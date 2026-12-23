package top.bogey.touch_tool.rust;

import java.util.concurrent.atomic.AtomicBoolean;

import top.bogey.touch_tool.bean.action.start.InnerStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.utils.GsonUtil;
import uniffi.touch_tool_core.FfiRunSummary;
import uniffi.touch_tool_core.TaskHandle;

/**
 * Rust 引擎管理器（第九刀）：双引擎共存的总闸。
 * <p>
 * 接管条件（三道闸全过才由 Rust 引擎执行，否则原路走 Java 引擎）：
 * 1. 全局开关 SettingSaver.TASK_RUST_ENGINE 打开（设置页手动开启，默认关）；
 * 2. 原生库 libtouch_tool_core.so 加载成功；
 * 3. 冒烟自检通过（内置最小任务真实跑一遍：解析 → 转换 → 执行 → 汇总）。
 * <p>
 * 逐任务再加一道闸：loadTask 转换报告 unsupported 非空（任务含 Rust 引擎未支持的动作）
 * 时同样回退 Java，绝不带病执行。
 * <p>
 * 线程模型：懒加载 + 懒自检，结果缓存。设置页用 {@link #describe()} 展示状态，
 * 任务线程用 {@link #shouldUseRust}（必要时同步等一次自检，毫秒级，仅一次）。
 */
public final class RustEngineManager {
    private static final String TAG = "RustEngineManager";

    /**
     * 冒烟任务：开始 → 日志 两卡最小链。跑通即证明：分享码/JSON 解析、动作转换、
     * FFI 回调、执行循环、变量汇总全链路可用。
     */
    private static final String SMOKE_TASK_SOURCE = """
            {
              "id": "rust-engine-smoke",
              "title": "Rust 引擎自检",
              "flag": 0,
              "actionManager": {
                "actions": [
                  { "id": "smoke-start", "type": "MANUAL_START", "pins": [
                    { "id": "smoke-e", "value": { "type": "BOOLEAN", "value": true } },
                    { "id": "smoke-out", "out": true, "value": { "type": "EXECUTE" },
                      "links": { "smoke-log-in": "smoke-log" } }
                  ] },
                  { "id": "smoke-log", "type": "LOG", "pins": [
                    { "id": "smoke-log-in", "value": { "type": "STRING", "value": "rust-engine-smoke-ok" } }
                  ] }
                ]
              },
              "taskManager": { "tasks": [] },
              "variableManager": { "vars": [] }
            }
            """;

    private static volatile Boolean libLoaded = null;
    private static volatile Boolean smokePassed = null;
    private static final AtomicBoolean smokeRunning = new AtomicBoolean(false);

    private RustEngineManager() {
    }

    /** 原生库是否加载成功（懒加载，结果缓存） */
    public static boolean libLoaded() {
        Boolean loaded = libLoaded;
        if (loaded != null) return loaded;
        synchronized (RustEngineManager.class) {
            if (libLoaded != null) return libLoaded;
            try {
                System.loadLibrary("touch_tool_core");
                libLoaded = true;
            } catch (Throwable t) {
                android.util.Log.w(TAG, "libtouch_tool_core.so 加载失败：" + t.getMessage());
                libLoaded = false;
            }
            return libLoaded;
        }
    }

    /**
     * 冒烟自检（结果缓存）：解析内置最小任务 → 执行 → 校验汇总。
     * 阻塞调用，任务线程/设置页后台线程调用均可；多线程并发时只跑一次。
     */
    public static boolean ensureReady() {
        if (!libLoaded()) return false;
        Boolean passed = smokePassed;
        if (passed != null) return passed;
        if (!smokeRunning.compareAndSet(false, true)) {
            // 另一个线程正在自检：等它出结果（毫秒级）
            while (smokePassed == null) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return false;
                }
            }
            return smokePassed;
        }
        try {
            smokePassed = smokeTest();
        } catch (Throwable t) {
            android.util.Log.w(TAG, "Rust 引擎冒烟自检异常：" + t.getMessage());
            smokePassed = false;
        } finally {
            smokeRunning.set(false);
        }
        return smokePassed;
    }

    private static boolean smokeTest() {
        TaskHandle handle = loadTask(SMOKE_TASK_SOURCE);
        if (handle == null) return false;
        try {
            FfiRunSummary summary = handle.run(top.bogey.touch_tool.rust.RustSmokeHost.INSTANCE);
            return summary != null && summary.getUnsupported().isEmpty();
        } finally {
            closeQuietly(handle);
        }
    }

    /** 当前引擎状态描述（设置页展示用） */
    public static String describe() {
        if (!libLoaded()) return "原生库缺失（需将 libtouch_tool_core.so 放入 jniLibs 后重启）";
        Boolean passed = smokePassed;
        if (passed == null) {
            return "未自检（打开开关时自动检测）";
        }
        return passed ? "自检通过，可用于任务执行" : "自检未通过，任务将回退 Java 引擎";
    }

    /**
     * 本次任务是否由 Rust 引擎接管。判定顺序：开关 → 内部启动豁免 → 自检。
     * 全程无副作用，可安全用于分发判断。
     */
    public static boolean shouldUseRust(Task task, StartAction startAction) {
        if (!SettingSaver.TASK_RUST_ENGINE.get()) return false;
        if (task == null || startAction == null) return false;
        // 并行分支 / 子任务内部启动不接管：Rust 引擎只接管顶层任务的一次完整运行
        if (startAction instanceof InnerStartAction) return false;
        return ensureReady();
    }

    /**
     * 加载任务源（Task JSON / 分享码）为可运行句柄。
     * 解析/转换失败返回 null（回退决策由调用方做）。
     */
    public static TaskHandle loadTask(String source) {
        try {
            return uniffi.touch_tool_core.Touch_tool_coreKt.loadTask(source);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "loadTask 失败：" + t.getMessage());
            return null;
        }
    }

    /** 任务源 JSON（GsonUtil.toJson(task) 产物可直入） */
    public static TaskHandle loadTask(Task task) {
        if (task == null) return null;
        return loadTask(GsonUtil.toJson(task));
    }

    public static void closeQuietly(TaskHandle handle) {
        if (handle == null) return;
        try {
            handle.close();
        } catch (Throwable ignored) {
        }
    }
}
