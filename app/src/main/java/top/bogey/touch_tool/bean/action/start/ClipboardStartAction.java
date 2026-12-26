package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import java.util.regex.Pattern;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleLineString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 剪贴板触发器：检测到新剪贴板内容即触发任务（宽松信号捕获 + 焦点抢取读取，
 * 详见 ClipboardWatchManager）。内容注入「内容」输出针脚。
 *
 * 过滤/路由：
 *  - 匹配词：内容包含匹配词才触发；开启「正则匹配」后按正则 find（部分匹配）
 *  - 来源应用包名：仅在指定应用内复制时触发，多个用逗号分隔，留空不限；
 *    来源未知时（极少见）若填写了过滤则不触发
 */
public class ClipboardStartAction extends StartAction {
    private final transient Pin matchPin = new NotLinkAblePin(new PinSingleLineString(), R.string.clipboard_start_action_match);
    private final transient Pin appFilterPin = new NotLinkAblePin(new PinSingleLineString(), R.string.clipboard_start_action_app_filter);
    private final transient Pin regexPin = new NotLinkAblePin(new PinBoolean(), R.string.clipboard_start_action_regex);
    private final transient Pin contentPin = new Pin(new PinString(), R.string.clipboard_start_action_content, true);

    public ClipboardStartAction() {
        super(ActionType.CLIPBOARD_START);
        addPins(matchPin, appFilterPin, regexPin, contentPin);
    }

    public ClipboardStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(matchPin, appFilterPin, regexPin, contentPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.ClipboardInfo info = TaskInfoSummary.getInstance().getClipboardInfo();
        if (info != null) {
            contentPin.setValue(PinBase.parseValue(info.content()));
            top.bogey.touch_tool.utils.AppLog.add("Clip", "任务执行", "内容长度=" + info.content().length()
                    + (info.sourcePkg() != null ? " 来源=" + info.sourcePkg() : ""));
        }
        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        TaskInfoSummary.ClipboardInfo info = TaskInfoSummary.getInstance().getClipboardInfo();
        if (info == null) return false;
        String content = info.content();
        if (content == null) return false;

        // 来源应用过滤：填写了包名但本次来源未知 → 不触发（输出日志便于诊断）
        String appFilter = getAppFilter();
        if (appFilter != null && !appFilter.isEmpty()) {
            String source = info.sourcePkg();
            if (source == null || source.isEmpty()) {
                top.bogey.touch_tool.utils.AppLog.add("Clip", "来源过滤", "本次复制来源未知，任务跳过（名单=" + appFilter + "）");
                return false;
            }
            boolean matched = false;
            for (String pkg : appFilter.split("[,，]")) {
                if (pkg.trim().equals(source)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                top.bogey.touch_tool.utils.AppLog.add("Clip", "来源过滤", "来源 " + source + " 不在名单（" + appFilter + "），任务跳过");
                return false;
            }
        }

        // 内容匹配：普通包含匹配，或正则 find
        String match = getMatch();
        if (match == null || match.isEmpty()) return true;
        if (isRegexEnabled()) {
            try {
                return Pattern.compile(match).matcher(content).find();
            } catch (Exception ignored) {
                return false; // 非法正则不触发
            }
        }
        return content.contains(match);
    }

    public String getMatch() {
        String value = matchPin.getValue(PinString.class).getValue();
        return value == null ? null : value.trim();
    }

    public String getAppFilter() {
        String value = appFilterPin.getValue(PinString.class).getValue();
        return value == null ? null : value.trim();
    }

    public boolean isRegexEnabled() {
        Boolean value = regexPin.getValue(PinBoolean.class).getValue();
        return Boolean.TRUE.equals(value);
    }
}
