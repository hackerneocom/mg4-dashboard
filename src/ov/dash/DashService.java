package ov.dash;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import android.view.WindowManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;

/**
 * 副屏 HUD 服务（多屏 WebView 版）。
 *
 * 每个 enabled 的 screen 对应一个独立 WebView（View 不能跨窗口，必须一屏一实例）。
 * HTML 用 file:// 加载，同目录下的图片/CSS/JS 走相对路径即可。
 *
 * 文件布局（根目录 = Android/media/ov.dash/，公共可见，adb push 无需 chmod）:
 *   config.json       全局配置
 *   ui-cluster.html   仪表屏 UI
 *   ui-main.html      中控 UI
 *   ...               任意 png/css/js，相对路径引用
 * 页面也可以写绝对路径（以 / 开头），但 app 读不到时会白屏。
 */
public class DashService extends Service {

    private static final String TAG = "OVDASH";
    static final String ACTION_STOP = "ov.dash.stop";
    static final String ACTION_RELOAD = "ov.dash.reload";
    /** 轻量重载：只更新标量配置（refresh / topCheckMs / http），不重建 WebView。 */
    static final String ACTION_CONFIG = "ov.dash.config";
    /** 整个服务重启：导入备份后用，让 keys.txt 也重新加载。 */
    static final String ACTION_RESTART = "ov.dash.restart";
    /** 手动触发自升级检查（调试用，adb 广播即可）。 */
    static final String ACTION_UPDATE = "ov.dash.update";
    /** 验证内置 adb 客户端能不能连上本机 adbd。 */
    static final String ACTION_ADBTEST = "ov.dash.adbtest";
    /** 用内置 adb 装一次 /sdcard/Download/ovdash.apk（调试用）。 */
    static final String ACTION_ADBINSTALL = "ov.dash.adbinstall";
    static final String ACTION_PROBE = "ov.dash.probe";
    static final String ACTION_SCAN = "ov.dash.scan";
    static final String ACTION_TOP = "ov.dash.top";
    static final String ACTION_MC = "ov.dash.mc";
    static final String ACTION_JSON = "ov.dash.json";
    static final String ACTION_MEDIA = "ov.dash.media";
    /** 设置页开合时自己发，让主屏浮层立刻让开/回来。 */
    static final String ACTION_CHECK = "ov.dash.check";
    private static final long WATCHDOG_MS = 120_000L;
    private static final int TYPE_OVERLAY = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;

    /** 主线程：只负责 WebView 操作。 */
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 后台线程：负责 binder 采集，避免阻塞 UI。 */
    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Signals signals = Signals.create();
    private final List<ScreenCtx> screens = new ArrayList<>();

    private Config cfg = Config.defaults();
    /** 实例引用：HttpFeed 这类外部需要只读取配置（比如 installer 包名）。 */
    private static DashService svc;
    private File baseDir;
    private File cfgFile;
    private FileObserver observer;
    private boolean pumping;
    private int tick;
    /** 跨线程可见：主线程写，采集线程读，避免直接读 screens 列表。 */
    private volatile boolean active;
    /** 已注册「等 display 出现」的屏，避免重复注册 DisplayListener。 */
    private final Set<Integer> waiting = new HashSet<>();

    /** 只读 HTTP 接口；null = 未开或启动失败。 */
    private HttpFeed http;
    /** 行程库；null = 没开或打开失败（U 盘未插时不降级）。 */
    private static TripStore tripStore;
    /** 最近一次采集的原始对象，喂行程库用，避免每秒钟重新解析一遍 JSON。 */
    private JSONObject lastObj;
    /** 上一次看到的档位，变化时打日志，方便实测编码。 */
    private int lastGear = -999;
    /** 最近一次采集结果，采集线程写、HTTP 线程读。 */
    private volatile String lastJson;

    /** 一块屏一个 WebView。 */
    private static final class ScreenCtx {
        Config.Screen cfg;
        String slotName;
        Display disp;
        WebView web;
        WindowManager wm;
        WindowManager.LayoutParams lp;
        boolean attached;
    }

