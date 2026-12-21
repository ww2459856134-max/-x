package top.bogey.touch_tool.bean.save.log;

import com.google.gson.annotations.SerializedName;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.utils.AppUtil;

public class LogSaver {
    private static LogSaver instance;

    public static LogSaver getInstance() {
        synchronized (LogSaver.class) {
            if (instance == null) {
                instance = new LogSaver();
            }
        }
        return instance;
    }

    private final static String LOG_DIR = MainApplication.getInstance().getCacheDir().getAbsolutePath() + "/" + AppUtil.LOG_DIR_NAME;
    @SerializedName("saves")
    private final Map<String, LogSave> saves = new ConcurrentHashMap<>();
    @SerializedName("listeners")
    private final Set<LogSaveListener> listeners = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    public LogSave getLogSave(String key) {
        return saves.computeIfAbsent(key, k -> new LogSave(key, LOG_DIR));
    }

    public void addLog(String key, LogInfo log, boolean autoUid) {
        LogSave logSave = getLogSave(key);
        logSave.addLog(log, autoUid);
        if (autoUid) listeners.stream().filter(Objects::nonNull).forEach(v -> v.onNewLog(logSave, log));
    }

    /** 批量落盘（性能优化 #11），单条 listener 通知语义与逐条 addLog 一致 */
    public void addLogs(String key, List<LogInfo> logs, boolean autoUid) {
        if (logs == null || logs.isEmpty()) return;
        LogSave logSave = getLogSave(key);
        logSave.addLogs(logs, autoUid);
        if (autoUid) {
            for (LogInfo log : logs) {
                if (log != null) listeners.stream().filter(Objects::nonNull).forEach(v -> v.onNewLog(logSave, log));
            }
        }
    }

    public void clearLog(String key) {
        LogSave logSave = saves.get(key);
        if (logSave == null) return;
        logSave.clearLog();
    }

    public void addListener(LogSaveListener listener) {
        listeners.add(listener);
    }

    public void removeListener(LogSaveListener listener) {
        listeners.remove(listener);
    }
}
