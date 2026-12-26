package top.bogey.touch_tool.service.clipboard;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityWindowInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.HashSet;
import java.util.Set;

import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 剪贴板监听 v3 —— 移植自开源项目 ClipDitto（duangdangding/android-copy，经用户
 * 在澎湃 OS 4 实测可用）的完整配方。
 *
 * 与 v2（失败版本）的根本区别：不精确识别「复制」按钮，而是宽松触发 + 内容去重兜底。
 * QQ 等自绘菜单的复制按钮不带文本/无源节点，精确匹配必然失败；宽松触发下
 * 任何点击都会引发一次焦点读取，读回内容与上次相同则直接丢弃，代价可控。
 *
 * 信号源与处理（对应 ClipDitto 的 CopySignal 分级）：
 *   ACTION（立即读取）：
 *     - 非输入框节点的点击（source 为 null 也触发——QQ 自绘菜单的场景）
 *     - 「已复制」Toast
 *     - 系统剪贴板变化回调 OnPrimaryClipChangedListener（能下发时最准）
 *   SELECTION（选区稳定后合并读取，防闪屏）：
 *     - TYPE_VIEW_TEXT_SELECTION_CHANGED 且选区非折叠（fromIndex != toIndex）
 *   WEAK_WINDOW（抑制后读取）：
 *     - 任何非本应用、非输入法、非系统弹窗的窗口切换/弹窗
 *
 * 抑制规则：输入法窗口可见、系统弹窗（systemui/安全中心/生物识别）显示中
 * 一律不抢焦点（会打断键盘动画和指纹认证）。
 *
 * 读取配方（照抄 ClipDitto 的关键参数）：
 *   - 悬浮窗：1px、alpha=0、FLAG_NOT_TOUCH_MODAL|FLAG_NOT_TOUCHABLE、
 *     softInputMode=UNCHANGED|ADJUST_NOTHING（绝不收键盘，否则输入框从
 *     无障碍树里消失）
 *   - 添加后固定等 100ms 直接读（不查 hasWindowFocus）；读空 100ms/250ms 两档补读
 *   - ACTION 信号双次读取：0ms 一次 + 500ms 补一次（复制事件先于剪贴板写入）
 */
public final class ClipboardWatchManager {
    private static final ClipboardWatchManager INSTANCE = new ClipboardWatchManager();

    public static ClipboardWatchManager getInstance() {
        return INSTANCE;
    }

    private ClipboardWatchManager() {
    }

    // ---------------------------------- 状态 ----------------------------------

    /** 去重基线：监听/任务写剪贴板（markWrite）共用 */
    private volatile String lastContent = null;

    private long lastPollAt = 0;
    private long lastSelectionAt = 0;
    private long lastSysDialogAt = 0;
    private boolean lastReadFoundNew = false;

    private View focusView = null;
    private Handler handler = null;

    /** 已启用输入法包名缓存（60 秒刷新），用于过滤键盘事件 */
    private Set<String> imePackages = new HashSet<>();
    private long imePackagesAt = 0;

    // ---------------------------------- 常量 ----------------------------------

    private static final long SIGNAL_THROTTLE_MS = 150;
    private static final long FOCUS_READ_DELAY_MS = 100;
    private static final long FOCUS_READ_RETRY_MS = 100;
    private static final long FOCUS_READ_RETRY2_MS = 250;
    private static final long ACTION_SECOND_READ_MS = 500;
    private static final long SELECTION_SETTLE_MS = 600;
    private static final long SELECTION_RECENT_MS = 3000;
    private static final long SYS_DIALOG_RECENT_MS = 2500;
    private static final long IME_CACHE_MS = 60000;

    // ---------------------------------- 外部入口 ----------------------------------

    /** 任务写剪贴板时登记，避免「写 → 触发」自触发（回调读回相同内容会被去重丢弃） */
    public void markWrite(String content) {
        lastContent = content;
    }

    /** 系统剪贴板变化回调（service 注册 OnPrimaryClipChangedListener 后转发到这里） */
    public void onSystemClipChanged(Context context) {
        AppLog.add("Clip", "信号捕获", "系统剪贴板变化回调");
        scheduleActionRead(context);
    }

