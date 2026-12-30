package top.bogey.touch_tool.bean.action;

import com.google.gson.annotations.SerializedName;

import android.graphics.Point;
import android.util.Log;

import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Constructor;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.base.Identity;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.other.log.NormalLog;
import top.bogey.touch_tool.bean.other.run.RunResultSaver;
import top.bogey.touch_tool.bean.other.watcher.VariableWatcher;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.PinDescribe;
import top.bogey.touch_tool.bean.pin.PinRunValueRecorder;
import top.bogey.touch_tool.bean.pin.PinListener;
import top.bogey.touch_tool.bean.pin.pin_objects.PinAdd;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinMap;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.PinValueArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_list.PinList;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.variable.VariableSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.task.Variable;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinCodeString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;

import top.bogey.touch_tool.utils.GsonUtil;
import top.bogey.touch_tool.utils.MathExpression;
import top.bogey.touch_tool.utils.VariableInterpolation;

public abstract class Action extends Identity implements PinListener {
    // 任务中只能存在一个
    public final static int SINGLE_IN_TASK = 1;
    // 任务中这个动作互相同步数据
    public final static int SYNC_IN_TASK = 2;


    @SerializedName("type")
    private final ActionType type;
    @SerializedName("pins")
    private final List<Pin> pins = new ArrayList<>();

    @SerializedName("expandType")
    private ExpandType expandType;
    @SerializedName("locked")
    private boolean locked = false;

    // 最近一次变量插值的诊断信息（null=全部替换成功），供输出日志等动作展示
    public transient String interpolationDiag;
    @SerializedName("pos")
    private Point pos = new Point();

    protected transient List<Pin> tmpPins = new ArrayList<>();
    protected final transient Set<ActionListener> listeners = new HashSet<>();

    private transient int flag = 0;

    protected Action(ActionType type) {
        this.type = type;
        // MMKV 存档损坏时索引可能越界，夹回合法区间
        int expandIdx = SettingSaver.BLUEPRINT_CARD_EXPAND_STATE.get();
        ExpandType[] types = ExpandType.values();
        expandType = types[Math.max(0, Math.min(types.length - 1, expandIdx))];
    }

    protected Action(JsonObject jsonObject) {
        super(jsonObject);
        type = GsonUtil.getAsObject(jsonObject, "type", ActionType.class, null);
        assert type != null;
        expandType = GsonUtil.getAsObject(jsonObject, "expandType", ExpandType.class, ExpandType.HALF);
        locked = GsonUtil.getAsBoolean(jsonObject, "locked", false);
        pos = GsonUtil.getAsObject(jsonObject, "pos", Point.class, new Point());
        tmpPins = GsonUtil.getAsObject(jsonObject, "pins", TypeToken.getParameterized(ArrayList.class, Pin.class).getType(), new ArrayList<>());
        // 旧版本存档可能在 pins 数组里写入 null 元素（Gson 对 JSON null 不走自定义反序列化器，
        // 直接留下 Java null），后续 reAddPin 对 null 调用会 NPE 导致整卡降级。加载时统一过滤。
        if (tmpPins != null && tmpPins.removeIf(Objects::isNull)) {
            Log.d("TAG", "filtered null pin entries from saved pins");
        }
    }

    public void addPin(Pin pin) {
        addPin(pins.size(), pin);
    }

    public void addPin(Pin flag, Pin pin) {
        int index = pins.indexOf(flag);
        if (index == -1) return;
        addPin(index, pin);
    }