    /** 后台线程执行：采集完把 JSON 丢回主线程分发。 */
    private final Runnable loop = new Runnable() {
        @Override
        public void run() {
            final String json = collectJson();
            if (json != null) {
                lastJson = json;
                feedTrip();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        distribute(json);
                    }
                });
            }
            getSharedPreferences(Watchdog.PREF, MODE_PRIVATE).edit()
                    .putLong(Watchdog.KEY_HB, System.currentTimeMillis()).apply();
            if (bgHandler != null) {
                bgHandler.postDelayed(this, Math.max(500, cfg.refresh));
            }
        }
    };

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (ACTION_STOP.equals(a)) {
                stopSelf();
            } else if (ACTION_RELOAD.equals(a)) {
                reloadAll();
            } else if (ACTION_CONFIG.equals(a)) {
                applyConfigLight();
            } else if (ACTION_RESTART.equals(a)) {
                restartSelf();
            } else if (ACTION_UPDATE.equals(a)) {
                Updater.check(DashService.this, null);
            } else if (ACTION_ADBINSTALL.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        Updater.installFile(DashService.this,
                                new File("/sdcard/Download/ovdash.apk"), "1.0.28",
                                true, cfg == null ? null : cfg.installInstaller);
                    }
                }, "ovdash-adbinstall").start();
            } else if (ACTION_ADBTEST.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String r1 = AdbShell.exec(DashService.this,
                                    "appops get ov.dash GET_USAGE_STATS", 8000);
                            Log.e(TAG, "adbtest single -> [" + r1.trim() + "]");
                            String r2 = AdbShell.exec(DashService.this,
                                    "settings get secure enabled_accessibility_services", 8000);
                            Log.e(TAG, "adbtest settings -> [" + r2.trim() + "]");
                        } catch (Throwable e) {
                            Log.e(TAG, "adbtest fail: " + e);
                        }
                    }
                }, "ovdash-adbtest").start();
            } else if (ACTION_CHECK.equals(a)) {
                handler.post(topChecker);
            } else if (ACTION_PROBE.equals(a)) {
                // binder 扫描不能跑主线程
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        signals.probePool(getPackageName());
                    }
                }).start();
            } else if (ACTION_SCAN.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        doScan();
                    }
                }).start();
            } else if (ACTION_TOP.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        probeTop();
                    }
                }).start();
            } else if (ACTION_MC.equals(a)) {
                MediaCenterReader.init(DashService.this);
                MediaCenterReader.refresh();
            } else if (ACTION_JSON.equals(a)) {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            android.location.LocationManager lm =
                                    (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
                            Log.e(TAG, "json: " + signals.collect(lm, DashService.this));
                        } catch (Throwable t) {
                            Log.e(TAG, "json fail: " + t);
                        }
                    }
                }).start();
            } else if (ACTION_MEDIA.equals(a)) {
                Log.e(TAG, "media: title=" + MediaCenterReader.title
                        + " | artist=" + MediaCenterReader.artist
                        + " | album=" + MediaCenterReader.album
                        + " | src=" + MediaCenterReader.kind
                        + " | playing=" + MediaListener.playing
                        + " | appWindow=" + TopWatcher.hasAppWindow
                        + " | appPkg=" + TopWatcher.topAppPkg
                        + " || onDesktop=" + isOnDesktop()
                        + " | fgApp=" + topPkg
                        + " | pushCount=" + Signals.pushCount.get());
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        svc = this;
        startForeground(1, notif());

        baseDir = pickBaseDir();
        cfgFile = new File(baseDir, "config.json");
        cfg = Config.load(cfgFile);
        Log.e(TAG, "config loaded: refresh=" + cfg.refresh + " screens=" + cfg.screens.size());

        copyMissingAssets();
        /* 开机自检：appops / 通知监听 / 无障碍，缺了用 adb shell 补上 */
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            boot = "perm";
                            String fixed = Perms.checkAndFix(DashService.this);
                            /* 首次安装时权限是后补的：启动阶段 addView 已经失败过，
                               补完必须重建一次，否则浮层永远不出现 */
                            if (fixed != null && !fixed.isEmpty()) {
                                Log.e(TAG, "perms fixed, rebuild screens");
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        reloadAll();
                                    }
                                });
                            }
                            boot = "a11y";
                            if (!TopWatcher.connected) {
                                boot = "fail:a11y";
                                return;
                            }
                            boot = "adb";
                            if (!AdbShell.reachable()) {
                                boot = "fail:adb";
                                return;
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "perms thread fail: " + t);
                            boot = "fail:" + t;
                            return;
                        }
                        /* 权限自检跑完再重置媒体服务，别和自检抢 adb 通道 */
                        boot = "media";
                        resetMediaOnce();
                    }
                }, "ovdash-perms").start();
            }
        }, 5000);
        /* pm install 会先杀掉本进程再继续装，所以结果日志要等它写完再读 */
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                Updater.checkPending(DashService.this);
            }
        }, 20000);
        boolean ok = signals.bind(getPackageName());
        Log.e(TAG, "signals bind=" + ok);
        signals.loadExtra(baseDir);
        if (ok) {
            // 订阅 + 首次填充都放后台：几百个 key 全量读一遍要几秒
            new Thread(new Runnable() {
                @Override
                public void run() {
                    Log.e(TAG, "subscribe=" + signals.subscribeAll());
                    signals.primeCache();
                }
            }, "ovdash-subscribe").start();
        }
        // 媒体中心 bind 放在这里发起，不依赖无障碍/通知监听是否连上
        MediaCenterReader.init(this);
        // 无障碍事件到达时直接触发一次检查，不再靠定时轮询
        TopWatcher.onChange = new Runnable() {
            @Override
            public void run() {
                handler.post(topChecker);
            }
        };

        startWatchdog();
        startObserver();
        buildScreens();
        startHttp();
        startTripStore();
        registerReceiver(rx, filter());

        bgThread = new HandlerThread("ovdash-collect");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
        bgHandler.post(loop);
        Log.e(TAG, "service ready dir=" + baseDir);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (svc == this) {
            svc = null;
        }
        handler.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(rx);
        } catch (Throwable ignore) {
            // 未注册
        }
        if (observer != null) {
            observer.stopWatching();
        }
        destroyAll();
        if (http != null) {
            http.stop();
            http = null;
        }
        if (tripStore != null) {
            tripStore.close();
            tripStore = null;
        }
        if (bgHandler != null) {
            bgHandler.removeCallbacksAndMessages(null);
        }
        if (bgThread != null) {
            bgThread.quitSafely();
        }
        super.onDestroy();
        Log.e(TAG, "destroyed");
    }

    private IntentFilter filter() {
        IntentFilter f = new IntentFilter(ACTION_STOP);
        f.addAction(ACTION_RELOAD);
        f.addAction(ACTION_CONFIG);
        f.addAction(ACTION_RESTART);
        f.addAction(ACTION_UPDATE);
        f.addAction(ACTION_ADBTEST);
        f.addAction(ACTION_ADBINSTALL);
        f.addAction(ACTION_PROBE);
        f.addAction(ACTION_SCAN);
        f.addAction(ACTION_TOP);
        f.addAction(ACTION_MC);
        f.addAction(ACTION_JSON);
        f.addAction(ACTION_MEDIA);
        f.addAction(ACTION_CHECK);
        return f;
    }

    // ---------------- 多屏管理 ----------------

    private void buildScreens() {
        destroyAll();
        for (Config.Screen s : cfg.screens) {
            if (!s.enabled) {
                Log.e(TAG, "screen disabled: display=" + s.display);
                continue;
            }
            createScreen(s);
        }
        active = !screens.isEmpty();
        Log.e(TAG, "active screens=" + screens.size() + " active=" + active);
        handler.removeCallbacks(topChecker);
        if (active && needTopCheck()) {
            handler.post(topChecker);
        }
    }

    private void createScreen(final Config.Screen s) {
        final DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        Display d = dm.getDisplay(s.display);
        if (d == null) {
            // 同一块屏只注册一次，否则热重载会堆积多个 listener，副屏一出现就叠出多个 WebView
            if (!waiting.add(s.display)) {
                Log.e(TAG, "display " + s.display + " not ready, already waiting");
                return;
            }
            Log.e(TAG, "display " + s.display + " not ready, waiting");
            dm.registerDisplayListener(new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int id) {
                    if (id == s.display) {
                        waiting.remove(s.display);
                        handler.post(new Runnable() {
                            @Override
                            public void run() {
                                createScreen(s);
                            }
                        });
                    }
                }

                @Override
                public void onDisplayRemoved(int id) {
                    Log.e(TAG, "display removed " + id);
                }

                @Override
                public void onDisplayChanged(int id) {
                    // no-op
                }
            }, handler);
            return;
        }

        ScreenCtx c = new ScreenCtx();
        c.cfg = s;
        c.slotName = slotNameOf(s);
        c.disp = d;
        c.lp = makeLp(s);
        buildWeb(c);
        // onlyOnDesktop 的屏由 topChecker 决定何时挂上去，先加载不显示
        if (!s.onlyOnDesktop || s.launcherPkg.equals(currentTop())) {
            try {
                c.wm.addView(c.web, c.lp);
                c.attached = true;
            } catch (Throwable t) {
                Log.e(TAG, "addView fail display=" + s.display + ": " + t);
                c.web.destroy();
                c.web = null;
                return;
            }
        }
        screens.add(c);
        // 副屏可能晚于 buildScreens 就绪，这里必须同步一次，否则采集被 active 短路
        active = !screens.isEmpty();
        Log.e(TAG, "screen created display=" + s.display + " html=" + s.html + " attached=" + c.attached);
    }

    /** config 里的 name，没写就用 html 文件名去后缀。 */
    private static String slotNameOf(Config.Screen s) {
        if (s.name != null && !s.name.isEmpty()) {
            return s.name;
        }
        String h = s.html == null ? "" : s.html;
        int p = h.lastIndexOf('.');
        return p > 0 ? h.substring(0, p) : h;
    }

    private WindowManager.LayoutParams makeLp(Config.Screen s) {
        int height = s.height;
        int y = 0;
        /* 触摸支持开启时，主屏浮层裁到「状态栏下沿 ~ 信息窗底」这一段：
         * 上下都让给系统（状态栏 / 桌面卡片），只有内容带吃触摸，其余穿透。
         * canvas 内 1 单位 = 1.5 物理 px（660 -> 880 CSS -> 990 物理）。 */
        if (cfg.overlayClickable && s.display == 0) {
            y = 74;      /* 69 + 5：整体再下移 5 物理，离状态栏远一点 */
            height = 700;/* 700 物理 = 622.22 CSS，内容底边 BOT_Y=509.5 正好不裁 */
        }
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        /* 触摸支持关闭时才让事件穿透；打开后只有内容带吃触摸 */
        if (!cfg.overlayClickable) {
            flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height > 0 ? height : ViewGroup.LayoutParams.MATCH_PARENT,
                TYPE_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.y = y;
        return lp;
    }

    /** 建一套 WebView（含该 display 的 WindowManager），并开始加载 html。 */
    private void buildWeb(ScreenCtx c) {
        Context ctx = createDisplayContext(c.disp);
        c.wm = (WindowManager) ctx.getSystemService(WINDOW_SERVICE);
        c.web = new WebView(ctx);
        Log.e(TAG, "display=" + c.cfg.display + " density="
                + ctx.getResources().getDisplayMetrics().density
                + " dpi=" + ctx.getResources().getDisplayMetrics().densityDpi);
        c.web.setBackgroundColor(Color.TRANSPARENT);
        c.web.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        WebSettings ws = c.web.getSettings();
        ws.setJavaScriptEnabled(true);
        /* 页面都是本地文件，禁用缓存：否则 push 新页面后 WebView 还在跑旧版本 */
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        ws.setAllowFileAccess(true);
        ws.setAllowFileAccessFromFileURLs(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        c.web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                return serveFallbackScript(req);
            }
        });
        c.web.setVerticalScrollBarEnabled(false);
        c.web.setHorizontalScrollBarEnabled(false);
        loadScreen(c);
    }

    /** file:// 加载，同目录相对路径的图片/CSS/JS 自动可用。 */
    /**
     * 页面引用的 .js 在同目录找不到时（用户自己在 Download / U 盘维护的页面），
     * 按同名到 media 目录找官方副本顶上。同目录存在就返回 null 交给 WebView，
     * 其它资源（图片等）也一律不碰。
     */
    private WebResourceResponse serveFallbackScript(WebResourceRequest req) {
        try {
            Uri u = req == null ? null : req.getUrl();
            if (u == null || u.getPath() == null) {
                return null;
            }
            String path = u.getPath();
            if (!path.endsWith(".js") || !"file".equals(u.getScheme())) {
                return null;
            }
            if (new File(path).exists()) {
                return null;
            }
            String name = path.substring(path.lastIndexOf('/') + 1);
            File official = new File(baseDir, name);
            if (!official.exists()) {
                return null;
            }
            Log.e(TAG, "js fallback " + name + " -> " + official);
            return new WebResourceResponse("application/javascript", "utf-8",
                    new FileInputStream(official));
        } catch (Throwable t) {
            Log.e(TAG, "serveFallbackScript fail: " + t);
            return null;
        }
    }

    private void loadScreen(ScreenCtx c) {
        File f = resolve(c.cfg.html);
        if (!f.exists() && c.cfg.html.startsWith("/")) {
            // 绝对路径可能在 U 盘 / Download，拔掉后先找共享目录里的同名文件
            File alt = new File(baseDir, new File(c.cfg.html).getName());
            if (alt.exists()) {
                f = alt;
                Log.e(TAG, "fallback " + c.cfg.html + " -> " + f.getName());
            }
        }
        if (!f.exists()) {
            // 最后兜底：APK 自带的默认页，保证不白屏也不报错页
            f = new File(baseDir, "ui-main.html");
            if (!f.exists()) {
                copyAsset("ui-main.html", f);
            }
            Log.e(TAG, "fallback to default ui-main.html for " + c.cfg.html);
        }
        String url = Uri.fromFile(f).toString();
        /* 触摸支持开启时主屏窗口被裁短并下移 69 物理，告诉页面补偿 canvas 位置 */
        if (cfg.overlayClickable && c.cfg.display == 0) {
            url += (url.indexOf('?') >= 0 ? "&" : "?") + "cropped=1";
        }
        Log.e(TAG, "load screen display=" + c.cfg.display + " url=" + url + " exists=" + f.exists());
        c.web.loadUrl(url);
    }

    private void destroyAll() {
        handler.removeCallbacks(topChecker);
        for (ScreenCtx c : screens) {
            try {
                /* 隐藏状态（attached=false）下窗口仍然挂着，必须按 getParent 判断 */
                if (c.wm != null && c.web != null && c.web.getParent() != null) {
                    c.wm.removeViewImmediate(c.web);
                    c.attached = false;
                }
            } catch (Throwable ignore) {
                // 已移除
            }
            try {
                if (c.web != null) {
                    c.web.destroy();
                }
            } catch (Throwable ignore) {
                // 已销毁
            }
        }
        screens.clear();
        active = false;
    }

    private void reloadAll() {
        cfg = Config.load(cfgFile);
        Log.e(TAG, "reload config: refresh=" + cfg.refresh + " screens=" + cfg.screens.size());
        /* 页面已在 onCreate 同步过，这里不再 copyMissingAssets()：
         * 88KB 的写会触发 FileObserver 再 loadScreen 一次，纯属浪费。 */
        buildScreens();
        startHttp();
        startTripStore();
        /* buildScreens 会重建全部窗口，媒体卡片又会被压住，重新对齐一次。
           进度条也回到最后一步：权限/无障碍/ADB 不会因保存配置而变化，只重跑媒体。 */
        boot = "media";
        mediaCenterResetDone = false;
        resetMediaOnce();
    }


    /**
     * 轻量重载：只把标量字段搬到运行中的 cfg 上，不碰 screens。
     * 改刷新周期或 HTTP 端口时用这个，否则会把主屏曲线和轨迹一起清掉。
     */
    private void applyConfigLight() {
        Config fresh = Config.load(cfgFile);
        boolean httpChanged = fresh.httpEnabled != cfg.httpEnabled
                || fresh.httpPort != cfg.httpPort;
        cfg.refresh = fresh.refresh;
        cfg.topCheckMs = fresh.topCheckMs;
        cfg.mediaCenterReset = fresh.mediaCenterReset;
        cfg.httpEnabled = fresh.httpEnabled;
        cfg.httpPort = fresh.httpPort;
        if (httpChanged) {
            startHttp();
        }

        boolean tripChanged = fresh.tripEnabled != cfg.tripEnabled
                || !fresh.tripStorage.equals(cfg.tripStorage)
                || fresh.tripFlushSec != cfg.tripFlushSec
                || fresh.tripRetainDays != cfg.tripRetainDays;
        cfg.tripEnabled = fresh.tripEnabled;
        cfg.tripStorage = fresh.tripStorage;
        cfg.tripRetainDays = fresh.tripRetainDays;
        cfg.tripFlushSec = fresh.tripFlushSec;
        cfg.gearP = fresh.gearP;
        cfg.gearD = fresh.gearD;
        cfg.tripMinDur = fresh.tripMinDur;
        cfg.tripMinOdo = fresh.tripMinOdo;
        if (tripChanged) {
            startTripStore();
        }
        Log.e(TAG, "light config: refresh=" + cfg.refresh
                + " http=" + cfg.httpEnabled + ":" + cfg.httpPort);
    }

    /**
     * 重启自己：导入备份后 keys.txt 变了，只有 onCreate 会重新读它。
     * 用主线程 Handler 而不是自己的 handler —— onDestroy 会把本服务的回调全清掉。
     */
    private void restartSelf() {
        Log.e(TAG, "restart requested");
        final android.content.Context app = getApplicationContext();
        final Intent i = new Intent(app, DashService.class);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    app.startForegroundService(i);
                } catch (Throwable t) {
                    Log.e(TAG, "restart fail: " + t);
                }
            }
        }, 1200);
        stopSelf();
    }

    /** 起停只读 HTTP 接口：配置变了就重开；端口被占只记日志，不影响其它功能。 */
    private void startHttp() {
        if (http != null) {
            http.stop();
            http = null;
        }
        if (!cfg.httpEnabled) {
            Log.e(TAG, "http off");
            return;
        }
        HttpFeed f = new HttpFeed(cfg.httpPort, getCacheDir(), this, new HttpFeed.Provider() {
            @Override
            public String json() {
                return lastJson;
            }

        });
        if (f.start()) {
            http = f;
            Log.e(TAG, "http on 0.0.0.0:" + cfg.httpPort);
        }
    }

    // ---------------- 行程库 ----------------

    /** 给设置页的 bridge 用：拿当前行程库（可能为 null）。 */
    static TripStore trips() {
        return tripStore;
    }

    /** 给 HttpFeed 等外部用的配置只读入口。 */
    static Config config() {
        return svc == null ? null : svc.cfg;
    }

    /**
     * 起停行程库。默认内部目录；选 usb 时必须真挂载，否则不降级也不记录。
     */
    private void startTripStore() {
        if (tripStore != null) {
            tripStore.close();
            tripStore = null;
        }
        if (!cfg.tripEnabled) {
            Log.e(TAG, "trip store off");
            return;
        }
        File f;
        if ("usb".equals(cfg.tripStorage)) {
            File vol = Paths.usbRoot(this);
            if (vol == null) {
                Log.e(TAG, "trip store: usb 未挂载，不记录");
                return;
            }
            f = new File(new File(vol, "ovdash"), "ovdash.db");
        } else {
            f = new File(baseDir, "ovdash.db");
        }
        TripStore ts = new TripStore();
        ts.setFlushSec(cfg.tripFlushSec);
        ts.setGear((int) cfg.gearD, (int) cfg.gearP);
        if (ts.open(f)) {
            ts.trim(cfg.tripRetainDays);
            tripStore = ts;
        }
    }

    /** 每秒喂一次行程库：判档位、记点。只在行程中记。 */
    /**
     * 每秒跑一次。阀值事件只有两个：档位变了 → 写 seg + 建/更新 trip。
     * 其余时间只往 point 表添一个点，不查表、不算账。
     */
    private void feedTrip() {
        TripStore ts = tripStore;
        JSONObject o = lastObj;
        if (ts == null || o == null || !ts.isOpen()) {
            return;
        }
        long now = System.currentTimeMillis();
        int gear = o.optInt("GEAR", -999);

        /* 里程只用小计里程 TRIP1（0.1km 分辨率）。它无效时宁可不记，也不退回 ODO：
         * ODO 是 1km 分辨率，两者混用会让同一个字段量纲不一致。 */
        double t1raw = o.optDouble("IPK_TRIPMETER_TRIP1", Double.NaN);
        if (Double.isNaN(t1raw) || t1raw < 0) {
            return;                                   /* 里程不可用，这一秒不记 */
        }
        /* 入库全部 ×1000：米 / Wh每百公里 / 0.001% */
        int trip1 = toInt(t1raw * 1000);
        int aec = toInt(o.optDouble("IPK_AVERAGE_PC_AEC1", 0) * 1000);   /* Wh/100km */
        int soc = toInt(o.optDouble("BMS_SOC_PERCENT", 0) * 1000);       /* 0.001% */

        /* 档位变化：任何档都写 seg（含 R/N）；trip 逻辑在 TripStore 里只认 P/D */
        if (gear != lastGear) {
            Log.e(TAG, "gear " + lastGear + " -> " + gear);
            lastGear = gear;
            ts.onGear(gear, now, trip1, aec, soc,
                    toInt(o.optDouble("ODO_DISP", 0) * 1000));           /* 米 */
        }

        /* 只在 D 档记点：P 档车不动，记了也是重复坐标 */
        if (gear == cfg.gearD) {
            ts.addPoint(now,
                    toInt(o.optDouble("lat", 0) * 1e7),              /* 1e-7 度 */
                    toInt(o.optDouble("lon", 0) * 1e7),
                    toInt(o.optDouble("SPEED", 0) * 1000),           /* m/h */
                    soc,                                              /* 0.001% */
                    aec,                                              /* Wh/100km */
                    toInt(o.optDouble("BMS_DISP_PACK_CURRENT_ORG", 0) * 1000),  /* mA */
                    toInt(o.optDouble("BMS_DISP_PACK_VOL_ORG", 0) * 1000));     /* mV */
        }
    }


    private static int toInt(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return 0;
        }
        return (int) Math.round(d);
    }

    // ---------------- 数据推送 ----------------

    /** 后台线程：采集全部信号，返回 JSON 字符串。 */
    private String collectJson() {
        if (pumping || !active) {
            return null;
        }
        pumping = true;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            JSONObject o = signals.collect(lm, this);
            tick++;
            o.put("_tick", tick);
            lastObj = o;
            // 当前是否在桌面，以及前台包名，作为数据源交给 HTML 自行处理
            try {
                boolean desktop = isOnDesktop();
                o.put("onDesktop", desktop);
                o.put("boot", boot);
                if (topPkg != null) {
                    o.put("fgApp", topPkg);
                }
            } catch (Throwable ignore) {
                // 前台状态取不到不影响其他字段
            }
            return o.toString();
        } catch (Throwable t) {
            Log.e(TAG, "collect fail: " + t);
            return null;
        } finally {
            pumping = false;
        }
    }

    /** 主线程：把 JSON 推给各屏 WebView，值未变化时按策略跳过。 */
    private void distribute(String json) {
        for (ScreenCtx c : screens) {
            if (c.web == null) {
                continue;
            }
            try {
                String per = json.substring(0, json.length() - 1)
                        + ",\"_slot\":\"" + c.slotName + "\",\"_h\":" + c.cfg.height + "}";
                c.web.evaluateJavascript("window.onData&&window.onData(" + per + ")", null);
            } catch (Throwable t) {
                Log.e(TAG, "distribute fail display=" + c.cfg.display + ": " + t);
            }
        }
    }

    // ---------------- 资源 ----------------

    /** 相对路径按根目录展开；以 / 开头当绝对路径（外部目录里的页面）。 */
    private File resolve(String path) {
        if (path == null) {
            return new File(baseDir, "ui-main.html");
        }
        return path.startsWith("/") ? new File(path) : new File(baseDir, path);
    }

    /**
     * 页面根目录。优先 Android/media/<pkg>：文件管理器可见，adb push 不需要
     * 中转和 chmod（Android/data 下 push 会 fchown 失败）。
     * 没有外部存储时退回私有目录。
     */
    private File pickBaseDir() {
        File picked = Paths.root(this);
        migrateLegacy(getExternalFilesDir(null), picked);
        return picked;
    }

    /** 老版本的页面在 Android/data 下，首次切目录时搬一次，不覆盖已有文件。 */
    private void migrateLegacy(File from, File to) {
        if (from == null || to == null) {
            return;
        }
        if (new File(to, "config.json").exists()) {
            return;                       // 已经迁移过
        }
        File[] fs = from.listFiles();
        if (fs == null) {
            return;
        }
        int n = 0;
        for (File f : fs) {
            if (!f.isFile()) {
                continue;
            }
            File dst = new File(to, f.getName());
            if (dst.exists()) {
                continue;
            }
            try {
                Files.copy(f.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                n++;
            } catch (Throwable t) {
                Log.e(TAG, "migrate fail " + f.getName() + ": " + t);
            }
        }
        Log.e(TAG, "migrated " + n + " files -> " + to);
    }

    /**
     * 启动时把 APK 里的页面同步到 media，config.json 不动。
     *
     * 复制是幂等的，所以不做版本判断 —— 每次启动都覆盖，media 下的页面
     * 永远跟 APK 一致（以前用 "不存在才复制"，导致升级 APK 后车机还在跑
     * 半个月前的旧页面，改了什么新功能都看不到）。
     *
     * Download/ov.dash/ 只在目录不存在时创建一份，当作用户改页面的起点；
     * 一旦存在就一个字节不碰，用户在里面怎么改都保留。
     */
    private void copyMissingAssets() {
        /* 用 .asset-ver 记上次同步的版本名。assets 里的 html/txt 被 aapt2
         * 压成 Defl:N，拿不到 fd 也数不了长度，只能靠版本号判断。
         * 版本一致就跳过；不一致（含首次安装、文件缺失）则全部重刷一遍。 */
        String cur = verName();
        File stamp = new File(baseDir, ".asset-ver");
        String old = "";
        if (stamp.exists()) {
            BufferedReader r = null;
            try {
                r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(stamp), "UTF-8"));
                String line = r.readLine();
                if (line != null) {
                    old = line.trim();
                }
            } catch (Throwable ignore) {
                // 读不到就当没同步过
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Throwable ignore) {
                        // ignore
                    }
                }
            }
        }

        if (!cur.equals(old)) {
            copyAsset("ui-main.html", new File(baseDir, "ui-main.html"));
            copyAsset("ui-cluster.html", new File(baseDir, "ui-cluster.html"));
            /* acts.js 是页面依赖的脚本，漏了它会 404：
               ACT 未定义 → drawCard 抛异常 → rAF 循环直接死掉，
               画面冻结在最后一帧（1.6.9 升级后实测，卡片空白 + 进度条不动） */
            copyAsset("acts.js", new File(baseDir, "acts.js"));
            copyAsset("keys.txt", new File(baseDir, "keys.txt"));
            writeStamp(stamp, cur);
            Log.e(TAG, "assets synced " + (old.isEmpty() ? "(new)" : old) + " -> " + cur);
        }

        /* Download/ov.dash：目录不存在、或存在但里面一个 html 都没有，才复制一份。
         * 不能只看目录存不存在 —— 曾经 backupTrips() 每次启动都往里写 trips.jsonl，
         * 目录会被它先建出来，两个 html 就永远不会被复制（实测就卡在这个坑里）。
         * 一旦目录里有 html 就一个字节不碰，用户怎么改都保留。 */
        File dlDir = new File(
                android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "ov.dash");
        File[] dlHtml = dlDir.listFiles(new java.io.FilenameFilter() {
            @Override
            public boolean accept(File dir, String n) {
                return n != null && n.endsWith(".html");
            }
        });
        if (!dlDir.exists() || dlHtml == null || dlHtml.length == 0) {
            copyAsset("ui-main.html", new File(dlDir, "ui-main.html"));
            copyAsset("ui-cluster.html", new File(dlDir, "ui-cluster.html"));
            copyAsset("acts.js", new File(dlDir, "acts.js"));
        }
    }

    /** 当前 APK 的版本名，当作 assets 的同步标记。 */
    private String verName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private void writeStamp(File f, String ver) {
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            fos.write((ver + "\n").getBytes("UTF-8"));
        } catch (Throwable t) {
            Log.e(TAG, "write .asset-ver fail: " + t);
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    /** 缓存的前台包名，由 topChecker 维护。 */
    private String topPkg;
    private long topCheckedAt;

    /** 当前是否在桌面。取配置里第一个 onlyOnDesktop 屏的 launcherPkg 作为基准。 */
    private boolean isOnDesktop() {
        String top = topPkg;
        if (top == null) {
            return false;
        }
        for (Config.Screen s : cfg.screens) {
            if (s.onlyOnDesktop && s.launcherPkg != null) {
                return s.launcherPkg.equals(top);
            }
        }
        return "com.zone.hmi.launcher".equals(top);
    }

    /** 取当前前台包名：无障碍事件只当触发器，实际值仍用 queryEvents 确认。
     *  因为 launcher 的常驻浮层也会发 TYPE_WINDOW_STATE_CHANGED，包名是 launcher，
     *  光信事件会被误判成「回到桌面」。 */
    private String currentTop() {
        UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usm == null) {
            return TopWatcher.connected ? TopWatcher.topPkg : topPkg;
        }
        long now = System.currentTimeMillis();
        long from = topCheckedAt > 0 ? topCheckedAt - 1000 : now - 3600000L;
        try {
            UsageEvents ev = usm.queryEvents(from, now);
            if (ev != null) {
                UsageEvents.Event e = new UsageEvents.Event();
                String p = null;
                long t = 0;
                while (ev.hasNextEvent()) {
                    ev.getNextEvent(e);
                    if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && e.getTimeStamp() >= t) {
                        t = e.getTimeStamp();
                        p = e.getPackageName();
                    }
                }
                // 过滤自己：topPkg 只表示「非 ov.dash 的前台 app」，
                // 设置页要不要让开浮层由 Main.visible 单独决定
                if (p != null && !getPackageName().equals(p)) {
                    if (!p.equals(topPkg)) {
                        Log.e(TAG, "top -> " + p);
                    }
                    topPkg = p;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "currentTop fail: " + t);
        }
        topCheckedAt = now;
        return topPkg;
    }

    /** 有主屏就必须知道前台状态：onlyOnDesktop 要用，onDesktop 字段也要用。 */
    private boolean needTopCheck() {
        for (Config.Screen s : cfg.screens) {
            if (s.enabled && s.display == 0) {
                return true;
            }
        }
        return false;
    }

    /** 按 topCheckMs 对 onlyOnDesktop 的屏做显示/隐藏判断。 */
    private final Runnable topChecker = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);   // 防止重复排队
            try {
                if (Main.visible) {
                    // 设置页自己在前台，主屏浮层直接让开，不看前台包名
                    for (ScreenCtx c : screens) {
                        if (c.cfg.display == 0) {
                            setScreenVisible(c, false);
                        }
                    }
                } else {
                    String top = currentTop();
                    for (ScreenCtx c : screens) {
                        /* onlyOnDesktop 跟桌面走；其余屏必须显式恢复，
                           否则被设置页隐藏后就回不来了（Main.visible 分支无条件藏 display 0） */
                        setScreenVisible(c, c.cfg.onlyOnDesktop ? c.cfg.launcherPkg.equals(top) : true);
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "topChecker fail: " + t);
            }
            // 无障碍在线时由事件触发，不再定时轮询；没连上才退回定时查询
            if (!TopWatcher.connected && active && needTopCheck()) {
                handler.postDelayed(this, Math.max(100, cfg.topCheckMs));
            }
        }
    };

    private void setScreenVisible(ScreenCtx c, boolean show) {
        if (c.attached == show) {
            return;
        }
        if (show) {
            try {
                if (c.web == null) {
                    buildWeb(c);
                    c.wm.addView(c.web, c.lp);
                } else if (c.web.getParent() == null) {
                    c.wm.addView(c.web, c.lp);
                } else {
                    c.web.setVisibility(View.VISIBLE);
                    c.web.onResume();
                }
                c.attached = true;
                Log.e(TAG, "display=" + c.cfg.display + " attached top=" + topPkg);
            } catch (Throwable t) {
                Log.e(TAG, "show display=" + c.cfg.display + " fail: " + t);
            }
        } else {
            /* 藏起来而不是摘下来：WebView 销毁会丢曲线；窗口摘掉再挂会重新分配
               mAddIndex，排到同类 overlay 最上面，盖住后打开的媒体卡片 */
            try {
                c.web.setVisibility(View.GONE);
            } catch (Throwable ignore) {
                // ignore
            }
            try {
                c.web.onPause();   // 停掉 rAF 和定时器，不在前台时不烧电
            } catch (Throwable ignore) {
                // ignore
            }
            c.attached = false;
            Log.e(TAG, "display=" + c.cfg.display + " hidden top=" + topPkg);
        }
    }

    /** 权限自检之后才重启一次媒体服务。媒体卡片和浮层同为 APPLICATION_OVERLAY，
     *  同层按 addView 顺序叠，浮层挂上就压住卡片；重启让卡片重新 addView 排到上面。
     *  开关见 cfg.mediaCenterReset。 */
    private boolean mediaCenterResetDone;
    /** 启动初始化进度：perm → a11y → adb → media → done（失败是 fail:xxx）。
        只在启动阶段顺序写一次，之后不变，给 HTML 显示加载进度。 */
    static volatile String boot = "perm";

    private void resetMediaOnce() {
        if (mediaCenterResetDone || !cfg.mediaCenterReset) {
            return;
        }
        mediaCenterResetDone = true;
        /* 内部有 sleep，必须在后台线程跑：reloadAll 是从主线程调的 */
        new Thread(new Runnable() {
            public void run() {
                try {
                    /* 刚补过权限或刚重建过浮层，等窗口挂稳再杀，否则顺序又反了 */
                    Thread.sleep(2000);
                    String before = pidOfMedia();
                    /* 杀掉后立刻主动拉起，不等系统 bind：空窗从 1.5s 降到 0.3s，
                       否则用户这时点多媒体会没反应 */
                    AdbShell.exec(DashService.this,
                            "am force-stop com.zone.service.mediacenter", 5000);
                    Thread.sleep(300);
                    AdbShell.exec(DashService.this, "am start-foreground-service -n "
                            + "com.zone.service.mediacenter/.MediaCenterService", 5000);
                    Thread.sleep(1500);
                    String after = pidOfMedia();
                    if (after.isEmpty()) {
                        /* 前台服务也起不来时再补一次（force-stop 会把包标成 stopped） */
                        AdbShell.exec(DashService.this, "am start-foreground-service -n "
                                + "com.zone.service.mediacenter/.MediaCenterService", 5000);
                        Thread.sleep(1500);
                        after = pidOfMedia();
                    }
                    boot = after.isEmpty() ? "fail:media" : "done";
                    Log.e(TAG, "reset mediacenter " + before + " -> " + after);
                } catch (Throwable t) {
                    Log.e(TAG, "reset mediacenter fail: " + t);
                }
            }
        }, "ovdash-mediareset").start();
    }

    private String pidOfMedia() throws Exception {
        return AdbShell.exec(DashService.this, "pidof com.zone.service.mediacenter", 3000).trim();
    }

    /** 调试：查当前前台包名（需要 GET_USAGE_STATS appop）。 */
    private void probeTop() {
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) {
                Log.e(TAG, "top: usm null");
                return;
            }
            long now = System.currentTimeMillis();
            // 方案 A：事件流，窗口拉大到 60 秒
            UsageEvents ev = usm.queryEvents(now - 3600000L, now);
            if (ev == null) {
                Log.e(TAG, "top(events) null, 权限没生效?");
            } else {
                UsageEvents.Event e = new UsageEvents.Event();
                String pkg = null;
                long t = 0;
                int n = 0;
                while (ev.hasNextEvent()) {
                    ev.getNextEvent(e);
                    n++;
                    if (e.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED && e.getTimeStamp() >= t) {
                        t = e.getTimeStamp();
                        pkg = e.getPackageName();
                    }
                }
                Log.e(TAG, "top(events) pkg=" + pkg + " n=" + n);
            }
            // 方案 B：使用统计，取 lastTimeUsed 最大那个
            java.util.List<android.app.usage.UsageStats> list =
                    usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 86400000L, now);
            if (list == null) {
                Log.e(TAG, "top(stats) null");
                return;
            }
            android.app.usage.UsageStats best = null;
            for (android.app.usage.UsageStats u : list) {
                if (u.getLastTimeUsed() > 0 && (best == null || u.getLastTimeUsed() > best.getLastTimeUsed())) {
                    best = u;
                }
            }
            Log.e(TAG, "top(stats) size=" + list.size() + " best="
                    + (best == null ? "null" : best.getPackageName() + " ago=" + (now - best.getLastTimeUsed()) + "ms"));
        } catch (Throwable t) {
            Log.e(TAG, "top fail: " + t);
        }
    }

    /** 调试：读取 files/keys.txt 里的候选 key，遍历全部子服务扫描一遍。 */
    private void doScan() {
        try {
            File kf = new File(baseDir, "keys.txt");
            if (!kf.exists()) {
                copyAsset("keys.txt", kf);
            }
            java.util.List<String> ks = new java.util.ArrayList<>();
            java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(kf));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.length() > 0 && !line.startsWith("#")) {
                        int p = line.indexOf('|');
                        ks.add(p > 0 ? line.substring(0, p).trim() : line);
                    }
                }
            } finally {
                br.close();
            }
            File out = new File(baseDir, "scan.txt");
            signals.scanKeys(getPackageName(), ks.toArray(new String[0]), out);
            Log.e(TAG, "scan finished -> " + out);
        } catch (Throwable t) {
            Log.e(TAG, "doScan fail: " + t);
        }
    }

    private void copyAsset(String name, File dst) {
        try {
            File dir = dst.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            AssetManager am = getAssets();
            InputStream in = am.open(name);
            FileOutputStream out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
            out.close();
            Log.e(TAG, "asset copied: " + name);
        } catch (Throwable t) {
            Log.e(TAG, "copy asset fail " + name + ": " + t);
        }
    }

    private void startObserver() {
        observer = new FileObserver(baseDir.getAbsolutePath(), FileObserver.CLOSE_WRITE) {
            @Override
            public void onEvent(int event, final String path) {
                if (path == null) {
                    return;
                }
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        /* config.json 的变更由 Main.save() 主动广播触发（那边区分
                           full / light），这里再 reload 一次就重复了：保存一次配置
                           会连续 reloadAll 两遍，窗口重建两次、媒体服务被连杀两遍。
                           这里只处理页面文件的变更。 */
                        for (ScreenCtx c : screens) {
                            if (path.equals(c.cfg.html)) {
                                Log.e(TAG, "html changed: " + path);
                                loadScreen(c);
                                break;
                            }
                        }
                    }
                });
            }
        };
        try {
            observer.startWatching();
        } catch (Throwable t) {
            Log.e(TAG, "observer fail: " + t);
        }
    }

    private void startWatchdog() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            Intent i = new Intent(this, Watchdog.class);
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            am.setRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, WATCHDOG_MS, WATCHDOG_MS, pi);
            Log.e(TAG, "watchdog armed");
        } catch (Throwable t) {
            Log.e(TAG, "watchdog fail: " + t);
        }
    }

    private Notification notif() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel("d", "ov.dash",
                NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
        return new Notification.Builder(this, "d")
                .setContentTitle("ov.dash")
                .setContentText("HUD running")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .build();
    }
}
