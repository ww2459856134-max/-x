package top.bogey.touch_tool.bean.action.start;

import com.google.gson.JsonObject;

import java.util.Map;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinMap;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleLineString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * Webhook 触发器：App 内嵌 HTTP Server（默认端口 8765），
 * 任何网络设备访问 http://手机IP:8765/&lt;路径&gt; 即可触发本任务。
 * URL 查询参数与 POST 请求体自动注入任务（参数→参数针脚，请求体→请求体针脚）。
 * 与「外部调用」的区别：外部调用只能被手机本机的深链/快捷方式唤起，
 * Webhook 可以被电脑、服务器、其他手机、iOS 快捷指令等跨设备触发。
 */
public class WebhookStartAction extends StartAction {
    private final transient Pin pathPin = new NotLinkAblePin(new PinSingleLineString(), R.string.webhook_start_action_path);
    private final transient Pin paramsPin = new Pin(new PinMap(new PinString(), new PinString()), R.string.webhook_start_action_params, true);
    private final transient Pin bodyPin = new Pin(new PinString(), R.string.webhook_start_action_body, true);

    public WebhookStartAction() {
        super(ActionType.WEBHOOK_START);
        addPins(pathPin, paramsPin, bodyPin);
    }

    public WebhookStartAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(pathPin, paramsPin, bodyPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        super.execute(runnable, pin);
        TaskInfoSummary.WebhookInfo info = TaskInfoSummary.getInstance().getWebhookInfo();
        if (info == null) return;

        paramsPin.setValue(PinBase.parseValue(info.params()));
        bodyPin.setValue(PinBase.parseValue(info.body()));

        executeNext(runnable, executePin);
    }

    @Override
    public boolean ready() {
        TaskInfoSummary.WebhookInfo info = TaskInfoSummary.getInstance().getWebhookInfo();
        if (info == null) return false;
        String path = getPath();
        if (path == null || path.isEmpty()) return false;
        return path.equals(info.path());
    }

    public String getPath() {
        String value = pathPin.getValue(PinString.class).getValue();
        // 容错：输入框常带首尾换行/空格（多行输入、输入法自动换行），匹配前统一去掉
        return value == null ? null : value.trim();
    }
}
