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

        // 启动器走双开版开关打开时，这里同样走双开通道：
        // QQ 等 singleTask 应用本体已在主屏运行时，am start --display 只会把主屏
        // 已有任务栈带到前台（--display 无效），双开版独立用户空间才能真正落到副屏
        boolean dual = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_AUTO_LAUNCH_DUAL.get();
        String err = dual
                ? ShizukuVirtualDisplayManager.launchDualApp(displayId, packageName)
                : ShizukuVirtualDisplayManager.launchAppReliable(displayId, packageName);
        if (err == null || err.isEmpty()) {
            ShizukuVirtualDisplayManager.Session session = ShizukuVirtualDisplayManager.getSession(displayId);
            if (session != null) session.packageName = packageName;
            executeNext(runnable, outPin);
        } else {
            top.bogey.touch_tool.utils.AppLog.e(new IllegalStateException("VD_LAUNCH_APP 失败: " + err));
            executeNext(runnable, elsePin);
        }
    }
}
