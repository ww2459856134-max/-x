package top.bogey.touch_tool.ui.blueprint.pin_widget;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.LayoutInflater;

import androidx.annotation.NonNull;

import top.bogey.touch_tool.bean.action.logic.BranchRule;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinBranchExecute;
import top.bogey.touch_tool.databinding.WidgetBranchExecuteBinding;
import top.bogey.touch_tool.ui.blueprint.card.ActionCard;
import top.bogey.touch_tool.ui.blueprint.pin.PinView;
import top.bogey.touch_tool.utils.callback.ResultCallback;

/**
 * 分流跳转分支引脚控件：显示规则摘要，点击进入规则编辑。
 */
@SuppressLint("ViewConstructor")
public class PinWidgetBranchExecute extends PinWidget<PinBranchExecute> {
    private final WidgetBranchExecuteBinding binding;

    public PinWidgetBranchExecute(@NonNull Context context, ActionCard card, PinView pinView, PinBranchExecute pinBase, boolean custom) {
        super(context, card, pinView, pinBase, custom);
        binding = WidgetBranchExecuteBinding.inflate(LayoutInflater.from(context), this, true);
        init();
    }

    @Override
    protected void initBase() {
        refreshSummary();

        binding.editRuleButton.setOnClickListener(v -> new BranchRuleEditDialog(getContext(), pinBase.getRule(), new BranchRuleEditDialog.ResultCallback() {
            @Override
            public void onResult(BranchRule rule) {
                if (rule == null) return;
                pinBase.setRule(rule);
                pinView.getPin().notifyValueUpdated(card.getTask());
                refreshSummary();
            }
        }));
    }

    private void refreshSummary() {
        binding.ruleSummary.setText(pinBase.getRule().toString());
    }

    @Override
    protected void initCustom() {

    }
}
