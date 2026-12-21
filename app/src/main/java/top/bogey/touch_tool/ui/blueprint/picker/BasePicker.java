package top.bogey.touch_tool.ui.blueprint.picker;

import android.annotation.SuppressLint;
import android.content.Context;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.utils.callback.ResultCallback;
import top.bogey.touch_tool.utils.float_window_manager.FloatCallback;
import top.bogey.touch_tool.utils.float_window_manager.FloatInterface;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;

@SuppressLint("ViewConstructor")
public class BasePicker<T> extends FrameLayout implements FloatInterface {
    protected final ResultCallback<T> callback;
    protected String tag;
    protected boolean dragAble = true;
    protected boolean editable = false;
    protected FloatCallback floatCallback;

    public BasePicker(@NonNull Context context, ResultCallback<T> callback) {
        super(context);
        this.callback = callback;
        tag = getClass().getName();
        floatCallback = new FloatBaseCallback();
    }

    public void setFloatCallback(FloatCallback floatCallback) {
        this.floatCallback = floatCallback;
    }

    @Override
    public void show() {
        // 同 tag 残留守卫：上次选区窗口异常退出（服务重启、编辑器直接返回等）
        // 会把 tag 留在 FloatWindow.tags 里，之后 Builder.show() 对同 tag 直接
        // return——选区浮窗从此"点了没反应"（261216_2305 视频现象）。
        // 每次显示前先清掉残留（不存在则无操作），保证新视图一定挂上
        FloatWindow.dismiss(tag);
        FloatWindow.with(MainApplication.getInstance().getService())
                .setLayout(this)
                .setTag(tag)
                .setDragAble(dragAble)
                .setExistEditText(editable)
                .setHideByScreenshot(SettingSaver.MANUAL_PLAY_VIEW_HIDE_WHEN_SCREENSHOT.get())
                .setCallback(floatCallback)
                .show();
    }

    @Override
    public void dismiss() {
        FloatWindow.dismiss(tag);
    }

    @Override
    public String getTag() {
        return tag;
    }
}
