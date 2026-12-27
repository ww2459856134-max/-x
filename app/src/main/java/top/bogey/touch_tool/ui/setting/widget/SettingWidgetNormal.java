package top.bogey.touch_tool.ui.setting.widget;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.color.MaterialColors;

import top.bogey.touch_tool.R;
import top.bogey.touch_tool.databinding.WidgetSettingNormalBinding;

public class SettingWidgetNormal extends FrameLayout {
    /**
     * 花瓣底座色板（2234）：与工具页同款三容器色循环；按图标资源 id 稳定取色，
     * 同一设置项每次进入颜色一致，行与行之间近似随机分布。
     */
    private static final int[] FLOWER_CONTAINERS = {
            com.google.android.material.R.attr.colorPrimaryContainer,
            com.google.android.material.R.attr.colorSecondaryContainer,
            com.google.android.material.R.attr.colorTertiaryContainer,
    };
    private static final int[] FLOWER_ON_CONTAINERS = {
            com.google.android.material.R.attr.colorOnPrimaryContainer,
            com.google.android.material.R.attr.colorOnSecondaryContainer,
            com.google.android.material.R.attr.colorOnTertiaryContainer,
    };

    private final WidgetSettingNormalBinding binding;

    public SettingWidgetNormal(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        binding = WidgetSettingNormalBinding.inflate(LayoutInflater.from(context), this, true);
        // 分组首末行的大圆角由布局里的 app:rowCorner 标注
        SettingRowCorner.apply(context, attrs, binding.getRoot());

        try (TypedArray typedArray = context.obtainStyledAttributes(attrs, R.styleable.SettingWidgetNormal)) {
            int icon = typedArray.getResourceId(R.styleable.SettingWidgetNormal_icon, 0);
            binding.icon.setImageResource(icon);
            applyFlowerTint(icon);

            String title = typedArray.getString(R.styleable.SettingWidgetNormal_title);
            binding.title.setText(title);

            String description = typedArray.getString(R.styleable.SettingWidgetNormal_description);
            binding.description.setText(description);
            binding.description.setVisibility(description == null || description.isEmpty() ? GONE : VISIBLE);

            // 说明即当前状态时用主色强调
            if (typedArray.getBoolean(R.styleable.SettingWidgetNormal_descriptionAccent, false)) {
                binding.description.setTextColor(MaterialColors.getColor(binding.description, androidx.appcompat.R.attr.colorPrimary));
            }
        }
    }

    /** 花瓣底座上主题容器色 + 对应 on 色（2234，覆盖 LeadingIcon 样式的圆形底与 tint） */
    private void applyFlowerTint(int icon) {
        int idx = (icon != 0 ? icon : 1) % FLOWER_CONTAINERS.length;
        int container = MaterialColors.getColor(binding.icon, FLOWER_CONTAINERS[idx]);
        int onContainer = MaterialColors.getColor(binding.icon, FLOWER_ON_CONTAINERS[idx]);
        binding.icon.setBackgroundTintList(ColorStateList.valueOf(container));
        binding.icon.setImageTintList(ColorStateList.valueOf(onContainer));
    }

    @Override
    public void setOnClickListener(OnClickListener listener) {
        binding.getRoot().setOnClickListener(listener);
    }

    public void setDescription(String description) {
        binding.description.setText(description);
    }
}
