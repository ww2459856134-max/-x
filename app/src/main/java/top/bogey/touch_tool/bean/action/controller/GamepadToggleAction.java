package top.bogey.touch_tool.bean.action.controller;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.service.controller.GamepadManager;

/**
 * 虚拟手柄开关：启动悬浮手柄面板并连接记住的宿主设备；
 * 已运行时再次执行则关闭。手机变成宿主的蓝牙手柄。
 */
public class GamepadToggleAction extends ExecuteAction {
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.vd_pin_fail, true);
    private final transient Pin stopPin = new Pin(new PinBoolean(), R.string.gamepad_pin_stop);

    public GamepadToggleAction() {
        super(ActionType.GAMEPAD_TOGGLE);
        addPins(stopPin, elsePin);
    }

    public GamepadToggleAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(stopPin, elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        boolean stop = getPinValue(runnable, stopPin) instanceof PinBoolean pinBoolean && pinBoolean.getValue();

        if (stop) {
            GamepadManager.stop();
            executeNext(runnable, outPin);
            return;
        }

        if (GamepadManager.isRunning()) {
            executeNext(runnable, outPin);
            return;
        }

        if (!GamepadManager.hasBluetoothPermission(MainApplication.getInstance())) {
            top.bogey.touch_tool.utils.AppLog.e("手柄", "虚拟手柄缺少蓝牙连接权限，请先在工具页打开一次虚拟手柄授权");
            executeNext(runnable, elsePin);
            return;
        }

        String mac = SettingSaver.CONTROLLER_TARGET_MAC.get();
        String err = GamepadManager.start(MainApplication.getInstance(), mac);
        if (err == null) {
            executeNext(runnable, outPin);
        } else {
            top.bogey.touch_tool.utils.AppLog.e("手柄", "虚拟手柄启动失败：" + err);
            executeNext(runnable, elsePin);
        }
    }
}
