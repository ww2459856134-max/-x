package top.bogey.touch_tool.ui.blueprint.card;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PointF;
import android.graphics.RectF;
import android.view.LayoutInflater;
import android.view.View;

import androidx.appcompat.widget.PopupMenu;

import com.google.android.material.button.MaterialButton;

import java.util.Arrays;
import java.util.List;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionCheckResult;
import top.bogey.touch_tool.bean.action.app.OpenUriSchemeAction;
import top.bogey.touch_tool.bean.action.start.TimeStartAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.databinding.CardNormalBinding;
import top.bogey.touch_tool.ui.blueprint.pin.PinBottomView;
import top.bogey.touch_tool.ui.blueprint.selecter.SaveOutputVariableDialog;
import top.bogey.touch_tool.ui.blueprint.pin.PinLeftView;
import top.bogey.touch_tool.ui.blueprint.pin.PinRightView;
import top.bogey.touch_tool.ui.blueprint.pin.PinTopView;
import top.bogey.touch_tool.ui.blueprint.pin.PinView;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.DisplayUtil;

@SuppressLint("ViewConstructor")
public class NormalActionCard extends ActionCard {
    private CardNormalBinding binding;

    public NormalActionCard(Context context, Task task, Action action) {
        super(context, task, action);
    }

    @Override
    public void init() {
        binding = CardNormalBinding.inflate(LayoutInflater.from(getContext()), this, true);

        initCardInfo(binding.icon, binding.title, binding.des);
        initEditDesc(binding.editButton, binding.des);
        initHelp(binding.helpButton);
        initDelete(binding.removeButton);
        initCopy(binding.copyButton);
        initLock(binding.lockButton);
        initSaveVariable(binding.saveButton);
        initExpand(binding.expandButton);
        initRestore(binding.restoreButton);
        initTest();
        initNextTime();
        initPosView(binding.position);
    }

    // 快速存变量入口：卡片有输出针脚时显示，点击弹出「选输出值 → 选变量」两步菜单
    private void initSaveVariable(MaterialButton button) {
        boolean hasOutput = false;
        for (Pin pin : action.getPins()) {
            if (SaveOutputVariableDialog.isSaveAblePin(pin)) {
                hasOutput = true;
                break;
            }
        }
        if (!hasOutput) {
            button.setVisibility(GONE);
        } else {
            button.setOnClickListener(v -> new SaveOutputVariableDialog(getContext(), task, action).show());
        }
    }

    // 「添加参数」：只在有参数被删除时出现，点一下把它们放回面板
    private void initRestore(MaterialButton button) {
        button.setOnClickListener(v -> showRemovedPinMenu());
        refreshRestoreButton();
    }

    // 被软删除的参数列表
    private List<Pin> getRemovedPins() {
        List<Pin> removedPins = new java.util.ArrayList<>();
        for (Pin pin : action.getPins()) {
            if (pin.isRemoved()) removedPins.add(pin);
        }
        return removedPins;
    }

    private void refreshRestoreButton() {
        if (binding == null) return;
        List<Pin> removedPins = getRemovedPins();
        if (removedPins.isEmpty()) {
            binding.restoreButton.setVisibility(GONE);
            return;
        }
        binding.restoreButton.setVisibility(VISIBLE);
        binding.restoreButton.setContentDescription(
                getContext().getString(R.string.add_removed_pin, removedPins.size()));
    }

