package top.bogey.touch_tool.service.clipboard;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 剪贴板监听 v2 —— 统一监听管线（状态机）：
 *
 *   [信号捕获] → [焦点抢取] → [循环读取 2s] → [去重交付]
 *
 * 背景（多轮实测结论，勿删）：
 * 1. Android 10+ 后台读剪贴板被系统「焦点检查」硬拦：只有前台焦点应用/默认输入法可读。
 *    权限层（appops=allow 已实测）与 shell uid（HyperOS 实测读取失败）都绕不开。
 * 2. MIUI/澎湃OS「智能允许」会把普通通道读取假值化（返回旧缓存装作成功），
 *    所以轮询只作兜底，复制瞬间必须靠焦点读取拿真值。
 * 3. QQ 等自绘菜单的「复制」按钮：点击事件不带文本、无源节点、窗口类名不含
 *    Menu/Popup——所以信号源要多路冗余，任一命中即触发焦点读取。
 *
 * 信号源（5 路）：
 *   S1 点击事件文本含「复制」/「copy」
 *   S2 点击源节点向上遍历（含 contentDescription）找到「复制」
 *   S3 菜单窗口期：Menu/Popup 窗口 / 节点树短文本「复制」 / 文本选中后 3 秒内的任意点击
 *   S4 「已复制」Toast（TYPE_NOTIFICATION_STATE_CHANGED + Toast 类名，必带文本）
 *   S5 文本选中事件（TYPE_VIEW_TEXT_SELECTION_CHANGED）：长按选中即复制前置动作
 */
public final class ClipboardWatchManager {
    private static final ClipboardWatchManager INSTANCE = new ClipboardWatchManager();

    public static ClipboardWatchManager getInstance() {
        return INSTANCE;
    }

    private ClipboardWatchManager() {
    }

    // ---------------------------------- 状态 ----------------------------------

    /** 去重基线：轮询/焦点读取/任务写剪贴板（markWrite）三方共用 */
    private volatile String lastContent = null;

    /** 菜单窗口期截止时间：期间任意点击都视为复制点击（S3） */
    private volatile long menuWindowUntil = 0;

    /** 节流时间戳 */
    private long lastFocusRead = 0;
    private long lastEmptyClickLog = 0;
    private long lastMenuScanLog = 0;
    private long lastSelectionLog = 0;

    /** 焦点读取悬浮窗 */
    private View focusView = null;
    private Handler handler = null;

    // ---------------------------------- 常量 ----------------------------------

    private static final long MENU_WINDOW_MS = 3000;
    private static final long FOCUS_READ_DEBOUNCE = 2000;
    private static final int FOCUS_READ_ATTEMPTS = 50; // 40ms × 50 = 2 秒读取窗口
    private static final long FOCUS_READ_INTERVAL_MS = 40;
    private static final long FOCUS_READ_SETTLE_MS = 120; // 加延迟：QQ 异步写剪贴板，获焦后先小歇再读

    // ---------------------------------- 外部入口 ----------------------------------

    /** 任务写剪贴板时登记，避免「写 → 触发」自触发 */
    public void markWrite(String content) {
        lastContent = content;
    }

    public String getLastContent() {
        return lastContent;
    }

    /**
     * 轮询通道（普通/Shizuku）统一入口：去重 + 交付。
     * heartbeatTag/deliverTag 保持与旧版日志一致，便于用户对照。
     */
    public void onPollContent(Context context, String content, String heartbeatTag, String deliverTag, boolean heartbeat) {
        if (content == null || content.isEmpty()) return;
        if (content.equals(lastContent)) {
            if (heartbeat) AppLog.add("Clip", heartbeatTag, "读到长度=" + content.length() + "（旧内容）");
            return;
        }
        lastContent = content;
        AppLog.add("Clip", deliverTag, "长度=" + content.length());
        TaskInfoSummary.getInstance().setClipboardInfo(content);
    }

    /** 无障碍事件分发入口（服务已确认剪贴板触发器启用） */
    public void onEvent(Context context, AccessibilityEvent event) {
        if (event == null) return;
        switch (event.getEventType()) {
            case AccessibilityEvent.TYPE_VIEW_CLICKED:
                handleClick(context, event);
                break;
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
                handleWindowStateChanged(context, event);
                break;
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED:
                handleWindowContentChanged(context);
                break;
            case AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED:
                handleCopyToast(event);
                break;
            case AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED:
                handleSelection(context, event);
                break;
        }
    }

    // ---------------------------------- 信号源 ----------------------------------

