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
 * 但系统完全不处理）。而 adbd 的 shell 用户带 INSTALL_PACKAGES 权限，所以借它：
 * 内置一个最小 adb 客户端（AdbShell）连 127.0.0.1:5555，用 shell 身份执行
 * pm install --user 0 -i com.zone.hmi.appstore -r。
 * -i 必须带 —— launcher 只认 installer=appstore 的包，否则图标不显示。
 *
 * 流程：下载固定地址的 APK → 读它自己的 versionCode 比对 → adb 安装 → 重启后对账。
 */
final class Updater {

    private static final String TAG = "OVDASH";

    /** 发版只换附件、不改 tag，固定地址永远是最新包。 */
    static final String URL_APK =
            "https://git.foresh.com/kicer/mg4-dashboard/releases/download/v1.0.0/ovdash.apk";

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
                /* 前置条件：没网下载不了；adbd 没起也装不了。任一不满足就直接报错。 */
                if (!online(ctx)) {
                    say(cb, "无网络连接，无法检查更新", true);
                    return;
                }
                if (!AdbShell.reachable() && !enableAdbTcp()) {
                    say(cb, "adbd 没开无线调试，请在车机上开启无线 adb", true);
                    return;
                }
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
                installFile(ctx, out, apk.versionName);
            }
        }, "ovdash-update").start();
    }

    /**
     * 自己试着把 adbd 的 TCP 监听打开，用车机自带无线 adb 那套命令序列：
     * sys.usb.config none → service.adb.tcp.port 5555 → sys.usb.config adb。
     * 中间那步会触发 init 重启 adbd。属性写不进去（SELinux 拒绝）就只能靠用户手动开。
     */
    private static boolean enableAdbTcp() {
        try {
            Log.e(TAG, "update: 尝试自己开 adbd tcp");
            sh("setprop", "sys.usb.config", "none");
            sh("setprop", "service.adb.tcp.port", "5555");
            sh("setprop", "sys.usb.config", "adb");
        } catch (Throwable t) {
            Log.e(TAG, "update: setprop fail: " + t);
        }
        for (int i = 0; i < 8; i++) {
            if (AdbShell.reachable()) {
                Log.e(TAG, "update: adbd tcp 已就绪");
                return true;
            }
            try {
                Thread.sleep(1000);
            } catch (Throwable ignore) {
                // ignore
            }
        }
        return false;
    }

    private static void sh(String... args) throws Exception {
        Process p = Runtime.getRuntime().exec(args);
        int code = p.waitFor();
        Log.e(TAG, "update: " + String.join(" ", args) + " -> " + code);
    }

    /**
     * 当前有没有能上网的网络。不限定 WiFi —— 车机有 4G 模块，
     * 没连热点时走蜂窝一样能下载。
     */
    private static boolean online(Context ctx) {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return true;                 /* 拿不到就别拦着 */
            }
            android.net.Network n = cm.getActiveNetwork();
            if (n == null) {
                return false;
            }
            android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null
                    && c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable t) {
            Log.e(TAG, "online fail: " + t);
            return true;
        }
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

    /** 装之前写下目标版本，下次启动对账用。 */
    private static final String PENDING = "/sdcard/Download/ovdash-pending.txt";

    /**
     * 走内置 adb：APK 先落到 /sdcard/Download，再让 shell 身份执行 pm install。
     * -i com.zone.hmi.appstore 必须带，否则 installer 变 null，launcher 不认图标。
     *
     * pm install -r 会立刻杀掉本进程，所以拿不到命令输出；改为安装前写一个
     * 「预期版本」文件，重启后对比实际版本就知道成没成。
     */
    static void installFile(Context ctx, File apk, String expectVer) {
        try {
            File dst = new File("/sdcard/Download/ovdash-update.apk");
            Paths.copyFile(apk, dst);
            if (expectVer != null) {
                /* 手动上传的包装完不知道版本，跳过对账 */
                writeText(new File(PENDING), expectVer);
            }
            String cmd = "pm install --user 0 -i com.zone.hmi.appstore -r "
                    + dst.getAbsolutePath();
            Log.e(TAG, "update: " + cmd);
            AdbShell.exec(ctx, cmd, 60000);
            Log.e(TAG, "update: install 命令返回（正常情况走不到这）");
        } catch (Throwable t) {
            /* 安装把本进程杀掉，socket 断开是预期行为 */
            Log.e(TAG, "update: install 结束: " + t);
        }
    }

    /** 重启后对账：预期版本 == 当前版本 → 装成功，否则失败。 */
    static void checkPending(Context ctx) {
        File f = new File(PENDING);
        if (!f.exists()) {
            return;
        }
        String want = "";
        try {
            byte[] b = new byte[(int) f.length()];
            FileInputStream fis = new FileInputStream(f);
            try {
                int off = 0;
                while (off < b.length) {
                    int n = fis.read(b, off, b.length - off);
                    if (n <= 0) {
                        break;
                    }
                    off += n;
                }
            } finally {
                fis.close();
            }
            want = new String(b, "UTF-8").trim();
        } catch (Throwable t) {
            Log.e(TAG, "pending read fail: " + t);
        }
        f.delete();

        String now = "";
        try {
            now = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable ignore) {
            // 取不到就算了
        }
        if (want.isEmpty()) {
            return;
        }
        if (want.equals(now)) {
            Log.e(TAG, "升级成功：" + want);
        } else {
            Log.e(TAG, "升级失败：期望 " + want + "，实际 " + now);
        }
    }

    private static void writeText(File f, String text) {
        try {
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(text.getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            Log.e(TAG, "write " + f + " fail: " + t);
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
