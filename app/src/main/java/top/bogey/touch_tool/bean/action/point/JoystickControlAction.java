package top.bogey.touch_tool.bean.action.point;

import android.graphics.Path;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import com.google.gson.JsonObject;

import java.util.Collections;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinFloat;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinPoint;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 游戏虚拟摇杆控制：按住屏幕上的摇杆，推向指定方向并保持，然后松开。
 * 适合王者荣耀/原神/吃鸡等带虚拟摇杆的游戏，可挂在任务里让角色持续移动。
 */
public class JoystickControlAction extends ExecuteAction {
    /** 摇杆中心点（游戏里摇杆底座的圆心） */
    private final transient Pin centerPin = new Pin(new PinPoint(), R.string.joystick_pin_center);
    /** 摇杆半径（px）：推满 = 半径 * 力度 */
    private final transient Pin radiusPin = new Pin(new PinInteger(60), R.string.joystick_pin_radius);
    /** 方向角度：0=上 90=右 180=下 270=左 */
    private final transient Pin anglePin = new Pin(new PinFloat(0), R.string.joystick_pin_angle);
    /** 推动力度 %（0~100），控制推杆位移比例 */
    private final transient Pin strengthPin = new Pin(new PinInteger(100), R.string.joystick_pin_strength);
    /** 按住时长 ms：推向目标点后的保持时间 */
    private final transient Pin timePin = new Pin(new PinInteger(1000), R.string.joystick_pin_time);
    /** 滑动时长 ms：从摇杆中心推到目标点的时间，太快容易被判定为瞬移 */
    private final transient Pin slidePin = new Pin(new PinInteger(150), R.string.joystick_pin_slide);
    /** 失败分支 */
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.vd_pin_fail, true);

    public JoystickControlAction() {
        super(ActionType.JOYSTICK_CONTROL);
        addPins(centerPin, radiusPin, anglePin, strengthPin, timePin, slidePin, elsePin);
    }

    public JoystickControlAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(centerPin, radiusPin, anglePin, strengthPin, timePin, slidePin, elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinPoint center = getPinValue(runnable, centerPin);
        PinInteger radius = getPinValue(runnable, radiusPin);
        PinFloat angle = getPinValue(runnable, anglePin);
        PinInteger strength = getPinValue(runnable, strengthPin);
        PinInteger time = getPinValue(runnable, timePin);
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
        // 0=上 90=右 180=下 270=左
        double rad = Math.toRadians(angle.floatValue());
        float dist = r * str / 100f;
        float tx = cx + (float) (Math.sin(rad) * dist);
        float ty = cy - (float) (Math.cos(rad) * dist);

        long slideTime = Math.max(50, slide.intValue());
        long holdTime = Math.max(0, time.intValue());
        long total = slideTime + holdTime;

        Path path = new Path();
        path.moveTo(cx, cy);
        path.lineTo(tx, ty);

        android.accessibilityservice.GestureDescription.StrokeDescription stroke =
                new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, total);
        java.util.Set<android.accessibilityservice.GestureDescription.StrokeDescription> strokes =
                Collections.singleton(stroke);

        long start = SystemClock.elapsedRealtime();
        boolean[] ok = new boolean[]{false};
        service.runGesture(strokes, result -> ok[0] = result);
        // 手势是异步分发的，这里同步等待到结束（含 hold）
        while (SystemClock.elapsedRealtime() - start < total + 500 && !ok[0]) {
            SystemClock.sleep(10);
        }

        executeNext(runnable, ok[0] ? outPin : elsePin);
    }
}
