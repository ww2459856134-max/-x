package top.bogey.touch_tool.bean.other.log;

import com.google.gson.annotations.SerializedName;

import android.content.Context;

import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.GsonUtil;
import top.bogey.touch_tool.utils.tree.ILazyTreeNodeData;
import top.bogey.touch_tool.utils.tree.ITreeNodeData;

public class LogInfo implements ILazyTreeNodeData {
    @SerializedName("uid")
    private String uid;
    @SerializedName("time")
    private long time;
    // 结束时间（_66e）：执行型动作在弹出日志栈时记录，计算型动作在记录时补齐；0 表示未知
    @SerializedName("endTime")
    private long endTime;
    // 高精度起止时钟（_66j）：SystemClock.elapsedRealtimeNanos()，微秒级耗时靠它；旧日志无此数据为 0
    @SerializedName("startNanos")
    private long startNanos;
    @SerializedName("endNanos")
    private long endNanos;
    @SerializedName("log")
    private final Log log;
    @SerializedName("children")
    private final List<String> children = new ArrayList<>();
    private final transient List<LogInfo> childrenLog = new ArrayList<>();

    public LogInfo(Log log) {
        uid = UUID.randomUUID().toString();
        time = System.currentTimeMillis();
        startNanos = android.os.SystemClock.elapsedRealtimeNanos();
        this.log = log;
    }

    public LogInfo(JsonObject jsonObject) {
        uid = GsonUtil.getAsString(jsonObject, "uid", "");
        time = GsonUtil.getAsLong(jsonObject, "time", 0);
        endTime = GsonUtil.getAsLong(jsonObject, "endTime", 0);
        startNanos = GsonUtil.getAsLong(jsonObject, "startNanos", 0);
        endNanos = GsonUtil.getAsLong(jsonObject, "endNanos", 0);
        log = GsonUtil.getAsObject(jsonObject, "log", Log.class, new NormalLog(""));
        children.addAll(GsonUtil.getAsObject(jsonObject, "children", TypeToken.getParameterized(ArrayList.class, String.class).getType(), new ArrayList<>()));
    }

    public void syncLog(Log log) {
        if (this.log instanceof ActionLog actionLog && log instanceof ActionLog logLog) {
            actionLog.syncLog(logLog);
        }
    }

    public String getUid() {
        return uid;
    }

    public void setUid(String uid) {
        this.uid = uid;
    }

    public long getTime() {
        return time;
    }

    public void setTime(long time) {
        this.time = time;
    }

    public long getEndTime() {
        return endTime;
    }

    public void setEndTime(long endTime) {
        if (endTime > this.time) this.endTime = endTime;
        if (endNanos == 0) endNanos = android.os.SystemClock.elapsedRealtimeNanos();
    }

    public long getStartNanos() {
        return startNanos;
    }

    public void setStartNanos(long startNanos) {
        this.startNanos = startNanos;
    }

    public long getEndNanos() {
        return endNanos;
    }

    public String getTime(Context context) {
        return AppUtil.formatDateTime(context, time, true, false);
    }

    public String getLog() {
        return log.getLog();
    }

    public Log getLogObject() {
        return log;
    }

    public void setChildren(List<String> children) {
        this.children.clear();
        this.children.addAll(children);
    }

    public void addChild(String child) {
        children.add(child);
    }

    @Override
    public List<Object> getChildrenFlags() {
        return new ArrayList<>(children);
    }

    public void addChild(LogInfo child) {
        childrenLog.add(child);
        addChild(child.getUid());
    }

    @Override
    public List<ITreeNodeData> getChildrenData() {
        return new ArrayList<>(childrenLog);
    }

    public static class LogInfoDeserialize implements JsonDeserializer<LogInfo> {
        @Override
        public LogInfo deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            return new LogInfo(json.getAsJsonObject());
        }
    }
}
