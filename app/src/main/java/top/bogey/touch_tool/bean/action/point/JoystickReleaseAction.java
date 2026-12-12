package top.bogey.touch_tool.bean.action.point;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 松开摇杆：结束按住状态，手指从摇杆上抬起。配合「按住摇杆」卡使用。
 */
public class JoystickReleaseAction extends ExecuteAction {
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.vd_pin_fail, true);

    public JoystickReleaseAction() {
        super(ActionType.JOYSTICK_RELEASE);
        addPins(elsePin);
    }

    public JoystickReleaseAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        if (!JoystickSession.isActive()) {
            // 没有按住的摇杆，视为无事发生，直接成功
            executeNext(runnable, outPin);
            return;
        }
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) {
            executeNext(runnable, elsePin);
            return;
        }
        String err = JoystickSession.release(service);
        if (err == null) {
            executeNext(runnable, outPin);
        } else {
            top.bogey.touch_tool.utils.AppLog.e("摇杆", "松开摇杆失败：" + err);
            executeNext(runnable, elsePin);
        }
    }
}
