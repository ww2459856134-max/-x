package top.bogey.touch_tool.bean.save.setting.special;

import android.app.Activity;

import top.bogey.touch_tool.bean.save.setting.SettingSave;

public class DynamicColorOption extends SettingSave<Integer> {

    public DynamicColorOption(String key, Integer defaultValue) {
        super(key, defaultValue);
    }

    public void set(Activity activity, Integer value) {
        super.set(value);
        handle(activity);
    }

    public void handle(Activity activity) {
        // MIUI 实测：取色回调里立即 recreate 会吞掉设置页分段按钮的文字
        // （空白胶囊，重设文字/显式着色均无效，纯渲染时序问题）——延迟到取色
        // 浮窗关闭、当前帧渲染稳定后再重建
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(activity::recreate, 600);
    }
}
