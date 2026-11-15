package top.bogey.touch_tool.bean.save.task;

import com.google.gson.annotations.SerializedName;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import com.tencent.mmkv.MMKV;

import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.utils.GsonUtil;

public class TaskSave {
    @SerializedName("mmkv")
    private final MMKV mmkv;
    @SerializedName("key")
    private final String key;

    @SerializedName("task")
    private Task task;
    @SerializedName("time")
    private long time = System.currentTimeMillis();

    public TaskSave(MMKV mmkv, String key) {
        this.mmkv = mmkv;
        this.key = key;
    }

    public TaskSave(MMKV mmkv, Task task) {
        this.mmkv = mmkv;
        this.key = task.getId();
        setTask(task);
    }

    public Task getTask() {
        if (task == null) {
            task = readAndMigrate(false);
        }
        time = System.currentTimeMillis();
        return task;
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
            if (parsed != null) parsed.setSchemaVersion(TaskMigrator.currentVersion());
            return parsed;
        } catch (Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    public void setTask(Task task) {
        this.task = task;
        mmkv.encode(key, GsonUtil.toJson(task));
    }

    // 大于10分钟没使用回收内存
    public void recycle() {
        long current = System.currentTimeMillis();
        if (current - time > 10 * 60 * 1000) {
            task = null;
        }
    }

    public void remove() {
        mmkv.remove(key);
    }
}
