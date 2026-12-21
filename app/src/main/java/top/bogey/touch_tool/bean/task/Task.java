package top.bogey.touch_tool.bean.task;

import com.google.gson.annotations.SerializedName;

import android.graphics.Point;

import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionCheckResult;
import top.bogey.touch_tool.bean.action.start.InnerStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.action.task.CustomStartAction;
import top.bogey.touch_tool.bean.action.task.ExecuteTaskAction;
import top.bogey.touch_tool.bean.action.variable.GetOrSetVariableAction;
import top.bogey.touch_tool.bean.action.variable.GetVariableAction;
import top.bogey.touch_tool.bean.action.variable.SetVariableAction;
import top.bogey.touch_tool.bean.base.Identity;
import top.bogey.touch_tool.bean.other.Usage;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.save.TagSaver;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.save.variable.VariableSaver;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.utils.GsonUtil;
import top.bogey.touch_tool.utils.callback.BooleanResultCallback;

public class Task extends Identity implements IActionManager, ITaskManager, IVariableManager, ITagManager {
    // 当前存档结构版本。改动字段类型/语义/拆分时 +1，并在 TaskMigrator 里补一步迁移
    public final static int SCHEMA_VERSION = 1;

    public final static int FLAG_DEBUG = 1;
    // 隐藏运行结果角标（默认显示，flag 语义保证旧任务兼容）
    public final static int FLAG_HIDE_RUN_BADGE = 2;

    @SerializedName("createTime")
    private final long createTime;

    @SerializedName("actionManager")
    private final ActionManager actionManager;

    @SerializedName("taskManager")
    private final TaskManager taskManager;
    @SerializedName("variableManager")
    private final VariableManager variableManager;

    @SerializedName("tagManager")
    private final TagManager tagManager;

    @SerializedName("flag")
    private int flag = 0;

    // 运行屏幕：0=主屏，1=虚拟屏。任务启动时自动建屏，识图/点击/控件全部路由到该屏，
    // 结束时按 runScreenDestroyOnEnd 决定销毁或回驻自动关闭
    @SerializedName("runScreenMode")
    private int runScreenMode = 0;

    // 虚拟屏建屏参数，格式 "宽x高/dpi"，空串表示跟随主屏原生参数
    @SerializedName("runScreenPreset")
    private String runScreenPreset = "";

    // 任务结束后是否销毁本次运行创建的虚拟屏
    @SerializedName("runScreenDestroyOnEnd")
    private boolean runScreenDestroyOnEnd = true;

    // 虚拟屏刷新率（Hz，0=跟随主屏最高值）：建屏时作为请求刷新率传给系统
    @SerializedName("runScreenRefreshHz")
    private int runScreenRefreshHz = 0;

    // 虚拟屏合成帧率（fps，0=默认 120 提示值）：Surface.setFrameRate 合成提示
    @SerializedName("runScreenFrameRate")
    private int runScreenFrameRate = 0;

    // 建屏后自动启动的应用包名（空=不启动），拉起到本次创建的虚拟屏
    @SerializedName("runScreenLaunchPkg")
    private String runScreenLaunchPkg = "";

    // 存档结构版本：老数据没有这个字段，读出为 0；新建/迁移后写当前版本。
    // 改字段类型、改字段语义、拆分字段时，靠它触发 TaskMigrator 的迁移链，
    // 单纯改字段名不需要加版本——@SerializedName 已经把 JSON key 绑死了。
    @SerializedName("schemaVersion")
    private int schemaVersion = SCHEMA_VERSION;

    private transient Task parent;

    private transient Map<String, PinObject> nextParams;
    private transient Pin nextPin;

    public Task() {
        super();
        createTime = System.currentTimeMillis();

        actionManager = new ActionManager();

        taskManager = new TaskManager(this);
        variableManager = new VariableManager(this);

        tagManager = new TagManager();
    }

    public Task(JsonObject jsonObject) {
        super(jsonObject);
        createTime = GsonUtil.getAsLong(jsonObject, "createTime", System.currentTimeMillis());

        actionManager = GsonUtil.getAsObject(jsonObject, "actionManager", ActionManager.class, new ActionManager());
        actionManager.filterNullAction();

        taskManager = GsonUtil.getAsObject(jsonObject, "taskManager", TaskManager.class, new TaskManager(this));
        taskManager.setParent(this);
        variableManager = GsonUtil.getAsObject(jsonObject, "variableManager", VariableManager.class, new VariableManager(this));
        variableManager.setParent(this);

        tagManager = GsonUtil.getAsObject(jsonObject, "tagManager", TagManager.class, new TagManager());

        flag = GsonUtil.getAsInt(jsonObject, "flag", 0);
    }

    @Override
    public void addAction(Action action) {
        actionManager.addAction(action);
        this.netIndexCache = null;
    }

