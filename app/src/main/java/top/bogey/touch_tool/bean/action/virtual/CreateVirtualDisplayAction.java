package top.bogey.touch_tool.bean.action.virtual;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionCheckResult;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinSubType;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_application.PinApplication;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager;
import top.bogey.touch_tool.service.super_user.SuperUser;

/**
 * 创建一块虚拟屏。分辨率配置格式与虚拟屏管理页一致：宽x高/DPI，如 1080x1920/320。
 * 成功输出新的 displayId；失败（Shizuku 未连接、创建失败）走失败分支。
 */
public class CreateVirtualDisplayAction extends ExecuteAction {
    private final transient Pin presetPin = new Pin(new PinString("1080x1920/320"), R.string.vd_pin_preset);
    /// 可选：建屏成功后把指定应用拉到新屏上（留空则不启动）
    private final transient Pin launchAppPin = new Pin(new PinApplication(PinSubType.SINGLE_APP), R.string.vd_pin_launch_app);
    private final transient Pin displayIdPin = new Pin(new PinInteger(), R.string.vd_pin_display_id, true);
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.vd_pin_fail, true);

    public CreateVirtualDisplayAction() {
        super(ActionType.VD_CREATE);
        addPins(presetPin, launchAppPin, displayIdPin, elsePin);
    }

    public CreateVirtualDisplayAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(presetPin, launchAppPin, displayIdPin, elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinString preset = getPinValue(runnable, presetPin);
        String spec = preset.getValue() == null ? "" : preset.getValue().trim();
        if (spec.isEmpty()) spec = ShizukuVirtualDisplayManager.PRESET_PORTRAIT_1080;

        if (!SuperUser.getInstance().isValid()) {
            SuperUser.getInstance().init(result -> {
            });
            executeNext(runnable, elsePin);
            return;
        }

        try {
            int displayId = ShizukuVirtualDisplayManager.createDisplay(spec);
            if (displayId > 0) {
                displayIdPin.getValue(PinInteger.class).setValue(displayId);

                // 启动应用针脚：选了应用就拉到新屏上（与启动应用卡同策略：
                // 不在目标屏时先 force-stop 本体，保证 singleTask 应用落到新屏）
                PinApplication app = getPinValue(runnable, launchAppPin);
                String packageName = app == null ? null : app.getPackageName();
                if (packageName != null && !packageName.isEmpty()) {
                    ShizukuVirtualDisplayManager.Session session = ShizukuVirtualDisplayManager.getSession(displayId);
                    boolean alreadyOnTarget = session != null && packageName.equals(session.packageName);
                    if (!alreadyOnTarget) {
                        ShizukuVirtualDisplayManager.run("am force-stop " + packageName);
                    }
                    String err = ShizukuVirtualDisplayManager.launchAppReliable(displayId, packageName);
                    if (err == null || err.isEmpty()) {
                        if (session != null) session.packageName = packageName;
                    } else {
                        top.bogey.touch_tool.utils.AppLog.e("虚拟屏", "建屏后启动应用失败: " + err);
                    }
                }

                executeNext(runnable, outPin);
                return;
            }
        } catch (Exception ignored) {
        }
        executeNext(runnable, elsePin);
    }

    @Override
    public void check(ActionCheckResult result, Task task) {
        super.check(result, task);
        if (!SuperUser.getInstance().isValid()) {
            result.addResult(ActionCheckResult.ResultType.ERROR, R.string.check_need_super_user_error);
        }
    }
}
