package top.bogey.touch_tool.service;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.Future;

import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.start.InnerStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.other.log.ActionLog;
import top.bogey.touch_tool.bean.other.log.DateTimeLog;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.other.run.RunResultSaver;
import top.bogey.touch_tool.bean.other.log.NormalLog;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.log.LogSaver;
import top.bogey.touch_tool.bean.task.Task;

public class TaskRunnable implements Runnable {
    private final Stack<TaskContext> taskContextStack = new Stack<>();
    private final Set<ITaskListener> listeners = new HashSet<>();

    private final Task task;
    private final StartAction startAction;
    private boolean debug;


    private int progress = 0;

    // 区间调试：到达该动作后停止后续执行（目标动作本身会执行完）
    private volatile String targetActionId;
    private volatile boolean targetReached = false;

    public void setTargetAction(String actionId) {
        this.targetActionId = actionId;
    }

    private Future<?> future;
    private volatile boolean interrupt = false;
    private volatile long pauseTime = -1;
    private volatile boolean forcePaused = false;
    // 完成状态快照：run() 的 finally 里会先把 interrupt 置 true（标记本 runnable 已结束、
    // 供 cleanInterruptTask 清理），然后才回调 onFinish 监听器。监听器里若用
    // isInterrupt() 判断"自然跑完还是被停止"会恒为 true——并行执行赛马模式
    // 从未胜出、汇合模式完成日志从不打印，就是这个原因。快照必须在置中断前取。
    private volatile boolean finishedNormally = false;

    private boolean cacheLog = false;
    private final List<LogInfo> cacheLogList = new ArrayList<>();

    // 已消耗的下游子树耗时累计（毫秒）。executeNext 是同步递归：每层把自己
    // execute 的总耗时累加上来，父层用「总耗时 - 增量」算出不含下游的本卡耗时。
    // 仅同一线程内嵌套调用，无并发问题；并行分支各自持有独立 TaskRunnable
    private long childTimeConsumed = 0;

    public long getChildTimeConsumed() {
        return childTimeConsumed;
    }

    public void addChildTimeConsumed(long time) {
        childTimeConsumed += time;
    }

    private boolean logged = false;
    private final Stack<LogInfo> logStack = new Stack<>();
    private final Stack<Integer> logStackIndex = new Stack<>();

    /**
     * 日志状态锁。
     * <p>
     * 为什么需要：底层 {@code LogSave.addLog} 是 synchronized 的，说明写日志本来就可能是
     * 多线程（并行分支、子任务、超时监听）。但 logStack / logStackIndex / cacheLogList
     * 这三处在这一层完全没有保护，push/pop 与写入交错时会丢日志层级，
     * 甚至在 logStack 为空时被 case -1 命中而抛 EmptyStackException。
     */
    private final Object logLock = new Object();

    public TaskRunnable(Task task, StartAction startAction) {
        this.task = task;
        this.startAction = startAction;
        this.debug = task.hasFlag(Task.FLAG_DEBUG) && SettingSaver.TASK_DETAIL_LOG.get();
    }

    @Override
    public void run() {
        // 双引擎开关（第九刀）：全局开关打开且 Rust 引擎自检通过时由 Rust 引擎接管；
        // 并行分支/内部启动不接管（RustEngineManager.shouldUseRust 里豁免），
        // 加载失败/任务未支持也会在 RustEngineBridge 里原路回退 runJava()
        if (top.bogey.touch_tool.rust.RustEngineManager.shouldUseRust(task, startAction)) {
            top.bogey.touch_tool.rust.RustEngineBridge.runWithRust(this);
            return;
        }
        runJava();
    }

    /**
     * Java 引擎执行路径（原 run() 主体）。
     * Rust 引擎加载/转换失败时也走本方法回退——回退时周边流程（beginRun/HID 复位/
     * 日志清理/运行屏幕）由 prepareRun 统一执行，两个入口不会重复做。
     */
    public void runJava() {
        prepareRun();
        try {
            task.execute(this, startAction, result -> {
        for (ITaskListener l : listeners) if (l != null) l.onStart(this);
            });
        } catch (Exception e) {
            e.printStackTrace();

            String errorInfo = e.toString();
            try {
                StringWriter stringWriter = new StringWriter();
                PrintWriter printWriter = new PrintWriter(stringWriter);
                e.printStackTrace(printWriter);
                errorInfo = stringWriter.toString();
            } catch (Exception ignored) {
            }
            addLog(errorInfo);
        }

        try {
            synchronized (logLock) {
                while (!logStack.isEmpty()) {
                    addLogLocked(logStack.pop());
                }
            }
            if (logged) addLog(new LogInfo(new DateTimeLog()), 0);
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            // 快照必须在置中断之前：true=自然跑完，false=中途被 stop
            finishedNormally = !interrupt;
            interrupt = true;
            teardownRunScreen();
        for (ITaskListener l : listeners) if (l != null) l.onFinish(this);
        }
    }

