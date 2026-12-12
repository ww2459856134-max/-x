package top.bogey.touch_tool.bean.action.point;

import android.graphics.PointF;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinFloat;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinPoint;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 按住摇杆（非阻塞）：按下摇杆推向指定方向后立即返回，手指保持按住不抬起。
 * 之后可以接攻击/技能等其他动作，实现"边移动边操作"。
 * 再次执行本卡可改变方向（无缝改向）；配合「松开摇杆」卡结束。
 */
public class JoystickHoldAction extends ExecuteAction {
    private final transient Pin centerPin = new Pin(new PinPoint(), R.string.joystick_pin_center);
    private final transient Pin radiusPin = new Pin(new PinInteger(60), R.string.joystick_pin_radius);
    private final transient Pin anglePin = new Pin(new PinFloat(0), R.string.joystick_pin_angle);
    private final transient Pin strengthPin = new Pin(new PinInteger(100), R.string.joystick_pin_strength);
    private final transient Pin slidePin = new Pin(new PinInteger(150), R.string.joystick_pin_slide);
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.vd_pin_fail, true);

    public JoystickHoldAction() {
        super(ActionType.JOYSTICK_HOLD);
        addPins(centerPin, radiusPin, anglePin, strengthPin, slidePin, elsePin);
    }

    public JoystickHoldAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(centerPin, radiusPin, anglePin, strengthPin, slidePin, elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinPoint center = getPinValue(runnable, centerPin);
        PinInteger radius = getPinValue(runnable, radiusPin);
        PinFloat angle = getPinValue(runnable, anglePin);
        PinInteger strength = getPinValue(runnable, strengthPin);
        PinInteger slide = getPinValue(runnable, slidePin);

        if (center == null || center.getValue() == null) {
            executeNext(runnable, elsePin);
            return;
        }

        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) {
            top.bogey.touch_tool.utils.AppLog.e("摇杆", "无障碍服务不可用");
            executeNext(runnable, elsePin);
            return;
        }

        float cx = center.getValue().x;
        float cy = center.getValue().y;
        float r = Math.max(1, radius.intValue());
        int str = Math.max(0, Math.min(100, strength.intValue()));
        double rad = Math.toRadians(angle.floatValue());
        float dist = r * str / 100f;
        float tx = cx + (float) (Math.sin(rad) * dist);
        float ty = cy - (float) (Math.cos(rad) * dist);

        long slideMs = Math.max(50, slide.intValue());
        boolean ok = JoystickSession.hold(runnable, service,
                new PointF(cx, cy), new PointF(tx, ty), slideMs);
        if (ok) {
            executeNext(runnable, outPin);
        } else {
            top.bogey.touch_tool.utils.AppLog.e("摇杆", "按住摇杆手势分发失败");
            executeNext(runnable, elsePin);
        }
    }
}
