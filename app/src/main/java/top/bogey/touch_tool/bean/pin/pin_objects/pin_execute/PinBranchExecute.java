package top.bogey.touch_tool.bean.pin.pin_objects.pin_execute;

import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;

import top.bogey.touch_tool.bean.action.logic.BranchRule;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinSubType;
import top.bogey.touch_tool.utils.GsonUtil;

/**
 * 分流跳转的分支引脚值：本质是执行引脚（可连线跳转），
 * 同时携带该分支的触发条件规则。
 */
public class PinBranchExecute extends PinExecute {
    @SerializedName("rule")
    private BranchRule rule = new BranchRule();

    public PinBranchExecute() {
        super(PinSubType.BRANCH);
    }

    public PinBranchExecute(JsonObject jsonObject) {
        super(jsonObject);
        rule = GsonUtil.getAsObject(jsonObject, "rule", BranchRule.class, new BranchRule());
    }

    public BranchRule getRule() {
        if (rule == null) rule = new BranchRule();
        return rule;
    }

    public void setRule(BranchRule rule) {
        this.rule = rule == null ? new BranchRule() : rule;
    }

    @Override
    public void reset() {
        super.reset();
        rule = new BranchRule();
    }

    @Override
    public void sync(PinBase value) {
        super.sync(value);
        if (value instanceof PinBranchExecute branch) {
            rule = branch.getRule().copy();
        }
    }

    @Override
    public boolean isDynamic() {
        return false;
    }
}
