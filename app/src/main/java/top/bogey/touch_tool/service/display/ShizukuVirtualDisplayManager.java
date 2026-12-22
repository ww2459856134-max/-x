package top.bogey.touch_tool.service.display;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.save.setting.SettingSave;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.super_user.CmdResult;
import top.bogey.touch_tool.service.super_user.ISuperUser;
import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 虚拟副屏管理（统一版）：全部走 shell 进程里的隐藏 API 建屏。
 *
 * 之前那套 settings overlay_display_devices 已废弃——它是主屏镜像，会套娃、关不掉、
 * 跨重启残留，而且拿不到画面。这里只在启动时清理它留下的残留设置。
 */
public class ShizukuVirtualDisplayManager {
    public static final String KEY = "overlay_display_devices";
    public static final String PRESET_PORTRAIT_1080 = "1080x1920/320";
    public static final String PRESET_PORTRAIT_720 = "720x1280/320";
    public static final String PRESET_LANDSCAPE_900 = "1600x900/300";

    /**
     * 本机尺寸预设："宽x高/dpi"，取主屏的真实分辨率（含状态栏/导航栏区域）和屏幕密度。
     * 副屏与真机等大等密度，模板、坐标、区域限制可直接照搬主屏上的取图结果。
     */
    public static String nativePreset(android.content.Context context) {
        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        android.view.WindowManager wm = (android.view.WindowManager) context.getSystemService(android.content.Context.WINDOW_SERVICE);
        if (wm == null) throw new IllegalStateException("无法获取 WindowManager");
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.graphics.Rect bounds = wm.getMaximumWindowMetrics().getBounds();
            metrics.widthPixels = bounds.width();
            metrics.heightPixels = bounds.height();
            metrics.densityDpi = context.getResources().getConfiguration().densityDpi;
        } else {
            wm.getDefaultDisplay().getRealMetrics(metrics);
        }
        return metrics.widthPixels + "x" + metrics.heightPixels + "/" + metrics.densityDpi;
    }

    private static final SettingSave<String> PRESET_SPECS = new SettingSave<>("VD_PRESET_SPECS", "");
    /** 自定义分辨率存档：逗号分隔的 WxH/DPI 列表，创建过一次自动记档，最多 8 条。 */
    private static final SettingSave<String> CUSTOM_SPECS = new SettingSave<>("VD_CUSTOM_SPECS", "");

    /** 记住一条自定义分辨率（去重、上限 8 条，新的在前）。 */
    public static void rememberCustom(String preset) {
        if (preset == null || !preset.matches("\\d+x\\d+/\\d+")) return;
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>(java.util.Arrays.asList(CUSTOM_SPECS.get().split(",")));
        set.remove(preset);
        java.util.List<String> list = new ArrayList<>();
        list.add(preset);
        list.addAll(set);
        while (list.size() > 8) list.remove(list.size() - 1);
        CUSTOM_SPECS.set(String.join(",", list));
    }

    /** 已存档的自定义分辨率列表。 */
    public static java.util.List<String> customSpecs() {
        java.util.List<String> list = new ArrayList<>();
        for (String s : CUSTOM_SPECS.get().split(",")) {
            if (s.matches("\\d+x\\d+/\\d+")) list.add(s);
        }
        return list;
    }

    public static void clearCustomSpecs() {
        CUSTOM_SPECS.set("");
    }

    /** 删除单条自定义分辨率存档。 */
    public static void removeCustom(String preset) {
        if (preset == null) return;
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>(java.util.Arrays.asList(CUSTOM_SPECS.get().split(",")));
        set.remove(preset);
        CUSTOM_SPECS.set(String.join(",", set));
    }
    private static final SettingSave<String> PRESET_PACKAGES = new SettingSave<>("VD_PRESET_PACKAGES", "");

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 正在运行的真实虚拟屏，键是 displayId。 */
    private static final Map<Integer, Session> SESSIONS = new LinkedHashMap<>();

    /** 内存诊断（_53）：当前虚拟副屏会话数 */
    public static int sessionCount() {
        synchronized (SESSIONS) {
            return SESSIONS.size();
        }
    }
    private static final Map<String, String> COMPONENT_CACHE = new LinkedHashMap<>();
    /** 会话增删时通知（前台服务据此更新通知/决定是否停服务）。 */
    private static final java.util.List<Runnable> SESSION_LISTENERS = new java.util.concurrent.CopyOnWriteArrayList<>();

    public static void addSessionListener(Runnable listener) {
        if (listener != null) SESSION_LISTENERS.add(listener);
    }

    public static void removeSessionListener(Runnable listener) {
        if (listener != null) SESSION_LISTENERS.remove(listener);
    }

    private static void notifySessionsChanged() {
        for (Runnable listener : SESSION_LISTENERS) {
            try {
                listener.run();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 副屏自动关闭定时任务（键 displayId），随 closeDisplay 取消。 */
    private static final Map<Integer, Runnable> AUTO_CLOSE_TASKS = new LinkedHashMap<>();

    /** 副屏停留时长：按该屏自己的分钟数倒计时自动关闭（0 = 不关闭）。 */
    public static void scheduleAutoClose(int displayId) {
        cancelAutoClose(displayId);
        Session session = getSession(displayId);
        if (session == null) return;
        int minutes = session.autoCloseMin;
        if (minutes <= 0) return;
        Runnable task = () -> {
            synchronized (AUTO_CLOSE_TASKS) {
                AUTO_CLOSE_TASKS.remove(displayId);
            }
            if (getSession(displayId) == null) return;
            logImportant("副屏 #" + displayId + " 停留时长已到（" + minutes + " 分钟），自动关闭");
            closeDisplayManual(displayId);
        };
        synchronized (AUTO_CLOSE_TASKS) {
            AUTO_CLOSE_TASKS.put(displayId, task);
        }
        MAIN.postDelayed(task, minutes * 60_000L);
    }

    /** 取消指定副屏的自动关闭倒计时。 */
    public static void cancelAutoClose(int displayId) {
        Runnable task;
        synchronized (AUTO_CLOSE_TASKS) {
            task = AUTO_CLOSE_TASKS.remove(displayId);
        }
        if (task != null) MAIN.removeCallbacks(task);
    }

    /** 设置变更/进程重启后对现存所有副屏重新安排自动关闭。 */
    public static void scheduleAllAutoClose() {
        for (Session session : listSessions()) scheduleAutoClose(session.displayId);
    }

    // ===== 回驻守护：主屏抢占后自动把应用搬回副屏 =====

    private static volatile Thread guardThread;
    /** 各副屏连续「应用不在任何前台」计数：连续 2 轮（约 6 秒）才搬回，防主屏应用启动过渡瞬间误判。 */
    private static final Map<Integer, Integer> guardMissCounts = new LinkedHashMap<>();
    /** 搬回失败后的重试冷却：同一副屏 30 秒内不反复重试，避免无效命令刷屏刷命令。 */
    private static final Map<Integer, Long> guardFailCooldown = new LinkedHashMap<>();

    /** 确保回驻守护轮询线程在跑；没有守护中的副屏时线程自退出。
     *  synchronized：检查+启动必须原子，无障碍重连与建屏并发触发时防双开线程。 */
    public static synchronized void ensureResidentGuard() {
        if (guardThread != null && guardThread.isAlive()) return;
        Thread thread = new Thread(() -> {
            Thread self = Thread.currentThread();
            while (true) {
                try {
                    Thread.sleep(3000L);
                } catch (InterruptedException e) {
                    return;
                }
                java.util.List<Session> guarded = new ArrayList<>();
                for (Session session : listSessions()) {
                    if (session.residentGuard) guarded.add(session);
                }
                if (guarded.isEmpty()) {
                    // 只有自己还是登记线程时才清引用：防误清后来新起线程的登记
                    if (guardThread == self) guardThread = null;
                    return;
                }
                for (Session session : guarded) {
                    tickResidentGuard(session);
                }
            }
        }, "vd-resident-guard");
        thread.setDaemon(true);
        guardThread = thread;
        thread.start();
    }

    /**
     * 单次守护检查：应用还占据任何屏前台（含主屏，用户可能正用着）→ 不动；
     * 应用不在任何前台且仍有存活任务 → am move-task 原样搬回副屏（界面/进度全保留）；
     * 应用已被杀（无任务）→ 不自动重启，留给用户/任务决定。
     */
    private static void tickResidentGuard(Session session) {
        String pkg = session.packageName;
        if (pkg == null || pkg.isEmpty()) return;
        try {
            // 前台判定：全局焦点窗口（覆盖主屏/默认屏）。焦点属于该应用 → 用户正用着，不动。
            // 若全局输出为空（ROM 格式差异），退回 per-display 输出兜底。
            String dump = run("dumpsys window | grep mCurrentFocus=");
            if (dump == null || dump.trim().isEmpty()) {
                dump = run("dumpsys window displays | grep mCurrentFocus=");
            }
            if (dump == null || dump.trim().isEmpty()) {
                logImportant("回驻守护：读不到前台焦点窗口（dumpsys 无输出），本轮跳过");
                return;
            }
            boolean focusedAnywhere = dump.contains(pkg);
            if (focusedAnywhere) {
                guardMissCounts.remove(session.displayId);
                return;
            }
            int misses = guardMissCounts.merge(session.displayId, 1, Integer::sum);
            if (misses < 2) return; // 连续 2 轮才搬回，防止主屏启动应用/切前台过渡期误判
            guardMissCounts.remove(session.displayId);
            Long cooldownUntil = guardFailCooldown.get(session.displayId);
            if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil) return;
            String error = moveTaskBack(session.displayId, pkg);
            if (error != null && !"no-task".equals(error)) {
                guardFailCooldown.put(session.displayId, System.currentTimeMillis() + 30_000L);
                logImportant("回驻守护搬回失败 副屏#" + session.displayId + " " + pkg + "：" + error);
            } else if (error != null) {
                logImportant("回驻守护跳过 副屏#" + session.displayId + "：" + pkg + " 无存活任务（应用已被杀，不自动重启）");
            } else {
                guardFailCooldown.remove(session.displayId);
            }
        } catch (Throwable throwable) {
            logImportant("回驻守护检查异常：" + throwable);
        }
    }

    /**
     * 把指定应用的存活任务原样搬回副屏（am move-task，应用状态/界面/进度全保留）。
     * 返回 null 成功；"no-task" 表示应用没有存活任务（已被杀）；其他为错误描述。
     */
    public static String moveTaskBack(int displayId, String packageName) {
        Session session = getSession(displayId);
        if (session == null || displayId <= 0) return "display 无效";
        String pkg = packageName == null || packageName.isEmpty() ? session.packageName : packageName;
        if (pkg == null || pkg.isEmpty()) return "无应用记录";
        try {
            String dump = run("dumpsys activity activities");
            if (dump == null || dump.isEmpty()) return "dumpsys 无输出";
            java.util.regex.Pattern pattern =
                    java.util.regex.Pattern.compile("(?:TaskRecord|Task)\\{[^}]*#(\\d+)[^}]*\\}");
            String taskId = null;
            for (String line : dump.split("\n")) {
                if (!line.contains(pkg)) continue;
                java.util.regex.Matcher matcher = pattern.matcher(line);
                if (matcher.find()) {
                    taskId = matcher.group(1);
                    break;
                }
            }
            if (taskId == null) return "no-task";
            String result = run("am move-task " + taskId + " " + displayId);
            if (result != null && result.contains("Unknown command")) {
                // MIUI 精简了 am move-task（实测 Unknown command: move-task）。
                // 降级方案：复用可靠启动通道把应用重新拉起到本副屏（不带 force-stop，
                // 系统会复用存活任务，界面进度尽量保留；MIUI 上这是唯一可行的搬回手段）
                String err = launchAppReliable(displayId, pkg);
                logImportant("回驻守护：move-task 不可用（ROM 精简），已改用重拉 → 副屏 #" + displayId
                        + " " + pkg + (err == null ? " 成功" : " 失败：" + err));
                return err;
            }
            logImportant("回驻守护：task #" + taskId + " (" + pkg + ") → 副屏 #" + displayId
                    + (result == null || result.isEmpty() ? "" : " 输出：" + result.trim()));
            return null;
        } catch (Throwable throwable) {
            return String.valueOf(throwable);
        }
    }

    public interface Callback<T> {
        void onResult(T value, String error);
    }

    public interface Task<T> {
        T run() throws Exception;
    }

    public static final class Session {
        public final int displayId;
        // M1：热调分辨率会改变尺寸，不再 final——volatile 保证悬浮窗/预览页跨线程读到新值
        public volatile int width;
        public volatile int height;
        public final int dpi;
        public final MirrorDisplaySession mirror;
        public String packageName;
        public String component;
        /** 副屏停留时长（分钟，0 = 不关闭），预览页 ⋮ 菜单按屏单独设置。 */
        public volatile int autoCloseMin = 0;
        /** 回驻守护：应用被主屏抢占后，检测到它不在任何前台时自动 move-task 搬回本副屏。 */
        public volatile boolean residentGuard = false;

        Session(int displayId, MirrorDisplaySession mirror) {
            this.displayId = displayId;
            this.mirror = mirror;
            this.width = mirror.getWidth();
            this.height = mirror.getHeight();
            this.dpi = mirror.getDpi();
        }

        /** 热调分辨率成功后同步元数据，触摸映射/画面比例随之更新。 */
        public void updateSize(int w, int h) {
            snapshotUpdateSize(this.width, this.height, this.dpi, w, h);
            this.width = w;
            this.height = h;
        }

        public String summary() {
            String base = "副屏 #" + displayId + "　" + width + "×" + height;
            return packageName == null || packageName.isEmpty() ? base : base + "　运行 " + packageName;
        }
    }

    public static <T> void async(Context context, Callback<T> callback, Task<T> task) {
        new Thread(() -> {
            T value = null;
            String error = null;
            try {
                if (!ensureShizuku(context)) {
                    error = "Shizuku 未授权或未连接";
                } else {
                    value = task.run();
                }
            } catch (Throwable throwable) {
                AppLog.e(throwable);
                error = throwable.getMessage();
            }
            final T finalValue = value;
            final String finalError = error;
            MAIN.post(() -> callback.onResult(finalValue, finalError));
        }, "vd-manager").start();
    }

    public static boolean ensureShizuku(Context context) {
        if (SettingSaver.PERMISSION_SUPER_USER.get() != 1) return false;
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser == null) return false;
        if (superUser.isValid()) return true;
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            superUser.init(result -> latch.countDown());
        } catch (Throwable throwable) {
            return false;
        }
        try {
            // 10s 而非 30s：init 已保证回调（未装 Shizuku 立即 false），
            // 但UserService 绑定若静默失败（如 Shizuku 恰好被杀）回调仍可能不来，
            // 10s + 后续 10×500ms 轮询（连接成功立即提前返回）足够覆盖正常绑定
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        for (int i = 0; i < 10; i++) {
            if (superUser.isValid()) return true;
            try {
                Thread.sleep(500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return superUser.isValid();
    }

    public static String run(String command) {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser == null) return null;
        CmdResult result = superUser.runCommand(command);
        String output = result == null ? null : result.getOutput();
        log("cmd=" + command + " ok=" + (result != null && result.getResult()) + " out=" + output);
        return output;
    }

    public static String runScript(String... commands) {
        StringBuilder script = new StringBuilder();
        for (String command : commands) {
            if (command == null || command.isEmpty()) continue;
            script.append('\'').append(command.replace("'", "'\\''")).append("'; ");
        }
        return run("sh -c \"" + script.toString().replace("\"", "\\\"") + "\"");
    }

    private static long lastLogMs = 0L;
    private static int droppedLogs = 0;

    /** 内存环形日志（诊断用）：管理页「运行日志」直接查看/复制，不受文件限流影响。 */
    private static final List<String> RECENT_LOGS = new ArrayList<>();

    /** 重要事件日志：绕过限流写入文件 + 记入内存环形缓冲。 */
    public static void logImportant(String line) {
        synchronized (RECENT_LOGS) {
            RECENT_LOGS.add(new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                    .format(new java.util.Date()) + " " + line);
            while (RECENT_LOGS.size() > 150) RECENT_LOGS.remove(0);
        }
        lastLogMs = 0L; // 重置限流，保证本条一定落盘
        log(line);
    }

    /**
     * 刷新率诊断：确认 ROM 是否把副屏/主屏压在低刷新率上。
     * 副屏滑动卡顿的最常见原因：建屏时虽然请求了主屏最高刷新率，
     * 但 MIUI 省电策略不理 requested 值，把副屏合成压回 60Hz。
     */
    public static String buildRefreshRateReport() {
        if (!ensureShizuku(null)) return "Shizuku 未连接，无法读取";
        StringBuilder sb = new StringBuilder();
        sb.append("== 各屏刷新率（DisplayDeviceInfo 段） ==\n");
        String dump = run("dumpsys display | grep -E \"DisplayDeviceInfo\\{|refreshRate|frameRateOverride\"");
        sb.append(dump == null || dump.trim().isEmpty() ? "（无输出）" : dump.trim());
        sb.append("\n\n== SurfaceFlinger 帧率决策（节选） ==\n");
        String sf = run("dumpsys SurfaceFlinger | grep -iE \"frameRate|refreshRate|desiredDisplayConfigIds\" | head -30");
        sb.append(sf == null || sf.trim().isEmpty() ? "（无输出）" : sf.trim());
        sb.append("\n\n== 全局刷新率设置 ==\n");
        sb.append("peak_refresh_rate = ").append(run("settings get system peak_refresh_rate")).append("\n");
        sb.append("min_refresh_rate = ").append(run("settings get system min_refresh_rate")).append("\n");
        sb.append("user_refresh_rate = ").append(run("settings get system user_refresh_rate")).append("\n");
        sb.append("\n[判定] 找到 TouchToolVD 那行看 refreshRate 值：低于主屏最高值 = ROM 压帧率，\n")
                .append("用下方「强制 120Hz」把全局刷新率锁高再观察滑动是否改善。");
        return sb.toString();
    }

    /** 强制全局 120Hz（MIUI 低帧率省电策略的总开关）；off 恢复系统自适应。 */
    public static void setGlobalHighRefreshRate(boolean on) {
        if (on) {
            run("settings put system peak_refresh_rate 120.0");
            run("settings put system min_refresh_rate 120.0");
            // 部分小米版本用 user_refresh_rate 控制用户档位
            run("settings put system user_refresh_rate 120.0");
        } else {
            run("settings delete system peak_refresh_rate");
            run("settings delete system min_refresh_rate");
            run("settings delete system user_refresh_rate");
        }
        logImportant("全局刷新率已" + (on ? "强制 120Hz（耗电略增，可随时恢复）" : "恢复系统自适应"));
    }

    /**
     * 崩溃诊断：读系统 dropbox 记录箱，判定进程死亡原因。
     * Native 崩溃（SIGSEGV 等）Java 处理器拦不住，只能从 dropbox 正文定位：
     * 输出最后几条 data_app_native_crash 完整正文（含进程名/信号/回溯）。
     */
    public static String buildCrashReport() {
        if (!ensureShizuku(null)) return "Shizuku 未连接，无法读取系统崩溃记录";
        StringBuilder sb = new StringBuilder();
        sb.append("== Native 崩溃正文（最后 1~2 条，含进程名/信号/回溯） ==\n");
        String nativeCrash = run("dumpsys dropbox --print data_app_native_crash | tail -180");
        if (nativeCrash != null && !nativeCrash.trim().isEmpty()) {
            sb.append(nativeCrash.trim());
            sb.append("\n\n[判定] ").append(nativeCrash.contains("top.bogey")
                    ? "崩溃进程包含本应用包名 → 本应用的 native 崩溃，需修代码"
                    : "崩溃进程不含本应用包名 → 是其他应用崩了（注意甄别）");
        } else {
            sb.append("（无）");
        }
        sb.append("\n\n== Java 崩溃（最后 1 条） ==\n");
        String javaCrash = run("dumpsys dropbox --print data_app_crash | tail -60");
        sb.append(javaCrash == null || javaCrash.trim().isEmpty() ? "（无）" : javaCrash.trim());
        return sb.toString();
    }

    /** 快照简述：供日志展示（含尺寸与待拉回应用，确认快照是否正确）。 */
    private static String snapshotBrief(List<Snapshot> snaps) {
        StringBuilder sb = new StringBuilder();
        for (Snapshot s : snaps) {
            if (sb.length() > 0) sb.append("、");
            sb.append(s.w).append("x").append(s.h).append("/").append(s.dpi);
            if (s.pkg != null && !s.pkg.isEmpty()) sb.append("+").append(s.pkg);
            else sb.append("(无应用)");
        }
        return sb.toString();
    }

    /** 管理页「运行日志」读取：文件日志尾部（跨进程重启存活）+ 当前进程内存日志。 */
    public static String recentLogs() {
        StringBuilder sb = new StringBuilder();
        try {
            java.io.File file = new java.io.File("/sdcard/Download/DSH-Go/vd-manager.log");
            if (file.exists() && file.length() > 0) {
                // 只读尾部 96KB，避免大文件拖慢对话框
                byte[] buf = new byte[(int) Math.min(file.length(), 96 * 1024)];
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r");
                raf.seek(file.length() - buf.length);
                raf.readFully(buf);
                raf.close();
                String content = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
                int nl = content.indexOf('\n');
                if (nl >= 0) content = content.substring(nl + 1); // 去掉被截断的首行
                sb.append(content.trim());
            }
        } catch (Throwable ignored) {
        }
        synchronized (RECENT_LOGS) {
            if (!RECENT_LOGS.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append("—— 以下为当前进程 ——\n");
                sb.append(String.join("\n", RECENT_LOGS));
            }
        }
        return sb.toString().trim();
    }

    public static void clearRecentLogs() {
        synchronized (RECENT_LOGS) {
            RECENT_LOGS.clear();
        }
        try {
            new java.io.File("/sdcard/Download/DSH-Go/vd-manager.log").delete();
        } catch (Throwable ignored) {
        }
    }

    /** 限流写日志：高频路径（触摸）每秒最多一条，避免每帧一次文件 IO。 */
    private static void log(String line) {
        long now = System.currentTimeMillis();
        if (now - lastLogMs < 1000L) {
            droppedLogs++;
            return;
        }
        lastLogMs = now;
        if (droppedLogs > 0) {
            line = line + "（前 1s 省略 " + droppedLogs + " 条）";
            droppedLogs = 0;
        }
        try {
            java.io.File dir = new java.io.File("/sdcard/Download/DSH-Go");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "vd-manager.log");
            if (file.exists() && file.length() > 512 * 1024) {
                java.io.File backup = new java.io.File(dir, "vd-manager.log.1");
                backup.delete();
                file.renameTo(backup);
            }
            try (java.io.FileWriter writer = new java.io.FileWriter(file, true)) {
                writer.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date())
                        + " " + line + "\n");
            }
        } catch (Throwable ignored) {
        }
    }

    public static List<Session> listSessions() {
        synchronized (SESSIONS) {
            return new ArrayList<>(SESSIONS.values());
        }
    }

    // ==================== 副屏守护模式：配置快照 + 进程被杀自动恢复 ====================
    // ROM 会周期性清理后台/无障碍进程（此前多份录屏已确认），进程一死 SESSIONS 内存表清空、
    // 副屏「凭空消失」。守护模式在建屏/启动应用时把配置持久化到 MMKV，服务重连后据此自动重建。

    /** 单条副屏快照。 */
    public static final class Snapshot {
        public int w, h;
        public final int dpi;
        public String pkg;
        /** 回驻守护开关：随快照持久化，副屏守护重建新会话后自动带上，不再丢失。 */
        public boolean guard = false;

        Snapshot(int w, int h, int dpi, String pkg) {
            this.w = w;
            this.h = h;
            this.dpi = dpi;
            this.pkg = pkg == null ? "" : pkg;
        }
    }

    private static final Object SNAPSHOT_LOCK = new Object();
    /** 最近一次自动恢复时间：30 秒内不重复触发，防服务抖动时连环建屏。 */
    private static volatile long lastRecoverMs = 0L;
    /** 各 displayId 连续判死计数：巡逻场景连续两轮判死才恢复，防 dumpsys 偶发误判循环重建。 */
    private static final Map<Integer, Integer> deadStreak = new LinkedHashMap<>();

    private static List<Snapshot> loadSnapshots() {
        List<Snapshot> list = new ArrayList<>();
        String json = SettingSaver.VD_SNAPSHOT.get();
        if (json == null || json.isEmpty()) return list;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                Snapshot snap = new Snapshot(o.getInt("w"), o.getInt("h"), o.getInt("dpi"), o.optString("pkg", ""));
                snap.guard = o.optBoolean("guard", false);
                list.add(snap);
            }
        } catch (Throwable throwable) {
            AppLog.e(throwable);
        }
        return list;
    }

    private static void saveSnapshots(List<Snapshot> list) {
        synchronized (SNAPSHOT_LOCK) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (Snapshot s : list) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("w", s.w);
                    o.put("h", s.h);
                    o.put("dpi", s.dpi);
                    if (s.pkg != null && !s.pkg.isEmpty()) o.put("pkg", s.pkg);
                    if (s.guard) o.put("guard", true);
                    arr.put(o);
                }
                SettingSaver.VD_SNAPSHOT.set(arr.length() == 0 ? "" : arr.toString());
            } catch (Throwable throwable) {
                AppLog.e(throwable);
            }
        }
    }

    /** 建屏成功：把这块屏的配置追加进守护快照。 */
    private static void snapshotAdd(int w, int h, int dpi) {
        synchronized (SNAPSHOT_LOCK) {
            List<Snapshot> list = loadSnapshots();
            for (Snapshot s : list) {
                if (s.w == w && s.h == h && s.dpi == dpi) return; // 同配置屏已在快照里
            }
            list.add(new Snapshot(w, h, dpi, ""));
            saveSnapshots(list);
        }
    }

    /** 手动关闭副屏：从快照移除同配置条目（守护模式不再恢复它）。 */
    private static void snapshotRemove(int w, int h, int dpi) {
        synchronized (SNAPSHOT_LOCK) {
            List<Snapshot> list = loadSnapshots();
            boolean changed = false;
            for (Snapshot s : list) {
                if (s.w == w && s.h == h && s.dpi == dpi) {
                    list.remove(s);
                    changed = true;
                    break;
                }
            }
            if (changed) saveSnapshots(list);
        }
    }

    /** 回驻守护开关变化：同步写进快照，守护重建/进程重启后自动带上。 */
    public static void snapshotSetGuard(int w, int h, int dpi, boolean guard) {
        synchronized (SNAPSHOT_LOCK) {
            List<Snapshot> list = loadSnapshots();
            boolean changed = false;
            for (Snapshot s : list) {
                if (s.w == w && s.h == h && s.dpi == dpi && s.guard != guard) {
                    s.guard = guard;
                    changed = true;
                }
            }
            if (changed) saveSnapshots(list);
        }
    }

    /** 启动应用成功：把包名写进快照，恢复时据此拉回应用。 */
    private static void snapshotSetPkg(int w, int h, int dpi, String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        synchronized (SNAPSHOT_LOCK) {
            List<Snapshot> list = loadSnapshots();
            boolean changed = false;
            for (Snapshot s : list) {
                if (s.w == w && s.h == h && s.dpi == dpi && !pkg.equals(s.pkg)) {
                    s.pkg = pkg;
                    changed = true;
                }
            }
            if (changed) saveSnapshots(list);
        }
    }

    /** 热调分辨率成功：同步快照里的尺寸。 */
    private static void snapshotUpdateSize(int oldW, int oldH, int dpi, int newW, int newH) {
        synchronized (SNAPSHOT_LOCK) {
            List<Snapshot> list = loadSnapshots();
            for (Snapshot s : list) {
                if (s.w == oldW && s.h == oldH && s.dpi == dpi) {
                    s.w = newW;
                    s.h = newH;
                    saveSnapshots(list);
                    return;
                }
            }
        }
    }

    /** 是否存在守护快照（供保活服务判断是否需要留守巡逻）。 */
    public static boolean hasSnapshot() {
        return !loadSnapshots().isEmpty();
    }

    /**
     * 守护恢复入口：在无障碍服务每次连上时调用（进程被杀后 sticky 服务重启必经之路）。
     * 判定为「意外丢失」才恢复：会话表为空（或全部已停止）且快照非空。
     * 用户手动关闭副屏时快照条目同步删除，此时快照为空不会误恢复。
     */
    public static void recoverIfNeeded(String reason) {
        List<Session> sessions = listSessions();
        List<Snapshot> snaps = loadSnapshots();
        if (sessions.isEmpty() && snaps.isEmpty()) return; // 没屏也没快照：静默返回（巡逻每30秒一次，不打日志）
        if (System.currentTimeMillis() - lastRecoverMs < 30_000L) {
            logImportant("守护检查[" + reason + "]：防抖跳过（30 秒内已触发过）");
            return; // 防抖
        }
        lastRecoverMs = System.currentTimeMillis();
        logImportant("守护启动[" + reason + "]：会话 " + sessions.size() + " 块，快照 " + snapshotBrief(snaps));

        final List<Session> current = new ArrayList<>(sessions);
        final List<Snapshot> snapshotList = new ArrayList<>(snaps);
        final String trigger = reason;
        new Thread(() -> {
            try {
                // Shizuku 可能未就绪/重启中：先等它连上（重试 5 次，间隔 5 秒）。
                // 存活性判定与清理全部放在就绪之后——未就绪时绝不碰会话表，防止误清活屏
                boolean shizukuOk = false;
                for (int i = 0; i < 5 && !shizukuOk; i++) {
                    logImportant("守护等待 Shizuku 连接（第 " + (i + 1) + "/5 次）");
                    shizukuOk = ensureShizuku(null);
                    if (!shizukuOk && i < 4) {
                        try {
                            Thread.sleep(5000L);
                        } catch (InterruptedException ignored) {
                            break;
                        }
                    }
                }
                logImportant("守护 Shizuku 连接" + (shizukuOk ? "就绪" : "失败"));
                if (!shizukuOk) {
                    logImportant("副屏守护恢复中止：" + trigger + "，Shizuku 未授权（已重试 5 次）");
                    toastMain("副屏守护恢复失败：Shizuku 未连接");
                    return;
                }
                // Shizuku 等待最长 25 秒，期间可能有新会话建出/旧会话被手动关闭：
                // 判定前重读会话表，绝不用触发时的过期快照（否则会把用户新建的屏
                // 当成“快照缺配置”再建一块重复屏）
                current.clear();
                current.addAll(listSessions());

                // Shizuku 就绪后逐屏判定：session 活着还不够，display 必须真在系统里。
                // 巡逻场景要求连续两轮判死才清理（防 dumpsys 偶发误判引发循环重建）；
                // 进程重启场景会话表本来就是空的，不受此限制，恢复即时
                List<Session> dead = new ArrayList<>();
                boolean anyAlive = false;
                for (Session s : current) {
                    boolean alive = s.mirror != null && s.mirror.isRunning() && displayExists(s.displayId);
                    logImportant("守护判定 #" + s.displayId + "：mirror" + (s.mirror != null && s.mirror.isRunning() ? "活" : "死")
                            + "，display" + (alive ? "在" : "不在"));
                    if (alive) {
                        deadStreak.remove(s.displayId);
                        anyAlive = true;
                    } else {
                        int streak = deadStreak.merge(s.displayId, 1, Integer::sum);
                        if (streak >= 2) {
                            deadStreak.remove(s.displayId);
                            dead.add(s);
                        } else {
                            anyAlive = true; // 存疑：本轮先按活着处理，下轮巡逻再确认
                        }
                    }
                }
                for (Session s : dead) closeDisplay(s.displayId); // 清死会话，不动快照

                // 需要重建的快照 = 没被存活屏覆盖的配置（部分存活时只补缺，不重复建屏）
                List<Snapshot> toRecover = new ArrayList<>();
                for (Snapshot snap : snapshotList) {
                    boolean covered = false;
                    for (Session s : current) {
                        if (dead.contains(s)) continue;
                        if (s.width == snap.w && s.height == snap.h && s.dpi == snap.dpi) {
                            covered = true;
                            break;
                        }
                    }
                    if (!covered) toRecover.add(snap);
                }
                if (toRecover.isEmpty()) return; // 所有屏都活着，无需恢复

                // 清理旧进程留下的孤儿虚拟屏（同配置的 shell 虚拟屏），避免任务留在旧屏上拉不回来
                removeOrphanDisplays(toRecover);
                List<Integer> recovered = new ArrayList<>();
                for (Snapshot snap : toRecover) {
                    try {
                        int id = createDisplay(snap.w + "x" + snap.h + "/" + snap.dpi);
                        recovered.add(id);
                        if (snap.pkg != null && !snap.pkg.isEmpty()) {
                            // 守护场景下应用多半已被系统杀掉或任务漂在旧孤儿屏上：
                            // 先 force-stop 拿干净状态，再冷启动到新屏，保证一定落在新屏
                            try {
                                run("am force-stop " + snap.pkg);
                            } catch (Throwable ignored) {
                            }
                            // 等副屏桌面就绪再拉应用，太早会被系统丢回主屏
                            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                                String err = launchAppReliable(id, snap.pkg);
                                logImportant("副屏守护：应用拉回 #" + id + " " + snap.pkg + (err == null ? " 成功" : " 失败：" + err));
                            }, 1200L);
                        }
                        logImportant("副屏守护：" + trigger + "，已按快照重建 #" + id + "（" + snap.w + "x" + snap.h + "）");
                    } catch (Throwable throwable) {
                        logImportant("副屏守护：重建失败 " + snap.w + "x" + snap.h + "：" + throwable.getMessage());
                    }
                }
                if (!recovered.isEmpty()) {
                    notifySessionsChanged();
                    toastMain("副屏守护：已自动恢复 " + recovered.size() + " 块副屏");
                } else {
                    toastMain("副屏守护恢复失败：建屏未成功，请手动重建");
                }
            } catch (Throwable throwable) {
                AppLog.e(throwable);
            }
        }, "vd-recover").start();
    }

    /**
     * 检查系统里该 displayId 是否还存在（dumpsys 精确匹配，避免 427 误匹配 4270）。
     * 命令执行失败（Shizuku 未就绪等）时保守判活——绝不能因查询失败把活屏误清。
     */
    private static boolean displayExists(int displayId) {
        try {
            String dump = run("dumpsys window displays | grep -E \"mDisplayId=" + displayId + "([^0-9]|$)\"");
            if (dump == null) return true; // 执行失败：保守判活
            return !dump.trim().isEmpty();
        } catch (Throwable ignored) {
            return true; // 查询异常：保守判活
        }
    }

    /** 主线程 Toast（服务上下文恢复结果反馈）。 */
    private static void toastMain(String msg) {
        MAIN.post(() -> {
            try {
                android.widget.Toast.makeText(MainApplication.getInstance(), msg, android.widget.Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        });
    }

    /**
     * 移除旧进程死亡后遗留的孤儿虚拟屏：dumpsys 找出尺寸与快照一致的非主屏 display，
     * shell 命令 display remove 逐个清理（命令不存在/失败一律忽略，不影响后续建屏）。
     */
    private static void removeOrphanDisplays(List<Snapshot> snaps) {
        try {
            String dump = run("dumpsys window displays | grep -E \"Display: mDisplayId=|mDisplayId=\"");
            if (dump == null || dump.isEmpty()) return;
            for (String line : dump.split("\n")) {
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("mDisplayId=(\\d+)").matcher(line);
                if (!m.find()) continue;
                int id = Integer.parseInt(m.group(1));
                if (id <= 0) continue; // 主屏不动
                java.util.regex.Matcher s = java.util.regex.Pattern
                        .compile("(\\d+)x(\\d+)").matcher(line);
                if (!s.find()) continue;
                int w = Integer.parseInt(s.group(1));
                int h = Integer.parseInt(s.group(2));
                for (Snapshot snap : snaps) {
                    if (snap.w == w && snap.h == h) {
                        try {
                            run("display remove " + id);
                            logImportant("副屏守护：清理孤儿屏 #" + id);
                        } catch (Throwable ignored) {
                        }
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 该副屏是否是当前任务目标屏 */
    /** 各副屏累计帧数快照：卡片/通知/息屏挂机验证都用它。 */
    public static java.util.Map<Integer, Long> frameCounts() {
        java.util.Map<Integer, Long> map = new java.util.LinkedHashMap<>();
        synchronized (SESSIONS) {
            for (Session s : SESSIONS.values()) {
                map.put(s.displayId, s.mirror == null ? 0L : s.mirror.getFrameCount());
            }
        }
        return map;
    }

    public static boolean isTaskTarget(int displayId) {
        return displayId > 0 && top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get() == displayId;
    }

    /** 取某块副屏镜像的最近一帧（虚拟屏截图路由用） */
    public static android.graphics.Bitmap getLatestFrame(int displayId) {
        Session session;
        synchronized (SESSIONS) {
            session = SESSIONS.get(displayId);
        }
        if (session == null || session.mirror == null) return null;
        return session.mirror.getLastFrame();
    }

    public static Session getSession(int displayId) {
        synchronized (SESSIONS) {
            return SESSIONS.get(displayId);
        }
    }

    /** 建屏是否进行中：残留屏自动清理据此避让，防止清到刚建好的屏。 */
    private static volatile boolean creatingDisplay = false;

    /** 建一块真实虚拟屏，返回 displayId。耗时较长，需在后台线程调用。 */
    public static int createDisplay(String preset) throws Exception {
        return createDisplay(preset, 0f, 0f);
    }

    /**
     * 带任务级参数建屏：refreshHz 为建屏请求刷新率（0=跟随主屏最高），
     * frameRate 为 Surface 合成帧率提示（0=默认 120）。耗时较长，需在后台线程调用。
     */
    public static int createDisplay(String preset, float refreshHz, float frameRate) throws Exception {
        if (listSessions().size() >= 3) throw new Exception("最多同时开 3 块副屏");
        creatingDisplay = true;
        try {
            return createDisplayInner(preset, refreshHz, frameRate);
        } finally {
            creatingDisplay = false;
        }
    }

    private static int createDisplayInner(String preset) throws Exception {
        return createDisplayInner(preset, 0f, 0f);
    }

    private static int createDisplayInner(String preset, float refreshHz, float frameRate) throws Exception {
        if (listSessions().size() >= 3) throw new Exception("最多同时开 3 块副屏");
        int[] size = parsePreset(preset);
        MirrorDisplaySession mirror = new MirrorDisplaySession();
        if (refreshHz > 0) mirror.setRequestedRefreshHz(refreshHz);
        if (frameRate > 0) mirror.setRequestedFrameRate(frameRate);
        mirror.start(size[0], size[1], size[2], null);
        int displayId = mirror.getDisplayId();
        if (displayId <= 0) {
            mirror.stop();
            String reason = "";
            ISuperUser superUser = SuperUser.getInstance();
            if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
                reason = shizuku.getLastVirtualDisplayError();
            }
            throw new Exception("建屏失败 displayId=" + displayId + (reason == null || reason.isEmpty() ? "" : "：" + reason));
        }
        Session session = new Session(displayId, mirror);
        synchronized (SESSIONS) {
            SESSIONS.put(displayId, session);
        }
        snapshotAdd(size[0], size[1], size[2]);
        // 同配置快照若记住了回驻守护开关，新会话自动带上（副屏守护重建场景不打断用户配置）
        for (Snapshot snap : loadSnapshots()) {
            if (snap.w == size[0] && snap.h == size[1] && snap.dpi == size[2] && snap.guard) {
                session.residentGuard = true;
                ensureResidentGuard();
                logImportant("回驻守护：副屏 #" + displayId + " 按快照自动恢复开关（开启）");
                break;
            }
        }
        logImportant("建屏成功 #" + displayId + "（" + size[0] + "x" + size[1] + "/" + size[2] + "）");
        notifySessionsChanged();
        scheduleAutoClose(displayId);
        return displayId;
    }

    /** 最近一次重启副屏的决策说明（供管理页 Toast 展示）。 */
    public static volatile String lastRestartDecision = "";

    /** 重启前先杀目标应用再重建的判定（借鉴 Mika ColdStart）。 */
    public enum ColdStart {
        /** 应用正在主屏被用户使用：热启动，绝不杀进程 */
        IN_USE,
        /** 应用在别的副屏上有任务：热启动，不杀进程 */
        WARM,
        /** 应用只在本副屏：冷启动，force-stop 拿干净状态 */
        RESTART
    }

    /**
     * 按 dumpsys 的各屏前台焦点判断目标应用当前落在哪：
     * 主屏（displayId 0）前台 == 目标包 → IN_USE；其他副屏前台 == 目标包 → WARM；否则 RESTART。
     */
    private static ColdStart decideColdStart(int displayId, String pkg) {
        if (pkg == null || pkg.isEmpty()) return ColdStart.RESTART;
        try {
            String dump = run("dumpsys window displays | grep -E \"Display: mDisplayId=|mCurrentFocus=\"");
            if (dump == null) return ColdStart.RESTART;
            int current = -1;
            boolean visibleOnMain = false;
            java.util.Set<Integer> onOtherDisplays = new java.util.HashSet<>();
            for (String line : dump.split("\n")) {
                String text = line.trim();
                if (text.startsWith("Display: mDisplayId=")) {
                    try {
                        String rest = text.substring("Display: mDisplayId=".length());
                        int end = rest.indexOf(' ');
                        current = Integer.parseInt(end > 0 ? rest.substring(0, end) : rest);
                    } catch (NumberFormatException ignored) {
                        current = -1;
                    }
                } else if (text.startsWith("mCurrentFocus=") && text.contains("/")) {
                    int slash = text.indexOf('/');
                    int space = text.lastIndexOf(' ', slash);
                    String focus = text.substring(space + 1, slash);
                    if (focus.equals(pkg)) {
                        if (current <= 0) visibleOnMain = true;
                        else if (current != displayId) onOtherDisplays.add(current);
                    }
                }
            }
            if (visibleOnMain) return ColdStart.IN_USE;
            if (!onOtherDisplays.isEmpty()) return ColdStart.WARM;
            return ColdStart.RESTART;
        } catch (Throwable throwable) {
            log("判断应用状态失败，按冷启动处理：" + throwable);
            return ColdStart.RESTART;
        }
    }

    /** "1080x1920/320" → {1080, 1920, 320} */
    private static int[] parsePreset(String preset) throws Exception {
        try {
            String[] parts = preset.split("/");
            String[] wh = parts[0].split("x");
            return new int[]{Integer.parseInt(wh[0]), Integer.parseInt(wh[1]), Integer.parseInt(parts[1])};
        } catch (Throwable throwable) {
            throw new Exception("分辨率配置不合法：" + preset);
        }
    }

    /** 重启某块副屏：按原尺寸重建并拉回原应用，返回新 displayId；任务目标屏跟随迁移。
     *  抄 Mika 三态决策（ColdStart）：
     *  IN_USE——应用此刻正显示在主屏上（用户亲手在用）：只重建副屏、热启动拉回，绝不杀进程；
     *  WARM——应用在别的副屏上还有任务运行：不杀进程，热启动；
     *  RESTART——应用只在本副屏上：force-stop 拿干净状态再冷启动。
     *  dumpsys 判断失败时保守按 RESTART（保持原行为）。 */
    public static int restartDisplay(int displayId) throws Exception {
        Session old;
        synchronized (SESSIONS) {
            old = SESSIONS.get(displayId);
        }
        if (old == null) throw new Exception("副屏 #" + displayId + " 不存在");
        String pkg = old.packageName;
        int w = old.width;
        int h = old.height;
        int dpi = old.dpi;
        ColdStart decision = decideColdStart(displayId, pkg);
        if (decision == ColdStart.RESTART && pkg != null && !pkg.isEmpty()) {
            try {
                run("am force-stop " + pkg);
            } catch (Throwable throwable) {
                AppLog.e(throwable);
            }
        }
        logImportant("重启副屏 #" + displayId + " 决策：" + decision.name()
                + (decision == ColdStart.RESTART ? "（冷启动）" : "（热启动，不杀进程）"));
        lastRestartDecision = switch (decision) {
            case IN_USE -> "应用正被主屏使用，热启动未杀进程";
            case WARM -> "应用在其他副屏运行中，热启动未杀进程";
            case RESTART -> "冷启动（已先关闭原应用）";
        };
        closeDisplay(displayId);
        int newId = createDisplay(w + "x" + h + "/" + dpi);
        if (pkg != null && !pkg.isEmpty()) {
            try {
                launchApp(MainApplication.getInstance(), newId, pkg);
            } catch (Throwable throwable) {
                AppLog.e(throwable);
            }
        }
        // 目标屏指向旧屏时迁移到新屏，避免任务识别悄悄回落主屏
        if (top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get() == displayId) {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.set(newId);
        }
        return newId;
    }

    /**
     * 关闭副屏（内部路径）：不动守护快照。意外掉线、重启重建、恢复流程清理都走这里，
     * 保证任何意外死亡都不会误清快照——之后服务重连时守护模式仍能按快照恢复。
     */
    public static void closeDisplay(int displayId) {
        Session session;
        synchronized (SESSIONS) {
            session = SESSIONS.remove(displayId);
        }
        if (session == null) return;
        logImportant("关屏 #" + displayId + "（" + session.width + "x" + session.height + "）");
        cancelAutoClose(displayId);
        try {
            session.mirror.setFrameListener(null);
            session.mirror.stop();
        } catch (Throwable throwable) {
            AppLog.e(throwable);
        }
        notifySessionsChanged();
    }

    /**
     * 手动关闭副屏：先从守护快照移除该屏配置再关闭——用户主动关闭的屏不会被守护模式恢复。
     * 预览页/管理页关闭按钮、蓝图关闭动作、停留时长到期都走这里。
     */
    public static void closeDisplayManual(int displayId) {
        Session session = getSession(displayId);
        // 开关打开时先停该屏上的应用再销毁 display：销毁时任务会被系统迁回主屏，
        // force-stop 掉则干净退出（绝杀自己/输入法等由 isSafePackage 与白名单兜底）
        if (session != null && top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_CLOSE_STOP_APPS.get()) {
            stopAppsOnDisplay(displayId, session.packageName);
        }
        if (session != null) snapshotRemove(session.width, session.height, session.dpi);
        closeDisplay(displayId);
    }

    /**
     * 停掉指定副屏上的应用（「关闭副屏时关闭应用」开关）。
     * 解析 dumpsys window displays，取该屏的焦点窗口与焦点应用（mCurrentFocus/mFocusedApp），
     * 加上会话记录的启动包名，逐一 force-stop。只处理本屏，不碰其他副屏与主屏。
     */
    private static void stopAppsOnDisplay(int displayId, String primaryPkg) {
        try {
            java.util.Set<String> packages = new java.util.HashSet<>();
            // 会话启动时记录的包名最可靠，直接计入
            if (isSafePackage(primaryPkg)
                    && !top.bogey.touch_tool.MainApplication.getInstance().getPackageName().equals(primaryPkg)) {
                packages.add(primaryPkg);
            }
            String dump = run("dumpsys window displays | grep -E \"Display: mDisplayId=|mCurrentFocus=|mFocusedApp=\"");
            if (dump != null) {
                int current = -1;
                for (String line : dump.split("\n")) {
                    String text = line.trim();
                    if (text.startsWith("Display: mDisplayId=")) {
                        try {
                            String rest = text.substring("Display: mDisplayId=".length());
                            int end = rest.indexOf(' ');
                            current = Integer.parseInt(end > 0 ? rest.substring(0, end) : rest);
                        } catch (NumberFormatException ignored) {
                            current = -1;
                        }
                    } else if (current == displayId) {
                        // mCurrentFocus=Window{... u0 com.pkg/...} / mFocusedApp=ActivityRecord{... u0 com.pkg/...}
                        for (String key : new String[]{"mCurrentFocus=", "mFocusedApp="}) {
                            int keyIdx = text.indexOf(key);
                            if (keyIdx < 0) continue;
                            int slash = text.indexOf('/', keyIdx);
                            if (slash < 0) continue;
                            int space = text.lastIndexOf(' ', slash);
                            if (space <= keyIdx) continue;
                            String pkg = text.substring(space + 1, slash);
                            // M3：绝不 force-stop 自己——自家进程承载无障碍/悬浮窗/全部会话
                            if (isSafePackage(pkg) && !top.bogey.touch_tool.MainApplication.getInstance().getPackageName().equals(pkg)) {
                                packages.add(pkg);
                            }
                        }
                    }
                }
            }
            for (String pkg : packages) {
                run("am force-stop " + pkg);
                logImportant("关闭副屏 #" + displayId + " 前停止应用：" + pkg);
            }
        } catch (Throwable throwable) {
            log("关闭副屏停应用失败（继续关屏）：" + throwable);
        }
    }

    public static void closeAll() {
        for (Session session : listSessions()) {
            closeDisplay(session.displayId);
        }
    }

    /** 手动关闭全部副屏（管理页按钮/通知收屏）：快照一并清空。 */
    public static void closeAllManual() {
        for (Session session : listSessions()) {
            closeDisplayManual(session.displayId);
        }
    }

    /**
     * 主屏前台应用包名（运行屏幕"结束切回主屏应用"用）。
     * 解析 dumpsys 的 mCurrentFocus，只取主屏（非虚拟屏会话）的焦点应用；
     * 桌面/输入法/系统弹窗返回 null（结束时不拉应用，保持现状）。
     */
    public static String mainFrontPackage() {
        // 多级兜底：mCurrentFocus（全局/分屏）→ ResumedActivity（活动栈，自由窗口/过渡期更稳）
        String focus = focusFromDump("dumpsys window displays | grep mCurrentFocus");
        if (focus == null) focus = focusFromDump("dumpsys window | grep mCurrentFocus=");
        if (focus == null) focus = resumedFromDump();
        return focus;
    }

    /** 从 mCurrentFocus 输出解析主屏前台包名，跳过系统界面/副屏焦点行。 */
    private static String focusFromDump(String cmd) {
        try {
            String dump = run(cmd);
            if (dump == null || dump.trim().isEmpty()) return null;
            for (String line : dump.split("\n")) {
                String text = line.trim();
                if (!text.contains("mCurrentFocus=")) continue;
                String value = text.substring(text.indexOf('=') + 1).trim();
                if (value.isEmpty() || "null".equals(value)) continue;
                int slash = value.indexOf('/');
                if (slash < 0) continue;
                int space = value.lastIndexOf(' ', slash);
                String focus = value.substring(space + 1, slash);
                if (focus.isEmpty() || !focus.contains(".") || focus.startsWith("com.android.systemui")) continue;
                if (isSessionFocused(focus)) continue;
                return focus;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 从 ResumedActivity 输出解析前台包名（mCurrentFocus 失效时的兜底）。 */
    private static String resumedFromDump() {
        try {
            String dump = run("dumpsys activity activities | grep -iE \"ResumedActivity\" | grep -v null");
            if (dump == null || dump.trim().isEmpty()) return null;
            for (String line : dump.split("\n")) {
                // 形如 ActivityRecord{abc u0 com.pkg/.Act t12} 或 ...Intent { cmp=com.pkg/.Act }
                int u0 = line.indexOf("u0 ");
                String token = null;
                if (u0 >= 0) {
                    int start = u0 + 3;
                    int end = line.indexOf(' ', start);
                    token = end < 0 ? line.substring(start).trim() : line.substring(start, end);
                }
                if (token == null || token.isEmpty() || !token.contains("/")) continue;
                String focus = token.substring(0, token.indexOf('/'));
                // 剔除残留大括号等
                focus = focus.replaceAll("[^\\w.]", "");
                if (focus.isEmpty() || !focus.contains(".") || focus.startsWith("com.android.systemui")) continue;
                if (isSessionFocused(focus)) continue;
                return focus;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 把应用的存活 task 原样搬回主屏（am move-task，界面/进度全保留）。
     * 只做 move-task 不做 am start——供"注销副屏前"调用（注销会杀掉副屏上的所有 task，
     * 必须先搬走）。返回 null 成功；其他为错误说明（含 no-task）。
     */
    public static String moveTaskToMain(String packageName) {
        if (packageName == null || packageName.isEmpty()) return "无包名";
        try {
            String dump = run("dumpsys activity activities");
            if (dump != null && !dump.isEmpty()) {
                java.util.regex.Pattern pattern =
                        java.util.regex.Pattern.compile("(?:TaskRecord|Task)\\{[^}]*#(\\d+)[^}]*\\}");
                for (String line : dump.split("\n")) {
                    if (!line.contains(packageName)) continue;
                    java.util.regex.Matcher matcher = pattern.matcher(line);
                    if (!matcher.find()) continue;
                    String taskId = matcher.group(1);
                    String result = run("am move-task " + taskId + " 0");
                    if (result == null || !result.contains("Unknown command")) {
                        logImportant("切回主屏：task #" + taskId + " (" + packageName + ") → 主屏"
                                + (result == null || result.isEmpty() ? "" : " 输出：" + result.trim()));
                        return null;
                    }
                    break; // move-task 不可用（ROM 精简）
                }
                return "无存活 task（应用未运行）";
            }
            return "dumpsys 无输出";
        } catch (Throwable throwable) {
            return String.valueOf(throwable);
        }
    }

    /**
     * 结束副屏后切回主屏原应用。
     * 关键：若该应用有存活 task 绑在副屏（任务运行屏幕拉起过它），am start 只会把旧 task
     * 提前到副屏，副屏注销后应用跟着消失——必须先用 am move-task 把 task 搬回主屏
     * （界面/进度全保留），搬不动再回退 am start --display 0。
     * 返回 null 表示成功，否则为错误说明。
     */
    public static String backToMainApp(String packageName) {
        if (packageName == null || packageName.isEmpty()) return "未记录到主屏前台应用";
        // 1) 存活 task 搬回主屏
        String moveErr = moveTaskToMain(packageName);
        if (moveErr == null) return null;
        // 2) 降级：am start --display 0（新建 task 启动，已有 task 可能仍绑副屏）
        String component = resolveComponent(packageName);
        if (!isSafeComponent(component)) return "无法解析启动入口：" + packageName + "（" + moveErr + "）";
        String output = run("am start --display 0 -n " + component);
        if (output != null && output.contains("Error")) return "am start 失败：" + output.trim();
        return null;
    }

    // ===== 微信读屏兼容：系统读屏服务（TalkBack）陪跑 =====
    // 微信 8.0.81 的服务端无障碍打击只清空第三方无障碍的节点，系统级读屏（TalkBack）
    // 通常在白名单内。用 Shizuku（shell）把系统读屏与自家无障碍服务同时挂到
    // enabled_accessibility_services，即可绕开"空白节点"策略。
    // 候选系统读屏组件：依次探测，找到第一个已安装的为准。
    private static final String[][] TALKBACK_CANDIDATES = {
            {"com.google.android.marvin.talkback", "com.google.android.marvin.talkback.TalkBackService"},
            {"com.xiaomi.accessibility.talkback", "com.xiaomi.accessibility.talkback.TalkBackService"},
            {"com.samsung.accessibility", "com.samsung.accessibility.SamsungAccessibility"},
            {"com.huawei.accessibility", "com.huawei.accessibility.HWSecurityAccessibilityService"},
    };

    /** 探测本机已安装的系统读屏服务组件；返回 null 表示没有。 */
    public static String detectSystemReader() {
        for (String[] c : TALKBACK_CANDIDATES) {
            String out = run("pm path " + c[0]);
            if (out != null && out.contains("package:")) return c[0] + "/" + c[1];
        }
        return null;
    }

    /** 当前 enabled_accessibility_services 原始值。 */
    public static String currentAccessibilityServices() {
        String cur = run("settings get secure enabled_accessibility_services");
        return cur == null || "null".equals(cur.trim()) ? "" : cur.trim();
    }

    /**
     * 开启微信读屏兼容：备份当前无障碍列表 → 追加系统读屏组件 → accessibility_enabled=1。
     * settings 写入后系统自动重绑无障碍服务（自家服务会重连一次，无需手动重启）。
     * 返回 null 成功；"already" 表示已在列表中；其他为错误说明。
     */
    public static String enableTalkBackCompanion() {
        String comp = detectSystemReader();
        if (comp == null) return "未找到系统读屏服务（TalkBack），请先在系统设置确认装有系统读屏";
        String cur = currentAccessibilityServices();
        if (cur.contains(comp)) return "already";
        SettingSaver.VD_TALKBACK_BACKUP.set(cur);
        String merged = cur.isEmpty() ? comp : cur + ":" + comp;
        String r1 = run("settings put secure enabled_accessibility_services " + merged);
        if (r1 != null && r1.contains("Exception")) return "写入失败：" + r1.trim();
        run("settings put secure accessibility_enabled 1");
        logImportant("微信读屏兼容：已追加 " + comp + "（原列表已备份）");
        return null;
    }

    /** 关闭微信读屏兼容：恢复开启前备份的无障碍服务列表。 */
    public static String disableTalkBackCompanion() {
        String backup = SettingSaver.VD_TALKBACK_BACKUP.get();
        String comp = detectSystemReader();
        String cur = currentAccessibilityServices();
        String target;
        if (backup != null && !backup.isEmpty()) {
            target = backup;
        } else if (comp != null && cur.contains(comp)) {
            // 无备份（兼容旧版）：从当前列表里剔除读屏组件
            StringBuilder sb = new StringBuilder();
            for (String item : cur.split(":")) {
                if (item.trim().isEmpty() || item.equals(comp)) continue;
                if (sb.length() > 0) sb.append(':');
                sb.append(item.trim());
            }
            target = sb.toString();
        } else {
            return null; // 本来就没有，视为成功
        }
        String cmd = target.isEmpty()
                ? "settings put secure enabled_accessibility_services \"\""
                : "settings put secure enabled_accessibility_services " + target;
        run(cmd);
        logImportant("微信读屏兼容：已恢复原无障碍服务列表");
        return null;
    }

    /** 读屏组件是否已在无障碍服务列表里（菜单勾选态用）。 */
    public static boolean isTalkBackCompanionOn() {
        String comp = detectSystemReader();
        return comp != null && currentAccessibilityServices().contains(comp);
    }

    /**
     * 切回主屏诊断：逐级打印原始 dumpsys 输出 + 解析结果 + 启动入口，
     * 用于排查"结束副屏后未切回主屏应用"。只读，不实际拉起。
     */
    public static String buildBackToMainReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("【切回主屏诊断】\n\n");
        String raw1 = run("dumpsys window displays | grep mCurrentFocus");
        sb.append("1) mCurrentFocus（displays）:\n").append(raw1 == null || raw1.trim().isEmpty() ? "（无输出）" : raw1.trim()).append("\n\n");
        String raw2 = run("dumpsys window | grep mCurrentFocus=");
        sb.append("2) mCurrentFocus（window）:\n").append(raw2 == null || raw2.trim().isEmpty() ? "（无输出）" : raw2.trim()).append("\n\n");
        String raw3 = run("dumpsys activity activities | grep -iE \"ResumedActivity\" | grep -v null");
        sb.append("3) ResumedActivity:\n").append(raw3 == null || raw3.trim().isEmpty() ? "（无输出）" : raw3.trim()).append("\n\n");
        String pkg = mainFrontPackage();
        sb.append("4) 识别结果 mainFrontPackage(): ").append(pkg == null ? "null（未识别，结束时将跳过切回）" : pkg).append("\n");
        if (pkg != null) {
            String component = resolveComponent(pkg);
            sb.append("5) 启动入口 resolveComponent(): ").append(component == null ? "null（无法解析，结束时切回会失败）" : component).append("\n");
        }
        // 6) 存活 task：绑在副屏的 task 是"切回失效"的最常见原因（am start 只提前旧 task，留在副屏）
        try {
            String dump = run("dumpsys activity activities");
            java.util.regex.Pattern pattern =
                    java.util.regex.Pattern.compile("(?:TaskRecord|Task)\\{[^}]*#(\\d+)[^}]*\\}");
            boolean found = false;
            if (dump != null && pkg != null) {
                for (String line : dump.split("\n")) {
                    if (!line.contains(pkg)) continue;
                    java.util.regex.Matcher matcher = pattern.matcher(line);
                    if (matcher.find()) {
                        sb.append("6) 存活 task: #").append(matcher.group(1))
                                .append("（切回时将 move-task 到主屏 0）\n");
                        found = true;
                        break;
                    }
                }
            }
            if (!found) sb.append("6) 存活 task: 无（应用未运行，切回走 am start 新建启动）\n");
        } catch (Throwable ignored) {
        }
        // 7) 副屏会话 + 切回目标预览（任务结束 teardown 实际会用的目标）
        sb.append("\n7) 副屏会话：\n");
        boolean hasSession = false;
        for (Session s : listSessions()) {
            hasSession = true;
            sb.append("   - 副屏 #").append(s.displayId).append(" 应用：")
                    .append(s.packageName == null || s.packageName.isEmpty() ? "（未拉起应用）" : s.packageName).append("\n");
        }
        if (!hasSession) sb.append("   （当前无存活副屏）\n");
        String vpPkg = null;
        for (Session s : listSessions()) {
            if (s.packageName != null && !s.packageName.isEmpty()) {
                vpPkg = s.packageName;
                break;
            }
        }
        sb.append("8) 切回目标（任务结束时将搬回主屏）: ")
                .append(vpPkg != null ? vpPkg + "（来源：副屏应用，move-task 搬回）"
                        : pkg != null ? pkg + "（来源：主屏前台识别）"
                        : "无（跳过切回）").append("\n");
        sb.append("\n说明：识别应在「主屏前台是目标应用」时进行；若上方 1/2/3 均无输出或全为系统界面，\n说明该 ROM 的 dumpsys 输出格式不同，请把本页全部内容复制反馈。");
        return sb.toString();
    }

    /** 焦点包名是否属于某块存活副屏（用于排除副屏前台）。 */
    private static boolean isSessionFocused(String pkg) {
        synchronized (SESSIONS) {
            for (Session session : SESSIONS.values()) {
                if (pkg.equals(session.packageName)) return true;
            }
        }
        return false;
    }

    /** 把应用拉到指定副屏：优先用 ActivityOptions 在应用进程内启动，其次回退 am start。 */
    public static String launchApp(Context context, int displayId, String packageName) {
        if (displayId <= 0) return "副屏无效，不能启动应用";
        Session session = getSession(displayId);
        if (session == null) return "副屏不存在";
        String component = resolveComponent(packageName);
        if (!isSafeComponent(component)) return "包名或组件不合法：" + packageName;
        boolean launched = false;
        if (context != null) {
            try {
                android.content.Intent intent = context.getPackageManager().getLaunchIntentForPackage(packageName);
                if (intent != null) {
                    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    android.app.ActivityOptions options = android.app.ActivityOptions.makeBasic();
                    options.setLaunchDisplayId(displayId);
                    context.startActivity(intent, options.toBundle());
                    launched = true;
                }
            } catch (Throwable throwable) {
                log("ActivityOptions 启动失败：" + throwable);
            }
        }
        if (!launched) {
            run("am start --display " + displayId + " -n " + component);
        }
        session.packageName = packageName;
        session.component = component;
        snapshotSetPkg(session.width, session.height, session.dpi, packageName);
        return null;
    }

    /**
     * 可靠启动：shell 的 am start --display 优先（不经过 ActivityOptions，
     * ROM 忽略 launchDisplayId 把应用开到主屏的老问题不会发生）。
     * 启动前先给副屏发 HOME 回到桌面，避免应用被堆进主屏已有的任务栈。
     */
    public static String launchAppReliable(int displayId, String packageName) {
        if (displayId <= 0) return "副屏无效，不能启动应用";
        Session session = getSession(displayId);
        if (session == null) return "副屏不存在";
        String component = resolveComponent(packageName);
        if (!isSafeComponent(component)) return "包名或组件不合法：" + packageName;
        pressKey(displayId, 3); // KEYCODE_HOME：先回副屏桌面再拉应用
        run("am start --display " + displayId + " -n " + component);
        session.packageName = packageName;
        session.component = component;
        snapshotSetPkg(session.width, session.height, session.dpi, packageName);
        return null;
    }

    public static String launchOnAll(String packageName) {
        List<Session> sessions = listSessions();
        if (sessions.isEmpty()) return "没有可用的副屏";
        String component = resolveComponent(packageName);
        if (!isSafeComponent(component)) return "包名或组件不合法：" + packageName;
        List<String> commands = new ArrayList<>();
        for (Session session : sessions) {
            commands.add("am start --display " + session.displayId + " -n " + component);
            session.packageName = packageName;
            session.component = component;
        }
        runScript(commands.toArray(new String[0]));
        return null;
    }

    /**
     * 已停用：把 launcher 启动到副屏会让它在主屏重建工作区，
     * 表现为“主屏图标排序被打乱”。副屏需要“回到某个界面”时请直接启动目标应用。
     */
    @Deprecated
    public static String launchHome(android.content.Context context, int displayId) {
        return "副屏不支持打开桌面（会影响主屏桌面布局）";
    }

    @Deprecated
    public static String launchHome(int displayId) {
        return "副屏不支持打开桌面（会影响主屏桌面布局）";
    }

    public static void tap(int displayId, int x, int y) {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            if (shizuku.injectTap(displayId, x, y)) {
                log("injectTap ok display=" + displayId + " x=" + x + " y=" + y);
                return;
            }
            log("injectTap 失败，回退 input -d");
        }
        run("input -d " + displayId + " tap " + x + " " + y);
    }

    public static void swipe(int displayId, int x1, int y1, int x2, int y2, int duration) {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            if (shizuku.injectSwipe(displayId, x1, y1, x2, y2, duration)) {
                log("injectSwipe ok display=" + displayId);
                return;
            }
            log("injectSwipe 失败，回退 input -d");
        }
        run("input -d " + displayId + " swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration);
    }

    /** 键盘按键值：粘贴 279，回车 66 */
    private static final int KEYCODE_PASTE = 279;
    private static final int KEYCODE_ENTER = 66;

    /**
     * 重启系统输入法服务：虚拟屏上输入法收起一次后就再也弹不起（IME 目标状态卡死）时，
     * force-stop 输入法进程让系统重建 IME 连接，下次点击输入框即可重新走完整弹出流程。
     * 成功返回输入法包名（供调用方轮询进程重启完成），失败返回 null。
     */
    public static String restartImeService() {
        try {
            String pkg = run("settings get secure default_input_method");
            if (pkg == null || pkg.trim().isEmpty() || "null".equals(pkg.trim())) return null;
            String trimmed = pkg.trim().split(":")[0];
            run("am force-stop " + trimmed);
            return trimmed;
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 本应用无障碍服务在系统设置里的组件名（跟随当前包名，共存版带 .coop 后缀）。 */
    private static String accessibilityComponent() {
        String pkg = top.bogey.touch_tool.MainApplication.getInstance().getPackageName();
        return pkg + "/com.google.android.accessibility.selecttospeak.SelectToSpeakService";
    }

    /** 无障碍服务是否已登记在系统设置里（读 enabled_accessibility_services）。 */
    public static boolean isAccessibilityRegistered() {
        String cur = run("settings get secure enabled_accessibility_services");
        if (cur == null) return false;
        cur = cur.trim();
        return !cur.isEmpty() && !"null".equals(cur) && cur.contains("SelectToSpeakService");
    }

    /**
     * 确保本应用的无障碍服务在系统设置里启用；掉了就写回，写回同值也会触发系统重连服务。
     * 值统一加单引号——之前写回没加引号，含特殊字符时被 shell 拆坏导致服务恢复失败。
     * 返回 null 表示成功，否则为错误描述。
     */
    public static String ensureAccessibilityService() {
        try {
            logImportant("救回无障碍：检查并写回 enabled_accessibility_services");
            String comp = accessibilityComponent();
            String cur = run("settings get secure enabled_accessibility_services");
            String merged;
            if (cur == null || cur.trim().isEmpty() || "null".equals(cur.trim())) {
                merged = comp;
            } else if (cur.contains("SelectToSpeakService")) {
                merged = cur.trim();
            } else {
                merged = cur.trim() + ":" + comp;
            }
            // 服务已注册但没连上时，写回同值不会触发系统重连（值没变）：
            // 必须先置空再写回，制造一次变化强制 rebind
            boolean registered = merged.contains("SelectToSpeakService") && cur != null
                    && cur.contains("SelectToSpeakService");
            if (registered) {
                run("settings put secure enabled_accessibility_services ''");
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                }
            }
            run("settings put secure enabled_accessibility_services '" + merged + "'");
            try {
                Thread.sleep(400L);
            } catch (InterruptedException ignored) {
            }
            String check = run("settings get secure enabled_accessibility_services");
            if (check == null || !check.contains("SelectToSpeakService")) return "写入未生效";
            return null;
        } catch (Throwable t) {
            return t.getMessage();
        }
    }

    /**
     * 重启无障碍服务：部分 ROM 上，无障碍服务的窗口缓存是服务连接时建立的，
     * 服务开启之后才创建的虚拟屏窗口永远进不了缓存（getWindowsOnAllDisplays 不含副屏），
     * 必须把服务关掉再开才会重建。借助 Shizuku 重写 enabled_accessibility_services 实现。
     * 返回 null 表示成功，否则为错误描述。
     */
    public static String restartAccessibilityService() {
        try {
            String cur = run("settings get secure enabled_accessibility_services");
            if (cur == null || cur.trim().isEmpty() || "null".equals(cur.trim())) return "无障碍服务未启用";
            cur = cur.trim();
            run("settings put secure enabled_accessibility_services ''");
            try {
                Thread.sleep(600L);
            } catch (InterruptedException ignored) {
            }
            run("settings put secure enabled_accessibility_services '" + cur + "'");
            try {
                Thread.sleep(600L);
            } catch (InterruptedException ignored) {
            }
            String check = run("settings get secure enabled_accessibility_services");
            if (check == null || !check.trim().equals(cur)) {
                // 写回被 shell 拆坏时兜底重写一次
                run("settings put secure enabled_accessibility_services '" + cur + "'");
            }
            return null;
        } catch (Throwable t) {
            return t.getMessage();
        }
    }

    /** 轮询等待某进程重启完成（pidof 有输出即视为就绪），超时返回 false。 */
    public static boolean waitForProcess(String pkg, long timeoutMs) {
        if (pkg == null || pkg.isEmpty()) return false;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String out = run("pidof " + pkg);
            if (out != null && !out.trim().isEmpty() && !"null".equals(out.trim())) return true;
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ignored) {
            }
        }
        return false;
    }

    /**
     * 输入法是否正在显示，最权威的信号：直接问系统输入法管理服务。
     * 注意：dumpsys 整段输出有几十 KB，轮询时全量走 binder 会把 Shizuku 通道堵死，
     * 必须截断——取前 8KB（IMMS 状态字段都在开头），App 端自行解析。
     */
    public static boolean isImeShown() {
        String out = runScript("dumpsys input_method | head -c 8000");
        if (out == null || out.isEmpty()) return false;
        return out.contains("mInputShown=true")
                || out.contains("mImeShown=true")
                || out.contains("mImeWindowVis=2");
    }

    /**
     * 绕过输入法向副屏输入文字（虚拟屏的输入法弹起受系统单 IME 路由限制，时灵时不灵）：
     * 先把文字放进系统剪贴板，再对副屏注入"粘贴"按键，由副屏输入框自己完成粘贴；
     * sendAfter 为 true 时粘贴完再注入一次回车，用于聊天场景直接发送。
     * 使用前提：先用点击注入让副屏的目标输入框获得焦点。
     */
    /** 向副屏注入回车键（发送消息用）。 */
    public static String pressEnter(int displayId) {
        try {
            ISuperUser superUser = SuperUser.getInstance();
            if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
                if (shizuku.injectKey(displayId, KEYCODE_ENTER)) return null;
            }
            run("input -d " + displayId + " keyevent " + KEYCODE_ENTER);
            return null;
        } catch (Throwable t) {
            return t.getMessage();
        }
    }

    public static String pasteText(int displayId, String text, boolean sendAfter) {
        if (displayId <= 0) return "副屏未就绪";
        if (text == null || text.isEmpty()) return "没有可输入的文字";
        try {
            android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                    MainApplication.getInstance().getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (clipboard == null) return "剪贴板不可用";
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("virtual-display", text));
            Thread.sleep(150L); // 留时间让剪贴板在系统侧落库
        } catch (Throwable throwable) {
            return "写入剪贴板失败：" + throwable.getMessage();
        }
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku
                && shizuku.injectKey(displayId, KEYCODE_PASTE)) {
            log("paste ok display=" + displayId + " len=" + text.length());
            if (sendAfter) {
                try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
                shizuku.injectKey(displayId, KEYCODE_ENTER);
            }
            return null;
        }
        // 注入失败回退 input 命令
        run("input -d " + displayId + " keyevent " + KEYCODE_PASTE);
        if (sendAfter) {
            try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
            run("input -d " + displayId + " keyevent " + KEYCODE_ENTER);
        }
        return null;
    }

    /** 是否优先走 InputManager 注入；一旦失败就固定走 shell，避免每条事件都试错。 */
    private static volatile boolean preferInputManager = true;

    /** 本轮手势是否注入成功，失败时在 UP 时回退成单点点击。 */
    private static boolean gestureOk = true;
    private static boolean gestureMoved = false;
    private static int gestureStartX = 0;
    private static int gestureStartY = 0;
    private static long gestureStartTs = 0L;

    /**
     * 横屏副屏坐标补偿：MIUI 会把横屏副屏的显示内容旋转（rotation 90/270），
     * 但注入的触摸坐标仍是未旋转的物理坐标——表现为画面里按键点不准。
     * 这里按副屏实际 rotation 把逻辑坐标（应用看到的位置）换算成物理注入坐标。
     * 竖屏副屏 rotation=0 不受影响；查询不到 display 时原样返回。
     */
    public static int[] mapRotation(int displayId, int x, int y, int lw, int lh) {
        try {
            android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager)
                    top.bogey.touch_tool.MainApplication.getInstance().getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm == null ? null : dm.getDisplay(displayId);
            int rot = d == null ? android.view.Surface.ROTATION_0 : d.getRotation();
            switch (rot) {
                case android.view.Surface.ROTATION_90: // 逆时针 90°：物理 = (ly, lw - lx)
                    return new int[]{y, lw - x};
                case android.view.Surface.ROTATION_180:
                    return new int[]{lw - x, lh - y};
                case android.view.Surface.ROTATION_270: // 顺时针 90°：物理 = (lh - ly, lx)
                    return new int[]{lh - y, x};
                default:
                    return new int[]{x, y};
            }
        } catch (Throwable t) {
            return new int[]{x, y};
        }
    }

    public static void touchDown(int displayId, int x, int y) {
        gestureMoved = false;
        gestureOk = false;
        gestureStartX = x;
        gestureStartY = y;
        gestureStartTs = System.currentTimeMillis();
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            // InputManager 生效时只有 1~2ms；不生效才退回 shell 的 motionevent
            if (preferInputManager) {
                gestureOk = shizuku.injectDown(displayId, x, y);
                if (!gestureOk) {
                    preferInputManager = false;
                    log("InputManager 注入不可用，改用 shell motionevent");
                }
            }
            if (!gestureOk) gestureOk = shizuku.injectMotion(displayId, 0, x, y);
            log("touchDown ok=" + gestureOk + " display=" + displayId + " x=" + x + " y=" + y);
            startSender(displayId);
        }
    }

    // 只保留最新位置，由发送线程按帧率取走，避免 MOVE 堆积造成越来越滞后
    private static volatile int pendingX;
    private static volatile int pendingY;
    private static volatile boolean pendingDirty;
    private static volatile boolean senderRunning;
    private static Thread senderThread;
    /** 最近一次 MOVE 注入往返耗时，界面上可显示。 */
    private static volatile long inputLatencyMs = 0L;

    public static long getInputLatencyMs() {
        return inputLatencyMs;
    }

    public static void touchMove(int displayId, int x, int y) {
        gestureMoved = true;
        if (preferInputManager) {
            // 直注只要 1~2ms，直接下发，不必等合并
            ISuperUser superUser = SuperUser.getInstance();
            if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
                gestureOk &= shizuku.injectMove(displayId, x, y);
            }
            return;
        }
        pendingX = x;
        pendingY = y;
        pendingDirty = true;
    }

    private static void startSender(int displayId) {
        stopSender();
        senderRunning = true;
        senderThread = new Thread(() -> {
            while (senderRunning) {
                try {
                    Thread.sleep(16L);
                } catch (InterruptedException ignored) {
                    break;
                }
                if (!pendingDirty) continue;
                pendingDirty = false;
                int x = pendingX;
                int y = pendingY;
                ISuperUser superUser = SuperUser.getInstance();
                if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
                    long start = System.currentTimeMillis();
                    boolean ok = false;
                    if (preferInputManager) {
                        ok = shizuku.injectMove(displayId, x, y);
                    }
                    if (!ok) ok = shizuku.injectMotion(displayId, 1, x, y);
                    inputLatencyMs = System.currentTimeMillis() - start;
                    gestureOk &= ok;
                }
            }
        }, "vd-touch-sender");
        senderThread.start();
    }

    private static void stopSender() {
        senderRunning = false;
        Thread thread = senderThread;
        senderThread = null;
        if (thread != null) {
            try {
                thread.join(200L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        pendingDirty = false;
    }

    /** 最近一次触摸抬起注入是否成功（诊断显示用）。 */
    public static volatile Boolean lastUpOk = null;

    public static void touchUp(int displayId, int x, int y) {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            stopSender();
            boolean upOk = false;
            if (preferInputManager) upOk = shizuku.injectUp(displayId, x, y);
            if (!upOk) upOk = shizuku.injectMotion(displayId, 2, x, y);
            log("touchUp ok=" + upOk + " gestureOk=" + gestureOk + " moved=" + gestureMoved);
            lastUpOk = upOk;
            if (!gestureOk || !upOk) {
                // 分步手势没被受理：位移大的按滑动补发，否则按点击补发
                int dx = Math.abs(x - gestureStartX);
                int dy = Math.abs(y - gestureStartY);
                long held = System.currentTimeMillis() - gestureStartTs;
                if (gestureMoved && (dx > 12 || dy > 12)) {
                    int duration = (int) Math.max(120L, Math.min(1200L, held));
                    run("input -d " + displayId + " swipe " + gestureStartX + " " + gestureStartY + " " + x + " " + y + " " + duration);
                } else if (held > 600L) {
                    // 长按：原地 swipe 撑满按住时长
                    run("input -d " + displayId + " swipe " + x + " " + y + " " + x + " " + y + " " + Math.min(3000L, held));
                } else if (!shizuku.injectTap(displayId, x, y)) {
                    run("input -d " + displayId + " tap " + x + " " + y);
                }
            }
        }
    }

    /** ASCII 直接 input text；含中文等字符时写剪贴板再发粘贴键（shell 的 input text 不支持非 ASCII）。 */
    public static void inputText(android.content.Context context, int displayId, String text) {
        if (text == null || text.isEmpty()) return;
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            String escaped = text.replace("'", "'\\''").replace(" ", "%s");
            run("input -d " + displayId + " text '" + escaped + "'");
            return;
        }
        if (context != null) {
            try {
                android.content.ClipboardManager clipboard =
                        (android.content.ClipboardManager) context.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("vd", text));
                }
            } catch (Throwable throwable) {
                log("写剪贴板失败：" + throwable);
            }
        }
        pressKey(displayId, 279);
    }

    public static void pressKey(int displayId, int keyCode) {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            if (shizuku.injectKey(displayId, keyCode)) return;
        }
        run("input -d " + displayId + " keyevent " + keyCode);
    }

    /** 保存当前布局（分辨率 + 每块屏的应用），供一键恢复。 */
    public static void savePreset() {
        List<Session> sessions = listSessions();
        StringBuilder specs = new StringBuilder();
        StringBuilder packages = new StringBuilder();
        for (Session session : sessions) {
            specs.append(session.width).append('x').append(session.height).append('/').append(session.dpi).append(',');
            packages.append(session.packageName == null ? "" : session.packageName).append(',');
        }
        PRESET_SPECS.set(specs.toString());
        PRESET_PACKAGES.set(packages.toString());
    }

    public static boolean hasPreset() {
        String specs = PRESET_SPECS.get();
        return specs != null && !specs.isEmpty();
    }

    public static String applyPreset() throws Exception {
        String specs = PRESET_SPECS.get();
        if (specs == null || specs.isEmpty()) return "还没有保存过预设";
        closeAll();
        String packages = PRESET_PACKAGES.get();
        String[] names = packages == null ? new String[0] : packages.split(",", -1);
        int index = 0;
        for (String spec : specs.split(",")) {
            String item = spec.trim();
            if (item.isEmpty()) continue;
            int displayId = createDisplay(item);
            if (index < names.length && !names[index].trim().isEmpty()) {
                // 预设恢复时没有 Activity 上下文，退回 am start
                run("am start --display " + displayId + " -n " + resolveComponent(names[index].trim()));
            }
            index++;
        }
        return null;
    }

    /**
     * 清理旧版残留：overlay_display_devices 是主屏镜像，跨重启保留。
     * 值正好是我们用过的预设时才删，避免误删用户自己的设置。
     */
    /** 清掉 shell 服务里所有遗留的虚拟屏（App 重启后会话表丢了，但 display 还在）。 */
    /**
     * 销毁副屏前先把它上面的应用停掉。
     * 否则 display 被移除时，系统会把这些任务迁回主屏——
     * 表现就是“一打开 App 就跳到设置页”，或者桌面被重建导致图标乱序。
     */
    public static void cleanTasksOnVirtualDisplays() {
        try {
            String dump = run("dumpsys window displays | grep -E \"Display: mDisplayId=|mCurrentFocus=\"");
            if (dump == null) return;
            int current = -1;
            java.util.Set<String> packages = new java.util.HashSet<>();
            for (String line : dump.split("\n")) {
                String text = line.trim();
                if (text.startsWith("Display: mDisplayId=")) {
                    try {
                        String rest = text.substring("Display: mDisplayId=".length());
                        int end = rest.indexOf(' ');
                        current = Integer.parseInt(end > 0 ? rest.substring(0, end) : rest);
                    } catch (NumberFormatException ignored) {
                        current = -1;
                    }
                } else if (current > 0 && text.startsWith("mCurrentFocus=") && text.contains("/")) {
                    int slash = text.indexOf('/');
                    int space = text.lastIndexOf(' ', slash);
                    String pkg = text.substring(space + 1, slash);
                    // M3：绝不 force-stop 自己——副屏桌面是自家应用，杀了它等于
                    // 杀死整个进程（无障碍服务、悬浮窗、全部虚拟屏会话跟着陪葬）
                    if (isSafePackage(pkg) && !top.bogey.touch_tool.MainApplication.getInstance().getPackageName().equals(pkg)) {
                        packages.add(pkg);
                    }
                }
            }
            for (String pkg : packages) {
                run("am force-stop " + pkg);
                log("销毁副屏前停止应用：" + pkg);
            }
        } catch (Throwable throwable) {
            log("清理副屏任务失败：" + throwable);
        }
    }

    public static void releaseOrphanDisplays() {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            // 先把副屏上的应用停掉，避免销毁时任务被迁回主屏
            cleanTasksOnVirtualDisplays();
            // 用户服务进程里创建过的虚拟屏会随进程退出被系统回收，
            // 单纯调 releaseAll 只能清当前进程记录，历史残留清不掉。
            shizuku.restartUserService();
            logImportant("已重启用户服务以释放遗留虚拟屏");
        }
    }

    /**
     * 残留屏自动清理：app 重启后会话表空了，但用户服务进程还活着、
     * 它建的虚拟屏全留在系统里（实测可堆到十几块，白占 GPU 内存与合成资源）。
     * 仅在「无会话 + 无守护快照 + 无建屏进行中」时执行——有任何活动屏都绝不碰。
     */
    public static void cleanupResidualDisplaysIfIdle() {
        if (creatingDisplay) return;
        if (!listSessions().isEmpty() || hasSnapshot()) return;
        new Thread(() -> {
            try {
                if (!ensureShizuku(null)) return;
                // 双重检查：进线程后建屏可能已经开始
                if (creatingDisplay || !listSessions().isEmpty() || hasSnapshot()) return;
                releaseOrphanDisplays();
            } catch (Throwable ignored) {
            }
        }, "vd-orphan-clean").start();
    }

    public static String diagnoseInjection() {
        ISuperUser superUser = SuperUser.getInstance();
        if (superUser instanceof top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser shizuku) {
            String result = shizuku.diagnoseInjection();
            log("注入诊断:\n" + result);
            return result;
        }
        return "当前不是 Shizuku 通道";
    }

    public static boolean cleanupStale() {
        String raw = run("settings get global " + KEY);
        if (raw == null) return false;
        String value = raw.trim();
        if (value.isEmpty() || value.contains("null") || value.contains("Invalid")) return false;
        boolean ours = false;
        for (String spec : value.split(",")) {
            String item = spec.trim();
            if (item.equals(PRESET_PORTRAIT_1080) || item.equals(PRESET_PORTRAIT_720) || item.equals(PRESET_LANDSCAPE_900)) {
                ours = true;
            } else if (!item.isEmpty()) {
                ours = false;
                break;
            }
        }
        if (!ours) return false;
        run("settings delete global " + KEY);
        return true;
    }

    // ---- 内部工具 ----

    private static final java.util.regex.Pattern SAFE_PACKAGE = java.util.regex.Pattern.compile("^[A-Za-z0-9._]+$");
    private static final java.util.regex.Pattern SAFE_COMPONENT = java.util.regex.Pattern.compile("^[A-Za-z0-9._]+/[A-Za-z0-9._$]+$");

    private static boolean isSafePackage(String packageName) {
        return packageName != null && SAFE_PACKAGE.matcher(packageName).matches();
    }

    private static boolean isSafeComponent(String component) {
        return component != null && SAFE_COMPONENT.matcher(component).matches();
    }

    private static String resolveComponent(String packageName) {
        if (!isSafePackage(packageName)) return null;
        String cached = COMPONENT_CACHE.get(packageName);
        if (cached != null) return cached;
        String output = run("cmd package resolve-activity --brief " + packageName);
        String component = lastComponent(output);
        if (component != null) COMPONENT_CACHE.put(packageName, component);
        return component;
    }

    private static String lastComponent(String output) {
        if (output == null) return null;
        String[] lines = output.trim().split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.contains("/")) return line;
        }
        return null;
    }
}
