package top.bogey.touch_tool.bean.action.logic;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.DynamicPinsAction;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinAdd;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.service.TaskRunnable;

/**
 * 如果…就…
 * <p>
 * 支持条件组：第一个条件针脚固定，可点加号继续添加条件针脚，
 * 按「条件组合」选择全部满足（且）/ 任一满足（或），短路求值。
 * 老任务没有条件组针脚时行为不变（单条件即全部满足语义）。
 */
public class IfConditionAction extends ExecuteAction implements DynamicPinsAction {
    private final static Pin morePin = new Pin(new PinBoolean(), R.string.pin_boolean_condition);

    private final transient Pin conditionPin = new Pin(new PinBoolean(), R.string.pin_boolean_condition);
    private final transient Pin modePin = new Pin(new PinSingleSelect(R.array.if_condition_mode, 0), R.string.if_action_condition_mode);
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.if_action_else, true);

    public IfConditionAction() {
        super(ActionType.IF_LOGIC);
        addPins(conditionPin, modePin, elsePin);
    }

    public IfConditionAction(JsonObject jsonObject) {
        super(jsonObject);
        // 顺序无关恢复（_6j）：不再按位置逐个消费 tmpPins。历史版本曾把「条件组合」
        // 存到「未达成」之后，按位置消费会错位——未达成（PinExecute）对上条件针脚
        // （PinBoolean）后连线被"消费但不回填"吞掉，表现为编辑时已连线、运行时
        // 分支不走。改为按类型全量扫描：布尔=条件（含动态），单选=条件组合，
        // 执行=未达成，其余（旧版添加针脚等）丢弃，最后按固定顺序重排列。
        List<Pin> booleans = new ArrayList<>();
        Pin single = null;
        Pin execute = null;
        for (Pin tmp : tmpPins) {
            if (tmp == null) continue;
            if (tmp.getValue() instanceof PinSingleSelect) {
                if (single == null) single = tmp;
            } else if (tmp.getValue() instanceof PinExecute) {
                if (execute == null) execute = tmp;
            } else if (tmp.getValue() instanceof PinBoolean) {
                booleans.add(tmp);
            }
        }
        tmpPins.clear();
        if (execute != null) elsePin.sync(execute);
        if (single != null) modePin.sync(single);
        if (!booleans.isEmpty()) conditionPin.sync(booleans.get(0));
        // 固定顺序重排：条件 → 组合 → 动态条件… → 未达成
        addPin(conditionPin);
        addPin(modePin);
        for (int i = 1; i < booleans.size(); i++) {
            Pin copy = morePin.newCopy();
            copy.sync(booleans.get(i));
            addPin(copy);
        }
        addPin(elsePin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        List<Pin> conditions = new ArrayList<>();
        conditions.add(conditionPin);
        for (Pin dynamicPin : getDynamicPins()) {
            if (dynamicPin.getValue() instanceof PinBoolean) conditions.add(dynamicPin);
        }

        // 且：全部为真才成立；或：任一为真即成立；均短路求值，后面的条件不再取值
        boolean isAnd = getModeIndex() == 0;
        boolean result = isAnd;
        for (Pin condition : conditions) {
            PinBoolean value = getPinValue(runnable, condition);
            boolean current = value.getValue();
            if (isAnd && !current) {
                result = false;
                break;
            }
            if (!isAnd && current) {
                result = true;
                break;
            }
        }

        if (result) {
            executeNext(runnable, outPin);
        } else {
            markUnachieved();
            // 未达成分支诊断（_6c）：连线真丢了（幽灵连线）或本来就没连时，executeNext 会静默
            // return——用户看到"不走执行针脚也不走未达成针脚"。这里补提示区分两种情况。
            // 附实例指纹与全针脚连接明细：UI 显示有连线但执行读不到时，可以立即看出
            // 是「两个任务实例」（hash 不同）还是「针脚连接恢复丢失」（links 分布异常）
            if (!elsePin.isLinked()) {
                StringBuilder diag = new StringBuilder("提示：「" + getTitle() + "」条件不成立，但「未达成」分支没有连线");
                diag.append("｜实例#").append(Integer.toHexString(System.identityHashCode(this)));
                diag.append("｜elsePin#").append(Integer.toHexString(System.identityHashCode(elsePin)));
                diag.append("｜elsePin在列表=").append(getPins().contains(elsePin));
                diag.append("｜未达成 links=").append(elsePin.getLinks());
                diag.append("｜针脚明细=");
                for (Pin p : getPins()) {
                    diag.append("[").append(p.getTitle()).append("/out=").append(p.isOut())
                            .append("/#").append(Integer.toHexString(System.identityHashCode(p)))
                            .append("/links=").append(p.getLinks().size()).append("]");
                }
                runnable.addLog(diag.toString());
            }
            executeNext(runnable, elsePin);
        }
    }

    @Override
    public List<Pin> getDynamicPins() {
        List<Pin> pins = new ArrayList<>();
        boolean start = false;
        for (Pin p : getPins()) {
            if (p == elsePin) start = false;
            if (start) pins.add(p);
            if (p == modePin) start = true;
        }
        return pins;
    }

    /** 顶部工具栏的加号按钮：在“未达成”输出前追加一个条件输入针脚。 */
    public void addCondition() {
        Pin pin = new Pin(new PinBoolean(), R.string.pin_boolean_condition, false, true);
        int index = getPins().indexOf(elsePin);
        if (index < 0) addPin(pin);
        else addPin(index, pin);
    }

    private int getModeIndex() {
        return modePin.getValue(PinSingleSelect.class).getIndex();
    }

    public Pin getConditionPin() {
        return conditionPin;
    }
}