    @Override
    public void removeAction(String id) {
        actionManager.removeAction(id);
        this.netIndexCache = null;
    }

    @Override
    public Action getAction(String id) {
        return actionManager.getAction(id);
    }

    @Override
    public List<Action> getActions() {
        return actionManager.getActions();
    }

    @Override
    public List<Action> getActions(String uid) {
        return actionManager.getActions(uid);
    }

    @Override
    public List<Action> getActions(Class<? extends Action> actionClass) {
        return actionManager.getActions(actionClass);
    }


    @Override
    public void addTask(Task task) {
        taskManager.addTask(task);
    }

    @Override
    public void removeTask(String id) {
        taskManager.removeTask(id);
    }

    @Override
    public Task getTask(String id) {
        return taskManager.getTask(id);
    }

    @Override
    public List<Task> getTasks() {
        return taskManager.getTasks();
    }

    @Override
    public List<Task> getTasks(String tag) {
        return taskManager.getTasks(tag);
    }

    @Override
    public Task upFindTask(String id) {
        return taskManager.upFindTask(id);
    }

    @Override
    public Task downFindTask(String id) {
        return taskManager.downFindTask(id);
    }

    @Override
    public Task getTopParent() {
        return taskManager.getTopParent();
    }

    @Override
    public boolean isMyParent(String id) {
        return taskManager.isMyParent(id);
    }

    public List<Usage> getTaskUses(String id) {
        List<Usage> usages = new ArrayList<>();
        List<Point> points = new ArrayList<>();
        for (Action action : getActions(ExecuteTaskAction.class)) {
            ExecuteTaskAction execute = (ExecuteTaskAction) action;
            String taskId = execute.getTaskId();
            if (id.equals(taskId)) {
                points.add(action.getPos());
            }
        }
        if (!points.isEmpty()) usages.add(new Usage(this, points));

        for (Task task : getTasks()) {
            usages.addAll(task.getTaskUses(id));
        }
        return usages;
    }

    public Set<Task> getTaskReferences() {
        Set<Task> tasks = new HashSet<>();
        for (Action action : getActions(ExecuteTaskAction.class)) {
            ExecuteTaskAction execute = (ExecuteTaskAction) action;
            String taskId = execute.getTaskId();
            Task task = TaskSaver.getInstance().getTask(taskId);
            if (task != null) tasks.add(task);
        }

        for (Task task : getTasks()) {
            tasks.addAll(task.getTaskReferences());
        }
        return tasks;
    }

    public Set<Variable> getVariableReferences() {
        Set<Variable> variables = new HashSet<>();
        for (Action action : getActions(GetVariableAction.class)) {
            GetVariableAction get = (GetVariableAction) action;
            String varId = get.getVarId();
            Variable variable = VariableSaver.getInstance().getVar(varId);
            if (variable != null) variables.add(variable);
        }
        for (Action action : getActions(SetVariableAction.class)) {
            SetVariableAction set = (SetVariableAction) action;
            String varId = set.getVarId();
            Variable variable = VariableSaver.getInstance().getVar(varId);
            if (variable != null) variables.add(variable);
        }
        for (Action action : getActions(GetOrSetVariableAction.class)) {
            GetOrSetVariableAction getOrSet = (GetOrSetVariableAction) action;
            String varId = getOrSet.getVarId();
            Variable variable = VariableSaver.getInstance().getVar(varId);
            if (variable != null) variables.add(variable);
        }
        for (Task task : getTasks()) {
            variables.addAll(task.getVariableReferences());
        }
        return variables;
    }

    @Override
    public boolean addVariable(Variable variable) {
        return variableManager.addVariable(variable);
    }

    @Override
    public void removeVariable(String id) {
        variableManager.removeVariable(id);
    }

    @Override
    public Variable getVariable(String id) {
        return variableManager.getVariable(id);
    }

    @Override
    public List<Variable> getVariables() {
        return variableManager.getVariables();
    }

    @Override
    public Variable upFindVariable(String id) {
        return variableManager.upFindVariable(id);
    }

    @Override
    public Variable downFindVariable(String id) {
        return variableManager.downFindVariable(id);
    }

    @Override
    public Variable findVariableByName(String name) {
        return variableManager.findVariableByName(name);
    }

    // 清理变量存档
    public void cleanVariableSave() {
        // 清理变量存档
        for (Variable variable : getVariables()) {
            variable.setSaveValue((PinObject) variable.getValue().copy());
        }

        for (Task task : getTasks()) {
            task.cleanVariableSave();
        }
    }

    // 清理无效标签
    public void cleanInvalidTag() {
        List<String> allTags = TagSaver.getInstance().getTags();
        for (String tag : new ArrayList<>(getTags())) {
            if (allTags.contains(tag)) continue;
            removeTag(tag);
        }

        for (Variable variable : getVariables()) {
            for (String tag : new ArrayList<>(variable.getTags())) {
                if (allTags.contains(tag)) continue;
                variable.removeTag(tag);
            }
        }

        for (Task task : getTasks()) {
            task.cleanInvalidTag();
        }
    }

