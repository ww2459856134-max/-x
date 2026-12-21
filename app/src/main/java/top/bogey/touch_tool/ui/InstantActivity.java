package top.bogey.touch_tool.ui;

import android.content.Intent;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.action.start.InnerStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.action.start.TimeStartAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.save.log.LogSaver;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.other.log.NormalLog;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.task.Variable;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.ui.tool.ToolView;
import top.bogey.touch_tool.utils.AppUtil;

public class InstantActivity extends BaseActivity {
    public static final String INTENT_KEY_DO_ACTION = "INTENT_KEY_DO_ACTION";
    public static final String TASK_ID = "TASK_ID";
    public static final String ACTION_ID = "ACTION_ID";
    public static final String PIN_ID = "PIN_ID";

    @Override
    protected void onStart() {
        super.onStart();

        Intent intent = getIntent();
        handleIntent(intent);
        finish();
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        setIntent(null);

        String action = intent.getAction();

        if (Intent.ACTION_VIEW.equals(action)) {
            Uri uri = intent.getData();
            if (uri != null) {
                String scheme = uri.getScheme();
                if ("tt".equals(scheme)) {
                    if ("do_action".equals(uri.getHost()) && uri.getQuery() != null) {
                        HashMap<String, String> params = new HashMap<>();
                        for (String name : uri.getQueryParameterNames()) {
                            params.put(name, uri.getQueryParameter(name));
                        }
                        String taskId = params.remove(TASK_ID);
                        String actionId = params.remove(ACTION_ID);
                        doAction(taskId, actionId, null, params);
                    }

                    if ("open_tool".equals(uri.getHost())) {
                        ToolView.openTool(this, uri.getQuery());
                    }
                }
            }
        } else if (Intent.ACTION_SEND.equals(action)) {
            Object object = null;
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) {
                String type = getContentResolver().getType(uri);
                if (type != null) {
                    if (type.startsWith("image")) {
                        try (InputStream inputStream = getContentResolver().openInputStream(uri)) {
                            object = BitmapFactory.decodeStream(inputStream);
                        } catch (IOException ignored) {
                        }
                    } else if (type.startsWith("text")) {
                        object = new String(AppUtil.readFile(this, uri));
                    }

                }
            } else {
                object = intent.getStringExtra(Intent.EXTRA_TEXT);
            }
            if (object != null) {
                PinBase pinBase = PinBase.parseValue(object);
                if (pinBase instanceof PinObject pinObject) {
                    TaskInfoSummary.getInstance().tryStartShareTask(pinObject);
                }
            }
        } else if (INTENT_KEY_DO_ACTION.equals(action)) {
            String taskId = intent.getStringExtra(TASK_ID);
            String actionId = intent.getStringExtra(ACTION_ID);
            String pinId = intent.getStringExtra(PIN_ID);
            doAction(taskId, actionId, pinId, null);
        }
    }

    /** 逐级查找起始卡片：解析副本 → 内存原版 → 任务里第一张启用的定时卡（兜底）；[0]=action [1]=所属任务 */
    private static Object[] findStartAction(Task task, Task copy, String actionId) {
        Action action = (copy != task) ? copy.getAction(actionId) : null;
        Task owner = action != null ? copy : task;
        if (action == null) action = task.getAction(actionId);
        if (action == null) {
            for (Action a : task.getActions(TimeStartAction.class)) {
                if (a instanceof TimeStartAction timeStart && timeStart.isEnable()) {
                    action = a;
                    owner = task;
                    break;
                }
            }
        }
        return new Object[]{action, owner};
    }

    public static void doAction(String taskId, String actionId, String pinId, Map<String, String> params) {
        if (taskId == null || actionId == null) return;

        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null || !service.isEnabled()) {
            LogSaver.getInstance().addLog(taskId, new LogInfo(new NormalLog("定时触发失败：无障碍服务未连接或未启用")), true);
            return;
        }

        // 通知栏一键全局暂停时，到点的闹钟不再执行（日志说明原因）
        if (SettingSaver.TIMERS_PAUSED.get()) {
            LogSaver.getInstance().addLog(taskId, new LogInfo(new NormalLog("定时触发跳过：定时执行已被通知栏一键暂停")), true);
            return;
        }

        Task task = TaskSaver.getInstance().getTask(taskId);
        if (task == null) {
            LogSaver.getInstance().addLog(taskId, new LogInfo(new NormalLog("定时触发失败：任务不存在或已删除")), true);
            return;
        }
        Task copy = task.copy();
        if (copy == null) copy = task;

        // 解析副本优先，丢卡时逐级兜底到内存原版任务，最后按类型兜底
        Object[] found = findStartAction(task, copy, actionId);
        Action action = (Action) found[0];
        Task owner = (Task) found[1];
        if (action == null) {
            String detail = Action.ActionDeserializer.lastError;
            LogSaver.getInstance().addLog(taskId, new LogInfo(new NormalLog("定时触发失败：找不到起始卡片" + (detail != null ? "（" + detail + "）" : "（任务反序列化异常），请重新保存任务后重试"))), true);
            return;
        }
        if (action instanceof StartAction startAction && !startAction.isEnable()) {
            LogSaver.getInstance().addLog(taskId, new LogInfo(new NormalLog("定时触发失败：起始卡片已被停用")), true);
            return;
        }

        if (action instanceof TimeStartAction timeStartAction) {
            // 到点先收掉倒计时进度通知
            service.cancelCountdownNotification(taskId, timeStartAction.getId());
            // 推进倒计时状态：序列/变量模式步进到下一项（循环），仅数值模式清零（一次性），随后重排下一轮
            if (timeStartAction.hasCountdown()) {
                timeStartAction.advanceCountdown();
                owner.save();
            }
            service.addAlarm(owner, timeStartAction);
        }

        if (action instanceof StartAction startAction) {
            if (params != null) {
                params.forEach((key, value) -> {
                    Variable var = owner.findVariableByName(key);
                    if (var != null) var.getSaveValue().cast(value);

                    Pin pin = startAction.getPinByTitle(key);
                    if (pin != null && pin.getValue() instanceof PinObject pinObject) {
                        pinObject.cast(value);
                    }
                });
            }
            service.runTask(owner, startAction);
        } else {
            if (pinId == null) return;
            Pin pin = action.getPinById(pinId);
            if (pin == null) return;

            InnerStartAction innerStartAction = new InnerStartAction(pin);
            service.runTask(owner, innerStartAction);
        }
    }
}
