package top.bogey.touch_tool.bean.save.task;

import android.os.Handler;
import android.os.Looper;

import com.google.gson.annotations.SerializedName;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.tencent.mmkv.MMKV;

import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.utils.GsonUtil;

public class TaskSave {
    /** 编辑防抖：密集编辑时合并落盘，避免每次操作都全量 Gson 序列化整任务树（第七轮 P2-1） */
    private static final long SAVE_DELAY_MS = 300;
    /** 防抖最长等待：持续编辑时也要保证最迟这么久落盘一次，限制崩溃丢数据窗口 */
    private static final long SAVE_MAX_WAIT_MS = 2000;

    @SerializedName("mmkv")
    private final MMKV mmkv;
    @SerializedName("key")
    private final String key;

    @SerializedName("task")
    private volatile Task task;
    @SerializedName("time")
    private long time = System.currentTimeMillis();

    // transient：不参与 Gson 序列化，反序列化后由懒加载重建
    private transient Handler saveHandler = null;
    private transient long pendingSince = 0;
    private transient long lastEncodeTime = 0;

    public TaskSave(MMKV mmkv, String key) {
        this.mmkv = mmkv;
        this.key = key;
    }

    public TaskSave(MMKV mmkv, Task task) {
        this.mmkv = mmkv;
        this.key = task.getId();
        setTask(task);
    }

    public synchronized Task getTask() {
        if (task == null) {
            task = readAndMigrate(false);
        }
        time = System.currentTimeMillis();
        return task;
    }

    /**
     * 后台预热：把首次解析挪到后台线程，主线程后续 getTask() 直接命中缓存。
     * 与 getTask() 共用同一把锁，两线程并发时不会把同一份 JSON 解析两遍。
     */
    public synchronized void preload() {
        if (task != null) return;
        Task parsed = readAndMigrate(false);
        if (parsed != null) task = parsed;
    }

    public Task getOriginTask() {
        return readAndMigrate(true);
    }

    /**
     * 读出并迁移任务。
     * <p>
     * 老逻辑是直接 {@code GsonUtil.getAsObject(json, Task.class, null)}，解析失败静默返回 null，
     * 迁移过程中抛异常也不会留下痕迹。这里补三件事：
     * 1. 迁移前把原始内容备份到独立命名空间（迁移代码本身也可能有 bug）；
     * 2. 迁移后回写，避免每次启动重复迁移；
     * 3. 迁移失败时用备份回滚，并降级成"按原样解析"，保证用户至少还能打开任务。
     *
     * @param keepOriginal true 时只读不写（getOriginTask 语义）
     */
    private Task readAndMigrate(boolean keepOriginal) {
        String raw;
        try {
            raw = mmkv.decodeString(key);
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
        if (raw == null) return null;

        JsonObject migrated = null;
        try {
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            int from = TaskMigrator.readVersion(json);
            if (from < TaskMigrator.currentVersion()) {
                // 先在独立命名空间留一份原件，再动数据
                TaskBackup.save(key, raw);
                migrated = TaskMigrator.migrate(json);
                if (migrated != null && !keepOriginal) {
                    mmkv.encode(key, migrated.toString());
                }
            } else {
                migrated = json;
            }
        } catch (Exception e) {
            e.printStackTrace();
            // 迁移失败：回滚到备份，并继续用原始内容解析，不让用户"丢任务"
            TaskBackup.restore(key, mmkv);
            migrated = null;
        }

        try {
            Task parsed = migrated != null
                    ? GsonUtil.gson.fromJson(migrated, Task.class)
                    : GsonUtil.getAsObject(raw, Task.class, null);
            if (parsed != null) {
                parsed.setSchemaVersion(TaskMigrator.currentVersion());
                // 卡片解析降级详情落到应用内日志，用户在日志页可见，不再只进 logcat
                String err = top.bogey.touch_tool.bean.action.Action.ActionDeserializer.lastError;
                if (err != null) {
                    try {
                        top.bogey.touch_tool.bean.save.log.LogSaver.getInstance().addLog(
                                parsed.getId(),
                                new top.bogey.touch_tool.bean.other.log.LogInfo(
                                        new top.bogey.touch_tool.bean.other.log.NormalLog("任务加载时卡片解析失败已降级：" + err)),
                                true);
                    } catch (Exception ignored) {
                    }
                    top.bogey.touch_tool.bean.action.Action.ActionDeserializer.lastError = null;
                }
            }
            return parsed;
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    public void setTask(Task task) {
        this.task = task;
        // 防抖合并：距上次落盘超过 SAVE_MAX_WAIT_MS 直接写，否则延迟 SAVE_DELAY_MS 合并写入
        long now = System.currentTimeMillis();
        if (now - lastEncodeTime >= SAVE_MAX_WAIT_MS) {
            encodeNow();
            return;
        }
        if (pendingSince == 0) pendingSince = now;
        if (now - pendingSince >= SAVE_MAX_WAIT_MS) {
            encodeNow();
        } else {
            if (saveHandler == null) saveHandler = new Handler(Looper.getMainLooper());
            saveHandler.removeCallbacks(this::encodeNow);
            saveHandler.postDelayed(this::encodeNow, SAVE_DELAY_MS);
        }
    }

    /** 立即落盘并清除待写状态 */
    private void encodeNow() {
        if (saveHandler != null) saveHandler.removeCallbacks(this::encodeNow);
        pendingSince = 0;
        lastEncodeTime = System.currentTimeMillis();
        if (task != null) mmkv.encode(key, GsonUtil.toJson(task));
    }

    // 大于10分钟没使用回收内存
    public void recycle() {
        long current = System.currentTimeMillis();
        if (current - time > 10 * 60 * 1000) {
            task = null;
        }
    }

    public void remove() {
        // 删除前先取消待写的防抖任务，防止删除后又被回调写回
        if (saveHandler != null) saveHandler.removeCallbacks(this::encodeNow);
        pendingSince = 0;
        mmkv.remove(key);
    }
}
