package top.bogey.touch_tool.service.clipboard;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.HashSet;
import java.util.Set;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 剪贴板监听 v3 —— 移植自开源项目 ClipDitto（duangdangding/android-copy，经用户
 * 在澎湃 OS 4 实测可用）的完整配方，并做可靠性/功耗优化。
 *
 * 与 v2（失败版本）的根本区别：不精确识别「复制」按钮，而是宽松触发 + 内容去重兜底。
 * QQ 等自绘菜单的复制按钮不带文本/无源节点，精确匹配必然失败；宽松触发下
 * 任何点击都会引发一次焦点读取，读回内容与上次相同则直接丢弃，代价可控。
 *
 * 信号源与处理（对应 ClipDitto 的 CopySignal 分级）：
 *   ACTION（立即读取）：
 *     - 非输入框节点的点击（source 为 null 也触发——QQ 自绘菜单的场景）
 *     - 「已复制」Toast
 *     - 系统剪贴板变化回调 OnPrimaryClipChangedListener（先无窗口直读，读到新值
 *       直接交付零延迟；被拦再走焦点窗口）
 *   SELECTION（选区稳定后合并读取，防闪屏）：
 *     - TYPE_VIEW_TEXT_SELECTION_CHANGED 且选区非折叠（fromIndex != toIndex）
 *   WEAK_WINDOW（抑制后读取）：
 *     - 任何非本应用、非输入法、非系统弹窗的窗口切换/弹窗
 *
 * 抑制规则：
 *   - 输入法窗口可见、系统弹窗（systemui/安全中心/生物识别）显示中一律不抢焦点
 *   - 锁屏（屏幕关闭）期间不处理任何信号，亮屏后事件驱动自然恢复
 *   - 同应用内连续 3 次读到旧内容进入 5 秒冷却（点击信号跳过），刷列表/短视频
 *     等高频点击场景减少无谓的焦点窗口开关；系统回调与 Toast 不受冷却限制，
 *     剪贴板真变化时仍有兜底路径
 *
 * 读取配方（照抄 ClipDitto 的关键参数）：
 *   - 悬浮窗：1px、alpha=0、FLAG_NOT_TOUCH_MODAL|FLAG_NOT_TOUCHABLE、
 *     softInputMode=UNCHANGED|ADJUST_NOTHING（绝不收键盘，否则输入框从
 *     无障碍树里消失）
 *   - 添加后固定等 100ms 直接读（不查 hasWindowFocus）；读空 100ms/250ms
 *     两档补读；另有 2 秒兜底移除，任何异常路径都不会残留焦点窗口
 *   - ACTION 信号双次读取：0ms 一次 + 500ms 补一次（复制事件先于剪贴板写入）
 *
 * 去重基线持久化：重启应用/无障碍服务后第一次读到剪贴板旧内容不会误触发任务。
 * 基线只存 SHA-256 哈希，不落明文（剪贴板可能含密码/验证码）。
 * 诊断日志（信号捕获/首读补读等）受设置「剪贴板调试日志」开关控制，关键节点
 * （新内容交付、错误、缺权限）始终记录。
 *
 * 线程模型：本类所有可变状态（lastReadFoundNew / cooldownUntil / handler 等）
 * 仅允许主线程读写——系统回调、无障碍事件、Handler 回调都在主线程串行执行；
 * 唯一例外是 Shizuku 专用实例（自带同步），以及 active/lastContent 两个
 * volatile 字段允许跨线程读。新增后台逻辑前必须确认不破坏这一约定。
 */
public final class ClipboardWatchManager {
    private static final ClipboardWatchManager INSTANCE = new ClipboardWatchManager();

    public static ClipboardWatchManager getInstance() {
        return INSTANCE;
    }

    private ClipboardWatchManager() {
    }

    // ---------------------------------- 状态 ----------------------------------

    /** 去重基线：监听/任务写剪贴板（markWrite）共用，并持久化到 SharedPreferences */
    private volatile String lastContent = null;
    /** 最近一次成功交付的时钟（uptimeMillis），用于重复内容再触发的间隔判定 */
    private volatile long lastDeliverAt = 0;
    /** 弹窗静默期：焦点窗口刚收场后的短暂休息，抑制连续弱信号导致的高频弹窗闪烁 */
    private volatile long popupRestUntil = 0;
    private boolean baselineLoaded = false;

    private long lastPollAt = 0;
    private long lastSysDialogAt = 0;
    private boolean lastReadFoundNew = false;