    // 弹出已删除的参数清单：第一项全部添加，后面逐项恢复
    private void showRemovedPinMenu() {
        List<Pin> removedPins = getRemovedPins();
        if (removedPins.isEmpty()) {
            refreshRestoreButton();
            return;
        }
        PopupMenu popupMenu = new PopupMenu(getContext(), binding.restoreButton);
        popupMenu.getMenu().add(0, 0, 0, getContext().getString(R.string.pin_restore_all));
        for (int i = 0; i < removedPins.size(); i++) {
            popupMenu.getMenu().add(0, i + 1, i + 1, removedPins.get(i).getTitle());
        }
        popupMenu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 0) {
                for (Pin pin : removedPins) pin.setRemoved(false);
                refreshPinsExpand();
            } else {
                restorePin(removedPins.get(id - 1));
            }
            refreshRestoreButton();
            return true;
        });
        popupMenu.show();
    }

    @Override
    public void refreshPinsExpand() {
        super.refreshPinsExpand();
        refreshRestoreButton();
        // 针脚编辑/展开刷新时重算下次执行时间，避免显示过期排期
        initNextTime();
    }

    // 「定时执行」卡片专属：显示下次执行时间，排期一目了然
    private void initNextTime() {
        if (action instanceof TimeStartAction timeStartAction && timeStartAction.isEnable()) {
            // 传 task：多时间点支持 {变量} 插值，插值结果依赖任务变量
            long next = timeStartAction.getNextStartTime(System.currentTimeMillis(), task);
            if (next > 0) {
                binding.nextTimeText.setText(getContext().getString(R.string.time_start_action_next, AppUtil.formatDateTime(getContext(), next, false, true)));
                binding.nextTimeText.setVisibility(VISIBLE);
            } else {
                // 过期（固定日期已过且无间隔）或过滤后无可用日期：隐藏而不是留旧值
                binding.nextTimeText.setVisibility(GONE);
            }
        }
    }

    // 「打开链接」卡片专属：试打开按钮，按当前配置直接打开链接，不用跑整个任务
    private void initTest() {
        if (action instanceof OpenUriSchemeAction schemeAction) {
            binding.testButton.setVisibility(VISIBLE);
            binding.testButton.setOnClickListener(v -> schemeAction.testRun());
        }
    }

    @Override
    public void refreshCardInfo() {
        initCardInfo(binding.icon, binding.title, binding.des);
    }

    @Override
    public void refreshCardLockState() {
        initLock(binding.lockButton);
    }

    @Override
    public boolean check() {
        ActionCheckResult result = new ActionCheckResult();
        action.check(result, task);
        ActionCheckResult.Result importantResult = result.getImportantResult();
        if (importantResult != null) {
            binding.errorText.setVisibility(VISIBLE);
            binding.errorText.setText(importantResult.msg());
            binding.errorText.setBackgroundColor(DisplayUtil.getAttrColor(getContext(), importantResult.type().getBackgroundColor()));
            binding.errorText.setTextColor(DisplayUtil.getAttrColor(getContext(), importantResult.type().getTextColor()));
        } else {
            binding.errorText.setVisibility(GONE);
        }
        return importantResult == null || importantResult.type() != ActionCheckResult.ResultType.ERROR;
    }

    @Override
    public void addPinView(Pin pin, int offset) {
        // 新增针脚在数据里追加在列表尾部，但显示顺序由 getDisplayPins 决定：
        // 若它排在某个已存在的针脚之前，offset 传 0 会插到面板第一位，这里直接追加到末尾
        int insertOffset = pin.isDynamic() ? 0 : offset;
        if (!pin.isDynamic()) {
            List<Pin> ordered = action.getDisplayPins();
            int selfIndex = ordered.indexOf(pin);
            if (selfIndex >= 0 && selfIndex < ordered.size() - 1) insertOffset = 0;
        }
        PinView pinView;
        if (pin.isOut()) {
            if (pin.isVertical()) {
                pinView = new PinBottomView(getContext(), this, pin);
                binding.bottomBox.addView(pinView, binding.bottomBox.getChildCount() - insertOffset);
            } else {
                pinView = new PinRightView(getContext(), this, pin);
                binding.outBox.addView(pinView, binding.outBox.getChildCount() - insertOffset);
            }
        } else {
            if (pin.isVertical()) {
                pinView = new PinTopView(getContext(), this, pin);
                binding.topBox.addView(pinView, binding.topBox.getChildCount() - insertOffset);
            } else {
                pinView = new PinLeftView(getContext(), this, pin);
                binding.inBox.addView(pinView, binding.inBox.getChildCount() - insertOffset);
            }
        }
        pinView.expand(action.getExpandType());
        pinViews.put(pin.getId(), pinView);
    }

    @Override
    public boolean isEmptyPosition(float x, float y) {
        // 顶部标题行上的独立按钮仍需逐个判断（它们不在按钮组里）
        List<View> buttons = Arrays.asList(binding.helpButton, binding.editButton, binding.testButton, binding.saveButton, binding.lockButton, binding.expandButton, binding.copyButton, binding.removeButton);
        for (View button : buttons) {
            if (hitView(button, x, y)) return false;
        }
        // 按钮组整块放行：组内以后再加按钮也不用逐个登记，避免漏登记后点击被画布当成"选中卡片"
        if (hitView(binding.buttonGroup, x, y)) return false;
        if (hitView(binding.restoreButton, x, y)) return false;
        return super.isEmptyPosition(x, y);
    }

    // 命中测试：用相对卡片的坐标判断是否落在某个视图内
    private boolean hitView(View view, float x, float y) {
        if (view == null || view.getVisibility() != VISIBLE || view.getWidth() <= 0) return false;
        float scale = getScaleX();
        PointF pointF = DisplayUtil.getLocationRelativeToView(view, this);
        float px = pointF.x * scale;
        float py = pointF.y * scale;
        float width = view.getWidth() * scale;
        float height = view.getHeight() * scale;
        return new RectF(px, py, px + width, py + height).contains(x, y);
    }
}
