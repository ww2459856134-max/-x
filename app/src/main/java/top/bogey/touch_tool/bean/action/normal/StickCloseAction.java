package top.bogey.touch_tool.bean.action.normal;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;

public class StickCloseAction extends ExecuteAction {
    private final transient Pin idPin = new Pin(new PinString(), R.string.stick_close_action_id);
    // 是否关闭成功：标志对应的贴图存在并已移除时为 true；标志填错/贴图已关闭时为 false。新针脚追加在末尾，旧任务不受影响
    private final transient Pin successPin = new Pin(new PinBoolean(), R.string.file_action_success, true);

    public StickCloseAction() {
        super(ActionType.CLOSE_STICK);
        addPins(idPin, successPin);
    }

    public StickCloseAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(idPin, successPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinString id = getPinValue(runnable, idPin);

        // 先确认贴图存在再移除，给下游一个可判断的成功标志（原先标志填错时静默无效果）
        boolean closed = FloatWindow.getView(id.getValue()) != null;
        FloatWindow.dismiss(id.getValue());
        successPin.getValue(PinBoolean.class).setValue(closed);

        executeNext(runnable, outPin);
    }
}
