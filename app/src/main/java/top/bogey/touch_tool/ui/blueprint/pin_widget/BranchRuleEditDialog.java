package top.bogey.touch_tool.ui.blueprint.pin_widget;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ArrayAdapter;

import androidx.annotation.NonNull;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.logic.BranchRule;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinColor;
import top.bogey.touch_tool.databinding.DialogBranchRuleEditBinding;
import top.bogey.touch_tool.ui.blueprint.picker.AreaPickerPreview;
import top.bogey.touch_tool.ui.blueprint.picker.ColorPickerPreview;
import top.bogey.touch_tool.ui.blueprint.picker.ImagePickerPreview;
import top.bogey.touch_tool.ui.blueprint.picker.NodePickerPreview;
import top.bogey.touch_tool.utils.DisplayUtil;

/**
 * 分流跳转分支规则编辑对话框：编辑一份规则副本，确认后回调。
 */
@SuppressLint("ViewConstructor")
public class BranchRuleEditDialog {
    private final DialogBranchRuleEditBinding binding;
    private final BranchRule rule;

    public BranchRuleEditDialog(@NonNull Context context, BranchRule source, ResultCallback callback) {
        rule = source == null ? new BranchRule() : source.copy();
        binding = DialogBranchRuleEditBinding.inflate(LayoutInflater.from(context));

        // 条件类型
        ArrayAdapter<String> typeAdapter = new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, context.getResources().getStringArray(R.array.branch_rule_type));
        binding.typeSpinner.setAdapter(typeAdapter);
        binding.typeSpinner.setSelection(rule.type);
        binding.typeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int position, long id) {
                rule.type = position;
                refreshRows();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });

        binding.notSwitch.setChecked(rule.not);
        binding.notSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> rule.not = isChecked);

        // 图片
        binding.imageThumb.setImageBitmap(rule.image.getImage());
        binding.pickImageButton.setOnClickListener(v -> new ImagePickerPreview(context, bitmap -> {
            rule.image.setImage(bitmap);
            binding.imageThumb.setImageBitmap(bitmap);
        }, rule.image.getImage()).show());

        // 文本（控件文本 / OCR 文字共用）
        binding.textEdit.setText(rule.text);
        // 控件 ID
        binding.idEdit.setText(rule.id);
        // 控件路径
        binding.pathEdit.setText(rule.path);
        binding.pickNodeButton.setOnClickListener(v -> new NodePickerPreview(context, path -> {
            if (path != null) binding.pathEdit.setText(path);
        }, rule.path).show());

        // 颜色
        binding.colorView.setBackgroundColor(rule.color);
        binding.pickColorButton.setOnClickListener(v -> new ColorPickerPreview(context, colorInfo -> {
            rule.color = colorInfo.getColor();
            binding.colorView.setBackgroundColor(rule.color);
        }, new PinColor.ColorInfo(rule.color, 0, 0)).show());

        // 变量为真
        binding.varNameEdit.setText(rule.varName);

        // 相似度
        binding.similarityEdit.setText(String.valueOf(rule.similarity));
        // 识别区域
        refreshAreaText();
        binding.pickAreaButton.setOnClickListener(v -> new AreaPickerPreview(context, rect -> {
            if (rect != null) {
                rule.area.setValue(rect);
                refreshAreaText();
            }
        }, rule.area.getValue()).show());
        binding.clearAreaButton.setOnClickListener(v -> {
            rule.area.reset();
            refreshAreaText();
        });

        // 第几个 / 超时
        binding.indexEdit.setText(String.valueOf(rule.index));
        binding.timeoutEdit.setText(String.valueOf(rule.timeout));

        // 点击后跳转
        binding.clickSwitch.setChecked(rule.clickAfter);
        binding.clickSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> rule.clickAfter = isChecked);
        binding.offsetXEdit.setText(String.valueOf(rule.offsetX));
        binding.offsetYEdit.setText(String.valueOf(rule.offsetY));

        // 结果变量名
        binding.resultVarEdit.setText(rule.resultVar);

        refreshRows();

        new MaterialAlertDialogBuilder(context)
                .setTitle(R.string.branch_rule_edit)
                .setView(binding.getRoot())
                .setPositiveButton(R.string.enter, (dialog, which) -> {
                    rule.text = getText(binding.textEdit);
                    rule.id = getText(binding.idEdit);
                    rule.path = getText(binding.pathEdit);
                    rule.varName = getText(binding.varNameEdit);
                    rule.similarity = toInt(getText(binding.similarityEdit), 80);
                    rule.index = Math.max(0, toInt(getText(binding.indexEdit), 0));
                    rule.timeout = Math.max(0, toInt(getText(binding.timeoutEdit), 5000));
                    rule.offsetX = toInt(getText(binding.offsetXEdit), 0);
                    rule.offsetY = toInt(getText(binding.offsetYEdit), 0);
                    rule.resultVar = getText(binding.resultVarEdit);
                    callback.onResult(rule);
                })
                .setNegativeButton(R.string.cancel, (dialog, which) -> callback.onResult(null))
                .show();
    }

    public interface ResultCallback {
        void onResult(BranchRule rule);
    }

    private String getText(com.google.android.material.textfield.TextInputEditText edit) {
        if (edit == null || edit.getText() == null) return "";
        return edit.getText().toString().trim();
    }

    private int toInt(String value, int def) {
        try {
            return Integer.parseInt(value);
        } catch (Exception e) {
            return def;
        }
    }

    private void refreshAreaText() {
        Rect area = rule.area.getValue();
        Rect screen = DisplayUtil.getScreenArea(binding.areaText.getContext());
        binding.areaText.setText(area.equals(screen)
                ? binding.areaText.getContext().getString(R.string.branch_rule_area_full)
                : String.format("(%d,%d,%d,%d)", area.left, area.top, area.right, area.bottom));
    }

    private void refreshRows() {
        int type = rule.type;
        binding.imageRow.setVisibility(type == BranchRule.TYPE_IMAGE ? View.VISIBLE : View.GONE);
        binding.textRow.setVisibility(type == BranchRule.TYPE_NODE_TEXT || type == BranchRule.TYPE_OCR ? View.VISIBLE : View.GONE);
        binding.idRow.setVisibility(type == BranchRule.TYPE_NODE_ID ? View.VISIBLE : View.GONE);
        binding.pathRow.setVisibility(type == BranchRule.TYPE_NODE_PATH ? View.VISIBLE : View.GONE);
        binding.colorRow.setVisibility(type == BranchRule.TYPE_COLOR ? View.VISIBLE : View.GONE);
        binding.variableRow.setVisibility(type == BranchRule.TYPE_VARIABLE ? View.VISIBLE : View.GONE);
        binding.similarityRow.setVisibility(type == BranchRule.TYPE_IMAGE || type == BranchRule.TYPE_COLOR || type == BranchRule.TYPE_OCR ? View.VISIBLE : View.GONE);
        binding.areaRow.setVisibility(type == BranchRule.TYPE_IMAGE || type == BranchRule.TYPE_COLOR || type == BranchRule.TYPE_NODE_TEXT || type == BranchRule.TYPE_NODE_ID || type == BranchRule.TYPE_OCR ? View.VISIBLE : View.GONE);
        binding.indexRow.setVisibility(type == BranchRule.TYPE_NODE_TEXT || type == BranchRule.TYPE_NODE_ID ? View.VISIBLE : View.GONE);
        binding.notSwitch.setVisibility(type == BranchRule.TYPE_VARIABLE ? View.GONE : View.VISIBLE);
    }
}
