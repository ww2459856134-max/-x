package top.bogey.touch_tool.service;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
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

    private boolean cacheLog = false;
    private final List<LogInfo> cacheLogList = new ArrayList<>();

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
        RunResultSaver.getInstance().beginRun(task.getId());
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

            task.execute(this, startAction, result -> {
                if (result) listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onStart(this));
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
            interrupt = true;
            listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onFinish(this));
        }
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
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onExecute(this, action, progress));

        if (targetActionId != null && targetActionId.equals(action.getId())) {
            targetReached = true;
        }

        StartAction startAction = getStartAction();
        if (startAction == null || startAction.stop(this)) stop();
        else checkStatus();
    }

    public void addCalculateProgress(Action action) {
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onCalculate(this, action));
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

    public void addDebugLog(Action action, int stackOption) {
        if (action instanceof InnerStartAction) return;
        if (debug) addLog(new LogInfo(new ActionLog(progress + 1, getTask(), action, stackOption != 0)), stackOption);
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
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPauseChanged(this, true));
    }

    public synchronized void forceResume() {
        if (!forcePaused) return;
        forcePaused = false;
        notifyAll();
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPauseChanged(this, false));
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
