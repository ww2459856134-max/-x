package top.bogey.touch_tool.utils;

import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import top.bogey.touch_tool.utils.thread.TaskQueue;
import top.bogey.touch_tool.utils.thread.TaskThreadPoolExecutor;

public class ThreadUtil {
    private static final ExecutorService executorService = new TaskThreadPoolExecutor(2, 10, 60, TimeUnit.SECONDS, new TaskQueue<>(10));
    private static final ExecutorService taskService = new TaskThreadPoolExecutor(5, 30, 60, TimeUnit.SECONDS, new TaskQueue<>(20));

    // 并行执行动作的分支专用池（性能优化 #4）：父任务在共享任务池的线程里阻塞等分支完成，
    // 分支若也排队同一个池，嵌套/并发场景下线程会全被"等待中的父任务"占满，
    // 队列里的分支永远轮不上（P1-1 死锁的根因）。分支走独立池后父与子互不抢桌。
    private static final ExecutorService branchService = new TaskThreadPoolExecutor(10, 16, 60, TimeUnit.SECONDS, new TaskQueue<>(20));

    // 发出即忘的辅助线程，调用方（删标签、自动备份、导入模型、整理布局等）不关心结果，
    // 池满时这里兜住拒绝异常，只记日志，不让它把 UI 线程炸掉
    public static void execute(Runnable runnable) {
        try {
            executorService.execute(runnable);
        } catch (RejectedExecutionException e) {
            Log.e("TAG", "execute: 线程池已满，任务未能提交", e);
        }
    }

    public static ExecutorService getExecutorService() {
        return executorService;
    }

    public static Future<?> submitTask(Runnable runnable) {
        return taskService.submit(runnable);
    }

    /** 并行执行动作的分支任务专用提交入口，池满时返回 null（调用方按启动失败处理） */
    public static Future<?> submitBranchTask(Runnable runnable) {
        try {
            return branchService.submit(runnable);
        } catch (RejectedExecutionException e) {
            Log.e("TAG", "submitBranchTask: 分支线程池已满，任务未能提交", e);
            return null;
        }
    }

    /** 内存诊断：三个业务线程池的「活跃/待办/峰值」一行汇总。 */
    public static String poolStats() {
        StringBuilder sb = new StringBuilder();
        java.util.concurrent.ThreadPoolExecutor[] pools = {
                (java.util.concurrent.ThreadPoolExecutor) executorService,
                (java.util.concurrent.ThreadPoolExecutor) taskService,
                (java.util.concurrent.ThreadPoolExecutor) branchService};
        String[] names = {"辅助池", "任务池", "分支池"};
        for (int i = 0; i < pools.length; i++) {
            java.util.concurrent.ThreadPoolExecutor p = pools[i];
            if (i > 0) sb.append("  ");
            sb.append(names[i]).append(" ").append(p.getActiveCount()).append("/").append(p.getQueue().size()).append("/").append(p.getMaximumPoolSize());
        }
        return sb.toString();
    }
}