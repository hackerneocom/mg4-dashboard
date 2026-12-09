package ov.dash;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;

/**
 * 只读 HTTP 接口，给外部工具取数据用。
 * 只支持 GET + Connection: close，单线程串行处理：请求都是几十字节，1Hz 轮询足够。
 * 绑定 0.0.0.0 而不是具体网卡 IP，WiFi 断开重连都不需要重新 bind。
 */
final class HttpFeed {

    private static final String TAG = "OVDASH";

    /** 数据来源。由服务实现，这里只管收发，不碰采集逻辑。 */
    interface Provider {
        /** 最近一次采集的完整 JSON，可能为 null（还没采到）。 */
        String json();
    }

    private final int port;
    private final Provider src;
    private ServerSocket ss;
    private Thread thread;
    private volatile boolean running;

    private final File cacheDir;
    private final Context ctx;

    HttpFeed(int port, File cacheDir, Context ctx, Provider src) {
        this.port = port;
        this.cacheDir = cacheDir;
        this.ctx = ctx;
        this.src = src;
    }

    /** 端口被占等失败只返回 false，调用方记日志即可，不能影响采集和浮层。 */
    boolean start() {
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", port));
        } catch (Throwable t) {
            Log.e(TAG, "http bind fail " + port + ": " + t);
            closeQuietly();
            return false;
        }
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "ovdash-http");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    void stop() {
        running = false;
        closeQuietly();
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void closeQuietly() {
        try {
            if (ss != null) {
                ss.close();
            }
        } catch (Throwable ignore) {
            // 已经关了
        }
        ss = null;
    }

    private void loop() {
        while (running) {
            Socket s;
            try {
                s = ss.accept();
            } catch (Throwable t) {
                if (running) {
                    Log.e(TAG, "http accept fail: " + t);
                }
                return;
            }
            try {
                s.setSoTimeout(3000);   /* 半开连接 3 秒踢掉，不会被一个卡住的浏览器拖死 */
                handle(s);
            } catch (Throwable t) {
                // 单个连接出错不影响服务
            } finally {
                try {
                    s.close();
                } catch (Throwable ignore) {
                    // 已关闭
                }
            }
        }
    }

    private void handle(Socket s) throws IOException {
        InputStream in = s.getInputStream();
        String line = readLine(in, 2048);
        if (line == null || line.isEmpty()) {
            return;
        }
        /* 请求头必须读完：带着未读数据 close 会让内核发 RST，
           客户端可能连已经发出的响应体一起丢掉（实测 /health 只剩头） */
        java.util.Map<String, String> hdr = readHeaders(in, 8192);

        String[] p = line.split(" ");
        if (p.length < 2) {
            return;
        }
        String method = p[0];
        String path = p[1];
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) {
            query = path.substring(q + 1);
            path = path.substring(0, q);
        }

        if ("/install".equals(path)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 上传 APK");
                return;
            }
            handleInstall(s, query, in, hdr);
            return;
        }

        /* 文件浏览：服务就在车机上，直接读本地文件系统，不用 adb */
        if (path.startsWith("/files/")) {
            handleFiles(s, path.substring(7), query, method, in, hdr);
            return;
        }

        if (!"GET".equals(method)) {
            send(s, 405, "text/plain; charset=utf-8", "只支持 GET");
            return;
        }

        if ("/".equals(path)) {
            sendAsset(s, "index.html", "text/html; charset=utf-8");
        } else if ("/keys.txt".equals(path)) {
            /* 字段分类表，手机端控制台按它分组显示；直接读 assets 里的同一份 */
            sendAsset(s, "keys.txt", "text/plain; charset=utf-8");
        } else if ("/json".equals(path)) {
            String body = pick(src.json(), query);
            send(s, 200, "application/json; charset=utf-8", body == null ? "{}" : body);
        } else if ("/trips".equals(path)) {
            TripStore ts = DashService.trips();
            int page = intParam(query, "page", 1);
            int size = intParam(query, "size", 20);
            send(s, 200, "application/json; charset=utf-8",
                    ts == null ? "{\"total\":0,\"rows\":[]}" : ts.trips(page, size));
        } else if (path.startsWith("/trips/")) {
            TripStore ts = DashService.trips();
            long id = 0;
            try {
                id = Long.parseLong(path.substring(7).trim());
            } catch (Throwable ignore) {
                // 非法 id 走 0，查询返回空
            }
            int step = intParam(query, "step", 5);
            send(s, 200, "application/json; charset=utf-8",
                    ts == null ? "{}" : ts.detail(id, step));
        } else if ("/stats".equals(path)) {
            TripStore ts = DashService.trips();
            int days = intParam(query, "days", 30);
            send(s, 200, "application/json; charset=utf-8",
                    ts == null ? "{\"rows\":[]}" : ts.stats(days));
        } else if ("/act".equals(path)) {
            /* 通用动作：可选启动 + 按文字点目标；找不到就按 nav 导航后再试。
               不回结果，前端从 onData 推送里看状态变化 */
            final String action = param(query, "x");
            final String act = param(query, "a");
            final String target = param(query, "t");
            final String nav = param(query, "nav");
            if (target == null || target.isEmpty()) {
                send(s, 400, "application/json; charset=utf-8",
                        "{\"ok\":false,\"error\":\"need t\"}");
                return;
            }
            new Thread(new Runnable() {
                public void run() {
                    try {
                        if (act != null && !act.isEmpty()) {
                            String cmd = "am start --activity-no-animation";
                            if (action != null && !action.isEmpty()) {
                                cmd += " -a " + action;
                            }
                            AdbShell.exec(ctx, cmd + " -n " + act, 6000);
                        }
                        TopWatcher w = TopWatcher.instance;
                        if (w == null) {
                            Log.e(TAG, "act: a11y not ready");
                            return;
                        }
                        /* 必须先导航到目标页：同一个 view-id 在不同二级 tab 下会被复用
                           （c_tab_indicator_item_text 在门窗页是「主驾车门」），直接点
                           目标会命中别的页面的同名节点，而且返回 true 看不出错 */
                        boolean navOk = true;
                        if (nav != null && !nav.isEmpty()) {
                            for (String n : nav.split(",")) {
                                if (!w.click(n, 1500)) {
                                    navOk = false;
                                    break;
                                }
                            }
                        }
                        boolean ok = navOk && w.click(target, 1500);
                        Log.e(TAG, "act " + target + " ok=" + ok);
                    } catch (Throwable t) {
                        Log.e(TAG, "act fail: " + t);
                    } finally {
                        /* 操作把设置页切到了前台，点完回桌面，用户不用自己返回 */
                        if (act != null && !act.isEmpty()) {
                            try {
                                AdbShell.exec(ctx, "am start -a android.intent.action.MAIN"
                                        + " -c android.intent.category.HOME", 4000);
                            } catch (Throwable ignore) {
                                // 回桌面失败不影响动作本身
                            }
                        }
                    }
                }
            }).start();
            send(s, 200, "application/json; charset=utf-8", "{\"ok\":true}");
        } else if ("/aidlset".equals(path)) {
            /* 走 AIDL 直写，比点设置页 UI 快得多。目前只有无线充电面板开关。 */
            final String k = param(query, "k");
            final String v = param(query, "v");
            new Thread(new Runnable() {
                public void run() {
                    int r;
                    try {
                        if ("wirelesscharging".equals(k)) {
                            r = Signals.wcSet(ctx.getPackageName(), "1".equals(v) ? 1 : 0);
                        } else {
                            r = -997;
                        }
                    } catch (Throwable t) {
                        r = -999;
                    }
                    Log.e(TAG, "aidlset " + k + "=" + v + " -> " + r);
                    /* 成功才响，失败不响，避免给了错误反馈。
                       用系统点击音（和设置页点开关同一个），走「系统音效」通道 */
                    if (r == 0) {
                        try {
                            android.media.AudioManager am = (android.media.AudioManager)
                                    ctx.getSystemService(Context.AUDIO_SERVICE);
                            if (am != null) {
                                am.playSoundEffect(android.media.AudioManager.FX_KEY_CLICK);
                            }
                        } catch (Throwable ignore) {
                            // 没声音不影响动作本身
                        }
                    }
                }
            }).start();
            send(s, 200, "application/json; charset=utf-8", "{\"ok\":true}");
        } else if ("/config".equals(path)) {
            File f = new File(Paths.root(ctx), "config.json");
            if (!f.exists()) {
                send(s, 404, "application/json; charset=utf-8", "{}");
                return;
            }
            try {
                java.io.FileInputStream fis = new java.io.FileInputStream(f);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = fis.read(b)) > 0) {
                        bo.write(b, 0, n);
                    }
                } finally {
                    fis.close();
                }
                send(s, 200, "application/json; charset=utf-8",
                        new String(bo.toByteArray(), "UTF-8"));
            } catch (Throwable t) {
                send(s, 500, "text/plain; charset=utf-8", String.valueOf(t));
            }
        } else if ("/db".equals(path)) {
            sendDb(s);
        } else if ("/health".equals(path)) {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("ts", System.currentTimeMillis());
                o.put("ver", verName());
                o.put("ip", localIp());
                /* adb 通道：升级和装包都靠它 */
                o.put("adb", AdbShell.reachable());
                /* 权限是否全部就绪 */
                o.put("perm", Perms.ok());
                /* 行程库是否可用 */
                TripStore ts = DashService.trips();
                o.put("trip", ts != null && ts.isOpen());
                send(s, 200, "application/json; charset=utf-8", o.toString());
            } catch (Throwable t) {
                send(s, 500, "text/plain; charset=utf-8", String.valueOf(t));
            }
        } else {
            send(s, 404, "text/plain; charset=utf-8", "没有这个接口，可用：/json /health /install");
        }
    }

    /** POST /install：收一个 APK（裸二进制或 multipart 都行），交给内置 adb 装。 */
    private void handleInstall(Socket s, String query, InputStream in, java.util.Map<String, String> hdr)
            throws IOException {
        int len = 0;
        try {
            len = Integer.parseInt(hdr.containsKey("content-length")
                    ? hdr.get("content-length").trim() : "0");
        } catch (Throwable ignore) {
            // 当 0 处理
        }
        if (len <= 0) {
            send(s, 400, "text/plain; charset=utf-8", "没有请求体");
            return;
        }
        if (len > 100 * 1024 * 1024) {
            send(s, 413, "text/plain; charset=utf-8", "太大");
            return;
        }
        /* curl 上传大文件会先发 Expect: 100-continue 等回应，不答会白等 1 秒 */
        String expect = hdr.get("expect");
        if (expect != null && expect.toLowerCase().contains("100-continue")) {
            OutputStream eo = s.getOutputStream();
            eo.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
            eo.flush();
        }

        byte[] body = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(body, off, len - off);
            if (n <= 0) {
                break;
            }
            off += n;
        }
        if (off < len) {
            send(s, 400, "text/plain; charset=utf-8", "请求体不完整");
            return;
        }

        byte[] apk = extractFile(hdr.get("content-type"), body);
        if (apk == null || apk.length < 1024) {
            send(s, 400, "text/plain; charset=utf-8", "没找到 APK 数据");
            return;
        }
        /* ZIP 魔数：任何 APK 都是 zip，先粗筛掉 png/jpg 这类 */
        if (apk[0] != 'P' || apk[1] != 'K') {
            send(s, 400, "text/plain; charset=utf-8", "不是 APK：文件头不是 ZIP（选错文件了？）");
            return;
        }
        /* 只接 APK，并且保留原文件名（装完车机下载目录里一眼能认出是哪个包） */
        String name = param(query, "name");
        if (name == null || name.trim().isEmpty()) {
            name = "upload.apk";
        }
        name = name.replace('\\', '/');
        int sl = name.lastIndexOf('/');
        if (sl >= 0) {
            name = name.substring(sl + 1);
        }
        if (!name.toLowerCase().endsWith(".apk")) {
            send(s, 400, "text/plain; charset=utf-8", "只接受 .apk 文件");
            return;
        }
        File f = new File(cacheDir, name);
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            try {
                fos.write(apk);
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            send(s, 500, "text/plain; charset=utf-8", "写入失败：" + t);
            return;
        }
        /* 严格校验：能解析出包名才是真 APK，否则 png 改名成 .apk 也会溜进来 */
        android.content.pm.PackageInfo pi;
        try {
            pi = ctx.getPackageManager().getPackageArchiveInfo(f.getAbsolutePath(), 0);
        } catch (Throwable t) {
            pi = null;
        }
        if (pi == null || pi.packageName == null || pi.packageName.isEmpty()) {
            f.delete();
            send(s, 400, "text/plain; charset=utf-8", "不是有效的 APK：解析不出包名");
            return;
        }
        boolean keepIcon = !"0".equals(param(query, "icon"));
        String installer = DashService.config() == null ? null
                : DashService.config().installInstaller;
        Log.e(TAG, "http install: " + pi.packageName + " " + apk.length
                + "B name=" + name + " icon=" + keepIcon + " installer=" + installer);
        /* 同步等 pm install 的结果：装的是别的 app 时能拿到 Success/Failure；
         * 装的是本应用时进程会被杀掉，下面的 send 永远执行不到，
         * 前端会收到连接断开 —— 那本身就是「在重启」的信号 */
        String out = Updater.installFile(ctx, f, null, keepIcon, installer);
        boolean ok = out != null && out.contains("Success");
        send(s, 200, "application/json; charset=utf-8",
                "{\"ok\":" + ok + ",\"pkg\":\"" + pi.packageName + "\""
                        + ",\"size\":" + apk.length
                        + ",\"out\":\"" + jsonEsc(out == null ? "" : out) + "\"}");
    }

    /* ================= 文件浏览 ================= */

    private static final String FILES_HOME = "/sdcard/Download";

    /** 删除保护：这些目录本身不允许删（规范化后比较，/sdcard 会被解成 /storage/emulated/0） */
    private static final String[] FILES_GUARD = {
            "/", "/sdcard", "/storage", "/storage/emulated", "/storage/emulated/0",
            "/storage/self", "/storage/self/primary", "/mnt", "/system", "/vendor",
            "/data", "/data/media", "/data/media/0", "/sdcard/Download/../..",
    };

    private void handleFiles(Socket s, String op, String query, String method,
                             InputStream in, java.util.Map<String, String> hdr) throws IOException {
        if ("list".equals(op)) {
            filesList(s, query);
        } else if ("get".equals(op)) {
            filesGet(s, query);
        } else if ("put".equals(op)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 上传");
                return;
            }
            filesPut(s, query, in, hdr);
        } else if ("del".equals(op)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 删除");
                return;
            }
            filesDel(s, query);
        } else if ("mkdir".equals(op)) {
            if (!"POST".equals(method)) {
                send(s, 405, "text/plain; charset=utf-8", "请用 POST 新建");
                return;
            }
            filesMkdir(s, query);
        } else {
            send(s, 404, "text/plain; charset=utf-8", "未知的文件操作");
        }
    }

    /** GET /files/list?path= —— 列目录；传进来的是文件就告诉前端去下载 */
    private void filesList(Socket s, String query) throws IOException {
        String p = param(query, "path");
        if (p == null || p.isEmpty()) {
            p = FILES_HOME;
        }
        File dir = new File(p);
        if (!dir.exists()) {
            sendJson(s, "{\"ok\":false,\"error\":\"路径不存在\"}");
            return;
        }
        if (!dir.isDirectory()) {
            sendJson(s, "{\"ok\":true,\"isDir\":false,\"path\":\"" + jsonEsc(p) + "\"}");
            return;
        }
        File[] fs = dir.listFiles();
        if (fs == null) {
            sendJson(s, "{\"ok\":false,\"error\":\"没有访问权限（Android 11 起 data/obb 受限）\"}");
            return;
        }
        java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean da = a.isDirectory(), db = b.isDirectory();
                if (da != db) {
                    return da ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        boolean trunc = fs.length > 500;
        int n = Math.min(fs.length, 500);
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\"ok\":true,\"isDir\":true,\"path\":\"").append(jsonEsc(p)).append('"');
        File par = dir.getParentFile();
        sb.append(",\"parent\":");
        sb.append(par == null ? "null" : "\"" + jsonEsc(par.getAbsolutePath()) + "\"");
        sb.append(",\"truncated\":").append(trunc);
        sb.append(",\"entries\":[");
        String base = p.endsWith("/") ? p : p + "/";
        for (int i = 0; i < n; i++) {
            File f = fs[i];
            if (i > 0) {
                sb.append(',');
            }
            boolean d = f.isDirectory();
            sb.append("{\"name\":\"").append(jsonEsc(f.getName()))
              .append("\",\"path\":\"").append(jsonEsc(base + f.getName()))
              .append("\",\"type\":\"").append(d ? "dir" : "file").append('"');
            if (!d) {
                sb.append(",\"size\":").append(f.length());
            }
            sb.append(",\"mtime\":").append(f.lastModified());
            sb.append('}');
        }
        sb.append("]}");
        sendJson(s, sb.toString());
    }

    /** GET /files/get?path= —— 直接吐文件流，支持中文文件名 */
    private void filesGet(Socket s, String query) throws IOException {
        String p = param(query, "path");
        File f = p == null ? null : new File(p);
        if (f == null || !f.isFile() || !f.canRead()) {
            send(s, 404, "text/plain; charset=utf-8", "文件不存在或不可读");
            return;
        }
        String raw = f.getName();
        String name = java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20");
        /* filename= 是给不认 RFC 5987 的旧客户端的 ASCII 兜底（非 ASCII 字符换下划线），
         * filename*= 才是完整文件名。只给 filename* 的话手机会拿到 get.bin */
        String ascii = raw.replaceAll("[^\\x20-\\x7e]", "_").replace("\"", "_");
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: application/octet-stream\r\n");
        h.append("Content-Length: ").append(f.length()).append("\r\n");
        h.append("Content-Disposition: attachment; filename=\"").append(ascii)
         .append("\"; filename*=UTF-8''").append(name).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");   /* 外部网页也能直接 fetch */
        h.append("Cache-Control: no-store\r\n");
        h.append("Connection: close\r\n\r\n");
        OutputStream out = s.getOutputStream();
        out.write(h.toString().getBytes("UTF-8"));
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] b = new byte[32768];
            int r;
            while ((r = fis.read(b)) > 0) {
                out.write(b, 0, r);
            }
        } finally {
            try {
                fis.close();
            } catch (Throwable ignore) {
                // 关不掉也不影响已发出去的数据
            }
        }
        out.flush();
    }

    /** POST /files/put?path=<目录>&name=<文件名> —— 上传单个文件到指定目录 */
    private void filesPut(Socket s, String query, InputStream in, java.util.Map<String, String> hdr)
            throws IOException {
        String dirPath = param(query, "path");
        String name = param(query, "name");
        if (dirPath == null || name == null || name.isEmpty()) {
            sendJson(s, "{\"ok\":false,\"error\":\"缺少 path 或 name\"}");
            return;
        }
        /* 只取 basename，防止名字里带 ../ 写到别处 */
        name = name.replace('\\', '/');
        int sl = name.lastIndexOf('/');
        if (sl >= 0) {
            name = name.substring(sl + 1);
        }
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            sendJson(s, "{\"ok\":false,\"error\":\"文件名不合法\"}");
            return;
        }
        File dir = new File(dirPath);
        if (!dir.isDirectory()) {
            sendJson(s, "{\"ok\":false,\"error\":\"目标不是目录\"}");
            return;
        }
        byte[] body = readBody(s, in, hdr, 200);
        if (body == null) {
            sendJson(s, "{\"ok\":false,\"error\":\"请求体读取失败或超过 200MB\"}");
            return;
        }
        byte[] data = extractFile(hdr.get("content-type"), body);
        if (data == null || data.length == 0) {
            sendJson(s, "{\"ok\":false,\"error\":\"没收到文件数据\"}");
            return;
        }
        File dst = new File(dir, name);
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(dst);
            try {
                fos.write(data);
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            sendJson(s, "{\"ok\":false,\"error\":\"写入失败：" + jsonEsc(String.valueOf(t)) + "\"}");
            return;
        }
        Log.e(TAG, "files put " + dst + " " + data.length + "B");
        sendJson(s, "{\"ok\":true,\"size\":" + data.length + "}");
    }

    /** POST /files/del?path= —— 删文件或整个目录，命中保护名单直接拒绝 */
    private void filesDel(Socket s, String query) throws IOException {
        String p = param(query, "path");
        if (p == null || p.isEmpty()) {
            sendJson(s, "{\"ok\":false,\"error\":\"缺少 path\"}");
            return;
        }
        File f = new File(p);
        String canon;
        try {
            canon = f.getCanonicalPath();
        } catch (Throwable t) {
            canon = f.getAbsolutePath();
        }
        for (String guard : FILES_GUARD) {
            if (canon.equals(guard)) {
                sendJson(s, "{\"ok\":false,\"error\":\"系统目录不允许删除\"}");
                return;
            }
        }
        if (!f.exists()) {
            sendJson(s, "{\"ok\":false,\"error\":\"路径不存在\"}");
            return;
        }
        boolean ok = deleteTree(f);
        Log.e(TAG, "files del " + canon + " -> " + ok);
        sendJson(s, ok ? "{\"ok\":true}"
                : "{\"ok\":false,\"error\":\"删除失败，可能无权限\"}");
    }

    /** POST /files/mkdir?path=<父目录>&name=<文件夹名> */
    private void filesMkdir(Socket s, String query) throws IOException {
        String dirPath = param(query, "path");
        String name = param(query, "name");
        if (dirPath == null || name == null || name.trim().isEmpty()) {
            sendJson(s, "{\"ok\":false,\"error\":\"缺少 path 或 name\"}");
            return;
        }
        name = name.trim().replace('\\', '/');
        int sl = name.lastIndexOf('/');
        if (sl >= 0) {
            name = name.substring(sl + 1);
        }
        if (name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            sendJson(s, "{\"ok\":false,\"error\":\"名字不合法\"}");
            return;
        }
        File parent = new File(dirPath);
        if (!parent.isDirectory()) {
            sendJson(s, "{\"ok\":false,\"error\":\"当前不是目录\"}");
            return;
        }
        File dst = new File(parent, name);
        if (dst.exists()) {
            sendJson(s, "{\"ok\":false,\"error\":\"已经有同名的了\"}");
            return;
        }
        boolean ok = dst.mkdirs();
        Log.e(TAG, "files mkdir " + dst + " -> " + ok);
        sendJson(s, ok ? "{\"ok\":true}"
                : "{\"ok\":false,\"error\":\"新建失败，可能无权限\"}");
    }

    private static boolean deleteTree(File f) {
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) {
                    deleteTree(c);
                }
            }
        }
        return f.delete();
    }

    /** 按 Content-Length 读完请求体；处理 Expect: 100-continue，超限返回 null */
    private static byte[] readBody(Socket s, InputStream in, java.util.Map<String, String> hdr,
                                   int maxMb) throws IOException {
        int len;
        try {
            len = Integer.parseInt(hdr.containsKey("content-length")
                    ? hdr.get("content-length").trim() : "0");
        } catch (Throwable t) {
            len = 0;
        }
        if (len <= 0 || len > maxMb * 1024 * 1024) {
            return null;
        }
        String expect = hdr.get("expect");
        if (expect != null && expect.toLowerCase().contains("100-continue")) {
            OutputStream eo = s.getOutputStream();
            eo.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes("UTF-8"));
            eo.flush();
        }
        byte[] body = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(body, off, len - off);
            if (n <= 0) {
                break;
            }
            off += n;
        }
        return off < len ? null : body;
    }

    private static void sendJson(Socket s, String body) throws IOException {
        send(s, 200, "application/json; charset=utf-8", body);
    }

    /** JSON 字符串转义：文件名里可能有引号、反斜杠、换行 */
    private static String jsonEsc(String v) {
        if (v == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(v.length() + 8);
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.toString();
    }

    /** multipart 取第一个文件；不是 multipart 就把整个 body 当文件。 */
    private static byte[] extractFile(String ctype, byte[] body) {
        if (ctype == null) {
            return body;
        }
        String ct = ctype.toLowerCase();
        if (!ct.startsWith("multipart/")) {
            return body;
        }
        int bi = ct.indexOf("boundary=");
        if (bi < 0) {
            return null;
        }
        String b = ctype.substring(bi + 9).trim();
        if (b.startsWith("\"")) {
            b = b.substring(1, b.length() - 1);
        }
        byte[] delim = ("--" + b).getBytes();
        int p1 = indexOf(body, delim, 0);
        if (p1 < 0) {
            return null;
        }
        byte[] sep = "\r\n\r\n".getBytes();
        int hs = indexOf(body, sep, p1);
        if (hs < 0) {
            return null;
        }
        int start = hs + 4;
        int end = indexOf(body, delim, start);
        if (end < 0) {
            return null;
        }
        int e = end;
        if (e >= 2 && body[e - 1] == '\n' && body[e - 2] == '\r') {
            e -= 2;
        }
        if (e <= start) {
            return null;
        }
        byte[] out = new byte[e - start];
        System.arraycopy(body, start, out, 0, out.length);
        return out;
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** 读请求头到 map（key 小写），最多 max 字节。 */
    private static java.util.Map<String, String> readHeaders(InputStream in, int max) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        int total = 0;
        try {
            while (total < max) {
                String l = readLine(in, max - total);
                if (l == null || l.isEmpty()) {
                    break;
                }
                total += l.length() + 2;
                int i = l.indexOf(':');
                if (i > 0) {
                    m.put(l.substring(0, i).trim().toLowerCase(), l.substring(i + 1).trim());
                }
            }
        } catch (Throwable ignore) {
            // 客户端提前断开
        }
        return m;
    }

    private String verName() {
        try {
            return ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 手机能连的那块网卡的地址；没连返回空串。 */
    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String n = ni.getName().toLowerCase();
                if (!n.startsWith("wlan") && !n.startsWith("ap") && !n.startsWith("swlan")) {
                    continue;
                }
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignore) {
            // 没网
        }
        return "";
    }

    /** 直接吐一个打包进 APK 的页面。 */
    private void sendAsset(Socket s, String name, String type) {
        try {
            InputStream in = ctx.getAssets().open(name);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    bo.write(b, 0, n);
                }
            } finally {
                in.close();
            }
            send(s, 200, type, new String(bo.toByteArray(), "UTF-8"));
        } catch (Throwable t) {
            Log.e(TAG, "sendAsset fail: " + t);
            try {
                send(s, 500, "text/plain; charset=utf-8", "页面读取失败");
            } catch (Throwable ignore) {
                // 客户端已断开
            }
        }
    }

    /** /json?keys=A,B —— 只返回指定字段。 */
    private static String pick(String json, String query) {
        String keys = param(query, "keys");
        if (json == null || keys == null || keys.isEmpty()) {
            return json;
        }
        try {
            JSONObject all = new JSONObject(json);
            JSONObject out = new JSONObject();
            for (String k : keys.split(",")) {
                k = k.trim();
                if (!k.isEmpty() && all.has(k)) {
                    out.put(k, all.opt(k));
                }
            }
            return out.toString();
        } catch (Throwable t) {
            return json;
        }
    }

    private static int intParam(String query, String name, int def) {
        String v = param(query, name);
        if (v == null || v.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    /** 下载 sqlite：先 VACUUM 一份快照，避免读到写到一半的页。 */
    private void sendDb(Socket s) {
        TripStore ts = DashService.trips();
        if (ts == null || !ts.isOpen()) {
            try {
                send(s, 503, "text/plain; charset=utf-8", "行程库未打开");
            } catch (Throwable ignore) {
                // 客户端已断开
            }
            return;
        }
        File snap = new File(cacheDir, "ovdash-snap.db");
        if (!ts.snapshot(snap)) {
            try {
                send(s, 500, "text/plain; charset=utf-8", "快照失败");
            } catch (Throwable ignore) {
                // ignore
            }
            return;
        }
        InputStream in = null;
        try {
            long len = snap.length();
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Content-Length: " + len + "\r\n"
                    + "Content-Disposition: attachment; filename=ovdash.db\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = s.getOutputStream();
            out.write(head.getBytes("UTF-8"));
            in = new FileInputStream(snap);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (Throwable t) {
            Log.e(TAG, "db download fail: " + t);
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignore) {
                // ignore
            }
            snap.delete();
        }
    }

    private static String param(String query, String name) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            if (i <= 0 || !name.equals(kv.substring(0, i))) {
                continue;
            }
            String v = kv.substring(i + 1);
            try {
                return URLDecoder.decode(v, "UTF-8");
            } catch (Throwable t) {
                return v;
            }
        }
        return null;
    }

    /** 读到空行为止，丢弃剩余请求头。 */
    private static void drainHeaders(InputStream in, int max) {
        int total = 0;
        try {
            while (total < max) {
                String l = readLine(in, max - total);
                if (l == null) {
                    return;
                }
                total += l.length() + 2;
                if (l.isEmpty()) {
                    return;
                }
            }
        } catch (Throwable ignore) {
            // 客户端提前断开，不影响已发出的响应
        }
    }

    /** 只读一行请求行就够，多余的头不解析。 */
    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c = -1;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                b.write(c);
            }
            if (b.size() > max) {
                break;
            }
        }
        if (c < 0 && b.size() == 0) {
            return null;
        }
        return new String(b.toByteArray(), "UTF-8");
    }

    private static void send(Socket s, int code, String type, String body) throws IOException {
        send(s, code, type, body, "");
    }

    private static void send(Socket s, int code, String type, String body, String extra)
            throws IOException {
        byte[] data = body == null ? new byte[0] : body.getBytes("UTF-8");
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(data.length).append("\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");   /* 外部网页也能直接 fetch */
        h.append("Cache-Control: no-store\r\n");
        h.append(extra);
        h.append("Connection: close\r\n\r\n");
        OutputStream out = s.getOutputStream();
        out.write(h.toString().getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private static String reason(int code) {
        switch (code) {
            case 200:
                return "OK";
            case 302:
                return "Found";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            default:
                return "Error";
        }
    }
}
