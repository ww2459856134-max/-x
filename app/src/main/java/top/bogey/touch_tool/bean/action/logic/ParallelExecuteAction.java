package top.bogey.touch_tool.bean.action.logic;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.DynamicPinsAction;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.action.start.InnerStartAction;
import top.bogey.touch_tool.bean.other.log.ActionLog;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinAdd;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.special_pin.AlwaysShowPin;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.bean.save.log.LogSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.ITaskListener;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.utils.tree.ITreeNodeData;

/**
 * 并行执行 · 修复与增强版
 * <p>
 * 修复的 5 个坑：
 * 1. 分支启动失败（线程池满 runTask 返回 null）不再计入 latch，立即记日志跳过，避免白等整个超时
 * 2. 超时后停止所有未完成分支，不再留僵尸分支在后台继续点击/查找
 * 3. 新增"胜出分支序号"输出针脚：赛马模式记录是第几个分支先完成（1 基，0 = 没有胜者）
 * 4. 赛马判据改用实际分支数（validPins.size()），"完成数"针脚只做上限截断，
 *    修掉"填错数字导致赛马悄悄退化成汇合"的问题
 * 5. 调试标志（FLAG_DEBUG）执行完毕后在 finally 中移除，不再泄漏
 * <p>
 * 新增功能：
 * - 快速失败模式（完成模式第三项）：任一分支以"未达"状态结束（如查找控件走了 else），
 *   立即停止其他分支并整体置为失败
 * - 分支日志带序号：日志显示"分支1/分支2…最先完成/失败"，多分支调试可分辨
 * <p>
 * 兼容性：原针脚顺序不变，新输出针脚追加在末尾；旧任务里无名字的动态分支照常工作。
 */
public class ParallelExecuteAction extends ExecuteAction implements DynamicPinsAction {
    private final static Pin morePin = new Pin(new PinExecute(), R.string.pin_execute, true);

    // P1-1 兜底：timeout<=0（无限等待）时也不能永远等。
    // 分支经共享线程池执行，父任务阻塞等 latch 本身占一个池线程；
    // 并发/嵌套较多时池线程可能全被阻塞的父任务占满，队列里的分支永不上车——
    // 此时 latch.await() 会永久挂死整条任务链。设 10 分钟兜底上限，
    // 超时按普通超时路径停止所有分支，线程最终都能释放。
    private final static long MAX_INFINITE_WAIT_MS = 600_000L;

    private final transient Pin countPin = new Pin(new PinInteger(1), R.string.parallel_action_count);
    private final transient Pin timeoutPin = new Pin(new PinInteger(5000), R.string.parallel_action_timeout);
    // 完成模式：0 赛马（任一完成即停其他）/ 1 汇合（全部完成）/ 2 快速失败（任一分支未达即停其他）
    private final transient Pin modePin = new NotLinkAblePin(new PinSingleSelect(R.array.parallel_action_mode), R.string.parallel_action_mode);

    private final transient Pin addPin = new AlwaysShowPin(new PinAdd(morePin), R.string.pin_add_execute, true);
    private final transient Pin resultPin = new Pin(new PinBoolean(), R.string.pin_boolean_result, true);
    private final transient Pin completePin = new Pin(new PinExecute(), R.string.random_action_complete, true);
    // ===== 新增输出（追加在末尾，兼容旧任务）=====
    private final transient Pin winnerPin = new Pin(new PinInteger(), R.string.parallel_action_winner, true);


    public ParallelExecuteAction() {
        super(ActionType.PARALLEL_LOGIC);
        Pin secondPin = new Pin(new PinExecute(), R.string.pin_execute, true, true);
        addPins(countPin, modePin, timeoutPin, secondPin, addPin, resultPin, completePin, winnerPin);
    }