    /** 无变化冷却：连续读到旧内容的次数与冷却截止时间 */
    private int noChangeStreak = 0;
    private long cooldownUntil = 0;

    /** 最近信号的来源应用包名：交付时带给触发器做来源过滤 */
    private volatile String lastSignalPkg = null;
    private long lastNonTextLogAt = 0;

    private View focusView = null;
    private Handler handler = null;
    /** 监听是否开启：关闭后任何读取动作（尤其焦点窗口）一律拒绝 */
    private volatile boolean active = false;

    /** 已启用输入法包名缓存（60 秒刷新），用于过滤键盘事件 */
    private Set<String> imePackages = new HashSet<>();
    private long imePackagesAt = 0;

    private PowerManager powerManager = null;
    private SharedPreferences prefs = null;

    // ---------------------------------- 常量 ----------------------------------

    private static final long SIGNAL_THROTTLE_MS = 150;
    private static final long FOCUS_READ_DELAY_MS = 100;
    private static final long FOCUS_READ_RETRY_MS = 100;
    private static final long FOCUS_READ_RETRY2_MS = 250;
    private static final long ACTION_SECOND_READ_MS = 500;
    private static final long SELECTION_SETTLE_MS = 600;
    private static final long SYS_DIALOG_RECENT_MS = 2500;
    private static final long IME_CACHE_MS = 60000;
    private static final long FOCUS_WINDOW_TIMEOUT_MS = 2000;
    private static final int NO_CHANGE_COOLDOWN_STREAK = 3;
    private static final long NO_CHANGE_COOLDOWN_MS = 5000;
    /** 重复内容再触发的最小间隔：超过视为用户再次复制，小于视为同一次复制的重复读取 */
    private static final long REPEAT_TRIGGER_INTERVAL_MS = 3000;
    /** 弹窗静默期：焦点窗口收场后短暂休息，弱信号不立即再弹（抑制闪烁） */
    private static final long POPUP_REST_MS = 250;
    private static final String PREFS_NAME = "clip_watch_prefs";
    private static final String PREF_KEY_LAST_CONTENT = "lastContent";

    // ---------------------------------- 基础设施 ----------------------------------

    private synchronized void ensureBaseline(Context context) {
        if (baselineLoaded) return;
        baselineLoaded = true;
        try {
            if (prefs == null) prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            lastContent = prefs.getString(PREF_KEY_LAST_CONTENT, null);
            // 旧版本基线存的是明文原文（隐私问题），迁移为 SHA-256：
            // 非十六进制 64 位视为明文，转为哈希后再参与比对
            if (lastContent != null && !lastContent.matches("[0-9a-f]{64}")) {
                lastContent = sha256Hex(lastContent);
            }
        } catch (Throwable ignored) {
        }
    }

