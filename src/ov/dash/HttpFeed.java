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
            handleInstall(s, in, hdr);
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
    private void handleInstall(Socket s, InputStream in, java.util.Map<String, String> hdr)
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
        File f = new File(cacheDir, "upload.apk");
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
        Log.e(TAG, "http install: " + apk.length + " bytes");
        send(s, 200, "application/json; charset=utf-8",
                "{\"ok\":true,\"size\":" + apk.length + "}");
        Updater.installFile(ctx, f, null);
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
