package top.bogey.touch_tool.bean.action.parent;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.service.TaskRunnable;

public abstract class FindExecuteAction extends ExecuteAction {
    protected final transient Pin elsePin = new Pin(new PinExecute(), R.string.if_action_else, true);
    protected final transient Pin timeoutPin = new Pin(new PinInteger(3000), R.string.wait_if_action_timeout, false, false, true);
    protected final transient Pin intervalPin = new Pin(new PinInteger(100), R.string.find_execute_action_interval, false, false, true);

    public FindExecuteAction(ActionType type) {
        super(type);
        addPins(elsePin, timeoutPin, intervalPin);
    }

    public FindExecuteAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(elsePin, timeoutPin, intervalPin);
    }

    @Override
    public final void execute(TaskRunnable runnable, Pin pin) {
        PinNumber<?> timeout = getPinValue(runnable, timeoutPin);
        PinNumber<?> interval = getPinValue(runnable, intervalPin);

        long startTime = System.currentTimeMillis();
        boolean found = find(runnable);
        while (!found) {
            if (runnable.isCurrentInterrupt()) {
                // 中断路径也要走收尾钩子：子类可能还挂着未输出的诊断信息
                onFindFinished(runnable, false, System.currentTimeMillis() - startTime);
                return;
            }
            if (timeout.intValue() < System.currentTimeMillis() - startTime) break;
            runnable.sleep(interval.intValue());
            found = find(runnable);
        }

        onFindFinished(runnable, found, System.currentTimeMillis() - startTime);

        if (found) {
            executeNext(runnable, outPin);
        } else {
            markUnachieved();
            executeNext(runnable, elsePin);
        }
    }

    /**
     * 找图结束钩子（无论命中、超时未达还是被中断都会回调一次）。
     * 子类可用来输出本轮识别的汇总信息（如识别路径诊断）。
     *
     * @param found   最终是否命中
     * @param elapsed 从进入本卡到结束的总耗时（含重试与等待间隔）
     */
    protected void onFindFinished(TaskRunnable runnable, boolean found, long elapsed) {
    }

    public abstract boolean find(TaskRunnable runnable);
}