    private void saveBaseline(Context context, String content) {
        lastContent = sha256Hex(content);
        try {
            if (prefs == null) prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putString(PREF_KEY_LAST_CONTENT, lastContent).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 去重基线只存 SHA-256，不落明文（剪贴板可能有密码/验证码） */
    private boolean sameAsLast(String content) {
        String hash = sha256Hex(content);
        return hash != null && hash.equals(lastContent);
    }

    private static String sha256Hex(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 诊断日志：受设置「剪贴板调试日志」开关控制 */
    private void debugLog(String tag, String message) {
        try {
            if (SettingSaver.CLIP_DEBUG_LOG.get()) AppLog.add("Clip", tag, message);
        } catch (Throwable ignored) {
        }
    }

    private boolean screenOn(Context context) {
        try {
            if (powerManager == null) {
                powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            }
            return powerManager == null || powerManager.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    /** 监听开启时由 MainAccessibilityService.updateClipboardWatcher 调用 */
    public void onWatchStarted() {
        active = true;
    }

    /** 监听停止：清掉队列里所有 pending 回调（补读/二次读取/复位定时器），
     *  并停用焦点窗口兜底——service onUnbind 后不允许再有任何读取动作 */
    public void stopAll() {
        active = false;
        lastReadFoundNew = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
    }

    // ---------------------------------- 外部入口 ----------------------------------

    /** 任务写剪贴板时登记，避免「写 → 触发」自触发（回调读回相同内容会被去重丢弃） */
    public void markWrite(String content) {
        // ClipShare 式防回环：同时抑制下一次回调（哈希去重挡不住 repeatDue 的周期重触发）
        ignoreNextSelfWrite();
        Context context = MainApplication.getInstance();
        if (context != null) {
            ensureBaseline(context);
            saveBaseline(context, content);
        } else {
            lastContent = sha256Hex(content);
        }
    }

    /** 锁屏期间收到的剪贴板变化：挂起标记，解锁后第一个无障碍事件到来时重放 */
    private boolean deferredClipChanged = false;

    // ClipShare 式 ignoreNextCopy 防回环：App 主动写剪贴板（文本/图片）后，
    // 跳过下一次回调——自己写→自己监听到→再触发→死循环。窗口过期自动失效。
    private volatile boolean ignoreNextClipCallback = false;
    private volatile long ignoreClipUntil = 0;

    /** App 主动写剪贴板后调用：抑制下一次剪贴板回调（图片写必用——写入后 shell 读回的 image:// 路径每次都不同，哈希去重挡不住） */
    public void ignoreNextSelfWrite() {
        ignoreNextClipCallback = true;
        ignoreClipUntil = SystemClock.uptimeMillis() + 1500;
    }

    /** 回调入口检查：命中抑制窗口则消费掉这次回调并返回 true（调用方直接 return） */
    private boolean consumeSelfWriteSuppression(Context context) {
        if (!ignoreNextClipCallback) return false;
        if (SystemClock.uptimeMillis() > ignoreClipUntil) {
            // 窗口过期：说明该次写入的回调早已错过（如锁屏期间），标志作废
            ignoreNextClipCallback = false;
            return false;
        }
        ignoreNextClipCallback = false;
        debugLog("防回环", "跳过自身写入的回调（ignoreNextCopy）");
        return true;
    }

    /** 系统剪贴板变化回调（service 注册 OnPrimaryClipChangedListener 后转发到这里） */
    public void onSystemClipChanged(Context context) {
        ensureBaseline(context);
        if (consumeSelfWriteSuppression(context)) return;
        if (!screenOn(context)) {
            // 锁屏期间不丢信号，挂起待解锁后重试（借鉴 ClipDitto 的 CLIP-LOCK-DEFER）
            deferredClipChanged = true;
            return;
        }
        if (lastReadFoundNew) return;
        // 回调不带来源信息，用当前前台应用兜底（用户刚复制，前台大概率就是来源）；
        // 注意：取不到时保留无障碍事件里已记录的来源，不能覆盖成 null——
        // 否则「填了来源名单」的任务会因来源未知而静默不触发
        String fgPkg = foregroundPkg(context);
        if (fgPkg != null && !isClipProxyPackage(fgPkg)) lastSignalPkg = fgPkg;
        // 直读加速：回调时若读得到（不被焦点检查拦），零延迟直接交付；
        // 读不到（MIUI 拦截返回旧值/空值）再走焦点窗口路径
        String content = readViaShizuku();
        if (content == null) content = readDirect(context);
        if (content != null && (!sameAsLast(content) || repeatDue())) {
            if (deliver(context, content)) {
                lastReadFoundNew = true;
                lastPollAt = SystemClock.uptimeMillis(); // 直读命中计入节流，防止弱信号紧接着重复读
                return;
            }
        }
        debugLog("信号捕获", "系统剪贴板变化回调");
        scheduleActionRead(context);
    }

    /**
     * Shizuku 反射监听回调（shell uid 服务进程注册的系统监听器跨进程回调到这里）：
     * 系统级精确信号，注册不受三方前台焦点检查限制。读取链与系统回调完全一致。
     * srcPkg：shell 侧直查的写入来源包名（2273，getPrimaryClipSource/dumpsys，可 null），
     * 精确度高于前台应用兜底——真实来源与前台不一致（如剪贴板同步类应用代写）时不再误判。
     */
    public void onShizukuClipChanged(Context context, String srcPkg) {
        ensureBaseline(context);
        if (consumeSelfWriteSuppression(context)) return;
        if (!screenOn(context)) {
            deferredClipChanged = true;
            return;
        }
        if (lastReadFoundNew) return;
        // 来源优先级：shell 直查 > 前台应用兜底。直查值过滤代理包与本应用后直接采信
        if (srcPkg != null && !srcPkg.equals(context.getPackageName()) && !isClipProxyPackage(srcPkg)) {
            lastSignalPkg = srcPkg;
        } else {
            String fgPkg = foregroundPkg(context);
            if (fgPkg != null && !isClipProxyPackage(fgPkg)) lastSignalPkg = fgPkg;
        }
        String content = readViaShizuku();
        if (content == null) content = readDirect(context);
        if (content != null && (!sameAsLast(content) || repeatDue())) {
            if (deliver(context, content)) {
                lastReadFoundNew = true;
                lastPollAt = SystemClock.uptimeMillis();
                return;
            }
        }
        debugLog("信号捕获", "Shizuku 反射监听回调");
        scheduleActionRead(context);
    }

    /** 无障碍事件分发入口 */
    public void onEvent(Context context, AccessibilityEvent event) {
        if (event == null) return;
        ensureBaseline(context);
        // 锁屏期间挂起的剪贴板变化：解锁后第一个事件到来时重放读取
        if (deferredClipChanged && screenOn(context)) {
            deferredClipChanged = false;
            AppLog.add("Clip", "锁屏挂起重放", "解锁后重试读取剪贴板变化");
            onSystemClipChanged(context);
        }
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs != null ? pkgCs.toString() : null;
        // 系统代理包（MIUI 内容扩展等）的事件不作为来源：QQ 里复制时 MIUI 会弹
        // 内容扩展窗口写入剪贴板，来源若记成它，来源过滤就会全部落空
        if (pkg != null && !pkg.equals(context.getPackageName()) && !isClipProxyPackage(pkg)) lastSignalPkg = pkg;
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

    /** 反射模式（shell 直读通道已就绪）：弱信号不弹窗，改走静默 shell 直读；
     *  未就绪（Shizuku 未连）时弱信号走原焦点窗口路径 */
    private boolean reflectionMode() {
        if (SettingSaver.CLIP_LISTEN_MODE.get() != 1) return false;
        try {
            return top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser
                    .getClipInstance().isClipServiceBound();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 反射模式弱信号静默读取：QQ「长按→编辑所选文本→复制」等路径不发系统剪贴板回调、
     *  也无复制 Toast，只能靠无障碍弱信号触发。反射模式下不弹窗抢焦点，只走 shell 直读，
     *  所以弱信号可以安全参与触发（保留冷却与节流防高频）。 */
    private void scheduleSilentRead(Context context, String tag) {
        if (SystemClock.uptimeMillis() < cooldownUntil) {
            debugLog("信号捕获", tag + "（无变化冷却期内，跳过静默直读）");
            return;
        }
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> {
            long now = SystemClock.uptimeMillis();
            if (now - lastPollAt < SIGNAL_THROTTLE_MS) return;
            lastPollAt = now;
            lastReadFoundNew = false;
            if (readViaShizuku() != null) {
                debugLog("信号捕获", tag + "（反射模式静默直读）");
                handler.postDelayed(() -> shellRead(context, 0), 50);
            } else {
                debugLog("信号捕获", tag + "（反射模式 shell 直读不可用，跳过）");
            }
        }, 60);
    }

    /** WEAK_WINDOW：窗口切换/弹窗——复制菜单关闭后的典型信号 */
    private void handleWindowChanged(Context context, String pkg) {
        if (pkg == null || pkg.equals(context.getPackageName())) return;
        if (!screenOn(context)) return;
        if (reflectionMode()) {
            if (isImePackage(context, pkg)) return;
            if (isSystemDialogPackage(pkg)) {
                lastSysDialogAt = SystemClock.uptimeMillis(); // 与标准路径一致：弹窗期间推迟
                return;
            }
            if (systemDialogRecently()) {
                debugLog("信号捕获", "窗口切换（系统弹窗近期出现，反射模式跳过）");
                return;
            }
            scheduleSilentRead(context, "窗口切换");
            return;
        }
        if (isImePackage(context, pkg)) return;
        if (isSystemDialogPackage(pkg)) {
            // 系统弹窗（指纹/应用锁/通知栏）出现：期间所有读取都要推迟
            lastSysDialogAt = SystemClock.uptimeMillis();
            return;
        }
        // 输入法可见时抢焦点会打断键盘，弱信号直接放弃
        if (imeVisible(context) || systemDialogRecently()) return;
        // 无变化冷却期内 / 弹窗静默期内：窗口切换不再弹窗（防止高频抢焦点导致界面闪烁）
        if (SystemClock.uptimeMillis() < cooldownUntil || popupResting()) return;
        debugLog("信号捕获", "窗口切换（弱信号）");
        scheduleActionRead(context);
    }

    /** ACTION：非输入框节点的点击（source 为 null 也触发，覆盖 QQ 自绘菜单） */
    private void handleClick(Context context, String pkg, AccessibilityEvent event) {
        if (pkg != null && pkg.equals(context.getPackageName())) return;
        if (!screenOn(context)) return;
        AccessibilityNodeInfo source = event.getSource();
        if (reflectionMode()) {
            // 反射模式静默直读：点输入框（要弹键盘）仍然跳过，其余点击都尝试直读；
            // 系统弹窗（指纹/应用锁）近期出现时也跳过，避免认证场景读剪贴板
            if (systemDialogRecently()) return;
            if (source == null || !source.isEditable()) scheduleSilentRead(context, "点击");
            return;
        }
        if (SystemClock.uptimeMillis() < cooldownUntil) return; // 无变化冷却期内跳过点击信号
        if (popupResting()) return; // 弹窗静默期内跳过，防止连续抢焦点闪烁
        if (source != null && source.isEditable()) return; // 点输入框是要弹键盘，不触发
        if (imeVisible(context) || systemDialogRecently()) {
            debugLog("信号捕获", "点击（输入法/弹窗中，延迟读取）");
            scheduleSettledRead(context);
            return;
        }
        debugLog("信号捕获", "点击（非输入框）");
        scheduleActionRead(context);
    }

    /** SELECTION：选中文字（选区非折叠），延迟到选区稳定后读取 */
    private void handleSelection(Context context, String pkg, AccessibilityEvent event) {
        if (pkg != null && pkg.equals(context.getPackageName())) return;
        if (!screenOn(context)) return;
        if (event.getFromIndex() == event.getToIndex()) return; // 光标移动不算
        if (reflectionMode()) {
            scheduleSilentRead(context, "文本选中");
            return;
        }
        debugLog("信号捕获", "文本选中（延迟到选区稳定后读取）");
        scheduleSettledRead(context);
    }

    /** ACTION：「已复制」Toast——最可靠的复制完成信号（不受冷却限制） */
    private void handleToast(Context context, String pkg, AccessibilityEvent event) {
        if (pkg != null && pkg.equals(context.getPackageName())) return;
        if (!screenOn(context)) return;
        CharSequence cls = event.getClassName();
        if (cls == null || !cls.toString().toLowerCase().contains("toast")) return;
        debugLog("信号捕获", "复制 Toast「" + event.getText() + "」");
        if (systemDialogRecently()) {
            scheduleSettledRead(context);
            return;
        }
        scheduleActionRead(context);
    }

    // ---------------------------------- 读取调度 ----------------------------------

    /**
     * ACTION 路径：150ms 节流，立即读一次，500ms 后若没读到新内容再补一次
     * （复制事件先于剪贴板写入，单次读会扑空）
     */
    private void scheduleActionRead(Context context) {
        long now = SystemClock.uptimeMillis();
        if (now - lastPollAt < SIGNAL_THROTTLE_MS) {
            debugLog("信号捕获", "节流中（150ms 内重复信号，跳过）");
            return;
        }
        lastPollAt = now;
        // 每个新触发序列重置补读标志（上一次序列的标志不能影响这一次）
        lastReadFoundNew = false;
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        // Shizuku 反射模式：shell uid 直读剪贴板，全程不弹焦点窗口（根治界面闪烁）
        if (readViaShizuku() != null) {
            debugLog("信号捕获", "Shizuku 直读路径（不弹窗）");
            handler.postDelayed(() -> shellRead(context, 0), 50);
            return;
        }
        if (reflectionMode()) {
            debugLog("信号捕获", "Shizuku 直读不可用，本次回退焦点窗口读取");
        }
        handler.postDelayed(() -> readOnce(context, true), 50);
    }

    /** SELECTION/被抑制的 ACTION 路径：等选区/动画稳定后再读 */
    private void scheduleSettledRead(Context context) {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> scheduleActionRead(context), SELECTION_SETTLE_MS);
    }

    /** 单次读取：弹 1px 聚焦悬浮窗 → 100ms 后直接读 → 两档补读 → 移除（2 秒兜底） */
    private void readOnce(Context context, boolean allowSecondRead) {
        readOnce(context, allowSecondRead, 0);
    }

    private void readOnce(Context context, boolean allowSecondRead, int busyRetry) {
        if (!active || lastReadFoundNew) return;
        if (!Settings.canDrawOverlays(context)) {
            AppLog.add("Clip", "焦点读取", "缺少悬浮窗权限，无法抢焦点读取");
            return;
        }
        if (focusView != null) {
            // 上一读取序列还在进行（补读/二次读取窗口最长约 1.4 秒）：
            // 排队延迟重试而不是丢弃——复制信号落在这个窗口内不能丢
            if (busyRetry < 3) {
                handler.postDelayed(() -> readOnce(context, allowSecondRead, busyRetry + 1), 200);
            } else {
                debugLog("焦点读取", "读取窗口持续占用，放弃本次信号");
            }
            return;
        }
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
            debugLog("焦点读取", "透明窗口已弹出，100ms 后读取");
            // 2 秒兜底：无论补读链走到哪，超时强制清场，焦点窗口绝不残留
            handler.postDelayed(() -> {
                if (focusView == view) {
                    try {
                        wm.removeView(view);
                    } catch (Throwable ignored) {
                    }
                    if (focusView == view) focusView = null;
                    popupRestUntil = SystemClock.uptimeMillis() + POPUP_REST_MS;
                }
            }, FOCUS_WINDOW_TIMEOUT_MS);
            handler.postDelayed(() -> {
                if (focusView != view) return; // 兜底已清场或后续序列接管
                String content = readDirect(context);
                debugLog("焦点读取", "首读" + (content == null ? "为空" : "长度=" + content.length()));
                if (content == null) {
                    // 焦点可能尚未授予本窗口，两档补读后再放弃
                    handler.postDelayed(() -> finishRead(context, wm, view, allowSecondRead, 1), FOCUS_READ_RETRY_MS);
                } else {
                    finishRead(context, wm, view, allowSecondRead, 0, content);
                }
            }, FOCUS_READ_DELAY_MS);
        } catch (Throwable t) {
            focusView = null;
            AppLog.add("Clip", "焦点读取", "窗口弹出失败: " + t);
        }
    }

    /** 首读/补读命中后的收尾：去重交付、移除窗口、必要时安排二次读取 */
    private void finishRead(Context context, WindowManager wm, View view, boolean allowSecondRead, int attempt, String content) {
        if (content != null) {
            // 只有真正交付了新内容才置位；读到旧值不能置位，否则弱信号（常早于
            // 剪贴板写入）会吞掉随后的系统/反射回调，新内容永远无法交付
            boolean delivered = deliver(context, content);
            lastReadFoundNew = delivered;
        }
        if (focusView == view) {
            try {
                wm.removeView(view);
            } catch (Throwable ignored) {
            }
            focusView = null;
            popupRestUntil = SystemClock.uptimeMillis() + POPUP_REST_MS;
        }
        if (allowSecondRead && !lastReadFoundNew) {
            // 双次读取：500ms 后再读一轮（等 QQ/系统异步写入落盘）
            handler.postDelayed(() -> readOnce(context, false), ACTION_SECOND_READ_MS);
        }
    }

    private void finishRead(Context context, WindowManager wm, View view, boolean allowSecondRead, int attempt) {
        if (focusView != view) return;
        String content = readDirect(context);
        debugLog("焦点读取", "补读" + attempt + (content == null ? "仍为空" : "长度=" + content.length()));
        if (content != null) {
            finishRead(context, wm, view, allowSecondRead, attempt, content);
            return;
        }
        if (attempt == 1) {
            handler.postDelayed(() -> finishRead(context, wm, view, allowSecondRead, 2), FOCUS_READ_RETRY2_MS);
            return;
        }
        finishRead(context, wm, view, allowSecondRead, attempt, null);
    }

    /** 去重 + 交付；读到旧内容时累计无变化冷却。返回是否真正交付了新内容 */
    private boolean deliver(Context context, String content) {
        if (sameAsLast(content)) {
            // 重复内容也触发：距上次交付超过 3 秒视为用户再次复制，重新执行
            // （3 秒内视为同一次复制的重复读取，不重复执行）
            if (SettingSaver.CLIP_REPEAT_TRIGGER.get()
                    && SystemClock.uptimeMillis() - lastDeliverAt > REPEAT_TRIGGER_INTERVAL_MS) {
                return deliverNew(context, content, true);
            }
            noChangeStreak++;
            if (noChangeStreak >= NO_CHANGE_COOLDOWN_STREAK && SystemClock.uptimeMillis() >= cooldownUntil) {
                cooldownUntil = SystemClock.uptimeMillis() + NO_CHANGE_COOLDOWN_MS;
                noChangeStreak = 0;
                debugLog("读取", "连续读到旧内容，点击信号冷却 5 秒");
            }
            return false;
        }
        return deliverNew(context, content, false);
    }

    /** 新内容（或开启重复触发后的再次复制）交付：去重状态更新 + 来源兜底 + 通知任务 */
    private boolean deliverNew(Context context, String content, boolean repeated) {
        noChangeStreak = 0;
        cooldownUntil = 0;
        lastDeliverAt = SystemClock.uptimeMillis();
        saveBaseline(context, content);
        // 交付兜底：来源缺失或被系统代理包污染时，用前台应用补一次
        // （用户刚复制完，前台大概率就是真实来源）
        if (lastSignalPkg == null || isClipProxyPackage(lastSignalPkg)) {
            String fg = foregroundPkg(context);
            if (fg != null && !isClipProxyPackage(fg)) lastSignalPkg = fg;
        }
        boolean isImage = content.startsWith("image://");
        AppLog.add("Clip", repeated ? "重复内容再次触发" : "检测到新剪贴板内容",
                (isImage ? "类型=图片 路径=" + content.substring("image://".length())
                        : "长度=" + content.length())
                        + (lastSignalPkg != null ? " 来源=" + lastSignalPkg : ""));
        TaskInfoSummary.getInstance().setClipboardInfo(content, lastSignalPkg);
        // 2 秒后自动复位「本次复制已交付」标志：反射模式下弱信号不重置它，
        // 不复位会让后续所有复制（如 QQ 长按消息复制，无 Toast）的系统回调被吞
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(() -> lastReadFoundNew = false, 2000);
        return true;
    }

    /** 是否处于弹窗静默期（系统/反射回调不受此限制，弱信号受） */
    private boolean popupResting() {
        return SystemClock.uptimeMillis() < popupRestUntil;
    }

    /** Shizuku（shell uid）直读剪贴板：不抢焦点不弹窗；模式未开/未连接返回 null。
     *  用独立专用实例，不依赖全局提权渠道设置 */
    private String readViaShizuku() {
        if (SettingSaver.CLIP_LISTEN_MODE.get() != 1) return null;
        try {
            return top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser
                    .getClipInstance().getClipboardText();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Shizuku 直读链：50ms 首读 + 250ms/400ms 两档补读（复制信号常早于剪贴板写入）；
     * 全部读不到（Shizuku 掉线等）回退焦点窗口路径一次
     */
    private void shellRead(Context context, int attempt) {
        if (lastReadFoundNew) return;
        String content = readViaShizuku();
        debugLog("Shell 直读", "Shizuku 直读" + (content == null ? "不可用" : "长度=" + content.length()));
        if (content != null) {
            boolean delivered = deliver(context, content);
            lastReadFoundNew = delivered;
            if (delivered) return;
        }
        if (attempt < 2 && !lastReadFoundNew) {
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(() -> shellRead(context, attempt + 1), attempt == 0 ? 250 : 400);
        } else if (content == null && attempt >= 2) {
            // Shizuku 直读不可用：回退焦点窗口一次
            readOnce(context, true);
        }
    }

    /** 是否允许重复内容立即交付：开启了重复触发且距上次交付已超间隔 */
    private boolean repeatDue() {
        return SettingSaver.CLIP_REPEAT_TRIGGER.get()
                && SystemClock.uptimeMillis() - lastDeliverAt > REPEAT_TRIGGER_INTERVAL_MS;
    }

    /** 普通通道读剪贴板原文（不更新去重状态） */
    private String readDirect(Context context) {
        try {
            ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard == null || !clipboard.hasPrimaryClip()) return null;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() <= 0) return null;
            // 非文本内容（图片/URI 等）感知：明确告诉用户"复制了但不是文本"，
            // 否则一直读不到会像失灵
            try {
                if (clip.getDescription().getMimeTypeCount() > 0) {
                    String mime = clip.getDescription().getMimeType(0);
                    if (mime != null && mime.startsWith("image/")) {
                        // App 进程读图片剪贴板（2275）：shell 侧读 URI 被拒时由 App 兜底——
                        // App 经 getPrimaryClip 拿到的剪贴板 URI 带临时读授权（粘贴原理），大多能直接读
                        String img = readClipImageLocally(context, clip, mime);
                        if (img != null) return img;
                        long now = SystemClock.uptimeMillis();
                        if (now - lastNonTextLogAt > 10000) {
                            lastNonTextLogAt = now;
                            AppLog.add("Clip", "读取", "图片剪贴板读取失败（" + mime + "），仅支持文本触发");
                        }
                        return null;
                    }
                    if (mime != null && !mime.startsWith("text/")) {
                        long now = SystemClock.uptimeMillis();
                        if (now - lastNonTextLogAt > 10000) {
                            lastNonTextLogAt = now;
                            AppLog.add("Clip", "读取", "剪贴板为非文本内容（" + mime + "），仅支持文本触发");
                        }
                        return null;
                    }
                }
            } catch (Throwable ignored) {
            }
            CharSequence text = clip.getItemAt(0).coerceToText(context);
            return (text == null || text.length() == 0) ? null : text.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * App 进程读图片剪贴板并落盘（2275）：shell 侧读 URI 被拒时的兜底。
     * App 经 getPrimaryClip 获取的剪贴板 URI 携带系统临时读授权（与粘贴同机制），
     * 大多来源 App 的图片 URI 可以直接读。魔数校验与扩展名纠正与 shell 侧一致。
     */
    private String readClipImageLocally(Context context, ClipData clip, String mime) {
        try {
            ClipData.Item item = clip.getItemAt(0);
            Uri uri = item.getUri();
            if (uri == null) return null;
            java.io.File dir = context.getExternalCacheDir();
            if (dir == null) dir = context.getCacheDir();
            if (dir == null) return null;
            if (!dir.exists()) dir.mkdirs();
            String ext = mime.contains("png") ? "png" : mime.contains("webp") ? "webp" : mime.contains("gif") ? "gif" : "jpg";
            java.io.File out = new java.io.File(dir, "clipboard_img_" + System.currentTimeMillis() + "." + ext);
            java.io.InputStream in;
            try {
                in = context.getContentResolver().openInputStream(uri);
            } catch (Throwable t) {
                debugLog("图片剪贴板", "App 读 URI 被拒 " + t.getClass().getSimpleName() + " uri=" + uri);
                return null;
            }
            if (in == null) return null;
            try (java.io.InputStream is = in; java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
            }
            if (out.length() <= 0) {
                out.delete();
                return null;
            }
            String realExt = top.bogey.touch_tool.utils.ImageTypeDetector.detect(out);
            if (realExt == null) {
                out.delete();
                debugLog("图片剪贴板", "App 侧魔数校验失败，拒交付");
                return null;
            }
            if (!out.getName().endsWith("." + realExt)) {
                java.io.File fixed = new java.io.File(out.getParentFile(),
                        out.getName().substring(0, out.getName().lastIndexOf('.') + 1) + realExt);
                if (out.renameTo(fixed)) out = fixed;
            }
            debugLog("图片剪贴板", "App 侧落盘 " + out.getName() + " " + out.length() + "B 格式=" + realExt);
            return "image://" + out.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前前台应用包名：取焦点应用窗口的根包名（系统回调来源兜底）。
     *  仅支持无障碍服务自身上下文，其他上下文返回 null */
    private String foregroundPkg(Context context) {
        if (!(context instanceof AccessibilityService)) return null;
        try {
            AccessibilityService service = (AccessibilityService) context;
            if (service.getWindows() == null) return null;
            for (android.view.accessibility.AccessibilityWindowInfo window : service.getWindows()) {
                if (window != null && window.isFocused()
                        && window.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) {
                    AccessibilityNodeInfo root = window.getRoot();
                    if (root != null) {
                        CharSequence pkg = root.getPackageName();
                        return pkg != null ? pkg.toString() : null;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------------------------- 抑制判定 ----------------------------------

    private boolean imeVisible(Context context) {
        try {
            AccessibilityService service = (AccessibilityService) context;
            if (service.getWindows() == null) return false;
            for (android.view.accessibility.AccessibilityWindowInfo window : service.getWindows()) {
                if (window != null && window.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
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

    /** 系统剪贴板代理包：MIUI 内容扩展（全能剪贴板）等代真实应用写入剪贴板的系统服务，
     *  它们的窗口事件不能作为复制来源，否则来源过滤全部落空 */
    private boolean isClipProxyPackage(String pkg) {
        if (pkg == null) return false;
        return pkg.equals("com.miui.contentextension")
                || pkg.equals("com.android.systemui")
                || pkg.equals("com.miui.securitycenter");
    }

    private boolean systemDialogRecently() {
        return SystemClock.uptimeMillis() - lastSysDialogAt < SYS_DIALOG_RECENT_MS;
    }
}