    /** S1/S2/S3：点击事件三连判定 */
    private void handleClick(Context context, AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        List<CharSequence> texts = event.getText();
        if (texts != null) for (CharSequence c : texts) sb.append(c).append(' ');
        String clicked = sb.toString().trim();

        String matched = null;
        if (clicked.contains("复制") || clicked.toLowerCase().contains("copy")) {
            matched = "点击文本";
        }
        if (matched == null) {
            // S2：源节点向上遍历（含 contentDescription）
            AccessibilityNodeInfo node = event.getSource();
            for (int i = 0; node != null && i < 5; i++) {
                String t = nodeTextOf(node);
                if (t.contains("复制") || t.toLowerCase().contains("copy")) {
                    matched = "点击节点:" + t.trim();
                    break;
                }
                node = node.getParent();
            }
        }
        if (matched == null && now < menuWindowUntil) {
            matched = "菜单窗口期";
        }
        if (matched != null) {
            AppLog.add("Clip", "信号捕获", "复制点击（" + matched + "）" + (clicked.isEmpty() ? "" : "「" + clicked + "」"));
            beginFocusRead(context);
        } else {
            // 诊断：未匹配点击节流记录（含空文本），便于定位自绘菜单事件形态
            if (now - lastEmptyClickLog > 10000) {
                lastEmptyClickLog = now;
                String cls = event.getClassName() != null ? event.getClassName().toString() : "?";
                AppLog.add("Clip", "焦点读取", "点击事件未匹配（文本:\"" + clicked + "\" 类:" + cls + " 菜单窗口期:" + (menuWindowUntil > now) + "）");
            }
        }
    }

    /** S3：窗口状态变化 → Menu/Popup 类名 或 节点树扫描 */
    private void handleWindowStateChanged(Context context, AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        String cls = event.getClassName() != null ? event.getClassName().toString() : "";
        if (cls.contains("Menu") || cls.contains("Popup") || cls.contains("Overflow")) {
            menuWindowUntil = now + MENU_WINDOW_MS;
        } else if (now - lastMenuScanLog > 1000) {
            lastMenuScanLog = now;
            if (scanWindowForCopyNode(context)) {
                menuWindowUntil = now + MENU_WINDOW_MS;
                AppLog.add("Clip", "信号捕获", "窗口含「复制」节点（" + cls + "），开启菜单窗口期");
            }
        }
    }

    /** S3：内容变化 → 节点树扫描（自绘菜单展开常只发 content 事件） */
    private void handleWindowContentChanged(Context context) {
        long now = System.currentTimeMillis();
        if (now - lastMenuScanLog > 1000) {
            lastMenuScanLog = now;
            if (scanWindowForCopyNode(context)) {
                menuWindowUntil = now + MENU_WINDOW_MS;
                AppLog.add("Clip", "信号捕获", "内容变化含「复制」节点，开启菜单窗口期");
            }
        }
    }

    /** S4：「已复制」Toast——复制成功后必然出现的提示，事件必带文本 */
    private void handleCopyToast(AccessibilityEvent event) {
        CharSequence cls = event.getClassName();
        if (cls == null || !cls.toString().contains("Toast")) return;
        List<CharSequence> texts = event.getText();
        if (texts == null || texts.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        for (CharSequence c : texts) sb.append(c).append(' ');
        String toast = sb.toString();
        if (toast.contains("复制") || toast.toLowerCase().contains("copied") || toast.toLowerCase().contains("copy")) {
            AppLog.add("Clip", "信号捕获", "复制 Toast「" + toast.trim() + "」");
            beginFocusRead(null);
        }
    }

    /** S5：文本选中——长按选中即复制前置动作，开菜单窗口期等复制点击 */
    private void handleSelection(Context context, AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        List<CharSequence> texts = event.getText();
        boolean hasSelection = texts != null;
        int len = 0;
        if (hasSelection) {
            for (CharSequence c : texts) len += c == null ? 0 : c.length();
        }
        // 有选中内容或选中被清空（复制完成的典型时序）都开窗口期
        if (now < menuWindowUntil) return;
        if (now - lastSelectionLog < 5000) return;
        lastSelectionLog = now;
        menuWindowUntil = now + MENU_WINDOW_MS;
        AppLog.add("Clip", "信号捕获", "文本选中事件（长度=" + len + "），开启菜单窗口期");
    }

    // ---------------------------------- 焦点读取 ----------------------------------

    /**
     * 弹 1px 透明可获焦悬浮窗抢焦点 → 本应用短暂成为焦点应用 → 普通通道立即可读。
     * 读取循环：获焦确认（hasWindowFocus）→ 获焦后再等 120ms（QQ 异步写剪贴板）
     * → 每 40ms 读一次，直到读到新内容或 2 秒窗口结束。
     */
    public void beginFocusRead(Context context) {
        long now = System.currentTimeMillis();
        if (now - lastFocusRead < FOCUS_READ_DEBOUNCE) return;
        lastFocusRead = now;
        final Context ctx = context;
        if (ctx == null) {
            AppLog.add("Clip", "焦点读取", "缺少上下文，无法抢焦点");
            return;
        }
        if (!Settings.canDrawOverlays(ctx)) {
            AppLog.add("Clip", "焦点读取", "缺少悬浮窗权限，无法抢焦点读取");
            return;
        }
        if (focusView != null) return;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            View view = new View(ctx);
            view.setBackground(new GradientDrawable());
            WindowManager.LayoutParams params = new WindowManager.LayoutParams();
            params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            params.format = PixelFormat.TRANSLUCENT;
            params.width = 1;
            params.height = 1;
            params.gravity = Gravity.TOP | Gravity.START;
            // 可获焦（不设 FLAG_NOT_FOCUSABLE）+ 不可触摸不挡操作 + 1px 布局无边界
            params.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            focusView = view;
            wm.addView(view, params);
            AppLog.add("Clip", "焦点读取", "透明窗口已弹出，等待焦点切换");
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            readWithFocus(ctx, wm, view, 0);
        } catch (Throwable t) {
            focusView = null;
            AppLog.add("Clip", "焦点读取", "窗口弹出失败: " + t);
        }
    }

