package top.bogey.touch_tool.ui.setting.widget;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.button.MaterialButtonToggleGroup;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.databinding.WidgetSettingSelectBinding;
import top.bogey.touch_tool.databinding.WidgetSettingSelectButtonHorizontalBinding;

public class SettingWidgetSelect extends FrameLayout {
    private final WidgetSettingSelectBinding binding;

    public SettingWidgetSelect(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        binding = WidgetSettingSelectBinding.inflate(LayoutInflater.from(context), this, true);

        try (TypedArray typedArray = context.obtainStyledAttributes(attrs, R.styleable.SettingWidgetSelect)) {
            int icon = typedArray.getResourceId(R.styleable.SettingWidgetSelect_icon, 0);
            binding.icon.setImageResource(icon);

            String title = typedArray.getString(R.styleable.SettingWidgetSelect_title);
            binding.title.setText(title);

            String description = typedArray.getString(R.styleable.SettingWidgetSelect_description);
            binding.description.setText(description);
            binding.description.setVisibility(description == null || description.isEmpty() ? GONE : VISIBLE);

            int options = typedArray.getResourceId(R.styleable.SettingWidgetSelect_options, 0);
            for (String option : getResources().getStringArray(options)) {
                WidgetSettingSelectButtonHorizontalBinding buttonBinding = WidgetSettingSelectButtonHorizontalBinding.inflate(LayoutInflater.from(context), binding.group, true);
                com.google.android.material.button.MaterialButton btn = buttonBinding.getRoot();
                btn.setText(option);
                btn.setId(generateViewId());
                // MIUI 实测：动态取色触发 recreate 后按钮文字消失（空胶囊）——XML 色值
                // selector 里的 ?attr 在主题切换时序下解析成透明色。改为运行时显式解析
                // 文字/图标颜色，并做非透明+对比度兜底，彻底绕开 selector 解析
                applySafeTextColor(btn);
                String text = option;
                btn.post(() -> btn.setText(text));
            }
            binding.group.check(binding.group.getChildAt(0).getId());
        }
    }

    @Override
    public void setOnClickListener(OnClickListener listener) {
        binding.getRoot().setOnClickListener(listener);
    }

    public void setOnButtonCheckedListener(MaterialButtonToggleGroup.OnButtonCheckedListener listener) {
        binding.group.addOnButtonCheckedListener(listener);
    }

    public void check(int id) {
        binding.group.check(id);
    }

    /** 分段按钮文字/图标显式着色：选中=底色上的反色（按亮度选黑白），未选中=前景色；全部非透明兜底 */
    private void applySafeTextColor(com.google.android.material.button.MaterialButton btn) {
        int primary = com.google.android.material.color.MaterialColors.getColor(btn, com.google.android.material.R.attr.colorPrimary, android.graphics.Color.BLACK);
        int surface = com.google.android.material.color.MaterialColors.getColor(btn, com.google.android.material.R.attr.colorSurface, android.graphics.Color.WHITE);
        int onSurface = com.google.android.material.color.MaterialColors.getColor(btn, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.BLACK);
        // 选中态底色是 colorPrimary：文字取反色（亮度对比大者），永不与底色同色
        int checkedText = isDark(primary) ? android.graphics.Color.WHITE : android.graphics.Color.BLACK;
        int uncheckedText = isDark(surface) ? android.graphics.Color.WHITE : onSurface;
        if (android.graphics.Color.alpha(uncheckedText) == 0) uncheckedText = isDark(surface) ? android.graphics.Color.WHITE : android.graphics.Color.BLACK;
        android.content.res.ColorStateList csl = new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{checkedText, uncheckedText});
        btn.setTextColor(csl);
        btn.setIconTint(csl);
    }

    private boolean isDark(int color) {
        double luma = 0.299 * android.graphics.Color.red(color) + 0.587 * android.graphics.Color.green(color) + 0.114 * android.graphics.Color.blue(color);
        return luma < 128;
    }

    public void checkIndex(int index) {
        View child = binding.group.getChildAt(index);
        if (child == null) return;
        check(child.getId());
    }
}