    public Set<String> getUsedTags() {
        Set<String> tags = new HashSet<>(getTags());

        for (Variable variable : getVariables()) {
            tags.addAll(variable.getTags());
        }

        for (Task task : getTasks()) {
            tags.addAll(task.getUsedTags());
        }

        return tags;
    }

    public List<Usage> getVariableUses(String id) {
        List<Usage> usages = new ArrayList<>();
        List<Point> points = new ArrayList<>();
        for (Action action : getActions(GetVariableAction.class)) {
            GetVariableAction get = (GetVariableAction) action;
            if (id.equals(get.getVarId())) {
                points.add(action.getPos());
            }
        }

        for (Action action : getActions(SetVariableAction.class)) {
            SetVariableAction set = (SetVariableAction) action;
            if (id.equals(set.getVarId())) {
                points.add(action.getPos());
            }
        }

        for (Action action : getActions(GetOrSetVariableAction.class)) {
            GetOrSetVariableAction getOrSet = (GetOrSetVariableAction) action;
            if (id.equals(getOrSet.getVarId())) {
                points.add(action.getPos());
            }
        }
        if (!points.isEmpty()) usages.add(new Usage(this, points));

        for (Task task : getTasks()) {
            usages.addAll(task.getVariableUses(id));
        }

        return usages;
    }

    @Override
    public void addTag(String tag) {
        tagManager.addTag(tag);
    }

    @Override
    public void removeTag(String tag) {
        tagManager.removeTag(tag);
    }

    public void removeInnerTag(String tag) {
        removeTag(tag);
        getTasks().forEach(task -> task.removeInnerTag(tag));
        getVariables().forEach(variable -> variable.removeTag(tag));
    }

    @Override
    public List<String> getTags() {
        return tagManager.getTags();
    }

    @Override
    public void setTags(List<String> tags) {
        tagManager.setTags(tags);
    }

    @Override
    public String getTagString() {
        return tagManager.getTagString();
    }

    public boolean isEnable() {
        for (Action action : getActions(StartAction.class)) {
            if (((StartAction) action).isEnable()) return true;
        }
        return false;
    }

    public void setEnable(boolean enable) {
        for (Action action : getActions(StartAction.class)) {
            ((StartAction) action).setEnable(enable);
        }
    }

    public void check(ActionCheckResult result) {
        getActions().stream().filter(Objects::nonNull).forEach(action -> action.check(result, this));
        getTasks().forEach(task -> task.check(result));
    }

    public void save() {
        if (parent != null) parent.save();
        else TaskSaver.getInstance().saveTask(this);
    }

    @Override
    public Task copy() {
        Task copy = GsonUtil.copy(this, Task.class);
        if (copy == null) {
            // TaskDeserialize 对个别存档解析失败会静默返回 null，降级为按运行时类直接反序列化
            try {
                copy = GsonUtil.gson.fromJson(GsonUtil.toJson(this), this.getClass());
            } catch (Exception ignored) {
            }
        }
        if (copy == null) return null;
        copy.parent = parent;
        copy.taskManager.setParent(copy);
        copy.variableManager.setParent(copy);
        return copy;
    }

    @Override
    public Task newCopy() {
        Task copy = copy();
        if (copy == null) return null;
        copy.setId(UUID.randomUUID().toString());
        copy.parent = null;
        copy.actionManager.newCopy();
        copy.taskManager.setNewParent(copy);
        copy.variableManager.setNewParent(copy);
        return copy;
    }

    public void execute(TaskRunnable runnable, StartAction startAction, BooleanResultCallback callback) {
        Task task = this;
        Action action = startAction;
        if (!(startAction instanceof InnerStartAction)) {
            Task copy = copy();
            // 副本解析丢卡（反序列化异常）时降级用原任务执行，避免 NPE
            Action copied = copy != null ? copy.getAction(startAction.getId()) : null;
            if (copy != null && copied != null) {
                task = copy;
                action = copied;
            }
        }
        runnable.pushStack(task, action);
        callback.onResult(true);
        if (action != null) action.execute(runnable, null);
    }

    public void execute(TaskRunnable runnable, ExecuteTaskAction startAction, Pin pin, Map<String, PinObject> params) {
        Task copy = copy();
        if (copy == null) copy = this;
        boolean flag = false;
        for (Action action : copy.getActions(CustomStartAction.class)) {
            ((CustomStartAction) action).setParams(params);
            runnable.pushStack(copy, action);
            action.execute(runnable, pin);
            flag = true;
            break;
        }

        if (flag) runnable.popStack();
        startAction.setParams(copy.nextParams);
        if (copy.nextPin == null) copy.nextPin = startAction.getFirstOutExecutePin();
        startAction.executeNext(runnable, copy.nextPin);
    }

