package top.bogey.touch_tool.bean.task;

import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import top.bogey.touch_tool.bean.action.Action;

public class ActionManager implements IActionManager {
    @SerializedName("actions")
    private final List<Action> actions = new ArrayList<>();

    // id → 动作索引（性能优化 #8）：getAction 是执行引擎每步都会调的热点，
    // 原 stream 线性扫 O(N)，卡多时每步都浪费。索引懒构建，增删动作时增量维护，
    // 反序列化/拷贝（actions 被整体替换）后自动重建。transient 不参与序列化
    private transient volatile Map<String, Action> idIndex;

    private Map<String, Action> index() {
        Map<String, Action> idx = idIndex;
        if (idx == null) {
            synchronized (this) {
                idx = idIndex;
                if (idx == null) {
                    idx = new HashMap<>();
                    for (Action action : actions) {
                        if (action != null && action.getId() != null) idx.put(action.getId(), action);
                    }
                    idIndex = idx;
                }
            }
        }
        return idx;
    }

    public void filterNullAction() {
        actions.removeIf(Objects::isNull);
        idIndex = null;
    }

    public void newCopy() {
        List<Action> list = new ArrayList<>(actions);
        actions.clear();
        for (Action action : list) {
            Action copy = action.copy();
            actions.add(copy);
        }
        idIndex = null;
    }

    @Override
    public void addAction(Action action) {
        actions.add(action);
        if (idIndex != null && action != null && action.getId() != null) idIndex.put(action.getId(), action);
    }

    @Override
    public void removeAction(String id) {
        Action action = getAction(id);
        if (action == null) return;
        actions.remove(action);
        if (idIndex != null) idIndex.remove(id);
    }

    @Override
    public Action getAction(String id) {
        if (id == null) return null;
        return index().get(id);
    }

    @Override
    public List<Action> getActions() {
        return actions;
    }

    @Override
    public List<Action> getActions(String uid) {
        return actions.stream().filter(action -> action.getUid().equals(uid)).collect(Collectors.toList());
    }

    @Override
    public List<Action> getActions(Class<? extends Action> actionClass) {
        return actions.stream().filter(actionClass::isInstance).collect(Collectors.toList());
    }
}
