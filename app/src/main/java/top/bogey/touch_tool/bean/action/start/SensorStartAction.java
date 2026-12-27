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

/**
 * 传感器触发器：摇一摇 / 翻转朝下 / 翻回正面 / 靠近遮挡 / 离开遮挡 触发任务。
 * 事件数值（加速度偏移量或距离值）注入「事件数据」输出针脚。
 *
 * 摇动灵敏度：加速度偏移量阈值（m/s²），越小越灵敏；监听层以 10 m/s² 宽松上报，
 * 本触发器按此针脚过滤，只对「摇一摇」事件生效。事件本身在监听层已做 800ms 冷却
 * （摇动）与 400ms 全局节流，不会出现单次摇动多次触发。
 */
public class SensorStartAction extends StartAction {
    private final transient Pin eventPin = new NotLinkAblePin(new PinSingleSelect(R.array.sensor_events), R.string.sensor_start_action_event);
    private final transient Pin sensitivityPin = new NotLinkAblePin(new PinInteger(15), R.string.sensor_start_action_sensitivity);
    private final transient Pin valuePin = new Pin(new PinString(), R.string.sensor_start_action_value, true);

    public SensorStartAction() {
        super(ActionType.SENSOR_START);
        addPins(eventPin, sensitivityPin, valuePin);
    }

    public SensorStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(eventPin, sensitivityPin, valuePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.SensorInfo info = TaskInfoSummary.getInstance().getSensorInfo();
        if (info != null) {
            valuePin.setValue((PinObject) PinBase.parseValue(info.detail()));
        }
        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        TaskInfoSummary.SensorInfo info = TaskInfoSummary.getInstance().getSensorInfo();
        if (info == null) return false;
        PinSingleSelect event = eventPin.getValue(PinSingleSelect.class);
        if (event == null || event.getIndex() != info.eventType()) return false;
        // 摇动灵敏度过滤：事件加速度偏移量需达到阈值（只对「摇一摇」生效）
        if (info.eventType() == top.bogey.touch_tool.service.sensor.SensorWatchManager.EVENT_SHAKE) {
            PinInteger sensitivity = sensitivityPin.getValue(PinInteger.class);
            float threshold = sensitivity != null ? Math.max(sensitivity.getValue(), 1) : 15f;
            float magnitude;
            try {
                magnitude = Float.parseFloat(info.detail());
            } catch (NumberFormatException e) {
                return false;
            }
            if (magnitude < threshold) return false;
        }
        return true;
    }
}
