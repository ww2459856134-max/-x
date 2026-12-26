package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleLineString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinUrlString;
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
    // 触发链接针脚：显示完整触发 URL（私钥自动拼入），点击复制，与「外部调用」卡片的深链针脚同款交互
    private final transient Pin linkPin = new NotLinkAblePin(new PinUrlString(), R.string.cloud_start_action_link);
    // 语音主题针脚：显示主题+006 后缀（巴法云小爱同学接入规则），点击复制；纯展示型，内容由主题实时生成
    private final transient Pin voicePin = new NotLinkAblePin(new PinUrlString(), R.string.cloud_start_action_voice);
    private final transient Pin msgPin = new Pin(new PinString(), R.string.cloud_start_action_msg, true);

    public CloudStartAction() {
        super(ActionType.CLOUD_START);
        addPins(topicPin, linkPin, voicePin, msgPin);
    }

    public CloudStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(topicPin, linkPin, voicePin, msgPin);
        // linkPin/voicePin 是纯展示型针脚（内容由 UI 实时生成）：reAddPin 的字符串族兼容分支会把
        // 旧版本针脚（如 v386 前的私钥针脚）的值/类型同步进来，导致显示脏数据（tt:// 深链）。
        // 加载后强制重置为干净的 URL 型空值。
        linkPin.setValue(new PinUrlString());
        voicePin.setValue(new PinUrlString());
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
        String topic = getTopic();
        if (topic == null || topic.isEmpty()) return false;
        String voiceTopic = getVoiceTopic();
        boolean topicMatched = topic.equals(info.topic()) || (voiceTopic != null && voiceTopic.equals(info.topic()));
        return topicMatched && getUids().contains(info.uid());
    }

    /** 私钥来自全局设置（支持多个，逗号分隔） */
    public java.util.List<String> getUids() {
        return SettingSaver.getBemfaUids();
    }

    /** 第一个私钥（触发链接展示用） */
    public String getUid() {
        java.util.List<String> uids = getUids();
        return uids.isEmpty() ? "" : uids.get(0);
    }

    public String getTopic() {
        String value = topicPin.getValue(PinString.class).getValue();
        return value == null ? null : value.trim();
    }

    /** 小爱同学语音主题：主题加 006 后缀（巴法云小爱接入规则），App 会自动订阅；主题本身已以 006 结尾则直接用 */
    public String getVoiceTopic() {
        String topic = getTopic();
        if (topic == null || topic.isEmpty()) return null;
        if (topic.endsWith("006")) return topic;
        return topic + "006";
    }

    /** 生成完整触发链接：私钥取自全局设置，主题取自卡片，msg 给默认示例 */
    public String buildTriggerLink() {
        String uid = getUid();
        if (uid == null || uid.isEmpty()) return "http://apis.bemfa.com/va/sendMessage?uid=请先在设置页填写云端触发私钥&topic=" + (getTopic() == null || getTopic().isEmpty() ? "qianDao" : getTopic()) + "&type=3&msg=hello";
        String topic = getTopic();
        if (topic == null || topic.isEmpty()) topic = "qianDao";
        return "http://apis.bemfa.com/va/sendMessage?uid=" + uid + "&topic=" + topic + "&type=3&msg=hello";
    }
}
