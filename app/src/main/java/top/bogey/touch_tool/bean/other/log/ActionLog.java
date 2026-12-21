package top.bogey.touch_tool.bean.other.log;

import com.google.gson.annotations.SerializedName;

import android.graphics.Bitmap;

import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.normal.LoggerAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.GsonUtil;

public class ActionLog extends Log {
    @SerializedName("index")
    private final int index;

    @SerializedName("topTaskId")
    private final String topTaskId;
    @SerializedName("taskId")
    private final String taskId;
    @SerializedName("actionId")
    private final String actionId;
    @SerializedName("execute")
    private final boolean execute;
    @SerializedName("values")
    private final Map<String, PinObject> values = new LinkedHashMap<>();

    public ActionLog(int index, Task task, Action action, boolean execute) {
        super(LogType.ACTION);
        this.index = index;
        this.execute = execute;
        topTaskId = task.getTopParent().getId();
        taskId = task.getId();
        actionId = action.getId();

        for (Pin pin : action.getPins()) {
            PinBase value = pin.getValue();
            if (!(value instanceof PinObject pinObject)) continue;
            // 性能优化 #10：执行针脚没有展示值，跳过（每张卡 2~10 个，纯浪费）
            if (value instanceof top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute) continue;
            if (value instanceof PinImage pinImage) {
                Bitmap bitmap = pinImage.getImage();
                if (bitmap == null) continue;
                if (bitmap.getWidth() > 200 || bitmap.getHeight() > 200) {
                    // 大图（截图帧）缩到 100x100 防止日志持住大位图
                    Bitmap scaled = DisplayUtil.safeScaleBitmap(bitmap, 100, 100);
                    PinImage copy = (PinImage) pinImage.copy();
                    copy.setImage(scaled);
                    values.put(pin.getId(), copy);
                } else {
                    // 小模板图直接引用，免缩放免拷贝（与其他 PinObject 的引用语义一致）
                    values.put(pin.getId(), pinObject);
                }
            } else values.put(pin.getId(), pinObject);
        }

        StringBuilder builder = new StringBuilder();
        if (index == -1 && action instanceof LoggerAction loggerAction) {
            builder.append(loggerAction.getLogPin().getValue().toString());
        } else {
            builder.append("[").append(index).append("] ");
            builder.append(action.getFullDescription());
        }
        log = builder.toString();
    }

    public ActionLog(JsonObject jsonObject) {
        super(jsonObject);
        index = GsonUtil.getAsInt(jsonObject, "index", -1);

        topTaskId = GsonUtil.getAsString(jsonObject, "topTaskId", "");
        taskId = GsonUtil.getAsString(jsonObject, "taskId", "");
        actionId = GsonUtil.getAsString(jsonObject, "actionId", "");
        execute = GsonUtil.getAsBoolean(jsonObject, "execute", true);
        values.putAll(GsonUtil.getAsObject(jsonObject, "values", TypeToken.getParameterized(LinkedHashMap.class, String.class, PinBase.class).getType(), new HashMap<>()));
    }

    public void syncLog(ActionLog log) {
        if (taskId.equals(log.taskId) && actionId.equals(log.actionId)) {
            this.values.clear();
            this.values.putAll(log.values);
        }
    }

    public int getIndex() {
        return index;
    }

    public String getTopTaskId() {
        return topTaskId;
    }

    public String getTaskId() {
        return taskId;
    }

    public String getActionId() {
        return actionId;
    }

    public boolean isExecute() {
        return execute;
    }

    public Map<String, PinObject> getValues() {
        return values;
    }
}