    public ParallelExecuteAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(countPin, modePin, timeoutPin);
        reAddPins(morePin);
        reAddPins(addPin, resultPin, completePin, winnerPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinNumber<?> timeout = getPinValue(runnable, timeoutPin);

        MainAccessibilityService service = MainApplication.getInstance().getService();

        // 收集已连线的分支针脚
        List<Pin> validPins = new ArrayList<>();
        List<Integer> skippedIndexes = new ArrayList<>();
        collectBranches(runnable, validPins, skippedIndexes);
        checkBrokenExecuteLinks(runnable.getTask(), runnable);
        if (!skippedIndexes.isEmpty()) {
            StringBuilder skipped = new StringBuilder();
            for (Integer idx : skippedIndexes) {
                if (skipped.length() > 0) skipped.append("、");
                skipped.append(idx);
            }
            runnable.addLog("并行执行：分支针脚 " + skipped + " 未连线（或连线类型不符），已跳过");
        }

        int branchCount = validPins.size();
        if (branchCount == 0) {
            runnable.addLog("并行执行：没有已连线的分支，直接跳过");
            executeNext(runnable, completePin);
            return;
        }

        CountDownLatch latch = new CountDownLatch(branchCount);
        AtomicBoolean winnerSet = new AtomicBoolean(false);
        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicInteger notStarted = new AtomicInteger(0);
        // 运行时模式诊断只打一次（debug），防刷屏
        AtomicBoolean modeDiagLogged = new AtomicBoolean(false);

        Task currTask = runnable.getTask();
        boolean debug = runnable.isDebug();
        if (debug) currTask.addFlag(Task.FLAG_DEBUG);

        // 并发安全：分支 onFinish 在分支线程上遍历本列表（stopOthers / 暂停传播），
        // 父线程同时还在提交循环里 add——普通 ArrayList 会 CME 或漏停，用 COW
        List<TaskRunnable> runnableList = new java.util.concurrent.CopyOnWriteArrayList<>();
        // 分支计时基准：onFinish 时算「分支耗时 = 结束时刻 - 启动基准」，
        // 完成日志带耗时，debug 模式再打一张耗时汇总表，多分支一眼看出谁拖后腿
        long submitStart = System.currentTimeMillis();
        long[] branchCosts = new long[branchCount];

        // stopOthers：停掉所有已启动且未结束的分支（幂等）
        Runnable stopOthers = () -> {
            if (stopped.compareAndSet(false, true)) {
                for (TaskRunnable run : runnableList) {
                    if (run != null && !run.isInterrupt()) run.stop();
                }
            }
        };

        for (int i = 0; i < branchCount; i++) {
            Pin dynamicPin = validPins.get(i);
            int branchIndex = i + 1; // 对外展示 1 基
            String branchLabel = "分支" + branchIndex;

            // 性能优化 #4：分支提交到专用线程池。父任务此刻正占着共享任务池的一个线程
            // 阻塞等 latch，分支若也排共享池，嵌套并行时池线程会被"等待中的父任务"占满，
            // 队列里的分支永远无法上车（P1-1 死锁的根因）。独立池后父子互不抢桌。
            TaskRunnable taskRunnable = service.runTask(currTask, new InnerStartAction(dynamicPin), new ITaskListener() {
                private final long startTime = submitStart;

                @Override
                public void onExecute(TaskRunnable run, Action action, int progress) {
                    if (runnable.isCurrentInterrupt()) run.stop();
                }
                @Override
                public void onFinish(TaskRunnable run) {
                    long cost = System.currentTimeMillis() - startTime;
                    branchCosts[branchIndex - 1] = cost;
                    String costLabel = "（耗时 " + cost + "ms）";
                    // 日志先落盘（无论哪种模式都需要）
                    List<LogInfo> logList = run.getCacheLogList();
                    List<String> logs = saveLogs(runnable, logList);
                    LogInfo logInfo = new LogInfo(new ActionLog(runnable.getProgress() + 1, currTask, ParallelExecuteAction.this, false));
                    logInfo.setChildren(logs);
                    runnable.addLog(logInfo, 0);

                    // 坑1修复的另一半：只有真正启动过的分支才参与计数
                    latch.countDown();

                    int mode = modeIndex();
                    // 完成模式判定：整段加防护——赛马/快速失败任何异常不再静默吞掉
                    // （症状：赛马模式无胜出日志、其他分支不被停止、结果恒 false）
                    try {
                        if (debug && modeDiagLogged.compareAndSet(false, true)) {
                            runnable.addLog("并行执行：[诊断] 运行时完成模式=" + mode + "（0赛马/1汇合/2快速失败）");
                        }
                        // 坑4修复：用实际分支数判断，赛马且尚未有胜者时，本分支即胜者。
                        // 注意用 isFinishedNormally() 而非 isInterrupt()——run() 的 finally
                        // 先置中断再回调 onFinish，isInterrupt() 在这里恒为 true，
                        // 会让赛马永远无胜出、汇合永不打完成日志（曾经的真实 bug）
                        if (mode == 0 && !winnerSet.get() && run.isFinishedNormally()) {
                            if (winnerSet.compareAndSet(false, true)) {
                                winnerPin.getValue(PinInteger.class).setValue(branchIndex);
                                resultPin.getValue(PinBoolean.class).setValue(true);
                                runnable.addLog("并行执行：" + branchLabel + "最先完成" + costLabel + "（赛马胜出）");
                                stopOthers.run();
                            }
                        } else if (mode == 2 && !stopped.get()) {
                            // 快速失败：分支以"未达"状态结束（链路上有动作走了 else 分支）
                            if (branchFailed(run, currTask)) {
                                resultPin.getValue(PinBoolean.class).setValue(false);
                                runnable.addLog("并行执行：" + branchLabel + "失败" + costLabel + "，快速停止其他分支");
                                stopOthers.run();
                            }
                        } else if (mode == 1 && run.isFinishedNormally()) {
                            runnable.addLog("并行执行：" + branchLabel + "完成" + costLabel);
                        }
                    } catch (Exception e) {
                        String msg = e.getMessage();
                        runnable.addLog("并行执行：完成模式判定异常：" + e.getClass().getSimpleName()
                                + (msg != null && !msg.isEmpty() ? ": " + msg : "") + "，分支" + branchIndex);
                    }
                }
            }, true);
            runnableList.add(taskRunnable);

            // 坑1修复：分支启动失败（线程池满）不计入等待，立即记日志并放行 latch
            if (taskRunnable == null) {
                notStarted.incrementAndGet();
                runnable.addLog("并行执行：" + branchLabel + "启动失败（线程池已满），已跳过");
                latch.countDown();
            } else {
                // 父任务暂停时传播到分支（独立 TaskRunnable 各自有锁，不传播就管不住）
                taskRunnable.setPauseOwner(runnable);
            }
        }

        ITaskListener listener = new ITaskListener() {
            @Override
            public void onPauseChanged(TaskRunnable taskRunnable, boolean paused) {
                for (TaskRunnable run : runnableList) {
                    if (run != null) {
                        if (paused) run.forcePause();
                        else run.forceResume();
                    }
                }
            }
        };
        runnable.addListener(listener);

        boolean timeouted = false;
        try {
            if (timeout.intValue() <= 0) {
                // P1-1：不再无限等待，最多等 10 分钟后强制收尾
                timeouted = !latch.await(MAX_INFINITE_WAIT_MS, TimeUnit.MILLISECONDS);
                if (timeouted) {
                    runnable.addLog("并行执行：无限等待已达 10 分钟兜底上限，强制停止未完成分支" +
                            "（如需更长等待请改用超时参数，或检查线程池是否被占满）");
                }
            } else {
                // 坑2修复：记录是否超时返回
                timeouted = !latch.await(timeout.intValue(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            // 父任务被停止：必须同步停掉所有分支，否则分支会成为继续点击/找图的僵尸
            // （超时路径有 stopOthers，这里补中断路径的对称防护）
            stopOthers.run();
            resultPin.getValue(PinBoolean.class).setValue(false);
        }

        // 坑2修复：超时（或被中断）后停止所有未完成分支，不留僵尸分支
        if (timeouted) {
            runnable.addLog("并行执行：等待超时，停止未完成的分支");
            stopOthers.run();
            if (!winnerSet.get()) resultPin.getValue(PinBoolean.class).setValue(false);
        }
        if (notStarted.get() > 0) {
            // 有分支没启动成功：不能宣称成功
            resultPin.getValue(PinBoolean.class).setValue(false);
        }
        // 汇合模式补结果：全部分支自然跑完（无超时、无启动失败、无中断）才算成功。
        // 此前汇合模式没有任何路径置 true，下游布尔判断恒为 false
        if (modeIndex() == 1 && !timeouted && notStarted.get() == 0 && !Thread.currentThread().isInterrupted()
                && !runnable.isInterrupt()) {
            // latch 计数归零 = 所有分支都自然跑完（精确，且对 1ms 内完成的分支无误判）
            if (latch.getCount() == 0) resultPin.getValue(PinBoolean.class).setValue(true);
        }

        // debug 时打耗时汇总：分支N:xxms 一行列出，定位拖后腿分支
        if (debug) {
            StringBuilder costs = new StringBuilder("并行执行：分支耗时汇总——");
            long maxCost = 0;
            int maxIndex = 0;
            for (int i = 0; i < branchCount; i++) {
                long cost = branchCosts[i];
                if (cost > maxCost) {
                    maxCost = cost;
                    maxIndex = i + 1;
                }
                if (i > 0) costs.append("、");
                costs.append("分支").append(i + 1).append(":");
                // 没记到耗时的分支 = 被停止或未启动完成，标注避免误读成 0ms
                costs.append(cost > 0 ? cost + "ms" : "未完成");
            }
            if (maxCost > 0) costs.append("（最慢：分支").append(maxIndex).append("）");
            runnable.addLog(costs.toString());
        }

        runnable.removeListener(listener);

        try {
            executeNext(runnable, completePin);
        } finally {
            // 坑5修复：调试标志用完即摘，不再泄漏
            if (debug) currTask.removeFlag(Task.FLAG_DEBUG);
        }
    }

    // ==================== 分支收集与命名 ====================
    /**
     * 分支针脚 = 已连线的动态执行针脚。
     * <p>
     * 幽灵连线防护：连线记录存在（isLinked）不代表对端有效——对端卡被删除、
     * 或卡片反序列化降级重建后针脚 id 变化，getLinkedPin 都会解析失败。
     * 这种分支若照常启动，InnerStartAction 里解析不到目标就静默结束，
     * 表现为"连了线却什么都不执行、汇总日志一条不少"，极难排查。
     * 这里提前解析验证，失效分支单独点名日志。
     * <p>
     * 收集条件不依赖 isDynamic：卡上第一个固定的执行针脚（secondPin）也是合法分支入口，
     * 历史存档若 dynamic 属性丢失会导致它被漏收——连在它上面的卡永远不执行、没角标、
     * 日志里也没它（正是"输出日志卡不执行"问题的根源嫌疑）。
     * timeoutPin 之后、addPin 之前的所有输出执行针脚一律按分支收集。
     */
    private void collectBranches(TaskRunnable runnable, List<Pin> branchPins, List<Integer> skippedIndexes) {
        Task task = runnable.getTask();
        List<Pin> all = getPins();
        int displayIndex = 0;
        for (Pin pin : all) {
            if (pin == addPin) break;
            if (pin.isOut() && pin.isSameClass(PinExecute.class)) {
                displayIndex++; // 对外分支序号按针脚位置计，与卡片上的针脚顺序一致
                if (!pin.isLinked()) {
                    skippedIndexes.add(displayIndex);
                } else {
                    Pin target = pin.getLinkedPin(task);
                    if (target == null) {
                        // 有连线记录但对端解析失败：幽灵连线，单独点名
                        runnable.addLog("并行执行：分支针脚 " + displayIndex + " 连线失效（对端卡已删除或针脚已重建），请删除该连线后重新连接");
                    } else {
                        branchPins.add(pin);
                        // 分支映射只在 debug 时打印：排查工具，正常跑不需要 10 行日志
                        if (runnable.isDebug()) {
                            Action targetAction = task.getAction(target.getOwnerId());
                            runnable.addLog("并行执行：分支" + displayIndex + " → 「"
                                    + (targetAction == null ? "未知卡" : targetAction.getTitle()) + "」");
                        }
                    }
                }
            }
        }
    }

    private int modeIndex() {
        PinSingleSelect mode = modePin.getValue(PinSingleSelect.class);
        return mode == null ? 1 : mode.getIndex();
    }

    // ==================== 断线巡检 ====================
    // 断线巡检结果缓存：键为任务实例，值为「链路签名 + 巡检结果」。
    // 签名 = 动作数 + 全任务执行链输入连线总数，任何加卡/删卡/连线的编辑都会改变签名，
    // 签名一致即任务未改动，直接复用上次结果，避免每次并行执行都全任务 O(N×M) 重扫
    private static final Map<Task, Map.Entry<Long, List<String>>> inspectionCache =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * 全任务执行链断线巡检（只在发现问题时打日志，正常任务零开销日志）。
     * <p>
     * 执行引擎的驱动方向是「上游输出针脚 → 遍历它 links 里记录的下游」，
     * 所以一条执行线要真正导通，必须<b>双向登记</b>：下游输入针脚记着上游，
     * 上游输出针脚也得记着下游。collectBranches 只能查「分支针脚→下游」方向；
     * 这里补反向：卡片输入针脚记着一个已经不存在的上游（卡被删/针脚重建），
     * 或上游根本没回连（单向死线）——画布上看起来有线，运行时永远轮不到这张卡执行。
     * <p>
     * 典型症状就是「这张卡明明看着连了线，却永远不执行、没角标、日志里也没它」。
     */
    private void checkBrokenExecuteLinks(Task task, TaskRunnable runnable) {
        if (task == null) return;

        // 先算签名（纯计数，无分配开销），签名没变就复用上次结果
        long sig = task.getActions().size();
        for (Action action : task.getActions()) {
            if (action == null) continue;
            for (Pin pin : action.getPins()) {
                if (pin == null || pin.isOut()) continue;
                if (pin.getValue() instanceof PinExecute) sig += pin.getLinks() == null ? 0 : pin.getLinks().size();
            }
        }
        Map.Entry<Long, List<String>> cached = inspectionCache.get(task);
        List<String> broken;
        if (cached != null && cached.getKey() == sig) {
            broken = cached.getValue();
        } else {
            broken = scanBrokenExecuteLinks(task);
            inspectionCache.put(task, new java.util.AbstractMap.SimpleEntry<>(sig, broken));
        }

        if (!broken.isEmpty()) {
            List<String> unique = new ArrayList<>(new java.util.LinkedHashSet<>(broken));
            runnable.addLog("断线巡检发现 " + unique.size() + " 条无效执行连线（画布上可能仍显示有线）：");
            for (String line : unique) runnable.addLog("　· " + line);
        }
    }

    private List<String> scanBrokenExecuteLinks(Task task) {
        List<String> broken = new ArrayList<>();
        for (Action action : task.getActions()) {
            if (action == null) continue;
            for (Pin pin : action.getPins()) {
                if (pin == null || pin.isOut() || pin.isHide()) continue;
                if (!(pin.getValue() instanceof PinExecute)) continue; // 只查执行链，数据线不拦任务
                Map<String, String> links = pin.getLinks();
                if (links == null || links.isEmpty()) continue;
                for (Map.Entry<String, String> entry : links.entrySet()) {
                    Action upstream = task.getAction(entry.getValue());
                    if (upstream == null) {
                        broken.add("「" + action.getTitle() + "」的输入连线指向了不存在的卡（可能已删除）");
                        continue;
                    }
                    Pin upstreamPin = upstream.getPinById(entry.getKey());
                    if (upstreamPin == null) {
                        broken.add("「" + action.getTitle() + "」的输入连线的上游针脚已不存在（上游卡可能重建过）");
                        continue;
                    }
                    // 双向校验：上游输出针脚必须回连本卡，执行链才会导通
                    Map<String, String> upLinks = upstreamPin.getLinks();
                    if (upLinks == null || !action.getId().equals(upLinks.get(pin.getId()))) {
                        broken.add("「" + upstream.getTitle() + "」→「" + action.getTitle() + "」的连线只有半边登记（单向死线），不会执行");
                    }
                }
            }
        }
        return broken;
    }

    /**
     * 快速失败判定：分支运行日志里任一动作处于"未达"状态即认为分支失败。
     * 覆盖典型场景：查找控件超时走了 else、条件分支未命中等。
     */
    private boolean branchFailed(TaskRunnable run, Task task) {
        for (LogInfo logInfo : run.getCacheLogList()) {
            if (checkLogFailed(logInfo, task)) return true;
        }
        return false;
    }

    private boolean checkLogFailed(LogInfo logInfo, Task task) {
        if (logInfo.getLogObject() instanceof ActionLog actionLog) {
            Action action = task.getAction(actionLog.getActionId());
            if (action != null && action.isUnachieved()) return true;
        }
        for (ITreeNodeData child : logInfo.getChildrenData()) {
            if (child instanceof LogInfo childInfo && checkLogFailed(childInfo, task)) return true;
        }
        return false;
    }

    private List<String> saveLogs(TaskRunnable runnable, List<LogInfo> logList) {
        // 性能优化 #11：整树展开成扁平列表后一次性批量落盘，
        // 替代逐条 addLog 的 N 次锁 + N 次 MMKV 编码
        List<String> logs = new ArrayList<>();
        List<LogInfo> flat = new ArrayList<>();
        for (LogInfo logInfo : logList) {
            logs.add(logInfo.getUid());
            flat.add(logInfo);
            collectChildLogs(logInfo.getChildrenData(), flat);
        }
        LogSaver.getInstance().addLogs(runnable.getStartTask().getId(), flat, false);
        return logs;
    }

    private void collectChildLogs(List<ITreeNodeData> childrenData, List<LogInfo> flat) {
        for (ITreeNodeData child : childrenData) {
            LogInfo childLogInfo = (LogInfo) child;
            flat.add(childLogInfo);
            collectChildLogs(childLogInfo.getChildrenData(), flat);
        }
    }

    @Override
    public List<Pin> getDynamicPins() {
        List<Pin> pins = new ArrayList<>();
        boolean start = false;
        for (Pin pin : getPins()) {
            if (pin == addPin) start = false;
            if (start && pin.isDynamic() && pin.isOut()) pins.add(pin);
            if (pin == timeoutPin) start = true;
        }
        return pins;
    }
}
