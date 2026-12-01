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

        /** 距上次采集的秒数，-1 表示还没采过。 */
        double ageSec();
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
        String line = readLine(s.getInputStream(), 2048);
        if (line == null || line.isEmpty()) {
            return;
        }
        /* 请求头必须读完：带着未读数据 close 会让内核发 RST，
           客户端可能连已经发出的响应体一起丢掉（实测 /health 只剩头） */
        drainHeaders(s.getInputStream(), 2048);
        String[] p = line.split(" ");
        if (p.length < 2) {
            return;
        }
        if (!"GET".equals(p[0])) {
            send(s, 405, "text/plain; charset=utf-8", "只支持 GET");
            return;
        }

        String path = p[1];
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) {
            query = path.substring(q + 1);
            path = path.substring(0, q);
        }

        if ("/".equals(path)) {
            send(s, 302, "text/plain; charset=utf-8", "", "Location: /json\r\n");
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
        } else if ("/update".equals(path)) {
            Updater.check(ctx, null);
            send(s, 200, "text/plain; charset=utf-8", "checking");
        } else if ("/db".equals(path)) {
            sendDb(s);
        } else if ("/health".equals(path)) {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("ts", System.currentTimeMillis());
                o.put("age", src.ageSec());
                o.put("port", port);
                send(s, 200, "application/json; charset=utf-8", o.toString());
            } catch (Throwable t) {
                send(s, 500, "text/plain; charset=utf-8", String.valueOf(t));
            }
        } else {
            send(s, 404, "text/plain; charset=utf-8", "没有这个接口，可用：/json  /health");
        }
    }

    /** ?keys=A,B 只返回指定字段，方便外部脚本取一两个值；不传就返回全量。 */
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
