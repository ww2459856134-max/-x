package top.bogey.touch_tool.rust;

import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.TaskRunnable;
import uniffi.touch_tool_core.FfiRunSummary;
import uniffi.touch_tool_core.FfiUnsupported;
import uniffi.touch_tool_core.FfiVar;
import uniffi.touch_tool_core.TaskHandle;

/**
 * Rust 引擎执行桥（第九刀）：TaskRunnable.run() 分发到这里的任务由 Rust 引擎完整执行。
 * <p>
 * 回退纪律（绝不带病执行）：
 * - 加载/转换失败（分享码不识别、JSON 不合法）：无任何副作用，原路回退 Java 引擎；
 * - 转换报告 unsupported 非空（任务含 Rust 引擎未支持的动作类型）：不执行，回退 Java 引擎；
 * - 执行中途异常：不回退重跑（避免动作重复执行的副作用），记日志后收尾。
 * <p>
 * 日志对齐：执行轨迹逐行写任务日志树（LogSaver），与 Java 引擎日志同视图。
 */
public final class RustEngineBridge {

    private RustEngineBridge() {
    }

    /** TaskRunnable.run() 的 Rust 分发入口。本方法返回即代表本次运行结束。 */
    public static void runWithRust(TaskRunnable runnable) {
        Task task = runnable.getStartTask();

        // ---- 第一道闸：加载与转换（不执行，无副作用，失败可安全回退）----
        TaskHandle handle;
        try {
            handle = RustEngineManager.loadTask(task);
        } catch (Throwable e) {
            runnable.addRustLog("Rust 引擎加载任务失败，回退 Java 引擎：" + e.getMessage());
            runnable.runJava();
            return;
        }
        if (handle == null) {
            runnable.addRustLog("Rust 引擎无法解析该任务，回退 Java 引擎");
            runnable.runJava();
            return;
        }
        if (!handle.unsupportedActions().isEmpty()) {
            StringBuilder sb = new StringBuilder("任务含 Rust 引擎未支持的动作（");
            boolean first = true;
            for (FfiUnsupported u : handle.unsupportedActions()) {
                if (!first) sb.append("、");
                sb.append(u.getTypeName()).append("×").append(u.getCount());
                first = false;
            }
            sb.append("），回退 Java 引擎");
            runnable.addRustLog(sb.toString());
            RustEngineManager.closeQuietly(handle);
            runnable.runJava();
            return;
        }

        // ---- 第二道闸通过：接管本次运行（周边流程与 Java 路径完全一致）----
        runnable.prepareRun();
        long begin = System.currentTimeMillis();
        try {
            runnable.fireOnStart();
            runnable.setRustStopHook(handle::stop);

            FfiRunSummary summary = handle.run(new TouchHostPlatform(runnable::addRustLog));

            // 执行轨迹逐行落任务日志树（引擎侧 trace 只收集不外发，统一在此落盘）
            for (String line : summary.getTrace()) {
                runnable.addRustLog(line);
            }

            long cost = System.currentTimeMillis() - begin;
            runnable.addRustLog("Rust 引擎执行完成，耗时 " + cost + "ms");

            StringBuilder vars = new StringBuilder();
            for (FfiVar v : summary.getVariables()) {
                if (vars.length() > 0) vars.append("  ");
                vars.append(v.getName()).append(" = ").append(v.getValue());
            }
            if (vars.length() > 0) runnable.addRustLog("变量终值：" + vars);

        } catch (Throwable e) {
            // 执行中途异常不回退重跑：动作可能已执行了一半，重跑会重复副作用
            runnable.addRustLog("Rust 引擎执行异常：" + e.getMessage());
        } finally {
            runnable.setRustStopHook(null);
            RustEngineManager.closeQuietly(handle);
            runnable.finishRust();
        }
    }
}
