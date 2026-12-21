package top.bogey.touch_tool.bean.save.log;

import com.google.gson.annotations.SerializedName;

import com.tencent.mmkv.MMKV;

import java.util.List;

import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.utils.GsonUtil;
import top.bogey.touch_tool.utils.tree.ILazyTreeNodeData;
import top.bogey.touch_tool.utils.tree.ITreeNodeDataLoader;

public class LogSave implements ITreeNodeDataLoader {
    private final static String COUNT = "count";

    @SerializedName("mmkv")
    private final MMKV mmkv;
    @SerializedName("key")
    private final String key;

    @SerializedName("time")
    private long time = System.currentTimeMillis();

    public LogSave(String key, String path) {
        this.key = key;
        mmkv = MMKV.mmkvWithID(key, MMKV.MULTI_PROCESS_MODE, null, path);
    }

    public LogInfo getLog(String key) {
        try {
            return GsonUtil.getAsObject(mmkv.decodeString(key), LogInfo.class, null);
        } catch (Exception e) {
            return null;
        }
    }

    public int getLogCount() {
        return mmkv.decodeInt(COUNT, 0);
    }

    public synchronized void addLog(LogInfo log, boolean autoUid) {
        if (autoUid) {
            int index = getLogCount();
            index++;
            log.setUid(String.valueOf(index));
            mmkv.encode(log.getUid(), GsonUtil.toJson(log));
            mmkv.encode(COUNT, index);
        } else {
            mmkv.encode(log.getUid(), GsonUtil.toJson(log));
        }
        time = System.currentTimeMillis();
    }

    /**
     * 批量落盘（性能优化 #11）：并行分支收尾的整树日志一次写完，
     * 只加一次锁、计数只编码一次，替代 N 次 addLog 的 N 次锁竞争 + N 次 count 编码
     */
    public synchronized void addLogs(List<LogInfo> logs, boolean autoUid) {
        if (logs == null || logs.isEmpty()) return;
        int index = autoUid ? getLogCount() : 0;
        for (LogInfo log : logs) {
            if (log == null) continue;
            if (autoUid) {
                index++;
                log.setUid(String.valueOf(index));
            }
            mmkv.encode(log.getUid(), GsonUtil.toJson(log));
        }
        if (autoUid) mmkv.encode(COUNT, index);
        time = System.currentTimeMillis();
    }

    public void clearLog() {
        mmkv.clearAll();
        time = 0;
    }

    public void destroy() {
        MMKV.removeStorage(mmkv.mmapID());
    }

    public boolean recycle() {
        long current = System.currentTimeMillis();
        if (current - time > 5 * 60 * 1000) {
            mmkv.close();
            return true;
        }
        return false;
    }

    public String getKey() {
        return key;
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;

        LogSave logSave = (LogSave) o;
        return getKey().equals(logSave.getKey());
    }

    @Override
    public int hashCode() {
        return getKey().hashCode();
    }

    @Override
    public ILazyTreeNodeData loadData(Object flag) {
        return getLog(String.valueOf(flag));
    }
}
