package top.bogey.touch_tool.ui.blueprint.picker;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.other.ScreenInfo;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.callback.ResultCallback;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;

@SuppressLint("ViewConstructor")
public abstract class FullScreenPicker<T> extends BasePicker<T> {
    protected final int[] location = new int[2];

    protected MainAccessibilityService service;
    protected ScreenInfo screenInfo;

    public FullScreenPicker(@NonNull Context context, ResultCallback<T> callback) {
        super(context, callback);
        dragAble = false;
        floatCallback = new FullScreenPickerCallback(this);
        service = MainApplication.getInstance().getService();
    }

    protected abstract void realShow();

    protected void onShow() {
        // 无障碍服务未连接（共存包下被系统关闭/未激活）：弹窗提示并关闭选择器，
        // 不能继续走 ScreenInfo（内部依赖 service 截图与 getWindows）导致 NPE 崩溃
        if (service == null) {
            android.widget.Toast.makeText(getContext(), "无障碍服务未连接，请先在系统设置中开启", android.widget.Toast.LENGTH_LONG).show();
            FloatWindow.dismiss(tag);
            if (callback != null) callback.onResult(null);
            return;
        }
        postDelayed(() -> {
            screenInfo = new ScreenInfo(service);
            // 截图未就绪（镜像/帧流冷启动、无障碍频控）：短暂重试一次，
            // 避免全屏选区长时间停在透明空窗让用户以为"点了没反应"
            if (screenInfo.getScreenShot() == null) {
                postDelayed(this::realOnShow, 500);
                return;
            }
            realOnShow();
        }, 300);
    }

    private void realOnShow() {
        if (screenInfo == null) screenInfo = new ScreenInfo(service);
        if (screenInfo.getScreenShot() == null) {
            // 重试仍失败：至少把选区 UI（按钮）显示出来，用户能明确返回，不再黑等
            FloatWindow.show(tag);
            realShow();
            return;
        }
        Bitmap bitmap = screenInfo.getScreenShot();
        if (bitmap != null) {
            screenInfo.setScreenShot(DisplayUtil.safeClipBitmap(bitmap, location[0], location[1], getWidth(), getHeight()));
        }
        FloatWindow.show(tag);
        realShow();
    }

    @Override
    public void show() {
        // 同 tag 残留守卫，理由见 BasePicker.show()
        FloatWindow.dismiss(tag);
        FloatWindow.with(MainApplication.getInstance().getService())
                .setLayout(this)
                .setTag(tag)
                .setDragAble(dragAble)
                .setExistEditText(editable)
                .setSize(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                .setCallback(floatCallback)
                .show();
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (changed) {
            getLocationOnScreen(location);
        }
    }

    protected static class FullScreenPickerCallback extends FloatBaseCallback {
        private boolean first = true;
        private final FullScreenPicker<?> picker;

        public FullScreenPickerCallback(FullScreenPicker<?> picker) {
            this.picker = picker;
        }

        @Override
        public void onShow(String tag) {
            if (first) {
                first = false;
                super.onShow(null);
                picker.onShow();
            } else {
                super.onShow(tag);
            }
        }
    }
}
