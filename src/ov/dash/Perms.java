package ov.dash;

import android.content.Context;
import android.util.Log;

/**
 * 权限自检与修复。
 *
 * 服务启动后检查 appops 三项、通知监听、无障碍，缺什么用 adb shell 补什么。
 * 位置权限不在此处理：那需要用户在系统弹窗里亲手确认，走设置页的授权流程。
 *
 * 注意：adbd 的 shell 通道对含 ";" 的复合命令会截断，所以这里每条命令单独执行。
 */
final class Perms {

    private static final String TAG = "OVDASH";

    private static final String PKG = "ov.dash";
    private static final String MEDIA_LISTENER = "ov.dash/ov.dash.MediaListener";
    private static final String A11Y_SERVICE = "ov.dash/.TopWatcher";
    private static final String ALL_OK = "全部正常";

    /** 最近一次检查得到的当前状态，供设置页显示。 */
    private static volatile String state = "未检查";

    private Perms() {
    }

    static String state() {
        return state;
    }

    /** 供接口使用的布尔值：权限是否全部就绪。 */
    static boolean ok() {
        return ALL_OK.equals(state);
    }

    /** 只读检查，不修改任何权限；用于设置页打开时刷新状态。 */
    static synchronized String readOnly(Context ctx) {
        try {
            if (!AdbShell.reachable() && !AdbShell.setTcp(true)) {
                state = "adb 不可用，无法自检";
                return state;
            }
            String still = missing(ctx);
            state = still == null ? "读取失败"
                    : (still.isEmpty() ? ALL_OK : ("仍缺：" + still));
            Log.e(TAG, "perms readOnly -> " + state);
        } catch (Throwable t) {
            Log.e(TAG, "perms readOnly fail: " + t);
            state = "自检异常";
        }
        return state;
    }

    /**
     * 检查并补齐缺失项。
     *
     * @return 本次补了哪些项（空格分隔，空串表示本来就齐）；当前状态写入 {@link #state()}
     */
    static synchronized String checkAndFix(Context ctx) {
        try {
            return checkAndFix0(ctx);
        } catch (Throwable t) {
            /* 调用方在后台线程，异常外抛会终止整个进程，此处必须兜住 */
            Log.e(TAG, "perms fail: " + t);
            state = "自检异常";
            return state;
        }
    }

    private static String checkAndFix0(Context ctx) {
        if (!AdbShell.reachable() && !AdbShell.setTcp(true)) {
            state = "adb 不可用，无法自检";
            Log.e(TAG, "perms: adb 不可用");
            return state;
        }

        boolean win = allow(ctx, "SYSTEM_ALERT_WINDOW");
        boolean usage = allow(ctx, "GET_USAGE_STATS");
        boolean storage = allow(ctx, "MANAGE_EXTERNAL_STORAGE");
        boolean notify = has(ctx, "settings get secure enabled_notification_listeners", MEDIA_LISTENER);
        boolean a11y = has(ctx, "settings get secure enabled_accessibility_services", A11Y_SERVICE);
        /* 无线充电面板开关走 AIDL 直写，这个权限是 dangerous 级，pm grant 就行。
           重装 APK 会清掉，所以放进自检里自愈。 */
        boolean wcp = has(ctx, "dumpsys package " + PKG,
                "zone.permission.wirelesscharge.SET: granted=true");

        StringBuilder fixed = new StringBuilder();
        if (!win) {
            run(ctx, "appops set " + PKG + " SYSTEM_ALERT_WINDOW allow");
            fixed.append("悬浮窗 ");
        }
        if (!usage) {
            run(ctx, "appops set " + PKG + " GET_USAGE_STATS allow");
            fixed.append("使用情况 ");
        }
        if (!storage) {
            run(ctx, "appops set " + PKG + " MANAGE_EXTERNAL_STORAGE allow");
            fixed.append("存储 ");
        }
        if (!notify) {
            run(ctx, "cmd notification allow_listener " + MEDIA_LISTENER);
            fixed.append("通知监听 ");
        }
        if (!a11y) {
            enableA11y(ctx);
            fixed.append("无障碍 ");
        }
        if (!wcp) {
            run(ctx, "pm grant " + PKG + " zone.permission.wirelesscharge.SET");
            fixed.append("无线充电 ");
        }

        if (fixed.length() == 0) {
            state = ALL_OK;
            Log.e(TAG, "perms: " + state);
            return "";
        }

        /* 修完复查一次，状态只记当前结果 */
        String still = missing(ctx);
        state = still == null ? "读取失败"
                : (still.isEmpty() ? ALL_OK : ("仍缺：" + still));
        Log.e(TAG, "perms: 修复[" + fixed.toString().trim() + "] 当前=" + state);
        return fixed.toString();
    }

    /** 追加无障碍服务，不能覆盖 —— 车机自带「所见即可说」的服务也在这一项里。 */
    private static void enableA11y(Context ctx) {
        String cur = run(ctx, "settings get secure enabled_accessibility_services");
        if (cur != null) {
            cur = cur.trim();
        }
        if (cur == null || cur.isEmpty() || "null".equals(cur)) {
            run(ctx, "settings put secure enabled_accessibility_services " + A11Y_SERVICE);
        } else if (!cur.contains(A11Y_SERVICE)) {
            run(ctx, "settings put secure enabled_accessibility_services " + cur + ":" + A11Y_SERVICE);
        }
        run(ctx, "settings put secure accessibility_enabled 1");
    }

    /**
     * 复查：返回仍缺的项。
     * 空串 = 全齐；null = 有命令读失败，状态未知（不能当成缺）。
     */
    private static String missing(Context ctx) {
        StringBuilder b = new StringBuilder();
        if (!allow(ctx, "SYSTEM_ALERT_WINDOW")) {
            b.append("悬浮窗 ");
        }
        if (!allow(ctx, "GET_USAGE_STATS")) {
            b.append("使用情况 ");
        }
        if (!allow(ctx, "MANAGE_EXTERNAL_STORAGE")) {
            b.append("存储 ");
        }
        if (!has(ctx, "settings get secure enabled_notification_listeners", MEDIA_LISTENER)) {
            b.append("通知监听 ");
        }
        if (!has(ctx, "settings get secure enabled_accessibility_services", A11Y_SERVICE)) {
            b.append("无障碍 ");
        }
        return b.toString().trim();
    }

    private static boolean allow(Context ctx, String op) {
        String r = run(ctx, "appops get " + PKG + " " + op);
        return r != null && r.contains(": allow");
    }

    private static boolean has(Context ctx, String cmd, String needle) {
        String r = run(ctx, cmd);
        return r != null && r.contains(needle);
    }

    /** 执行一条 shell 命令；失败重试一次，仍失败返回 null（区别于「没有权限」）。 */
    private static String run(Context ctx, String cmd) {
        for (int i = 0; i < 2; i++) {
            try {
                return AdbShell.exec(ctx, cmd, 15000);
            } catch (Throwable t) {
                Log.e(TAG, "perms exec fail(" + i + "): " + cmd + " -> " + t);
                try {
                    Thread.sleep(300);
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
        return null;
    }
}
