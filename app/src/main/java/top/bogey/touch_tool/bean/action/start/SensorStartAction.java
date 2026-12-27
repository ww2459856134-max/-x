package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.PinSubType;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.service.sensor.SensorWatchManager;

/**
 * 传感器触发器：摇一摇 / 翻转朝下 / 翻回正面 / 靠近遮挡 / 离开遮挡 /
 * 光线变暗 / 光线变亮 / 快速旋转 / 计步 触发任务。
 * 事件数值（加速度偏移量、重力值、距离、光照、角速度或累计步数）注入「事件数据」输出针脚。
 *
 * 「灵敏度」针脚：摇一摇为加速度偏移量阈值（m/s²，默认 8，越小越灵敏）；
 * 快速旋转为陀螺仪角速度阈值（rad/s，默认 3）。对其他事件不生效。
 * 「步数间隔」针脚：仅计步事件生效——累计步数比上次触发增加该值才触发（默认 1，每步触发）。
 */
public class SensorStartAction extends StartAction {
    private final transient Pin eventPin = new NotLinkAblePin(new PinSingleSelect(R.array.sensor_events), R.string.sensor_start_action_event);
    private final transient Pin sensitivityPin = new NotLinkAblePin(new PinInteger(8), R.string.sensor_start_action_sensitivity);
    private final transient Pin stepIntervalPin = new NotLinkAblePin(new PinInteger(1), R.string.sensor_start_action_step_interval);
    private final transient Pin valuePin = new Pin(new PinString(), R.string.sensor_start_action_value, true);

    /** 上次触发时的累计步数（计步事件间隔过滤） */
    private transient Integer lastFiredSteps = null;

    public SensorStartAction() {
        super(ActionType.SENSOR_START);
        addPins(eventPin, sensitivityPin, stepIntervalPin, valuePin);
    }

    public SensorStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(eventPin, sensitivityPin, stepIntervalPin, valuePin);
    }

    /** 当前选中的事件类型索引（供监听层收集所需传感器） */
    public int getSelectedEventIndex() {
        PinSingleSelect event = eventPin.getValue(PinSingleSelect.class);
        return event != null ? event.getIndex() : 0;
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.SensorInfo info = TaskInfoSummary.getInstance().getSensorInfo();
        if (info != null) {
            valuePin.setValue((PinObject) PinBase.parseValue(info.detail()));
            // 计步：记录本次触发时的累计步数，作为下次「步数间隔」过滤的基准
            if (info.eventType() == SensorWatchManager.EVENT_STEP) {
                try {
                    lastFiredSteps = Integer.parseInt(info.detail());
                } catch (NumberFormatException ignored) {
                }
            }
        }
        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        TaskInfoSummary.SensorInfo info = TaskInfoSummary.getInstance().getSensorInfo();
        if (info == null) return false;
        PinSingleSelect event = eventPin.getValue(PinSingleSelect.class);
        if (event == null || event.getIndex() != info.eventType()) return false;
        float threshold = parseSensitivity();
        // 摇动灵敏度过滤：事件加速度偏移量需达到阈值
        if (info.eventType() == SensorWatchManager.EVENT_SHAKE) {
            if (parseDetail(info.detail()) < threshold) return false;
        }
        // 旋转灵敏度过滤：陀螺仪角速度需达到阈值（rad/s）
        if (info.eventType() == SensorWatchManager.EVENT_GYRO_SPIN) {
            if (parseDetail(info.detail()) < Math.max(threshold, 0.5f)) return false;
        }
        // 计步间隔过滤：累计步数比上次触发增加「步数间隔」才触发
        if (info.eventType() == SensorWatchManager.EVENT_STEP) {
            PinInteger interval = stepIntervalPin.getValue(PinInteger.class);
            int n = interval != null ? Math.max(interval.getValue(), 1) : 1;
            int total = (int) parseDetail(info.detail());
            if (lastFiredSteps != null && total - lastFiredSteps < n) return false;
        }
        return true;
    }

    private float parseSensitivity() {
        PinInteger sensitivity = sensitivityPin.getValue(PinInteger.class);
        return sensitivity != null ? Math.max(sensitivity.getValue(), 1) : 8f;
    }

    private float parseDetail(String detail) {
        try {
            return Float.parseFloat(detail);
        } catch (NumberFormatException e) {
            return Float.MAX_VALUE;
        }
    }
}
