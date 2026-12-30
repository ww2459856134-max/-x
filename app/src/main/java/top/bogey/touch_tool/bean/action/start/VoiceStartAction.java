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
 * 语音触发（_6l）：本地语音识别，说出关键词即触发任务。
 * 无障碍服务持有系统 SpeechRecognizer 持续监听（含部分结果），识别文本
 * 命中任一关键词即运行本任务；命中文本写入输出针脚供下游使用。
 * 识别能力依赖系统的语音识别服务（MIUI 自带中文识别），离线可用性由系统识别服务决定。
 */
public class VoiceStartAction extends StartAction {
    private final transient Pin keywordsPin = new NotLinkAblePin(new PinSingleLineString(), R.string.voice_start_action_keywords);
    private final transient Pin textPin = new Pin(new PinSingleLineString(), R.string.voice_start_action_text, true);

    public VoiceStartAction() {
        super(ActionType.VOICE_START);
        addPins(keywordsPin, textPin);
    }

    public VoiceStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(keywordsPin, textPin);
    }

    public String getKeywords() {
        PinString value = keywordsPin.getValue(PinString.class);
        return value == null ? null : value.getValue();
    }

    /** 识别文本包含任一关键词即命中；关键词以逗号/顿号/空格分隔 */
    public boolean matchKeywords(String text) {
        if (text == null || text.isEmpty()) return false;
        String keywords = getKeywords();
        if (keywords == null || keywords.trim().isEmpty()) return false;
        String lower = text.toLowerCase();
        for (String keyword : keywords.split("[,，、\\s]+")) {
            if (keyword == null || keyword.trim().isEmpty()) continue;
            if (lower.contains(keyword.trim().toLowerCase())) return true;
        }
        return false;
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        String text = TaskInfoSummary.getInstance().getVoiceText(getId());
        if (text != null) textPin.setValue(PinBase.parseValue(text));
        executeNext(runnable, executePin);
    }
}
