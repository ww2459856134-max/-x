package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleLineString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 剪贴板触发器：无障碍服务在窗口切换事件时读取系统剪贴板（无障碍服务不受
 * Android 10+ 剪贴板后台访问限制），检测到新内容即触发任务。
 * 内容注入「内容」输出针脚；可填匹配词做关键词过滤（内容包含匹配词才触发）。
 * 注意：Android 12+ 系统可能弹出「已获取剪贴板」提示，属系统知情设计，无法隐藏。
 */
public class ClipboardStartAction extends StartAction {
    private final transient Pin matchPin = new NotLinkAblePin(new PinSingleLineString(), R.string.clipboard_start_action_match);
    private final transient Pin contentPin = new Pin(new PinString(), R.string.clipboard_start_action_content, true);

    public ClipboardStartAction() {
        super(ActionType.CLIPBOARD_START);
        addPins(matchPin, contentPin);
    }

    public ClipboardStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(matchPin, contentPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.ClipboardInfo info = TaskInfoSummary.getInstance().getClipboardInfo();
        if (info != null) {
            contentPin.setValue(PinBase.parseValue(info.content()));
            top.bogey.touch_tool.utils.AppLog.add("Clip", "任务执行", "内容长度=" + info.content().length());
        }
        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        TaskInfoSummary.ClipboardInfo info = TaskInfoSummary.getInstance().getClipboardInfo();
        if (info == null) return false;
        String match = getMatch();
        if (match == null || match.isEmpty()) return true;
        return info.content() != null && info.content().contains(match);
    }

    public String getMatch() {
        String value = matchPin.getValue(PinString.class).getValue();
        return value == null ? null : value.trim();
    }
}
