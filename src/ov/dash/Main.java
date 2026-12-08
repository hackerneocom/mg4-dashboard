package ov.dash;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.EditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;

/**
 * 设置界面。就是一个 WebView 跑 assets/ui-settings.html，
 * 页面通过 window.dash 读写 config.json，不需要 adb。
 */
public class Main extends Activity {

    private static final String TAG = "OVDASH";
    /** 定位权限请求码 */
    private static final int REQ_LOC = 1001;
    /** 设置页是否在前台。Service 靠它决定主屏浮层让不让开。 */
    static volatile boolean visible;
    private WebView web;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        startForegroundService(new Intent(this, DashService.class));

        web = new WebView(this);
        // 先铺深色底，避免 WebView 初始化时闪白
        web.setBackgroundColor(0xFF0B1116);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "dash");
        web.loadUrl("file:///android_asset/ui-settings.html");
        setContentView(web);

        askLocation();
    }

    /** 设置页打开时查一次定位权限：被车机收走了就弹系统授权框。 */
    private void askLocation() {
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED) {
                return;
            }
            Log.e(TAG, "ask location permission");
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
        } catch (Throwable t) {
            Log.e(TAG, "askLocation fail: " + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code != REQ_LOC) {
            return;
        }
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        Log.e(TAG, "location permission granted=" + ok);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        ping();
    }

    @Override
    protected void onPause() {
        visible = false;
        ping();
        super.onPause();
    }

    /** 告诉服务重新判定浮层显隐，不依赖无障碍事件是否及时。 */
    private void ping() {
        sendBroadcast(new Intent(DashService.ACTION_CHECK).setPackage(getPackageName()));
    }

    @Override
    protected void onDestroy() {
        // 设置页是独立 WebView，Activity 退出就销毁，不拖内存
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    /** 当前包版本号，设置页显示用。 */
    private String verName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /** JS 接口。被 WebView 的 JS 线程调用，同步 IO 都是小文件。 */
    private class Bridge {

        /** 环境 + 当前配置。故意不含页面列表（扫 U 盘会很慢），那部分走 pages()。 */
        @JavascriptInterface
        public String info() {
            try {
                JSONObject o = new JSONObject();
                o.put("root", Paths.root(Main.this).getAbsolutePath());
                String ip = localIp();
                Log.e(TAG, "localIp=" + ip);
                o.put("ip", ip);
                TripStore ts = DashService.trips();
                o.put("tripOpen", ts != null && ts.isOpen());
                o.put("tripDb", ts != null && ts.file() != null
                        ? ts.file().getAbsolutePath() : "");
                o.put("usb", Paths.usbRoot(Main.this) != null);
                o.put("adb", AdbShell.reachable());
                o.put("perm", Perms.state());
                o.put("a11y", a11yOn());
                o.put("ver", verName());
                o.put("config", readConfigText());
                return o.toString();
            } catch (Throwable t) {
                Log.e(TAG, "info fail: " + t);
                return "{\"error\":\"" + t + "\"}";
            }
        }

        /** 三块屏的实时参数（分辨率 / dpi / 状态），用于配置页的「显示屏」卡片。 */
        @JavascriptInterface
        public String displays() {
            try {
                android.hardware.display.DisplayManager dm =
                        (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
                JSONArray arr = new JSONArray();
                if (dm == null) {
                    return "[]";
                }
                for (android.view.Display d : dm.getDisplays()) {
                    android.util.DisplayMetrics m = new android.util.DisplayMetrics();
                    d.getRealMetrics(m);          /* 真实分辨率，含 system decor */
                    JSONObject o = new JSONObject();
                    o.put("id", d.getDisplayId());
                    o.put("name", d.getName());
                    o.put("w", m.widthPixels);
                    o.put("h", m.heightPixels);
                    o.put("dpi", m.densityDpi);
                    o.put("density", m.density);
                    o.put("state", d.getState());
                    o.put("fps", Math.round(d.getRefreshRate()));
                    o.put("flags", d.getFlags());
                    o.put("rot", d.getRotation() * 90);
                    arr.put(o);
                }
                return arr.toString();
            } catch (Throwable t) {
                Log.e(TAG, "displays fail: " + t);
                return "{\"error\":\"" + t + "\"}";
            }
        }

        /** 扫描可选页面。可能读 U 盘，慢，单独给，让首屏先渲染。 */
        @JavascriptInterface
        public String pages() {
            try {
                return pagesJson();
            } catch (Throwable t) {
                Log.e(TAG, "pages fail: " + t);
                return "[]";
            }
        }

        /**
         * 用原生输入框收数字。车机自带输入法（com.zone.hmi.ime.mainscreen）在 WebView
         * 的 input 上会 ANR，换成原生 EditText 的 InputConnection 就正常。
         */
        @JavascriptInterface
        public void inputNumber(final String title, final String value, final String cb) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    final EditText et = new EditText(Main.this);
                    et.setInputType(InputType.TYPE_CLASS_NUMBER);
                    et.setText(value == null ? "" : value);
                    et.setSelection(et.getText().length());
                    new AlertDialog.Builder(Main.this)
                            .setTitle(title)
                            .setView(et)
                            .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface d, int w) {
                                    jsCall(cb, et.getText().toString());
                                }
                            })
                            .setNegativeButton("取消", null)
                            .show();
                }
            });
        }

        /** 关闭设置页：finish 掉 Activity，浮层由 onPause 的 ping 叫回来。 */
        @JavascriptInterface
        public void close() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    finish();
                }
            });
        }

        /** 备份：整个数据目录 → Download/ov.dash；库用一致性快照，不拷正在写的文件。 */
        @JavascriptInterface
        public String backupAll() {
            try {
                File src = Paths.root(Main.this);
                File dst = Paths.backupDir();
                if (!dst.exists() && !dst.mkdirs()) {
                    return "建目录失败: " + dst;
                }
                TripStore ts = DashService.trips();
                File snap = null;
                if (ts != null && ts.isOpen()) {
                    snap = new File(getCacheDir(), "backup-snap.db");
                    if (!ts.snapshot(snap)) {
                        snap = null;
                    }
                }
                int n = 0;
                File[] fs = src.listFiles();
                if (fs != null) {
                    for (File f : fs) {
                        if (f.getName().equals("ovdash.db")) {
                            continue;                       /* 用快照代替 */
                        }
                        if (f.isDirectory()) {
                            n += Paths.copyDir(f, new File(dst, f.getName()));
                        } else {
                            Paths.copyFile(f, new File(dst, f.getName()));
                            n++;
                        }
                    }
                }
                if (snap != null) {
                    Paths.copyFile(snap, new File(dst, "ovdash.db"));
                    snap.delete();
                    n++;
                }
                Log.e(TAG, "backup -> " + dst + " (" + n + " files)");
                return "";
            } catch (Throwable t) {
                Log.e(TAG, "backup fail: " + t);
                return String.valueOf(t);
            }
        }

        /** 导入：Download/ov.dash → 数据目录；先关库，导完广播全量重载。 */
        @JavascriptInterface
        public String importAll() {
            try {
                File src = Paths.backupDir();
                if (!src.exists()) {
                    return "没有备份目录: " + src;
                }
                TripStore ts = DashService.trips();
                if (ts != null) {
                    ts.close();                             /* 必须先关，否则句柄还指着旧文件 */
                }
                int n = Paths.copyDir(src, Paths.root(Main.this));
                /* 重启服务：keys.txt 只有 onCreate 会读，reload 不够 */
                sendBroadcast(new Intent(DashService.ACTION_RESTART).setPackage(getPackageName()));
                Log.e(TAG, "import <- " + src + " (" + n + " files)");
                return "";
            } catch (Throwable t) {
                Log.e(TAG, "import fail: " + t);
                return String.valueOf(t);
            }
        }

        /** 只读刷新权限状态（不修），设置页打开时用。 */
        @JavascriptInterface
        public void permRefresh() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String st = Perms.readOnly(Main.this);
                        /* 静默刷新：只更新行内状态，不弹 toast */
                        jsCall2("onPermsSilent", st, !Perms.ok());
                    } catch (Throwable t) {
                        jsCall2("onPerms", "自检异常", true);
                    }
                }
            }, "ovdash-permrefresh").start();
        }

        /** 权限自检的当前状态，给设置页刷新用。 */
        @JavascriptInterface
        public String permState() {
            return Perms.state();
        }

        /** 一键修复权限，结果异步回调到 onPerms()。 */
        @JavascriptInterface
        public void fixPerms() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String fixed = Perms.checkAndFix(Main.this);
                        String st = Perms.state();
                        boolean ok = "全部正常".equals(st);
                        String msg;
                        if (!ok) {
                            msg = st;                       /* 仍缺：xxx */
                        } else if (fixed.isEmpty()) {
                            msg = "权限已就绪";
                        } else {
                            msg = "已修复：" + fixed.trim();
                        }
                        jsCall2("onPerms", msg, !ok);
                    } catch (Throwable t) {
                        Log.e(TAG, "fixPerms fail: " + t);
                        jsCall2("onPerms", "修复失败", true);
                    }
                }
            }, "ovdash-fixperms").start();
        }

        /** 开 / 关 adbd 的 TCP 监听，结果异步回调到 onAdb()。 */
        @JavascriptInterface
        public void setAdb(final boolean on) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    boolean ok = AdbShell.setTcp(on);
                    jsCall2("onAdb", ok ? (on ? "ADB 已开启" : "ADB 已关闭")
                            : "操作失败，请检查权限", !ok);
                }
            }, "ovdash-adbtoggle").start();
        }

        /** 当前 adbd TCP 状态。 */
        @JavascriptInterface
        public boolean adbOn() {
            return AdbShell.reachable();
        }

        /** 点版本号：检查并安装新版本。 */
        @JavascriptInterface
        public void checkUpdate() {
            Updater.check(Main.this, new Updater.Cb() {
                @Override
                public void on(String text, boolean bad) {
                    jsCall2("onUpdate", text, bad);
                }
            });
        }

        /** 行程列表分页。 */
        @JavascriptInterface
        public String trips(int page, int size) {
            TripStore ts = DashService.trips();
            return ts == null ? "{\"total\":0,\"rows\":[]}" : ts.trips(page, size);
        }

        /** 单段详情 + 曲线点。step 是降采样秒数。 */
        @JavascriptInterface
        public String tripDetail(long id, int step) {
            TripStore ts = DashService.trips();
            return ts == null ? "{}" : ts.detail(id, step);
        }

        /** 按日聚合。 */
        @JavascriptInterface
        public String tripStats(int days) {
            TripStore ts = DashService.trips();
            return ts == null ? "{\"rows\":[]}" : ts.stats(days);
        }

        /** 单日详情 + 全天曲线点。 */
        @JavascriptInterface
        public String tripDay(int day, int step) {
            TripStore ts = DashService.trips();
            return ts == null ? "{}" : ts.dayDetail(day, step);
        }

        /** 单日轨迹点（经纬度 ×1e7，已抽样）。 */
        @JavascriptInterface
        public String tripTrack(int day, int maxPts) {
            TripStore ts = DashService.trips();
            return ts == null ? "{\"points\":[]}" : ts.track(day, maxPts);
        }

        /**
         * 写配置并通知服务。返回空串表示成功，否则是错误信息。
         * full=true 重建所有屏（改了显示模式/页面）；false 只热更新标量（刷新周期/端口）。
         */
        @JavascriptInterface
        public String save(String json, boolean full) {
            try {
                File f = new File(Paths.root(Main.this), "config.json");
                Config.parse(new JSONObject(json)).save(f);
                String act = full ? DashService.ACTION_RELOAD : DashService.ACTION_CONFIG;
                sendBroadcast(new Intent(act).setPackage(getPackageName()));
                Log.e(TAG, "settings saved (" + (full ? "full" : "light") + ") -> " + f);
                return "";
            } catch (Throwable t) {
                Log.e(TAG, "settings save fail: " + t);
                return String.valueOf(t);
            }
        }
    }

    private String readConfigText() {
        File f = new File(Paths.root(this), "config.json");
        if (!f.exists()) {
            Config.defaults().save(f);
        }
        try {
            byte[] buf = new byte[(int) f.length()];
            FileInputStream in = new FileInputStream(f);
            int n = in.read(buf);
            in.close();
            return new String(buf, 0, Math.max(n, 0), "UTF-8");
        } catch (Throwable t) {
            return "{}";
        }
    }

    /** 两个目录下所有 html，按目录分组靠 dir 字段区分。 */
    private String pagesJson() {
        JSONArray arr = new JSONArray();
        for (File dir : Paths.scanDirs(this)) {
            List<File> found = new ArrayList<>();
            collect(dir, found, 2);
            Collections.sort(found, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getAbsolutePath().compareTo(b.getAbsolutePath());
                }
            });
            String base = dir.getAbsolutePath();
            for (File f : found) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("path", f.getAbsolutePath());
                    o.put("name", f.getAbsolutePath().substring(base.length() + 1));
                    o.put("dir", Paths.label(this, dir));
                    o.put("size", f.length());
                    arr.put(o);
                } catch (Throwable ignore) {
                    // 单个文件出错不影响整个列表
                }
            }
        }
        return arr.toString();
    }

    /** 递归最多 maxDepth 层，跳过隐藏目录。U 盘里文件可能很多，封顶 300 个。 */
    private void collect(File dir, List<File> out, int maxDepth) {
        if (dir == null || !dir.isDirectory() || out.size() >= 300) {
            return;
        }
        File[] fs;
        try {
            fs = dir.listFiles();
        } catch (Throwable t) {
            return;
        }
        if (fs == null) {
            return;
        }
        for (File f : fs) {
            if (out.size() >= 300) {
                return;
            }
            String name = f.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (f.isDirectory()) {
                if (maxDepth > 0) {
                    collect(f, out, maxDepth - 1);
                }
            } else {
                String n = name.toLowerCase();
                if (n.endsWith(".html") || n.endsWith(".htm")) {
                    out.add(f);
                }
            }
        }
    }

    /**
     * 手机能访问到的局域网 IP。车机内部有一堆 172.31.x 的 eth/vlan 网卡（车载以太网），
     * 先枚举到就会拿到那些地址，所以必须优先挑 wlan，否则显示的地址手机根本连不上。
     */
    /** 调页面里的全局函数，参数按 JSON 字符串转义。 */
    private void jsCall(String fn, String arg) {
        if (web == null || fn == null || fn.isEmpty()) {
            return;
        }
        try {
            web.evaluateJavascript("window." + fn + "&&window." + fn + "("
                    + JSONObject.quote(arg) + ")", null);
        } catch (Throwable t) {
            Log.e(TAG, "jsCall fail: " + t);
        }
    }

    /**
     * 带一个布尔参数的 JS 回调，用来区分成功/失败样式。
     * 升级流程在后台线程跑，而 WebView 只能在主线程调，所以这里必须切回去。
     */
    private void jsCall2(final String fn, final String text, final boolean bad) {
        if (fn == null || fn.isEmpty()) {
            return;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web == null) {
                    return;
                }
                try {
                    web.evaluateJavascript("window." + fn + "&&window." + fn + "("
                            + JSONObject.quote(text) + "," + bad + ")", null);
                } catch (Throwable t) {
                    Log.e(TAG, "jsCall2 fail: " + t);
                }
            }
        });
    }

    private String localIp() {
        String other = null;
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String ip = firstV4(ni);
                if (ip == null) {
                    continue;
                }
                String n = ni.getName().toLowerCase();
                if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")) {
                    return ip;
                }
                if (other == null && !internalNic(n)) {
                    other = ip;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "localIp fail: " + t);
        }
        return other == null ? "" : other;
    }

    private static String firstV4(NetworkInterface ni) {
        Enumeration<InetAddress> addrs = ni.getInetAddresses();
        while (addrs.hasMoreElements()) {
            InetAddress a = addrs.nextElement();
            if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                return a.getHostAddress();
            }
        }
        return null;
    }

    /** 车机内部网卡 / 蜂窝：不作为对外地址展示。 */
    private static boolean internalNic(String n) {
        return n.startsWith("eth") || n.startsWith("vlan") || n.startsWith("rmnet")
                || n.startsWith("ccmni") || n.startsWith("pdp") || n.startsWith("wwan")
                || n.startsWith("clat") || n.startsWith("sit") || n.startsWith("tun")
                || n.startsWith("dummy");
    }

    private boolean a11yOn() {
        try {
            String s = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (s == null) {
                return false;
            }
            // 系统里存的是短名 ov.dash/.TopWatcher，dumpsys 才展开成全名
            String full = getPackageName() + "/" + TopWatcher.class.getName();
            String brief = getPackageName() + "/." + TopWatcher.class.getSimpleName();
            return s.contains(full) || s.contains(brief);
        } catch (Throwable t) {
            return false;
        }
    }
}
