package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.regex.Pattern;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.PinSubType;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_application.PinApplication;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_list.PinApplications;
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
 *  - 来源应用：应用选择器多选（手动执行卡片同款），仅在选中应用内复制时触发，留空不限；
 *    来源未知时（极少见）若选了应用则不触发
 */
public class ClipboardStartAction extends StartAction {
    private final transient Pin matchPin = new NotLinkAblePin(new PinSingleLineString(), R.string.clipboard_start_action_match);
    private final transient Pin appFilterPin = new NotLinkAblePin(new PinApplications(PinSubType.MULTI_APP), R.string.clipboard_start_action_app_filter);
    private final transient Pin regexPin = new NotLinkAblePin(new PinBoolean(), R.string.clipboard_start_action_regex);
    private final transient Pin contentPin = new Pin(new PinString(), R.string.clipboard_start_action_content, true);

    public ClipboardStartAction() {
        super(ActionType.CLIPBOARD_START);
        addPins(matchPin, appFilterPin, regexPin, contentPin);
    }

    public ClipboardStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(matchPin, appFilterPin, regexPin, contentPin);
        migrateLegacyAppFilter();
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

        // 来源应用过滤：复用 PinApplications.contains 的完整语义——
        // 勾选「通用」= 匹配所有应用（还可配合排除应用），只勾应用则精确匹配
        try {
            PinBase filterValue = appFilterPin.getValue();
            if (filterValue instanceof PinApplications apps && !apps.isEmpty()) {
                String source = info.sourcePkg();
                if (source == null || source.isEmpty()) {
                    top.bogey.touch_tool.utils.AppLog.add("Clip", "触发器", "选了来源应用但本次来源未知，跳过触发");
                    return false;
                }
                if (!apps.contains(new PinApplication(source))) {
                    top.bogey.touch_tool.utils.AppLog.add("Clip", "触发器", "来源 " + source + " 不在过滤名单中，跳过触发");
                    return false;
                }
            }
        } catch (Throwable t) {
            top.bogey.touch_tool.utils.AppLog.add("Clip", "触发器", "来源过滤读取异常，已忽略: " + t);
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

    /**
     * 旧存档迁移：1980 前本针脚是字符串输入（逗号分隔包名），直接 cast 到
     * PinApplications 会在 ready() 抛 ClassCastException 导致触发器整体失效。
     * 加载时把旧字符串值转换成应用列表（按逗号拆分为 PinApplication）。
     */
    private void migrateLegacyAppFilter() {
        try {
            PinBase value = appFilterPin.getValue();
            if (value instanceof PinSingleLineString) {
                PinApplications apps = new PinApplications(PinSubType.MULTI_APP);
                String raw = ((PinString) value).getValue();
                if (raw != null && !raw.trim().isEmpty()) {
                    for (String pkg : raw.split("[,，]")) {
                        String p = pkg.trim();
                        if (!p.isEmpty()) apps.add(new PinApplication(p));
                    }
                }
                appFilterPin.setValue(apps);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 防御式提取过滤名单：任何异常都降级为「不过滤」，绝不让触发器死在 ready 上 */
    private List<String> extractFilterPkgs() {
        try {
            PinBase value = appFilterPin.getValue();
            if (!(value instanceof PinApplications apps)) return List.of();
            return new java.util.ArrayList<>(apps.getPackageNames());
        } catch (Throwable t) {
            top.bogey.touch_tool.utils.AppLog.add("Clip", "触发器", "来源过滤读取异常，已忽略: " + t);
            return List.of();
        }
    }

    public String getMatch() {
        String value = matchPin.getValue(PinString.class).getValue();
        return value == null ? null : value.trim();
    }

    public boolean isRegexEnabled() {
        Boolean value = regexPin.getValue(PinBoolean.class).getValue();
        return Boolean.TRUE.equals(value);
    }
}
