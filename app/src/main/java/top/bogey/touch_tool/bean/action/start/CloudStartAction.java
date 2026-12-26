package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleLineString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 云端触发器：通过巴法云（bemfa.com）消息通道实现外网触发。
 * App 以设置页配置的巴法云私钥(UID)登录云端并订阅主题，任何设备/服务通过一行 HTTP 请求
 * （如 http://apis.bemfa.com/va/sendMessage?uid=私钥&topic=主题&type=3&msg=内容）
 * 即可从公网触发本任务，消息内容注入「消息」输出针脚。
 * 无需内网穿透、无需公网 IP、无需安装其他 App。
 * 私钥在「设置 → 云端触发私钥」中配置（邮箱注册 cloud.bemfa.com 即可获取），主题由 App 自动创建。
 */
public class CloudStartAction extends StartAction {
    private final transient Pin topicPin = new NotLinkAblePin(new PinSingleLineString(), R.string.cloud_start_action_topic);
    private final transient Pin msgPin = new Pin(new PinString(), R.string.cloud_start_action_msg, true);

    public CloudStartAction() {
        super(ActionType.CLOUD_START);
        addPins(topicPin, msgPin);
    }

    public CloudStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(topicPin, msgPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.CloudInfo info = TaskInfoSummary.getInstance().getCloudInfo();
        if (info == null) return;

        msgPin.setValue(PinBase.parseValue(info.msg()));

        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        TaskInfoSummary.CloudInfo info = TaskInfoSummary.getInstance().getCloudInfo();
        if (info == null) return false;
        String uid = getUid();
        String topic = getTopic();
        if (uid == null || uid.isEmpty() || topic == null || topic.isEmpty()) return false;
        return uid.equals(info.uid()) && topic.equals(info.topic());
    }

    /** 私钥来自全局设置（设置 → 云端触发私钥） */
    public String getUid() {
        String value = SettingSaver.CLOUD_BEMFA_UID.get();
        return value == null ? null : value.trim();
    }

    public String getTopic() {
        String value = topicPin.getValue(PinString.class).getValue();
        return value == null ? null : value.trim();
    }
}
