package ov.dash;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 自升级。
 *
 * 车机 ROM 不允许普通 app 走 PackageInstaller（会话能建、commit 也返回成功，
 * 但系统完全不处理）。德赛自带的 com.desay.xadb 在 8080 上开了个口子，
 * 它执行的是 pm install --user 0 -i com.zone.hmi.appstore -r，
 * installer 能保住 —— launcher 只认 installer=appstore 的包，否则图标不显示。
 *
 * 所以流程是：下载固定地址的 APK → 读它自己的 versionCode → 比当前新就
 * multipart POST 到 127.0.0.1:8080/install。
 */
final class Updater {

    private static final String TAG = "OVDASH";

    /** 发版只换附件、不改 tag，固定地址永远是最新包。 */
    static final String URL_APK =
            "https://git.foresh.com/kicer/mg4-dashboard/releases/download/v1.0.0/ovdash.apk";

    /** 德赛 xadb 的安装接口（车机本机）。 */
    private static final String URL_INSTALL = "http://127.0.0.1:8080/install";

    interface Cb {
        void on(String text, boolean bad);
    }

    private Updater() {
    }

    /** 后台线程：下载、比对、交给 xadb 安装。cb 可为 null（广播触发时只打日志）。 */
    static void check(final Context ctx, final Cb cb) {
        say(cb, "正在检查更新…", false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                File out = new File(ctx.getCacheDir(), "update.apk");
                String err = download(URL_APK, out);
                if (err != null) {
                    say(cb, "下载失败：" + err, true);
                    return;
                }
                PackageInfo apk = ctx.getPackageManager()
                        .getPackageArchiveInfo(out.getAbsolutePath(), 0);
                if (apk == null) {
                    say(cb, "APK 解析失败", true);
                    return;
                }
                int cur = 0;
                try {
                    cur = ctx.getPackageManager()
                            .getPackageInfo(ctx.getPackageName(), 0).versionCode;
                } catch (Throwable ignore) {
                    // 取不到当 0
                }
                Log.e(TAG, "update check: remote=" + apk.versionCode
                        + " (" + apk.versionName + ") local=" + cur);
                if (apk.versionCode <= cur) {
                    out.delete();
                    say(cb, "已是最新 v" + apk.versionName, false);
                    return;
                }
                say(cb, "发现 v" + apk.versionName + "，正在安装…", false);
                String res = postApk(out);
                if (res == null) {
                    say(cb, "安装接口无响应", true);
                } else if (res.contains("Success")) {
                    say(cb, "已安装 v" + apk.versionName, false);
                } else {
                    say(cb, "安装失败：" + res.replace('\n', ' '), true);
                }
            }
        }, "ovdash-update").start();
    }

    private static void say(Cb cb, String text, boolean bad) {
        Log.e(TAG, "update: " + text);
        if (cb != null) {
            cb.on(text, bad);
        }
    }

    private static String download(String url, File out) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            if (code != 200) {
                return "HTTP " + code;
            }
            InputStream in = c.getInputStream();
            FileOutputStream fos = new FileOutputStream(out);
            try {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    fos.write(b, 0, n);
                }
            } finally {
                closeQuietly(in);
                closeQuietly(fos);
            }
            Log.e(TAG, "update: downloaded " + out.length() + " bytes");
            return null;
        } catch (Throwable t) {
            return String.valueOf(t);
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    /** multipart/form-data，字段名必须是 file（跟 xadb 页面里的一致）。 */
    private static String postApk(File apk) {
        String boundary = "----ovdash" + System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(URL_INSTALL).openConnection();
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setConnectTimeout(5000);
            c.setReadTimeout(180000);
            c.setRequestProperty("Content-Type",
                    "multipart/form-data; boundary=" + boundary);
            OutputStream os = c.getOutputStream();
            try {
                os.write(("--" + boundary + "\r\n").getBytes("UTF-8"));
                os.write(("Content-Disposition: form-data; name=\"file\";"
                        + " filename=\"ovdash.apk\"\r\n").getBytes("UTF-8"));
                os.write("Content-Type: application/vnd.android.package-archive\r\n\r\n"
                        .getBytes("UTF-8"));
                FileInputStream in = new FileInputStream(apk);
                try {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        os.write(b, 0, n);
                    }
                } finally {
                    closeQuietly(in);
                }
                os.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
            } finally {
                closeQuietly(os);
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) {
                return "HTTP " + code;
            }
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            try {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) {
                    bo.write(b, 0, n);
                }
            } finally {
                closeQuietly(in);
            }
            String text = new String(bo.toByteArray(), "UTF-8").trim();
            Log.e(TAG, "update: install resp " + code + " -> " + text);
            return text.isEmpty() ? ("HTTP " + code) : text;
        } catch (Throwable t) {
            Log.e(TAG, "update post fail: " + t);
            return null;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            if (c != null) {
                c.close();
            }
        } catch (Throwable ignore) {
            // ignore
        }
    }
}