    private void readWithFocus(final Context ctx, final WindowManager wm, final View view, final int attempt) {
        handler.post(() -> {
            if (focusView != view) return;
            boolean focused = view.hasWindowFocus();
            String content = focused ? readDirect(ctx) : null;
            boolean isNew = !TextUtils.isEmpty(content) && !content.equals(lastContent);
            if (isNew) {
                removeFocusView(wm, view);
                lastContent = content;
                AppLog.add("Clip", "焦点读取", "第" + (attempt + 1) + "次读到新内容 长度=" + content.length());
                TaskInfoSummary.getInstance().setClipboardInfo(content);
            } else if (attempt < FOCUS_READ_ATTEMPTS) {
                handler.postDelayed(() -> readWithFocus(ctx, wm, view, attempt + 1), FOCUS_READ_INTERVAL_MS);
            } else {
                removeFocusView(wm, view);
                AppLog.add("Clip", "焦点读取", "未读到新内容（焦点" + (focused ? "已获得但内容未变化" : "未切换") + "）");
            }
        });
    }

    private void removeFocusView(WindowManager wm, View view) {
        try {
            wm.removeView(view);
        } catch (Throwable ignored) {
        }
        if (focusView == view) focusView = null;
    }

    /** 普通通道读剪贴板原文（不更新去重状态），焦点读取专用 */
    private String readDirect(Context ctx) {
        try {
            ClipboardManager clipboard = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) return null;
            CharSequence text = clip.getItemAt(0).coerceToText(ctx);
            return (text == null || text.length() == 0) ? null : text.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------------------------- 工具 ----------------------------------

    /**
     * 节流扫描当前活动窗口节点树（限 120 节点）找短文本「复制」/「copy」，
     * 识别 QQ 等类名不含 Menu/Popup 的自绘复制菜单。
     */
    private boolean scanWindowForCopyNode(Context context) {
        try {
            AccessibilityNodeInfo root = ((AccessibilityService) context).getRootInActiveWindow();
            if (root == null) return false;
            java.util.ArrayDeque<AccessibilityNodeInfo> queue = new java.util.ArrayDeque<>();
            queue.add(root);
            int visited = 0;
            while (!queue.isEmpty() && visited < 120) {
                AccessibilityNodeInfo node = queue.poll();
                visited++;
                String t = nodeTextOf(node).trim();
                // 菜单项文本就是「复制」二字，要求短文本避免聊天内容里恰好含「复制」误判
                if ((t.length() <= 8 && t.contains("复制")) || (t.length() <= 8 && t.toLowerCase().contains("copy"))) return true;
                if (node.getChildCount() > 0 && visited < 100) {
                    for (int i = 0; i < node.getChildCount() && queue.size() < 100; i++) {
                        AccessibilityNodeInfo child = node.getChild(i);
                        if (child != null) queue.add(child);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static String nodeTextOf(AccessibilityNodeInfo node) {
        if (node == null) return "";
        StringBuilder sb = new StringBuilder();
        CharSequence t = node.getText();
        if (t != null) sb.append(t);
        CharSequence d = node.getContentDescription();
        if (d != null) sb.append(' ').append(d);
        return sb.toString();
    }
}
