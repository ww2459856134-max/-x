package top.bogey.touch_tool.ui.setting.widget;

import android.content.Context;
import android.widget.ImageView;

import androidx.core.content.ContextCompat;

import top.bogey.touch_tool.R;

/**
 * 花瓣底座六色上色（2240）：Strata 风格暖调柔和色板，浅色/深色主题各自配套，
 * 按图标资源 id 稳定取色——同一图标每次进入颜色一致，行与行/工具与工具之间六色轮换。
 * 工具页与设置页四类行统一走这里。
 */
public final class FlowerTint {
    private static final int[] FLOWER_BG = {
            R.color.flower_sage_bg,
            R.color.flower_rose_bg,
            R.color.flower_butter_bg,
            R.color.flower_mist_bg,
            R.color.flower_mauve_bg,
            R.color.flower_apricot_bg,
    };
    private static final int[] FLOWER_FG = {
            R.color.flower_sage_fg,
            R.color.flower_rose_fg,
            R.color.flower_butter_fg,
            R.color.flower_mist_fg,
            R.color.flower_mauve_fg,
            R.color.flower_apricot_fg,
    };

    private FlowerTint() {
    }

    /** 花瓣底座上六色板轮换色，图标用对应深色（浅色主题）/浅色（深色主题）保证对比 */
    public static void apply(ImageView icon, int iconRes) {
        int idx = (iconRes != 0 ? iconRes : 1) % FLOWER_BG.length;
        Context context = icon.getContext();
        icon.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(context, FLOWER_BG[idx])));
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(context, FLOWER_FG[idx])));
    }
}
