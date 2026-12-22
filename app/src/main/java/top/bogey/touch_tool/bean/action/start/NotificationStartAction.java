package top.bogey.touch_tool.bean.action.start;

import android.app.Notification;

import com.google.gson.JsonObject;

import java.util.Map;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinMap;
import top.bogey.touch_tool.bean.pin.pin_objects.PinSubType;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_application.PinApplication;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_list.PinApplications;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;

public class NotificationStartAction extends StartAction {
    private final transient Pin appsPin = new NotLinkAblePin(new PinApplications(PinSubType.MULTI_APP, MainApplication.getInstance().getString(R.string.common_package)), R.string.pin_app);
    private final transient Pin typePin = new NotLinkAblePin(new PinSingleSelect(R.array.notification_type), R.string.notification_start_action_type);
    // 内容过滤（_46）：留空=不过滤；填了则按正则匹配标题+正文，命中才触发。
    // 正则天然支持多关键词（如 验证码|转账|提现）；写非法正则时退化为纯包含匹配
    private final transient Pin keywordPin = new NotLinkAblePin(new PinString(), R.string.notification_start_action_match);
    // 匹配范围（_47）：0=标题+正文（默认）/ 1=仅标题 / 2=仅正文
    private final transient Pin matchScopePin = new NotLinkAblePin(new PinSingleSelect(R.array.notification_match_scope), R.string.notification_start_action_match_scope);
    private final transient Pin notifyAppPin = new Pin(new PinApplication(PinSubType.SINGLE_APP), R.string.notification_start_action_notify_app, true);
    private final transient Pin notifyTitlePin = new Pin(new PinString(), R.string.notification_start_action_notify_title, true);
    private final transient Pin notifyTextPin = new Pin(new PinString(), R.string.notification_start_action_notify_text, true);
    private final transient Pin notifyValuePin = new Pin(new PinMap(new PinString(), new PinString()), R.string.notification_start_action_notify_value, true);

    public NotificationStartAction() {
        super(ActionType.NOTIFICATION_START);
        addPins(appsPin, typePin, keywordPin, matchScopePin, notifyAppPin, notifyTitlePin, notifyTextPin, notifyValuePin);
    }

    public NotificationStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(appsPin, typePin, keywordPin, matchScopePin, notifyAppPin, notifyTitlePin, notifyTextPin, notifyValuePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.Notification notification = TaskInfoSummary.getInstance().getNotification(getId());
        PinApplication application = new PinApplication(notification.packageName());
        notifyAppPin.setValue(application);
        Map<String, String> content = notification.content();
        PinBase pinBase = PinBase.parseValue(content);
        notifyValuePin.setValue(pinBase);
        notifyTitlePin.getValue(PinString.class).setValue(content.getOrDefault(Notification.EXTRA_TITLE, ""));
        notifyTextPin.getValue(PinString.class).setValue(content.get(Notification.EXTRA_TEXT));
        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        return false;
    }

    public boolean ready(TaskInfoSummary.Notification notification) {
        if (notification == null || notification.content() == null) return false;
        int index = typePin.getValue(PinSingleSelect.class).getIndex();
        if (index != notification.type().ordinal()) return false;
        PinApplication application = new PinApplication(notification.packageName());
        if (!appsPin.getValue(PinApplications.class).contains(application)) return false;
        // 内容过滤（_46/47）：按匹配范围选标题/正文拼接，空关键词直接放行
        String keyword = keywordPin.getValue(PinString.class).getValue();
        if (keyword == null || keyword.trim().isEmpty()) return true;
        String title = String.valueOf(notification.content().get(Notification.EXTRA_TITLE));
        String text = String.valueOf(notification.content().get(Notification.EXTRA_TEXT));
        int scope = matchScopePin.getValue(PinSingleSelect.class).getIndex();
        String full = switch (scope) {
            case 1 -> title;
            case 2 -> text;
            default -> title + "\n" + text;
        };
        if (full.isEmpty()) return false;
        try {
            return java.util.regex.Pattern.compile(keyword).matcher(full).find();
        } catch (java.util.regex.PatternSyntaxException e) {
            return full.contains(keyword);
        }
    }
}