    public void setNext(Map<String, PinObject> nextParams, Pin nextPin) {
        this.nextParams = nextParams;
        this.nextPin = nextPin;
    }

    public long getCreateTime() {
        return createTime;
    }

    public Task getParent() {
        return parent;
    }

    void setParent(Task parent) {
        this.parent = parent;
    }

    public int getFlag() {
        return flag;
    }

    /**
     * 存档结构版本。0 表示"引入版本号之前的历史数据"，已在 TaskSave 读取时自动迁移。
     */
    public int getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(int schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    public void setFlag(int flag) {
        this.flag = flag;
    }

    public void addFlag(int flag) {
        this.flag |= flag;
    }

    public void removeFlag(int flag) {
        this.flag &= ~flag;
    }

    public void toggleFlag(int flag) {
        this.flag ^= flag;
    }

    public boolean hasFlag(int flag) {
        return (this.flag & flag) != 0;
    }

    public int getRunScreenMode() {
        return runScreenMode;
    }

    public void setRunScreenMode(int mode) {
        this.runScreenMode = mode;
    }

    public String getRunScreenPreset() {
        return runScreenPreset;
    }

    public void setRunScreenPreset(String preset) {
        this.runScreenPreset = preset;
    }

    public boolean isRunScreenDestroyOnEnd() {
        return runScreenDestroyOnEnd;
    }

    public void setRunScreenDestroyOnEnd(boolean destroyOnEnd) {
        this.runScreenDestroyOnEnd = destroyOnEnd;
    }

    public int getRunScreenRefreshHz() {
        return runScreenRefreshHz;
    }

    public void setRunScreenRefreshHz(int hz) {
        this.runScreenRefreshHz = hz;
    }

    public int getRunScreenFrameRate() {
        return runScreenFrameRate;
    }

    public void setRunScreenFrameRate(int fps) {
        this.runScreenFrameRate = fps;
    }

    public String getRunScreenLaunchPkg() {
        return runScreenLaunchPkg;
    }

    public void setRunScreenLaunchPkg(String pkg) {
        this.runScreenLaunchPkg = pkg == null ? "" : pkg.trim();
    }

    public static class TaskDeserialize implements JsonDeserializer<Task> {
        @Override
        public Task deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            return new Task(json.getAsJsonObject());
        }
    }

    /** 网络名索引缓存；invalidateNetIndex() 时置空，下次查询重建。 */
    private java.util.Map<String, java.util.List<Pin>> netIndexCache;

    public void invalidateNetIndex() {
        this.netIndexCache = null;
    }

    private java.util.Map<String, java.util.List<Pin>> buildNetIndex() {
        java.util.Map<String, java.util.List<Pin>> index = new java.util.HashMap<>();
        for (Action action : getActions()) {
            for (Pin pin : action.getPins()) {
                String name = pin.getNetName();
                if (name == null || name.isEmpty()) continue;
                java.util.List<Pin> list = index.get(name);
                if (list == null) {
                    list = new java.util.ArrayList<>();
                    index.put(name, list);
                }
                list.add(pin);
            }
        }
        return index;
    }

    public java.util.List<Pin> getPinsByNetName(String netName) {
        String name = Pin.normalizeNetName(netName);
        if (name.isEmpty()) return new java.util.ArrayList<>();
        java.util.Map<String, java.util.List<Pin>> index = this.netIndexCache;
        if (index == null) {
            index = buildNetIndex();
            this.netIndexCache = index;
        }
        java.util.List<Pin> found = index.get(name);
        if (found == null) return new java.util.ArrayList<>();
        return new java.util.ArrayList<>(found);
    }

    public java.util.Set<String> getAllNetNames() {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Action action : getActions()) {
            for (Pin pin : action.getPins()) {
                if (pin.hasNetName()) names.add(pin.getNetName());
            }
        }
        return names;
    }

    public java.util.List<Pin> getNetPeerPins(Pin pin) {
        java.util.List<Pin> peers = getPinsByNetName(pin.getNetName());
        peers.remove(pin);
        return peers;
    }

    /** 同一任务同时只排一次保存，避免频繁编辑时堆积大量序列化线程。 */
    private transient final java.util.concurrent.atomic.AtomicBoolean savePending = new java.util.concurrent.atomic.AtomicBoolean(false);

    public void saveAsync() {
        if (!savePending.compareAndSet(false, true)) return;
        top.bogey.touch_tool.utils.ThreadUtil.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    save();
                } finally {
                    savePending.set(false);
                }
            }
        });
    }


    // 新画布编辑用：编辑中的目标上下文（X 版恒为 null，保持兼容）
    public Object getExecutionTarget() {
        return null;
    }
}