    public void addPin(int index, Pin pin) {
        if (pin == null) return;
        if (getPinById(pin.getId()) != null) return;
        pins.add(index, pin);
        pin.setOwnerId(getId());
        pin.addListener(this);
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinAdded(pin, index));
    }

    public void addPins(Pin... pins) {
        for (Pin pin : pins) addPin(pin);
    }

    // 从临时列表中获取一个类似的针脚加入到正式列表中
    public void reAddPin(Pin def) {
        reAddPin(def, false);
    }

    public void reAddPin(Pin def, boolean backSync) {
        if (!tmpPins.isEmpty()) {
            Pin tmpPin = tmpPins.get(0);
            if (tmpPin == null) {
                // 容错：null 元素直接消费丢弃，避免对 null 调用触发 NPE
                tmpPins.remove(0);
            } else if (def.isSameClass(tmpPin)) {
                tmpPins.remove(0);
                def.sync(tmpPin);
            } else if (def.getValue() instanceof PinString && tmpPin.getValue() instanceof PinString) {
                // 字符串族子类型升级（如普通文本升级为文件路径/代码文本）：保留旧值与连线
                tmpPins.remove(0);
                def.sync(tmpPin);
            } else {
                // 类型不匹配说明该位置的旧值不可复用。但先别急着丢（_6g）：
                // 针脚顺序在保存/编辑过程中可能被打乱（如动态条件针脚跑到未达成之后），
                // 按位置消费会错位——未达成（PinExecute）对上条件针脚（PinBoolean），
                // 它携带的连线就被"消费但不回填"吞掉，表现为编辑时已连线、
                // 运行时分支没连线。这里向后扫描找同类旧针脚优先回填。
                tmpPins.remove(0);
                for (int i = 0; i < tmpPins.size(); i++) {
                    Pin candidate = tmpPins.get(i);
                    if (candidate != null && def.isSameClass(candidate)) {
                        tmpPins.remove(i);
                        def.sync(candidate);
                        return;
                    }
                }
                if (backSync) {
                    def.setValue(tmpPin.getValue());
                    def.sync(tmpPin);
                }
            }
        }
        addPin(def);
    }

    public void reAddPins(Pin... pins) {
        List<Pin> list = new ArrayList<>(Arrays.asList(pins));
        for (Pin e : list) reAddPin(e);
    }

    // 从临时列表获取一系列类似针脚加入到正式列表中，直到出现添加针脚为止
    public void reAddPins(Pin def) {
        if (tmpPins.isEmpty()) {
            return;
        }

        Pin tmpPin = tmpPins.get(0);
        while (!tmpPins.isEmpty() && !(tmpPin != null && tmpPin.isSameClass(PinAdd.class))) {
            if (tmpPin == null) {
                tmpPins.remove(0);
            } else if (def.isSameClass(tmpPin)) {
                Pin copy = def.newCopy();
                if (copy.getTitleId() == 0) {
                    copy.setTitle(tmpPin.getTitle());
                }
                reAddPin(copy);
            } else {
                tmpPins.remove(0);
            }
            if (tmpPins.isEmpty()) break;
            tmpPin = tmpPins.get(0);
        }
    }

    // 动态针脚工厂：动态参数卡片（DynamicParamsActionCard）的添加按钮调用
    // 需要自定义动态针脚类型的动作覆写此方法
    public Pin createDynamicPin() {
        return new Pin(new PinString(), 0, true, true);
    }

    // 从临时列表获取一系列针脚加入到正式列表中，直到出现添加针脚或到结束
    public void reAddPins(Pin def, boolean toEnd) {
        if (tmpPins.isEmpty()) {
            return;
        }

        Pin tmpPin = tmpPins.get(0);
        while (!tmpPins.isEmpty() && (toEnd || !(tmpPin != null && tmpPin.isSameClass(PinAdd.class)))) {
            if (tmpPin == null) {
                // 容错：null 元素直接消费丢弃
                tmpPins.remove(0);
                if (tmpPins.isEmpty()) break;
                tmpPin = tmpPins.get(0);
                continue;
            }
            if (def != null) tmpPin.setTitleId(def.getTitleId());
            addPin(tmpPin);
            tmpPins.remove(0);

            if (tmpPins.isEmpty()) break;
            tmpPin = tmpPins.get(0);
        }
    }

    public void removePin(Pin pin) {
        if (pin == null) return;
        if (pins.remove(pin)) {
            pin.removeListener(this);
            listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinRemoved(pin));
        }
    }

    public void removePin(Task context, Pin pin) {
        if (pin == null) return;
        pin.clearLinks(context);
        removePin(pin);
    }

    public Pin getPinById(String id) {
        return pins.stream().filter(pin -> pin.getId().equals(id)).findFirst().orElse(null);
    }

    public Pin getPinByUid(String uid) {
        return pins.stream().filter(pin -> pin.getUid().equals(uid)).findFirst().orElse(null);
    }

    public Pin getPinByTitle(String title) {
        return pins.stream().filter(p -> p.isOut() && p.getTitle().equals(title)).findFirst().orElse(null);
    }

    public Pin findConnectToAblePin(Pin pin) {
        return pins.stream().filter(p -> p.linkAble() && p.linkAble(pin)).findFirst().orElse(null);
    }

    public void addListener(ActionListener listener) {
        listeners.add(listener);
    }

    public void removeListener(ActionListener listener) {
        listeners.remove(listener);
    }

    @Override
    public Action copy() {
        Action copy = GsonUtil.copy(this, Action.class);
        if (copy == null) {
            // ActionDeserializer 解析失败会静默返回 null，降级为按运行时类直接反序列化
            try {
                copy = GsonUtil.gson.fromJson(GsonUtil.toJson(this), this.getClass());
            } catch (Exception ignored) {
            }
        }
        return copy;
    }

    @Override
    public Action newCopy() {
        Action copy = copy();
        if (copy == null) {
            // ActionDeserializer 对个别存档解析失败会静默返回 null（吞异常），
            // 降级为按运行时类直接反序列化，绕过 Action 分发器
            try {
                copy = GsonUtil.gson.fromJson(GsonUtil.toJson(this), this.getClass());
            } catch (Exception ignored) {
            }
        }
        if (copy == null) return null;
        Action result = copy;
        result.setId(UUID.randomUUID().toString());
        result.setLocked(false);
        result.getPins().forEach(pin -> {
            pin.setId(UUID.randomUUID().toString());
            pin.setOwnerId(result.getId());
            pin.getLinks().clear();
        });

        result.pos.offset(1, 1);
        return result;
    }

    @Override
    public String getTitle() {
        ActionInfo info = ActionInfo.getActionInfo(getType());
        if (info == null) return "";
        return info.getTitle();
    }

    public abstract void execute(TaskRunnable runnable, Pin pin);

    // 未达成标记：动作执行成功但逻辑目标未达成（如找图未找到走了else分支）
    private transient boolean unachieved = false;

    public void markUnachieved() {
        unachieved = true;
    }

    public boolean isUnachieved() {
        return unachieved;
    }

    public void resetUnachieved() {
        unachieved = false;
    }

    public void executeNext(TaskRunnable runnable, Pin pin) {
        // 快速存变量：此时 execute 主体已完成（输出针脚已写入新值），而下游动作尚未执行，
        // 在这里保存输出值到绑定变量，保证下游用 {变量} 插值读到的是本次的最新值
        saveOutputVariables(runnable);

        beforeExecuteNext(runnable, pin);

        if (runnable.isCurrentInterrupt()) return;
        if (pin == null) return;
        if (!pin.isOut()) return;

        Pin linkedPin = pin.getLinkedPin(runnable.getTask());
        if (linkedPin == null) {
            if (pin.isLinked()) {
                // 幽灵连线：连线记录还在，但对端卡已删除或针脚已重建（id 变了），解析不出目标。
                // 原实现静默 return，链路"无声断线"——并行执行的空分支（连了线却什么都不执行）
                // 就是它造成的。只对"有连线记录却解析失败"打日志，正常的空分支（本来就没连）不打。
                runnable.addLog("连线失效：" + getTitle() + " 的连线目标不存在（对端卡可能已删除或针脚已重建），请删除该连线后重新连接");
                return;
            }
            // 单向连线自愈（_6d）：对端针脚记录了指向本端的连线、但本端 links 为空（历史
            // 清线/undo bug 的单向残留）。UI 按 out 端记录画线会显示"有连线"，执行时本端
            // 解析不到就静默断链——表现为"不走执行针脚也不走未达成针脚"。这里反向扫描
            // 全任务针脚，找到对端记录后双向补齐并继续执行，同时落日志告知
            Pin reverse = findReverseLink(runnable.getTask(), pin);
            if (reverse != null) {
                pin.mutualAddLink(runnable.getTask(), reverse);
                runnable.addLog("检测到单向连线，已自动修复：「" + getTitle() + "」的连线恢复");
                linkedPin = reverse;
            } else {
                return;
            }
        }
        Action action = runnable.getTask().getAction(linkedPin.getOwnerId());
        if (action == null) return;

        runnable.addExecuteProgress(action);
        runnable.addDebugLog(action, 1);
        action.resetReturnValue(runnable, linkedPin);
        action.resetUnachieved();
        // 执行前延迟：所有可执行动作通用，等待不计入动作耗时统计
        if (action instanceof ExecuteAction executeAction) {
            long preDelay = executeAction.getPreDelay(runnable);
            if (preDelay > 0) runnable.sleep(preDelay);
            if (runnable.isCurrentInterrupt()) return;
        }
        long runStartTime = System.currentTimeMillis();
        String taskId = runnable.getStartTask().getId();
        long childBase = runnable.getChildTimeConsumed();
        // 开始执行先打"运行中"标记，编辑页角标实时跟随（手动执行专项 #9）
        RunResultSaver.getInstance().markRunning(action, taskId);
        try {
            action.execute(runnable, linkedPin);
            // 执行完后记录所有可展示针脚的当前值，供长按针脚查看“上次运行值”
            for (Pin runPin : action.getPins()) {
                String desc = PinDescribe.describe(runPin.getValue());
                if (desc == null) continue;
                runPin.recordRunValue(runPin.getValue());
                PinRunValueRecorder.record(action.getId(), runPin, desc);
            }
            int status = action.isUnachieved() ? 1 : 0;
            String shot = status != 0 ? RunResultSaver.getInstance().saveFailureScreenshot(taskId) : null;
            // 双显耗时：inclusive 含下游整条同步递归链，own 只算本卡自身
            long inclusive = System.currentTimeMillis() - runStartTime;
            long own = Math.max(0L, inclusive - (runnable.getChildTimeConsumed() - childBase));
            RunResultSaver.getInstance().record(action, status, inclusive, taskId, shot, null, own);
        } catch (Exception e) {
            String shot = RunResultSaver.getInstance().saveFailureScreenshot(taskId);
            String reason = e.getClass().getSimpleName()
                    + (e.getMessage() != null && !e.getMessage().isEmpty() ? ": " + e.getMessage() : "");
            long inclusive = System.currentTimeMillis() - runStartTime;
            long own = Math.max(0L, inclusive - (runnable.getChildTimeConsumed() - childBase));
            RunResultSaver.getInstance().record(action, 2, inclusive, taskId, shot, reason, own);
            // 异常可见化（_6b）：之前异常只记进角标系统（RunResultSaver），运行日志一片安静，
            // 任务无声中断——用户看到的就是"这张卡不走执行针脚也不走未达成针脚"。这里补一条运行日志
            runnable.addLog("动作执行异常：" + action.getTitle() + " → " + reason + "（详见该卡运行角标）");
            throw e;
        } finally {
            // 本层总耗时累加进计数器，供父层扣减
            runnable.addChildTimeConsumed(System.currentTimeMillis() - runStartTime);
        }
    }

    public void beforeExecuteNext(TaskRunnable runnable, Pin pin) {
        runnable.addDebugLog(this, -1);
    }

    /** 单向连线自愈（_6d）：扫描任务内所有针脚，找记录了指向 pin 的连线但对端缺失本端记录的针脚 */
    private Pin findReverseLink(top.bogey.touch_tool.bean.task.Task task, Pin pin) {
        for (Action action : task.getActions()) {
            if (action == null) continue;
            for (Pin p : action.getPins()) {
                if (p == null || p == pin) continue;
                String ownerId = p.getLinks().get(pin.getId());
                if (ownerId != null && ownerId.equals(pin.getOwnerId())) {
                    return p;
                }
            }
        }
        return null;
    }

    // 快速存变量：输出针脚绑定了变量（saveVarId）时，动作执行成功后把针脚当前值写入该变量
    // 未达成（如找图失败）时不写入，保留变量旧值，下游链式判断更安全；任何异常不影响任务继续执行
    public void saveOutputVariables(TaskRunnable runnable) {
        if (isUnachieved()) return;
        Task task = runnable.getTask();
        for (Pin pin : getPins()) {
            String varId = pin.getSaveVarId();
            if (varId == null || varId.isEmpty()) continue;
            PinObject value = pin.getValue();
            if (value == null) continue;
            try {
                Variable var = task.upFindVariable(varId);
                if (var == null) var = VariableSaver.getInstance().getVar(varId);
                if (var == null) continue;
                PinObject oldValue = var.getValue();
                var.setSaveValue((PinObject) value.copy());
                VariableWatcher.getInstance().record(var.getTitle(),
                        oldValue == null ? "" : oldValue.toString(),
                        value.toString(), getTitle());
            } catch (Exception e) {
                Log.e("Action", "saveOutputVariables error: " + e.getMessage());
            }
        }
    }

    public abstract void calculate(TaskRunnable runnable, Pin pin);

    public void resetReturnValue(TaskRunnable runnable, Pin pin) {

    }

    public <T extends PinObject> T getPinValue(TaskRunnable runnable, Pin pin) {
        if (pin.isOut()) {
            resetReturnValue(runnable, pin);
            // 数据卡角标（_45）：获取时间等无执行针脚的纯计算卡从不过 executeNext，
            // 之前没有任何运行记录、编辑页角标永远空白。这里在取值时补记：
            // 先打运行中标记（角标实时蓝点），算完记成功/失败+耗时（叶子语义 own=总耗时）
            String taskId = runnable.getStartTask().getId();
            long calcStartTime = System.currentTimeMillis();
            // 计算型动作日志（_66l）：起止时间用局部变量记录，算完直接传给日志系统，
            // 不再经由 TaskRunnable 的共享成员传递（异常/嵌套时会残留污染下一条日志）
            long calcStartNanos = android.os.SystemClock.elapsedRealtimeNanos();
            RunResultSaver.getInstance().markRunning(this, taskId);
            try {
                calculate(runnable, pin);
                RunResultSaver.getInstance().record(this,
                        top.bogey.touch_tool.bean.other.run.ActionRunResult.STATUS_SUCCESS,
                        System.currentTimeMillis() - calcStartTime, taskId, null, null,
                        System.currentTimeMillis() - calcStartTime);
            } catch (Exception e) {
                RunResultSaver.getInstance().record(this,
                        top.bogey.touch_tool.bean.other.run.ActionRunResult.STATUS_ERROR,
                        System.currentTimeMillis() - calcStartTime, taskId, null,
                        e.getClass().getSimpleName(),
                        System.currentTimeMillis() - calcStartTime);
                throw e;
            }
            runnable.addDebugLog(this, 0, calcStartTime, calcStartNanos);
            runnable.addCalculateProgress(this);
            pin.recordRunValue(pin.getValue());
            return returnValue(pin.getValue());
        }

        if (pin.isLinked()) {
            Pin linkedPin = pin.getLinkedPin(runnable.getTask());
            if (linkedPin != null) {
                Action action = runnable.getTask().getAction(linkedPin.getOwnerId());
                if (action != null) {
                    T pinValue = action.getPinValue(runnable, linkedPin);
                    pin.setValue(pinValue);
                    pin.recordRunValue(pinValue);
                    return pinValue;
                }
            }
        }
        // 变量插值：针脚自身值（未连线）中的 {变量名} 在运行时替换为变量值；返回拷贝，不污染针脚原配置
        // 代码文本（JS/SQL）除外，避免误伤代码中的大括号；任何异常都不影响任务继续执行
        // 类型判断用针脚本体值（声明类型可靠），插值结果写进拷贝；拷贝类型丢失时直接换新串
        // 性能快速路径：纯值语义且无插值可能的标量针脚直接返回本体引用，
        // 省去 Gson 深拷贝（每步派发开销的一半来自这里）；文本/容器/图片不进快速路径
        T value = fastReturnValue(pin.getValue());
        if (value == null) value = returnValue(pin.getValue());
        interpolationDiag = null;
        PinObject live = pin.getValue();
        // 区间插值：区间针脚（如执行前延迟的最小/最大）配置了表达式时，插值后解析写入拷贝；失败保持原值
        if (live instanceof PinValueArea srcValueArea
                && srcValueArea.getExpression() != null && srcValueArea.getExpression().contains("{")) {
            try {
                String replaced = VariableInterpolation.interpolate(runnable.getTask(), srcValueArea.getExpression());
                PinValueArea resolved = new PinValueArea();
                if (resolved.parse(replaced)) {
                    if (value instanceof PinValueArea copyValueArea) {
                        copyValueArea.setMin(resolved.getMin());
                        copyValueArea.setMax(resolved.getMax());
                        return value;
                    }
                }
            } catch (Exception ignored) {
                // 插值或解析失败保持针脚原值，不影响任务继续执行
            }
        }
        // 区域插值：区域针脚配置了表达式（如 {上一步识别的区域}）时，插值后解析为区域写入拷贝；失败保持原值
        if (live instanceof PinArea srcArea
                && srcArea.getExpression() != null && srcArea.getExpression().contains("{")) {
            try {
                String replaced = VariableInterpolation.interpolate(runnable.getTask(), srcArea.getExpression());
                PinArea resolved = new PinArea();
                if (resolved.cast(replaced.trim())) {
                    if (value instanceof PinArea copyArea) {
                        copyArea.setValue(resolved.getValue());
                        return value;
                    }
                }
            } catch (Exception ignored) {
                // 插值或解析失败保持针脚原值，不影响任务继续执行
            }
        }
        // 数值插值：数值针脚配置了表达式（如 {单价}*{数量}）时，先插值变量再求值，结果写入拷贝；失败保持原值
        if (live instanceof PinNumber<?> srcNumber
                && srcNumber.getExpression() != null && srcNumber.getExpression().contains("{")) {
            try {
                String replaced = VariableInterpolation.interpolate(runnable.getTask(), srcNumber.getExpression());
                Number evaluated = MathExpression.evaluate(replaced);
                if (evaluated == null) throw new NumberFormatException(replaced);
                if (value instanceof PinNumber<?> copyNumber) {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    PinNumber raw = (PinNumber) copyNumber;
                    raw.setValue(evaluated);
                    return value;
                }
            } catch (Exception ignored) {
                // 插值或求值失败保持针脚原值，不影响任务继续执行
            }
        }
        if (live instanceof PinString src && !(live instanceof PinCodeString)
                && src.getValue() != null && src.getValue().contains("{")) {
            try {
                String original = src.getValue();
                String replaced = VariableInterpolation.interpolate(runnable.getTask(), original);
                if (value instanceof PinString copyString) {
                    copyString.setValue(replaced);
                } else {
                    @SuppressWarnings("unchecked")
                    T newValue = (T) new PinString(replaced);
                    value = newValue;
                }
                if (replaced.equals(original)) {
                    // 诊断：列出任务内与全局变量的实际值，方便定位变量找不到的原因
                    StringBuilder diag = new StringBuilder("任务变量:");
                    java.util.List<Variable> vars = runnable.getTask().getVariables();
                    if (vars.isEmpty()) diag.append(" 无");
                    for (Variable v : vars) {
                        PinObject sv = v.getSaveValue();
                        diag.append(" ").append(v.getTitle()).append("=")
                                .append(sv == null ? "空" : sv.getClass().getSimpleName() + ":" + sv);
                    }
                    diag.append("；全局变量:");
                    java.util.List<Variable> globals = VariableSaver.getInstance().getVars();
                    if (globals.isEmpty()) diag.append(" 无");
                    for (Variable v : globals) {
                        PinObject sv = v.getSaveValue();
                        diag.append(" ").append(v.getTitle()).append("=")
                                .append(sv == null ? "空" : sv.getClass().getSimpleName() + ":" + sv);
                    }
                    interpolationDiag = diag.toString();
                    runnable.addLog(new LogInfo(new NormalLog("[插值] 未替换 " + original + "；" + diag)), 0);
                }
            } catch (Throwable t) {
                // 根因（ExceptionInInitializerError 等包装异常的 cause）+ 出错位置，弹窗直接可见
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                StackTraceElement[] stack = cause.getStackTrace();
                String where = stack.length > 0
                        ? " @" + stack[0].getClassName().replace("top.bogey.touch_tool.", "") + "." + stack[0].getMethodName() + ":" + stack[0].getLineNumber()
                        : "";
                interpolationDiag = "插值出错:" + cause + where;
                StringBuilder stackLog = new StringBuilder("[插值] 异常堆栈:\n");
                for (int i = 0; i < Math.min(stack.length, 8); i++) {
                    stackLog.append("  ").append(stack[i]).append("\n");
                }
                runnable.addLog(new LogInfo(new NormalLog(stackLog.toString())), 0);
            }
        } else if (live != null && !(live instanceof PinCodeString)
                && live.toString() != null && live.toString().contains("{")) {
            // 值不是文本类型但内容含大括号：记录实际类型，弹窗可见
            interpolationDiag = "值类型异常:" + live.getClass().getSimpleName();
        }
        return value;
    }

    // 控件、列表和集合类型返回引用，其他类型返回拷贝
    protected <T extends PinObject> T returnValue(T value) {
        if (value instanceof PinList || value instanceof PinMap) return value;
        return (T) value.copy();
    }

    // 快速路径白名单：不可变/纯值语义的标量针脚，动作侧只读，返回本体引用不会污染配置
    // 精确类型匹配（不用 instanceof），子类行为未知时不放行
    private static final java.util.Set<Class<?>> FAST_REF_PINS = java.util.Set.of(
            top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean.class,
            top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger.class,
            top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinDouble.class,
            top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinColor.class,
            top.bogey.touch_tool.bean.pin.pin_objects.PinValueArea.class,
            top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinArea.class);

    /**
     * 快速返回：标量针脚无插值表达式时直接返回本体引用，避免 Gson 深拷贝。
     * 不满足快速路径条件时返回 null（调用方回退到 returnValue 拷贝）。
     * 文本（PinString）暂不进快速路径：动作侧存在对返回值 setValue 的可能，需逐个确认后再放开。
     */
    @SuppressWarnings("unchecked")
    private <T extends PinObject> T fastReturnValue(PinObject live) {
        if (live == null) return null;
        if (!FAST_REF_PINS.contains(live.getClass())) return null;
        // 配置了插值表达式时不能返回本体：插值结果要写进拷贝
        if (live instanceof PinValueArea a && a.getExpression() != null && a.getExpression().contains("{")) return null;
        if (live instanceof PinArea a && a.getExpression() != null && a.getExpression().contains("{")) return null;
        if (live instanceof PinNumber<?> n && n.getExpression() != null && n.getExpression().contains("{")) return null;
        return (T) live;
    }

    public void check(ActionCheckResult result, Task task) {
        // 检查所有输入针脚是否真的能连上
        getPins().forEach(pin -> {
            if (!pin.isOut() && !pin.isVertical()) {
                Pin linkedPin = pin.getLinkedPin(task);
                if (linkedPin != null && !pin.linkAble(linkedPin)) {
                    result.addResult(ActionCheckResult.ResultType.ERROR, R.string.check_pin_linkable_error);
                }
            }
        });
    }

    @Override
    public void onLinkedTo(Task task, Pin origin, Pin to) {
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinChanged(origin));
    }

    @Override
    public void onUnLinkedFrom(Task task, Pin origin, Pin from) {
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinChanged(origin));
    }

    @Override
    public void onValueReplaced(Task task, Pin origin, PinBase value) {
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinChanged(origin));
    }

    @Override
    public void onValueUpdated(Task task, Pin origin, PinBase value) {
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinChanged(origin));
    }

    @Override
    public void onTitleChanged(Pin origin, String title) {
        listeners.stream().filter(Objects::nonNull).forEach(listener -> listener.onPinChanged(origin));
    }

    public ActionType getType() {
        return type;
    }

    public List<Pin> getPins() {
        return pins;
    }

    // 卡片面板的显示顺序。存放顺序由反序列化位置决定，不能随便动；
    // 需要重排面板的动作覆写此方法，返回排好序的完整针脚列表。
    public List<Pin> getDisplayPins() {
        return pins;
    }

    public ExpandType getExpandType() {
        return expandType;
    }

    public void setExpandType(ExpandType expandType) {
        this.expandType = expandType;
    }

    public boolean canExpand() {
        for (Pin pin : getPins()) {
            if (pin.isHide()) return true;
        }
        return false;
    }

    public boolean isLocked() {
        return locked;
    }

    public void setLocked(boolean locked) {
        this.locked = locked;
    }

    public Point getPos() {
        return pos;
    }

    public void setPos(Point pos) {
        this.pos = pos;
    }

    public void setPos(int x, int y) {
        pos.set(x, y);
    }


    public int getFlag() {
        return flag;
    }

    public void setFlag(int flag) {
        this.flag = flag;
    }

    public void addFlag(int flag) {
        this.flag |= flag;
    }

    public void toggleFlag(int flag) {
        this.flag ^= flag;
    }

    public boolean hasFlag(int flag) {
        return (this.flag & flag) != 0;
    }

    public enum ExpandType {
        NONE, HALF, FULL
    }

    public static class ActionDeserializer implements JsonDeserializer<Action> {
        // 最近一次反序列化失败的诊断信息（哪张卡、什么异常），供任务加载后写入应用内日志
        public static volatile String lastError = null;

        @Override
        public Action deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            JsonObject jsonObject = json.getAsJsonObject();
            ActionType type = GsonUtil.getAsObject(jsonObject, "type", ActionType.class, null);
            if (type == null) return null;
            ActionInfo info = ActionInfo.getActionInfo(type);
            if (info == null) return null;
            try {
                Constructor<? extends Action> constructor = info.getClazz().getConstructor(JsonObject.class);
                return constructor.newInstance(jsonObject);
            } catch (Exception e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                String detail = type + " 卡片反序列化异常: " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
                Log.d("TAG", "deserialize action: " + info);
                Log.d("TAG", "deserialize action json: " + json);
                e.printStackTrace();
                // 降级保卡：卡片构造失败不再静默丢弃（表现为卡片凭空消失），
                // 改为无参构造兜底实例，位置恢复、针脚值按顺序尽力恢复，卡片至少还在画布上
                try {
                    Action fallback = info.getClazz().getConstructor().newInstance();
                    restorePinsBestEffort(fallback, jsonObject);
                    Point savedPos = GsonUtil.getAsObject(jsonObject, "pos", Point.class, null);
                    if (savedPos != null) fallback.pos = savedPos;
                    lastError = detail + "（已降级保留卡片，针脚值尽力恢复）";
                    return fallback;
                } catch (Exception e2) {
                    Throwable cause2 = e2.getCause() != null ? e2.getCause() : e2;
                    lastError = detail + "；降级构造也失败: " + cause2.getClass().getSimpleName() + ": " + cause2.getMessage();
                    return null;
                }
            }
        }

        // 降级时的针脚恢复：与 reAddPin 同源的位置匹配语义（类型匹配则回填值，不匹配则消费丢弃），全程 try/catch
        private static void restorePinsBestEffort(Action target, JsonObject jsonObject) {
            try {
                List<Pin> saved = GsonUtil.getAsObject(jsonObject, "pins",
                        TypeToken.getParameterized(ArrayList.class, Pin.class).getType(), null);
                if (saved == null || saved.isEmpty()) return;
                List<Pin> defs = target.getPins();
                for (Pin def : defs) {
                    if (saved.isEmpty()) break;
                    Pin tmp = saved.get(0);
                    if (tmp == null) {
                        saved.remove(0);
                        continue;
                    }
                    if (def.isSameClass(tmp)
                            || (def.getValue() instanceof PinString && tmp.getValue() instanceof PinString)) {
                        saved.remove(0);
                        def.sync(tmp);
                    } else {
                        // 类型不匹配：消费但不回填，避免后续针脚整体错位
                        saved.remove(0);
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }
}
