package top.bogey.touch_tool.bean.action.normal;

import android.os.Handler;
import android.os.Looper;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinPoint;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.ui.custom.float_view.StickScreenFloatView;
import top.bogey.touch_tool.utils.EAnchor;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;

public class StickScreenAction extends ExecuteAction {
    private final transient Pin valuePin = new Pin(new PinString(), R.string.pin_object);

    private final transient Pin anchorPin = new Pin(new PinSingleSelect(R.array.anchor, 4), R.string.window_anchor, false, false, true);
    private final transient Pin gravityPin = new Pin(new PinSingleSelect(R.array.anchor, 4), R.string.screen_anchor, false, false, true);
    private final transient Pin showPosPin = new Pin(new PinPoint(), R.string.screen_anchor_pos, false, false, true);

    private final transient Pin idPin = new Pin(new PinString(), R.string.stick_screen_action_id, true);
    // 自动关闭秒数：0 = 常驻（旧行为），N 秒后自动消失。新针脚追加在末尾，旧任务按位置同步不受影响
    private final transient Pin autoClosePin = new NotLinkAblePin(new PinInteger(0), R.string.stick_screen_action_auto_close);

    public StickScreenAction() {
        super(ActionType.STICK);
        addPins(valuePin, anchorPin, gravityPin, showPosPin, idPin, autoClosePin);
    }

    public StickScreenAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(valuePin, anchorPin, gravityPin, showPosPin, idPin, autoClosePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinObject value = getPinValue(runnable, valuePin);
        PinSingleSelect anchor = getPinValue(runnable, anchorPin);
        PinSingleSelect gravity = getPinValue(runnable, gravityPin);
        PinPoint showPos = getPinValue(runnable, showPosPin);
        PinString id = idPin.getValue();

        String tag = StickScreenFloatView.showStick(value, EAnchor.values()[anchor.getIndex()], EAnchor.values()[gravity.getIndex()], showPos.getValue());
        id.setValue(tag);

        // 自动关闭：到时从主线程移除贴图；任务中途停止时浮窗仍会按计划关闭，不留残影
        int autoClose = Math.max(0, ((PinInteger) getPinValue(runnable, autoClosePin)).intValue());
        if (autoClose > 0) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> FloatWindow.dismiss(tag), autoClose * 1000L);
        }

        executeNext(runnable, outPin);
    }
}