    /** 无障碍事件分发入口 */
    public void onEvent(Context context, AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs != null ? pkgCs.toString() : null;
        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
                handleWindowChanged(context, pkg);
                break;
            case AccessibilityEvent.TYPE_VIEW_CLICKED:
                handleClick(context, pkg, event);
                break;
            case AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED:
                handleSelection(context, pkg, event);
                break;
            case AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED:
                handleToast(context, pkg, event);
                break;
        }
    }

    // ---------------------------------- 信号源 ----------------------------------

    /** WEAK_WINDOW：窗口切换/弹窗——复制菜单关闭后的典型信号 */
    private void handleWindowChanged(Context context, String pkg) {
        if (pkg == null || pkg.equals(context.getPackageName())) return;
        if (isImePackage(context, pkg)) return;
        if (isSystemDialogPackage(pkg)) {
            // 系统弹窗（指纹/应用锁/通知栏）出现：期间所有读取都要推迟
            lastSysDialogAt = SystemClock.uptimeMillis();
            return;
        }
        // 输入法可见时抢焦点会打断键盘，弱信号直接放弃
        if (imeVisible(context) || systemDialogRecently()) return;
        AppLog.add("Clip", "信号捕获", "窗口切换（弱信号）");
        scheduleActionRead(context);
    }

    /** ACTION：非输入框节点的点击（source 为 null 也触发，覆盖 QQ 自绘菜单） */
    private void handleClick(Context context, String pkg, AccessibilityEvent event) {
        if (pkg != null && pkg.equals(context.getPackageName())) return;
        AccessibilityNodeInfo source = event.getSource();
        if (source != null && source.isEditable()) return; // 点输入框是要弹键盘，不触发
        if (imeVisible(context) || systemDialogRecently()) {
            AppLog.add("Clip", "信号捕获", "点击（输入法/弹窗中，延迟读取）");
            scheduleSettledRead(context);
            return;
        }
        AppLog.add("Clip", "信号捕获", "点击（非输入框）");
        scheduleActionRead(context);
    }

    /** SELECTION：选中文字（选区非折叠），延迟到选区稳定后读取 */
    private void handleSelection(Context context, String pkg, AccessibilityEvent event) {
        if (pkg != null && pkg.equals(context.getPackageName())) return;
        if (event.getFromIndex() == event.getToIndex()) return; // 光标移动不算
        lastSelectionAt = SystemClock.uptimeMillis();
        AppLog.add("Clip", "信号捕获", "文本选中（延迟到选区稳定后读取）");
        scheduleSettledRead(context);
    }

    /** ACTION：「已复制」Toast——最可靠的复制完成信号 */
    private void handleToast(Context context, String pkg, AccessibilityEvent event) {
        if (pkg != null && pkg.equals(context.getPackageName())) return;
        CharSequence cls = event.getClassName();
        if (cls == null || !cls.toString().toLowerCase().contains("toast")) return;
        AppLog.add("Clip", "信号捕获", "复制 Toast「" + event.getText() + "」");
        if (systemDialogRecently()) {
            scheduleSettledRead(context);
            return;
        }
        scheduleActionRead(context);
    }

    // ---------------------------------- 读取调度 ----------------------------------

    /**
     * ACTION 路径：350ms 节流，立即读一次，900ms 后若没读到新内容再补一次
     * （复制事件先于剪贴板写入，单次读会扑空）
     */
    private void scheduleActionRead(Context context) {
        long now = SystemClock.uptimeMillis();
        if (now - lastPollAt < SIGNAL_THROTTLE_MS) {
            AppLog.add("Clip", "信号捕获", "节流中（150ms 内重复信号，跳过）");
            return;
        }
        lastPollAt = now;
        // 每个新触发序列重置补读标志（上一次序列的标志不能影响这一次）
        lastReadFoundNew = false;
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> readOnce(context, true), 50);
    }

    /** SELECTION/被抑制的 ACTION 路径：等选区/动画稳定后再读 */
    private void scheduleSettledRead(Context context) {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> scheduleActionRead(context), SELECTION_SETTLE_MS);
    }

    /** 单次读取：弹 1px 聚焦悬浮窗 → 200ms 后直接读 → 读空 150ms 补一次 → 移除 */
    private void readOnce(Context context, boolean allowSecondRead) {
        if (lastReadFoundNew) return;
        if (!Settings.canDrawOverlays(context)) {
            AppLog.add("Clip", "焦点读取", "缺少悬浮窗权限，无法抢焦点读取");
            return;
        }
        if (focusView != null) return;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            View view = new View(context);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams();
            params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            params.format = PixelFormat.TRANSLUCENT;
            params.width = 1;
            params.height = 1;
            params.gravity = Gravity.TOP | Gravity.START;
            params.alpha = 0f;
            // 不加 NOT_FOCUSABLE：需要焦点才能读剪贴板；NOT_TOUCHABLE：触摸穿透不挡操作
            params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            // 关键：不收键盘、不引起布局变化，否则输入框从无障碍树里消失
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
            focusView = view;
            wm.addView(view, params);
            AppLog.add("Clip", "焦点读取", "透明窗口已弹出，100ms 后读取");
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(() -> {
                String content = readDirect(context);
                AppLog.add("Clip", "焦点读取", "首读" + (content == null ? "为空" : "长度=" + content.length()));
                if (content == null) {
                    // 焦点可能尚未授予本窗口，两档补读后再放弃
                    handler.postDelayed(() -> finishRead(context, wm, view, allowSecondRead, 1), FOCUS_READ_RETRY_MS);
                } else {
                    deliver(content);
                    lastReadFoundNew = true;
                    finishRead(context, wm, view, false, 0);
                }
            }, FOCUS_READ_DELAY_MS);
        } catch (Throwable t) {
            focusView = null;
            AppLog.add("Clip", "焦点读取", "窗口弹出失败: " + t);
        }
    }

    private void finishRead(Context context, WindowManager wm, View view, boolean allowSecondRead, int attempt) {
        // 补读（读空后的重试，最多两档）
        if (focusView == view) {
            String content = readDirect(context);
            AppLog.add("Clip", "焦点读取", "补读" + attempt + (content == null ? "仍为空" : "长度=" + content.length()));
            if (content != null) {
                deliver(content);
                lastReadFoundNew = true;
            } else if (attempt == 1) {
                handler.postDelayed(() -> finishRead(context, wm, view, false, 2), FOCUS_READ_RETRY2_MS);
                return;
            }
        }
        if (focusView == view) {
            try {
                wm.removeView(view);
            } catch (Throwable ignored) {
            }
            focusView = null;
        }
        if (allowSecondRead && !lastReadFoundNew) {
            // 双次读取：900ms 后再读一轮（等 QQ/系统异步写入落盘）
            handler.postDelayed(() -> readOnce(context, false), ACTION_SECOND_READ_MS);
        }
    }

    /** 去重 + 交付 */
    private void deliver(String content) {
        if (content.equals(lastContent)) return;
        lastContent = content;
        AppLog.add("Clip", "检测到新剪贴板内容", "长度=" + content.length());
        TaskInfoSummary.getInstance().setClipboardInfo(content);
    }

    /** 普通通道读剪贴板原文（不更新去重状态） */
    private String readDirect(Context context) {
        try {
            ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) return null;
            CharSequence text = clip.getItemAt(0).coerceToText(context);
            return (text == null || text.length() == 0) ? null : text.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------- 抑制判定 ----------------------------------

    private boolean imeVisible(Context context) {
        try {
            AccessibilityService service = (AccessibilityService) context;
            if (service.getWindows() == null) return false;
            for (AccessibilityWindowInfo window : service.getWindows()) {
                if (window != null && window.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean isImePackage(Context context, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        long now = System.currentTimeMillis();
        if (imePackages.isEmpty() || now - imePackagesAt > IME_CACHE_MS) {
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imePackages = new HashSet<>();
                    for (android.view.inputmethod.InputMethodInfo info : imm.getEnabledInputMethodList()) {
                        imePackages.add(info.getPackageName());
                    }
                }
                imePackagesAt = now;
            } catch (Throwable ignored) {
            }
        }
        return imePackages.contains(pkg);
    }

    /** 系统弹窗包名：生物识别/应用锁/通知栏等，抢焦点会打断认证 */
    private boolean isSystemDialogPackage(String pkg) {
        if (pkg == null) return false;
        return pkg.equals("com.android.systemui")
                || pkg.contains("security")
                || pkg.contains("biometric")
                || pkg.contains("faceunlock");
    }

    private boolean systemDialogRecently() {
        return SystemClock.uptimeMillis() - lastSysDialogAt < SYS_DIALOG_RECENT_MS;
    }

    private boolean selectionRecently() {
        return SystemClock.uptimeMillis() - lastSelectionAt < SELECTION_RECENT_MS;
    }
}
