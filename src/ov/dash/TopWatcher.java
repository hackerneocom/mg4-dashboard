package ov.dash;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

/**
 * 前台应用监听。只关心 TYPE_WINDOW_STATE_CHANGED 的包名，
 * 不读窗口内容（canRetrieveWindowContent=false）。
 *
 * 作用：替代 UsageStatsManager 轮询，切应用瞬间就能知道。
 */
public class TopWatcher extends AccessibilityService {

    private static final String TAG = "OVDASH";
    /** 只在设置页的节点树里找目标，避免误点桌面上的同名文字 */
    private static final String SETTINGS_PKG = "com.zone.hmi.settings";

    /** 当前前台包名，DashService 直接读这个字段。 */
    static volatile String topPkg;
    /** 供 DashService 的 ACTION_MEDIA 日志使用，值等同 topPkg。 */
    static volatile String topAppPkg;
    /** 同理，只用于日志。 */
    static volatile boolean hasAppWindow;
    /** 无障碍服务是否已连上。false 时 DashService 退回轮询。 */
    static volatile boolean connected;
    /** 事件到达时的回调，由 DashService 注册。 */
    static volatile Runnable onChange;
    /** 服务实例：同进程直接调 click()，比 input 命令（1.2s）快得多。 */
    static volatile TopWatcher instance;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        connected = true;
        instance = this;
        Log.e(TAG, "a11y connected");
        fire();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        connected = false;
        Log.e(TAG, "a11y unbound");
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent ev) {
        if (ev == null || ev.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence cs = ev.getPackageName();
        if (cs == null) {
            return;
        }
        String p = cs.toString();
        // 永远不把 ov.dash 当成前台 app：设置页的显隐由 Main.visible 单独处理
        if (getPackageName().equals(p)) {
            return;
        }
        if (!p.equals(topPkg)) {
            topPkg = p;
            Log.e(TAG, "a11y top -> " + p + " / " + ev.getClassName());
        }
        /* 这两个字段只给 DashService 的 ACTION_MEDIA 日志用，事件里现成就有。
           原来的 scanWindows() 靠 getWindows() 遍历 TYPE_APPLICATION 窗口，实测
           连全屏铺上的多媒体 Activity 都识别不出来（accessibility 窗口列表里没有它），
           所以删掉了。 */
        topAppPkg = p;
        hasAppWindow = !p.equals("com.zone.hmi.launcher");
        fire();
    }

    /**
     * 轮询等待目标出现并点击。
     * 支持两种目标：
     *   普通文字  —— 按文字找（会被合并节点漏掉，能用 id 就别用文字）
     *   @viewId  —— 按 view-id 找，最可靠；@id#n 取第 n 个（同一 id 多节点时）
     * 只认设置页的树，否则会拿到桌面的树把桌面上的同名文字点掉。
     */
    boolean click(String target, int timeoutMs) {
        if (!connected) {
            Log.e(TAG, "click: a11y not connected");
            return false;
        }
        long t0 = System.currentTimeMillis();
        int loops = 0;
        boolean byId = target.startsWith("@");
        String viewId = null;
        int nth = 0;
        if (byId) {
            String spec = target.substring(1);
            int h = spec.lastIndexOf('#');
            if (h > 0) {
                try {
                    nth = Integer.parseInt(spec.substring(h + 1));
                } catch (Throwable ignore) {
                    nth = 0;
                }
                spec = spec.substring(0, h);
            }
            viewId = SETTINGS_PKG + ":id/" + spec;
        }
        long deadline = t0 + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            loops++;
            try {
                java.util.List<AccessibilityWindowInfo> wins = getWindows();
                if (wins != null) {
                    for (AccessibilityWindowInfo w : wins) {
                        AccessibilityNodeInfo root = w.getRoot();
                        if (root == null || !SETTINGS_PKG.contentEquals(root.getPackageName())) {
                            continue;
                        }
                        AccessibilityNodeInfo hit = byId
                                ? findById(root, viewId, nth) : findClickable(root, target);
                        if (hit != null) {
                            boolean ok = hit.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            if (!ok) {
                                /* 有些行容器声明了 clickable 但不响应无障碍点击，
                                   真正的开关在它的子节点里 */
                                AccessibilityNodeInfo inner = firstClickable(hit, 0);
                                if (inner != null) {
                                    ok = inner.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                                }
                            }
                            Log.e(TAG, "click " + target + " -> " + ok + " loops=" + loops
                                    + " cost=" + (System.currentTimeMillis() - t0) + "ms");
                            return ok;
                        }
                    }
                }
                Thread.sleep(40);
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                Log.e(TAG, "click fail: " + t);
                break;
            }
        }
        Log.e(TAG, "click timeout: " + target + " loops=" + loops);
        return false;
    }

    /**
     * 按 view-id 找节点。命中后向上找 4 层内的 clickable 祖先——
     * 设置页有些控件把 clickable 放在外层容器上，节点本身点不动。
     *
     * 注意 view-id 的选择：
     *   - 优先用控件专属 id（如 outer_door_lock_wrap_1），最稳
     *   - 驾驶体验页的「单踏板控制」没有专属 id，可点容器是 RecyclerView 的
     *     通用 id `item`，且该页只有这一个 item，所以用 @item#0。
     *     如果那个页面以后多出别的列表项，#0 会指错，此时需重新找专属 id。
     */
    private AccessibilityNodeInfo findById(AccessibilityNodeInfo root, String viewId, int nth) {
        java.util.List<AccessibilityNodeInfo> ns;
        try {
            ns = root.findAccessibilityNodeInfosByViewId(viewId);
        } catch (Throwable t) {
            Log.e(TAG, "findById fail: " + t);
            return null;
        }
        if (ns == null || ns.size() <= nth) {
            return null;
        }
        AccessibilityNodeInfo n = ns.get(nth);
        Log.e(TAG, "findById " + viewId.substring(viewId.indexOf('/') + 1)
                + "#" + nth + " size=" + ns.size() + " text=" + n.getText());
        for (int i = 0; i < 4 && n != null; i++) {
            if (n.isClickable()) {
                return n;
            }
            n = n.getParent();
        }
        return null;
    }

    /** 子树里第一个可点节点。行容器自己声明 clickable 却点不动时，
     *  真正的开关是它的子节点。 */
    private AccessibilityNodeInfo firstClickable(AccessibilityNodeInfo n, int depth) {
        if (n == null || depth > 4) {
            return null;
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) {
                continue;
            }
            if (c.isClickable()) {
                return c;
            }
            AccessibilityNodeInfo d = firstClickable(c, depth + 1);
            if (d != null) {
                return d;
            }
        }
        return null;
    }

    /** findByText 是模糊匹配（"高" 会把 "极高" 带出来），先精确比对再向上找可点祖先。 */
    private AccessibilityNodeInfo findClickable(AccessibilityNodeInfo root, String text) {
        java.util.List<AccessibilityNodeInfo> ns = root.findAccessibilityNodeInfosByText(text);
        if (ns == null) {
            return null;
        }
        for (AccessibilityNodeInfo n : ns) {
            CharSequence t = n.getText();
            if (t == null || !text.contentEquals(t)) {
                continue;
            }
            AccessibilityNodeInfo p = n;
            for (int i = 0; i < 6 && p != null; i++) {
                if (p.isClickable()) {
                    return p;
                }
                p = p.getParent();
            }
        }
        return null;
    }

    private void fire() {
        Runnable r = onChange;
        if (r != null) {
            try {
                r.run();
            } catch (Throwable t) {
                Log.e(TAG, "a11y fire fail: " + t);
            }
        }
    }

    @Override
    public void onInterrupt() {
        // 不需要打断处理
    }
}
