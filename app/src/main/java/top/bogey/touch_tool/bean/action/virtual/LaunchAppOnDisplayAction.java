package top.bogey.touch_tool.bean.action.virtual;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinSubType;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_application.PinApplication;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager;

/**
 * 往指定虚拟屏上启动应用。
 */
public class LaunchAppOnDisplayAction extends ExecuteAction {
    private final transient Pin appPin = new Pin(new PinApplication(PinSubType.SINGLE_APP), R.string.pin_app);
    private final transient Pin displayIdPin = new Pin(new PinInteger(), R.string.vd_pin_display_id);
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.vd_pin_fail, true);

    public LaunchAppOnDisplayAction() {
        super(ActionType.VD_LAUNCH_APP);
        addPins(appPin, displayIdPin, elsePin);
    }

    public LaunchAppOnDisplayAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(appPin, displayIdPin, elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinApplication app = getPinValue(runnable, appPin);
        String packageName = app.getPackageName();
        int displayId = ((PinInteger) getPinValue(runnable, displayIdPin)).intValue();

        if (packageName == null || packageName.isEmpty() || ShizukuVirtualDisplayManager.getSession(displayId) == null) {
            executeNext(runnable, elsePin);
            return;
        }

        // 启动器不用双开：为保证 singleTask 应用（QQ 等）落到副屏，
        // 先 force-stop 本体再拉起（本体已在主屏运行时 am start --display 只会带起主屏任务栈）。
        // 应用已经在目标副屏跑着时不杀，避免打断挂机任务。
        ShizukuVirtualDisplayManager.Session session = ShizukuVirtualDisplayManager.getSession(displayId);
        boolean alreadyOnTarget = session != null && packageName.equals(session.packageName);
        if (!alreadyOnTarget) {
            ShizukuVirtualDisplayManager.run("am force-stop " + packageName);
        }
        String err = ShizukuVirtualDisplayManager.launchAppReliable(displayId, packageName);
        if (err == null || err.isEmpty()) {
            if (session != null) session.packageName = packageName;
            executeNext(runnable, outPin);
        } else {
            top.bogey.touch_tool.utils.AppLog.e(new IllegalStateException("VD_LAUNCH_APP 失败: " + err));
            executeNext(runnable, elsePin);
        }
    }
}
