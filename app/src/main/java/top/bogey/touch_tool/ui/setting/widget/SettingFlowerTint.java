package top.bogey.touch_tool.ui.setting.widget;

import android.widget.ImageView;

import com.google.android.material.color.MaterialColors;

/**
 * 设置行花瓣底座上色（2238）：Switch/Select/Slider/Normal 四类行统一走这里。
 * 与工具页同款三容器色循环；按图标资源 id 稳定取色，同一设置项每次进入颜色一致，
 * 行与行之间近似随机分布。
 */
public final class SettingFlowerTint {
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

    private SettingFlowerTint() {
    }

    /** 花瓣底座主题容器色 + 对应 on 色，覆盖 LeadingIcon 样式的圆形底与 tint */
    public static void apply(ImageView icon, int iconRes) {
        int idx = (iconRes != 0 ? iconRes : 1) % FLOWER_CONTAINERS.length;
        int container = MaterialColors.getColor(icon, FLOWER_CONTAINERS[idx]);
        int onContainer = MaterialColors.getColor(icon, FLOWER_ON_CONTAINERS[idx]);
        icon.setBackgroundTintList(android.content.res.ColorStateList.valueOf(container));
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(onContainer));
    }
}
