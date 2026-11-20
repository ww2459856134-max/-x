package top.bogey.touch_tool.bean.action.normal;

import android.graphics.Point;
import android.util.Size;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.other.log.NormalLog;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinPoint;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.ui.custom.float_view.ToastFloatView;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.EAnchor;

public class LoggerAction extends ExecuteAction {
    private final transient Pin logPin = new Pin(new PinString(), R.string.log_action_text);
    // 输出最终显示的文本（含变量插值结果），供运行详情弹窗展示与下游动作连线取用
    private final transient Pin logOutPin = new Pin(new PinString(), R.string.log_action_content, true);
    private final transient Pin showPin = new Pin(new PinBoolean(true), R.string.log_action_show, false, false, true);
    private final transient Pin anchorPin = new Pin(new PinSingleSelect(R.array.anchor, 7), R.string.window_anchor, false, false, true);
    private final transient Pin gravityPin = new Pin(new PinSingleSelect(R.array.anchor, 7), R.string.screen_anchor, false, false, true);
    private final transient Pin showPosPin = new Pin(new PinPoint(), R.string.screen_anchor_pos, false, false, true);
    private final transient Pin savePin = new Pin(new PinBoolean(true), R.string.log_action_save, false, false, true);
    // 弹出提示的显示时长（毫秒），默认 1500，0 回退默认，上限 60 秒。新针脚追加在末尾，旧任务按位置同步不受影响
    private final transient Pin durationPin = new NotLinkAblePin(new PinInteger(1500), R.string.log_action_show_duration);

    public LoggerAction() {
        super(ActionType.LOG);
        Size size = DisplayUtil.getScreenSize(MainApplication.getInstance());
        showPosPin.getValue(PinPoint.class).setValue(new Point(0, -size.getHeight() / 5));
        addPins(logPin, logOutPin, showPin, anchorPin, gravityPin, showPosPin, savePin, durationPin);
    }

    public LoggerAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(logPin, logOutPin, showPin, anchorPin, gravityPin, showPosPin, savePin, durationPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinObject logObject = getPinValue(runnable, logPin);
        String text = logObject == null ? "" : logObject.toString();
        // 变量插值失败时（诊断非空），把诊断信息附加到输出，弹窗直接可见
        if (interpolationDiag != null) text = text + "【插值诊断:" + interpolationDiag + "】";
        logOutPin.setValue(new PinString(text));
        PinBoolean show = getPinValue(runnable, showPin);
        PinSingleSelect anchor = getPinValue(runnable, anchorPin);
        PinSingleSelect gravity = getPinValue(runnable, gravityPin);
        PinPoint showPos = getPinValue(runnable, showPosPin);
        PinBoolean save = getPinValue(runnable, savePin);

        if (show.getValue()) {
            // 显示时长针脚：0/负数回退默认 1.5 秒，上限 60 秒（ToastFloatView 内再兜底）
            int duration = ((PinInteger) getPinValue(runnable, durationPin)).intValue();
            ToastFloatView.showToast(text, EAnchor.values()[anchor.getIndex()], EAnchor.values()[gravity.getIndex()], showPos.getValue(), duration);
        }

        if (save.getValue()) {
            runnable.addLog(new LogInfo(new NormalLog(text)), 0);
        }

        executeNext(runnable, outPin);
    }

    public Pin getLogPin() {
        return logPin;
    }

    public boolean switchLog() {
        boolean show = showPin.getValue(PinBoolean.class).getValue();
        show = !show;
        showPin.setValue(new PinBoolean(show));
        savePin.setValue(new PinBoolean(show));
        return show;
    }

    public boolean getLogSwitch() {
        return showPin.getValue(PinBoolean.class).getValue();
    }
}