    /**
     * 运行公共前置（Java/Rust 两引擎共用）：运行起点记录、HID 残留复位、
     * 日志清理、任务级运行屏幕。
     */
    public void prepareRun() {
        // 并行分支不推进"本轮运行开始时间"：分支各自 beginRun 会互相覆盖 runMark，
        // 后启动分支的时间戳会把先启动分支刚写入的执行记录误判为"上次残留"（角标灰点）。
        // 一次并行执行 = 一次运行，runBeginTime 由父任务唯一确立。
        if (!(startAction instanceof InnerStartAction)) {
            RunResultSaver.getInstance().beginRun(task.getId());
        }
        if (startAction instanceof InnerStartAction) {
            cacheLog = true;
        }
        // HID 残留按下复位：上一次手势中途丢包会让硬件一直保持"按下"，
        // 表现为之后所有点击都变成拖拽、界面乱滑。任务启动时先发一次抬起复位。
        try {
            if (top.bogey.touch_tool.utils.HidClient.isReady()) {
                String host = top.bogey.touch_tool.utils.HidClient.getConfigHost();
                top.bogey.touch_tool.utils.HidClient.sendReset(host,
                        top.bogey.touch_tool.utils.HidClient.getConfigPort(), null);
            }
        } catch (Exception ignored) {
        }
        try {
            if (SettingSaver.TASK_RESET_DETAIL_LOG.get()) {
                LogSaver.getInstance().clearLog(task.getId());
            }

            setupRunScreen();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // ===== Rust 引擎桥接（第九刀）=====

    /** Rust 侧停止钩子：stop() 透传给当前运行的 Rust TaskHandle（null=无 Rust 运行） */
    private volatile Runnable rustStopHook;
    private volatile boolean rustStopRequested = false;

    public void setRustStopHook(Runnable hook) {
        rustStopHook = hook;
        // stop 先于钩子注册的场景：注册时立即补发一次停止
        if (rustStopRequested && hook != null) {
            try {
                hook.run();
            } catch (Exception ignored) {
            }
        }
    }

    /** Rust 引擎路径收尾（对齐 runJava 的 finally）：快照 + 中断位 + 运行屏幕回收 + onFinish */
    public void finishRust() {
        // 快照必须在置中断之前：true=自然跑完，false=中途被 stop
        finishedNormally = !rustStopRequested;
        interrupt = true;
        teardownRunScreen();
        for (ITaskListener l : listeners) if (l != null) l.onFinish(this);
    }

    /** Rust 引擎执行轨迹 → 任务日志（LogSaver 落盘，任务日志界面与 Java 引擎同视图） */
    public void addRustLog(String text) {
        addLog(new LogInfo(new NormalLog(text)), 0);
    }

    /** 通知所有监听器 onStart（Rust 路径手动触发；Java 路径在 task.execute 回调里触发） */
    public void fireOnStart() {
        for (ITaskListener l : listeners) if (l != null) l.onStart(this);
    }

    /** onFinish 回调时判断本次运行是否自然完成（未中途被 stop） */
    public boolean isFinishedNormally() {
        return finishedNormally;
    }

    // ===== 运行屏幕（任务级虚拟屏）=====

    /** 本次运行创建的虚拟屏编号，0 表示未启用运行屏幕 */
    private int ownedDisplayId = 0;
    /** 运行前的全局目标屏，任务结束时恢复 */
    private int prevTargetDisplay = 0;
    /** 运行前主屏前台应用包名，用于结束后切回 */
    private String mainFocusPkgBeforeRun = null;

    /**
     * 任务级运行屏幕：任务配置为虚拟屏运行时，启动前自动建屏并把
     * 识图/点击/控件的目标屏切到该屏；结束（finally）时恢复并按配置销毁。
     * 建屏失败（Shizuku 不可用、达到 3 屏上限等）回退主屏并记日志，不中断任务。
     */
    private void setupRunScreen() {
        if (task.getRunScreenMode() != 1) return;
        // 已有存活的运行屏（父任务/并行分支先建）：直接复用，不重复建屏
        int current = SettingSaver.TARGET_DISPLAY_ID.get();
        if (current > 0 && top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.getSession(current) != null) {
            return;
        }
        try {
            String preset = task.getRunScreenPreset();
            if (preset == null || preset.isEmpty()) {
                preset = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                        .nativePreset(top.bogey.touch_tool.MainApplication.getInstance());
            }
            // 任务级刷新率/帧率参数（0=默认值）
            int displayId = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.createDisplay(
                    preset, task.getRunScreenRefreshHz(), task.getRunScreenFrameRate());
            ownedDisplayId = displayId;
            prevTargetDisplay = current;
            // 屏幕归本任务管：取消系统自动关闭，结束与否由任务配置决定
            top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.cancelAutoClose(displayId);
            SettingSaver.TARGET_DISPLAY_ID.set(displayId);
            addLog("运行屏幕：虚拟屏 #" + displayId + " 已创建（" + preset
                    + (task.getRunScreenRefreshHz() > 0 ? "，" + task.getRunScreenRefreshHz() + "Hz" : "")
                    + (task.getRunScreenFrameRate() > 0 ? "，" + task.getRunScreenFrameRate() + "fps" : "")
                    + "），本任务识图/点击路由至该屏");
            // 运行前记录主屏前台应用（结束后按全局开关切回）；识别到本应用自己则忽略
            mainFocusPkgBeforeRun = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.mainFrontPackage();
            if (mainFocusPkgBeforeRun != null
                    && mainFocusPkgBeforeRun.equals(top.bogey.touch_tool.MainApplication.getInstance().getPackageName())) {
                mainFocusPkgBeforeRun = null;
            }
            addLog("运行屏幕：主屏前台应用 = " + (mainFocusPkgBeforeRun != null ? mainFocusPkgBeforeRun : "未识别（桌面/系统界面/本应用）"));
            // 全局开关：运行屏幕悬浮窗预览（需主线程）
            if (top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_FLOAT_WINDOW.get()) {
                android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
                ui.post(() -> {
                    try {
                        boolean ok = top.bogey.touch_tool.service.display.VirtualFloatController.show(displayId);
                        if (!ok) addLog("运行屏幕：悬浮窗显示失败");
                    } catch (Exception fe) {
                        addLog("运行屏幕：悬浮窗异常 " + fe.getMessage());
                    }
                });
            }
            // 建屏后自动拉起配置的应用到该屏（失败只记日志，不中断任务）
            String launchPkg = task.getRunScreenLaunchPkg();
            if (launchPkg != null && !launchPkg.isEmpty()) {
                String err = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                        .launchApp(top.bogey.touch_tool.MainApplication.getInstance(), displayId, launchPkg);
                if (err == null) {
                    addLog("运行屏幕：已启动应用 " + launchPkg + " → 虚拟屏 #" + displayId);
                } else {
                    addLog("运行屏幕：应用启动失败（" + launchPkg + "）：" + err);
                }
            }
        } catch (Exception e) {
            ownedDisplayId = 0;
            addLog("运行屏幕创建失败，任务回退主屏：" + e.getMessage());
        }
    }

    private void teardownRunScreen() {
        if (ownedDisplayId <= 0) return;
        // 先取副屏会话的应用包名（必须在 closeDisplay 之前，注销后 session 就没了）。
        // 切回目标优先级：副屏正在跑的应用（搬回主屏继续用）> 运行前主屏前台。
        String vpPkg = null;
        try {
            top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.Session session =
                    top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.getSession(ownedDisplayId);
            if (session != null && session.packageName != null && !session.packageName.isEmpty()) {
                vpPkg = session.packageName;
            }
        } catch (Exception ignored) {
        }
        try {
            SettingSaver.TARGET_DISPLAY_ID.set(prevTargetDisplay);
            // 关键顺序：注销虚拟屏会杀掉其上所有 task，副屏应用必须在注销"前"搬回主屏
            boolean vpMoved = false;
            if (top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_BACK_TO_MAIN_APP.get() && vpPkg != null) {
                String err = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.moveTaskToMain(vpPkg);
                if (err == null) {
                    vpMoved = true;
                    top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                            .logImportant("运行屏幕：已切回主屏应用 " + vpPkg + "（来源：副屏应用，注销前搬回）");
                } else {
                    top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                            .logImportant("运行屏幕：副屏应用搬回未成功（" + err + "），注销后尝试重开");
                }
            }
            // 结束是否注销：只看全局开关（任务级旧配置不再生效）
            boolean destroy = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_DESTROY_ON_END.get();
            if (destroy) {
                top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.closeDisplay(ownedDisplayId);
            } else {
                // 不销毁：恢复系统自动关闭策略（回驻）
                top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.scheduleAutoClose(ownedDisplayId);
            }
            // 悬浮窗跟随任务收尾：任务结束自动收起（注销后屏没了，留着只会黑屏卡帧）
            if (top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_FLOAT_WINDOW.get()) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    try {
                        top.bogey.touch_tool.service.MainAccessibilityService svc =
                                top.bogey.touch_tool.MainApplication.getInstance().getService();
                        if (svc != null) svc.hideVirtualFloat();
                    } catch (Exception ignored) {
                    }
                });
            }
            // 副屏应用没搬成（无 task/被杀）或没有副屏应用：注销后延迟重开/启动目标应用
            if (!vpMoved && top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_BACK_TO_MAIN_APP.get()
                    && (vpPkg != null || mainFocusPkgBeforeRun != null)) {
                final String pkg = (vpPkg != null) ? vpPkg : mainFocusPkgBeforeRun;
                final String source = (vpPkg != null) ? "副屏应用重开" : "运行前前台";
                new Thread(() -> {
                    try {
                        Thread.sleep(800);
                    } catch (InterruptedException ignored) {
                    }
                    String err = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.backToMainApp(pkg);
                    if (err == null) {
                        top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                                .logImportant("运行屏幕：已切回主屏应用 " + pkg + "（来源：" + source + "）");
                        return;
                    }
                    try {
                        android.content.Context ctx = top.bogey.touch_tool.MainApplication.getInstance();
                        android.content.Intent intent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
                        if (intent != null) {
                            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            ctx.startActivity(intent);
                            top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                                    .logImportant("运行屏幕：shell 切回失败（" + err + "），已用应用内启动切回 " + pkg);
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                    top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                            .logImportant("运行屏幕：切回主屏应用未执行（" + err + "）");
                }, "back-to-main-app").start();
            } else if (vpMoved || vpPkg != null || mainFocusPkgBeforeRun == null) {
                if (vpPkg == null && mainFocusPkgBeforeRun == null) {
                    top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager
                            .logImportant("运行屏幕：未识别到切回目标（无副屏应用、无运行前前台），跳过切回");
                }
            }
        } catch (Exception ignored) {
        }
        ownedDisplayId = 0;
        mainFocusPkgBeforeRun = null;
    }

    /**
     * 子任务递归限深。
     * Task.copy() 保留原任务 id，调用链上再次出现同一任务 id 即为递归调用
     * （A 调 A、A↔B 互调），每层整树拷贝无限增长直至 OOM/StackOverflow，直接拒绝。
     * 并行分支走独立 TaskRunnable（栈独立），不受此限制误伤。
     */
    private static final int MAX_TASK_STACK_DEPTH = 32;

    public void pushStack(Task task, Action action) {
        if (task != null) {
            int depth = 0;
            boolean repeated = false;
            for (TaskContext context : taskContextStack) {
                if (context.task != null && task.getId() != null && task.getId().equals(context.task.getId())) {
                    repeated = true;
                }
                depth++;
            }
            if (repeated || depth >= MAX_TASK_STACK_DEPTH) {
                throw new IllegalStateException((repeated ? "任务递归调用" : "任务嵌套超过 " + MAX_TASK_STACK_DEPTH + " 层")
                        + "，已中断执行（任务：" + task.getTitle() + "）");
            }
        }
        taskContextStack.push(new TaskContext(task, action));
        if (debug) {
            synchronized (logLock) {
                logStackIndex.push(logStack.size());
            }
        }
    }

    public void popStack() {
        taskContextStack.pop();
        if (debug) {
            synchronized (logLock) {
                if (logStackIndex.isEmpty()) return;
                int index = logStackIndex.pop();
                while (logStack.size() > index) {
                    addLogLocked(logStack.pop());
                }
            }
        }
    }

    public Task getTask() {
        if (taskContextStack.isEmpty()) return task;
        return taskContextStack.peek().getTask();
    }

    public Action getAction() {
        return taskContextStack.peek().getStartAction();
    }

    public Task getStartTask() {
        return task;
    }

    public StartAction getStartAction() {
        return startAction;
    }

    public void addListener(ITaskListener listener) {
        listeners.add(listener);
    }

    public void removeListener(ITaskListener listener) {
        listeners.remove(listener);
    }

    public void addExecuteProgress(Action action) {
        // 区间调试：已到达目标动作，拦截后续所有动作
        if (targetReached) {
            stop();
            return;
        }
        progress++;
        for (ITaskListener l : listeners) if (l != null) l.onExecute(this, action, progress);

        if (targetActionId != null && targetActionId.equals(action.getId())) {
            targetReached = true;
        }

        StartAction startAction = getStartAction();
        if (startAction == null || startAction.stop(this)) stop();
        else checkStatus();
    }

    public void addCalculateProgress(Action action) {
        for (ITaskListener l : listeners) if (l != null) l.onCalculate(this, action);
        checkStatus();
    }

    public void addLog(String log) {
        addLog(new LogInfo(new NormalLog(log)), 0);
    }

    public void addLog(LogInfo logInfo, int stackOption) {
        // 锁内同时保证"栈结构"与"落盘顺序"一致：若把 LogSaver 调用挪到锁外，
        // 多线程下日志条目的 uid 会与实际层级顺序错位，日志树看起来会乱。
        synchronized (logLock) {
            switch (stackOption) {
                case -1 -> {
                    if (logStack.isEmpty()) {
                        // 防御：没有对应的入栈记录（父日志可能已被提前弹出），退化为普通日志
                        fallbackLog(logInfo);
                        return;
                    }
                    LogInfo info = logStack.pop();
                    info.syncLog(logInfo.getLogObject());
                    // 动作结束时补记结束时间（_66e），时间线视图用真实起止画色块
                    info.setEndTime(System.currentTimeMillis());
                    addLogLocked(info);
                }
                case 0 -> addLogLocked(logInfo);
                case 1 -> logStack.push(logInfo);
            }
        }
    }

    /** 调用方必须已持有 logLock */
    private void addLogLocked(LogInfo logInfo) {
        if (logStack.isEmpty()) {
            if (!cacheLog) {
                LogSaver.getInstance().addLog(task.getId(), logInfo, true);
                logged = true;
            }
            addCacheLog(logInfo);
        } else {
            logStack.peek().addChild(logInfo);
            if (!cacheLog) {
                LogSaver.getInstance().addLog(task.getId(), logInfo, false);
                logged = true;
            }
        }
    }

    /** 调用方必须已持有 logLock */
    private void fallbackLog(LogInfo logInfo) {
        if (!cacheLog) {
            LogSaver.getInstance().addLog(task.getId(), logInfo, true);
            logged = true;
        }
        addCacheLog(logInfo);
    }

    /** 缓存日志上限 2000 条，防止长期运行的任务日志无限增长导致 OOM */
    private static final int MAX_CACHE_LOG_SIZE = 2000;

    /** 调用方必须已持有 logLock */
    private void addCacheLog(LogInfo logInfo) {
        if (cacheLogList.size() >= MAX_CACHE_LOG_SIZE) cacheLogList.remove(0);
        cacheLogList.add(logInfo);
    }

    /** 计算型动作日志（_66l）：起止时间由调用方以局部变量传入（纳秒时钟），不再走共享成员——
     *  旧实现 markCalcDebugStart 存在共享状态里，异常/嵌套取值时残留会污染下一条日志的起点，
     *  导致时间线父子动作衔接错位（开始时间相同甚至倒退）、耗时被夸大 */
    public void addDebugLog(Action action, int stackOption, long calcStartMillis, long calcStartNanos) {
        if (action instanceof InnerStartAction) return;
        if (!debug) return;
        LogInfo logInfo = new LogInfo(new ActionLog(progress + 1, getTask(), action, stackOption != 0));
        logInfo.setTime(calcStartMillis);
        logInfo.setStartNanos(calcStartNanos);
        logInfo.setEndTime(System.currentTimeMillis());
        addLog(logInfo, stackOption);
    }

    public void addDebugLog(Action action, int stackOption) {
        if (action instanceof InnerStartAction) return;
        if (debug) {
            LogInfo logInfo = new LogInfo(new ActionLog(progress + 1, getTask(), action, stackOption != 0));
            addLog(logInfo, stackOption);
        }
    }

    /** 返回快照：调用方（并行分支汇总）会遍历，直接给内部 list 会触发并发修改异常 */
    public List<LogInfo> getCacheLogList() {
        synchronized (logLock) {
            return new ArrayList<>(cacheLogList);
        }
    }

    public int getProgress() {
        return progress;
    }

    public synchronized void stop() {
        // Rust 引擎运行中：先透传停止（TaskHandle.stop 置引擎中断位，下一动作边界生效）
        Runnable hook = rustStopHook;
        if (hook != null) {
            rustStopRequested = true;
            try {
                hook.run();
            } catch (Exception ignored) {
            }
        }
        interrupt = true;
        forceResume();
        if (pauseTime >= 0) resume();
        if (future != null) future.cancel(true);
        taskContextStack.forEach(taskContext -> taskContext.setInterrupt(true));
    }

    public void stopCurrent() {
        taskContextStack.peek().setInterrupt(true);
    }

    public boolean isInterrupt() {
        return interrupt;
    }

    public boolean isCurrentInterrupt() {
        return interrupt || taskContextStack.peek().isInterrupt();
    }

    // 暂停归属：并行分支是独立 TaskRunnable，父任务暂停时需传播到分支（手动执行专项 #4）
    private volatile TaskRunnable pauseOwner = null;

    public void setPauseOwner(TaskRunnable owner) {
        pauseOwner = owner;
    }

    public boolean isPaused() {
        return forcePaused || pauseTime >= 0 || (pauseOwner != null && pauseOwner.isPaused());
    }

    private synchronized void checkStatus() {
        while (isPaused() && !interrupt) {
            try {
                if (forcePaused || (pauseOwner != null && pauseOwner.forcePaused)) {
                    wait();
                } else {
                    long currentPauseTime = pauseTime;
                    wait(currentPauseTime);
                    if (pauseTime == currentPauseTime) {
                        pauseTime = -1;
                    }
                }
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
    }

    public void sleep(long time) {
        if (time <= 0) return;
        long remainTime = time;
        long sleepTime = Math.min(remainTime, 100);
        while (sleepTime > 0) {
            try {
                Thread.sleep(sleepTime);
                remainTime = remainTime - 100;
                sleepTime = Math.min(remainTime, 100);
                checkStatus();
            } catch (InterruptedException e) {
                stop();
                break;
            }
        }
    }

    public void await() {
        await(0);
    }

    public synchronized void await(long ms) {
        long currPauseTime = pauseTime;
        pauseTime = ms;

        if (currPauseTime > 0) {
            // 当前正处于短暂停状态，则跳过当前暂停，执行新的暂停
            notifyAll();
        } else if (currPauseTime < 0) {
            // 处于正常状态，则暂停并等待
            checkStatus();
        }
    }

    public synchronized void resume() {
        pauseTime = -1;
        notifyAll();
    }

    // 其他线程告诉当前任务要暂停了
    public synchronized void forcePause() {
        if (forcePaused) return;
        forcePaused = true;
        for (ITaskListener l : listeners) if (l != null) l.onPauseChanged(this, true);
    }

    public synchronized void forceResume() {
        if (!forcePaused) return;
        forcePaused = false;
        notifyAll();
        for (ITaskListener l : listeners) if (l != null) l.onPauseChanged(this, false);
    }


    public boolean isDebug() {
        return debug;
    }

    public void setDebug(boolean debug) {
        this.debug = debug;
    }

    public void setFuture(Future<?> future) {
        this.future = future;
    }

    private static class TaskContext {
        private final Task task;
        private final Action startAction;

        private boolean interrupt = false;

        public TaskContext(Task task, Action startAction) {
            this.task = task;
            this.startAction = startAction;
        }

        public void setInterrupt(boolean interrupt) {
            this.interrupt = interrupt;
        }

        public boolean isInterrupt() {
            return interrupt;
        }

        public Task getTask() {
            return task;
        }

        public Action getStartAction() {
            return startAction;
        }
    }
}
