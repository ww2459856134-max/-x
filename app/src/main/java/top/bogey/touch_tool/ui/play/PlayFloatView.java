package top.bogey.touch_tool.ui.play;

import android.content.Context;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import com.google.android.material.shape.CornerFamily;
import com.google.android.material.shape.ShapeAppearanceModel;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.start.ManualStartAction;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.other.log.NormalLog;
import top.bogey.touch_tool.bean.save.log.LogSaver;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.databinding.FloatPlayBinding;

import top.bogey.touch_tool.service.ITaskListener;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.ui.blueprint.picker.FloatBaseCallback;
import top.bogey.touch_tool.ui.custom.float_view.KeepAliveFloatView;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.EAnchor;
import top.bogey.touch_tool.utils.float_window_manager.FloatDockSide;
import top.bogey.touch_tool.utils.float_window_manager.FloatInterface;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindowHelper;

public class PlayFloatView extends FrameLayout implements FloatInterface, ITaskListener {
    public static final int UNIT_DP_SIZE = 2;
    public static final int BUTTON_DP_SIZE = 32;
    public static final int UNIT_GROW_DP_SIZE = 8;


    private static String HIDE_PACKAGE = null;
    private static long HIDE_TIME = 0;
    private static boolean NOT_PLAY_HIDE = false;

    private final FloatPlayBinding binding;

    private final Handler handler;
    private final int padding = SettingSaver.MANUAL_PLAY_VIEW_PADDING.get() * UNIT_DP_SIZE;

    private int runningTaskCount = 0;

    public static void showActions(List<TaskInfoSummary.ManualExecuteInfo> actions) {
        TaskInfoSummary.PackageActivity packageActivity = TaskInfoSummary.getInstance().getPackageActivity();
        if (packageActivity != null && packageActivity.packageName().equals(HIDE_PACKAGE)) {
            return;
        }
        if (System.currentTimeMillis() < HIDE_TIME) {
            return;
        }
        HIDE_PACKAGE = null;
        HIDE_TIME = 0;

        KeepAliveFloatView keepView = (KeepAliveFloatView) FloatWindow.getView(KeepAliveFloatView.class.getName());
        if (keepView == null) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            View playFloatView = FloatWindow.getView(PlayFloatView.class.getName());
            if (playFloatView == null) {
                if (!actions.isEmpty()) new PlayFloatView(keepView.getThemeContext(), actions).show();
            } else {
                PlayFloatView existView = (PlayFloatView) playFloatView;
                existView.setActions(actions);
                // 悬浮窗修复（_65n）：更新路径不会重放位置，历史坏坐标（如负数）会让窗口滞留屏外——强制重新贴边归位
                existView.postDelayed(existView::reDockToSide, 100);
            }
        });
    }



    public static void addRunningAction(TaskRunnable runnable) {
        TaskInfoSummary.PackageActivity packageActivity = TaskInfoSummary.getInstance().getPackageActivity();
        if (packageActivity != null && packageActivity.packageName().equals(HIDE_PACKAGE)) return;
        if (System.currentTimeMillis() < HIDE_TIME) return;
        HIDE_PACKAGE = null;
        HIDE_TIME = 0;

        KeepAliveFloatView keepView = (KeepAliveFloatView) FloatWindow.getView(KeepAliveFloatView.class.getName());
        if (keepView == null) return;
        new Handler(Looper.getMainLooper()).post(() -> {
            PlayFloatView playFloatView = (PlayFloatView) FloatWindow.getView(PlayFloatView.class.getName());
            if (playFloatView == null) {
                playFloatView = new PlayFloatView(keepView.getThemeContext());
                playFloatView.show();
            }
            playFloatView.addAction(runnable);
        });
    }

    public PlayFloatView(@NonNull Context context) {
        super(context);
        binding = FloatPlayBinding.inflate(LayoutInflater.from(context), this, true);
        DisplayUtil.setViewMargin(binding.playButtonBox, padding, 0, padding, 0);

        applyStyle();

        int alpha = SettingSaver.MANUAL_PLAY_VIEW_NOT_USED_FADE_LEVEL.get();
        setAlpha(NOT_PLAY_HIDE ? alpha / 100f : 1f);

        handler = new Handler(Looper.getMainLooper());

        int size = SettingSaver.MANUAL_PLAY_VIEW_ZOOM_SIZE.get();
        int buttonDpSize = BUTTON_DP_SIZE * 2 / 3;
        int growDpSize = (BUTTON_DP_SIZE - buttonDpSize) / 2;
        int px = (int) DisplayUtil.dp2px(context, buttonDpSize + growDpSize * (size - 1));
        DisplayUtil.setViewWidth(binding.dragSpaceButton, px);

        binding.dragSpaceButton.setOnClickListener(v -> {
            if (NOT_PLAY_HIDE) {
                playHide(false);
                playHide(true);
            } else {
                refreshExpand(true);
                refreshCorner(false);
                toDockSide();
            }
        });

        binding.dragSpaceButton.setOnLongClickListener(v -> {
            hide(SettingSaver.MANUAL_PLAY_VIEW_HIDE_TYPE.get());
            return true;
        });

        binding.closeButton.setOnClickListener(v -> {
            if (NOT_PLAY_HIDE) {
                playHide(false);
                playHide(true);
            } else {
                refreshExpand(false);
                refreshCorner(false);
                toDockSide();
            }
        });

        binding.closeButton.setOnLongClickListener(v -> {
            hide(SettingSaver.MANUAL_PLAY_VIEW_HIDE_TYPE.get());
            return true;
        });

        binding.buttonBox.setOnHierarchyChangeListener(new OnHierarchyChangeListener() {
            @Override
            public void onChildViewAdded(View parent, View child) {

            }

            @Override
            public void onChildViewRemoved(View parent, View child) {
                int childCount = binding.buttonBox.getChildCount();
                if (childCount == 0) dismiss();
            }
        });

        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service != null) service.addListener(this);

        playHide(true);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service != null) service.removeListener(this);
    }

    public PlayFloatView(Context context, List<TaskInfoSummary.ManualExecuteInfo> actions) {
        this(context);
        setActions(actions);
    }

    public void addAction(TaskRunnable runnable) {
        Task task = runnable.getStartTask();
        StartAction action = runnable.getStartAction();
        PlayFloatItemView itemView = new PlayFloatItemView(getContext(), task, action);
        itemView.applySurfaceStyle(SettingSaver.MANUAL_PLAY_VIEW_STYLE.get());
        binding.buttonBox.addView(itemView);
        itemView.setNeedRemove(true);
        itemView.onStart(runnable);
        runnable.addListener(itemView);

        if (runnable.isInterrupt()) itemView.onFinish(runnable);
    }

    public void setActions(List<TaskInfoSummary.ManualExecuteInfo> actions) {
        // 悬浮窗修复（_65p）：不同任务复制后动作 uid+id 可能相同，Identity.equals 会把第二个任务的按钮误判为
        // 「已存在」而跳过（单任务正常、多任务少按钮）——改用 任务ID+动作ID 复合键判重
        Set<String> already = new HashSet<>();
        Set<PlayFloatItemView> needRemove = new HashSet<>();

        int childCount = binding.buttonBox.getChildCount();
        for (int index = childCount - 1; index >= 0; index--) {
            PlayFloatItemView itemView = (PlayFloatItemView) binding.buttonBox.getChildAt(index);
            // 如果itemView不在actions中，则移除
            boolean flag = true;
            for (TaskInfoSummary.ManualExecuteInfo info : actions) {
                Task task = info.task();
                ManualStartAction action = info.action();
                if (itemView.check(task, action)) {
                    already.add(dedupKey(task, action));
                    itemView.setNeedRemove(false);
                    flag = false;
                    break;
                }
            }
            if (flag) {
                needRemove.add(itemView);
            }
        }

        boolean expand = false;
        for (TaskInfoSummary.ManualExecuteInfo info : actions) {
            Task task = info.task();
            ManualStartAction action = info.action();
            if (action.isExpand()) expand = true;
            if (already.contains(dedupKey(task, action))) {
                continue;
            }
            PlayFloatItemView itemView = new PlayFloatItemView(getContext(), task, action);
            itemView.applySurfaceStyle(SettingSaver.MANUAL_PLAY_VIEW_STYLE.get());
            itemView.setVisibility(isHideNotRunningPlayItem() ? View.GONE : View.VISIBLE);
            binding.buttonBox.addView(itemView);
            already.add(dedupKey(task, action));
        }
        if (expand) refreshExpand(true);

        needRemove.forEach(PlayFloatItemView::tryRemoveFromParent);
    }

    private static String dedupKey(Task task, ManualStartAction action) {
        return task.getId() + "|" + action.getId();
    }

    private void refreshExpand(boolean expand) {
        SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.set(expand);
        binding.playButtonBox.setVisibility(expand ? VISIBLE : GONE);
        binding.dragSpace.setVisibility(expand ? GONE : VISIBLE);
        binding.dragSpaceButton.setIconResource(inLeft() ? R.drawable.icon_keyboard_arrow_right : R.drawable.icon_keyboard_arrow_left);
    }

    /**
     * 悬浮窗样式（_65i）：0=经典竖排（默认） 1=横排条 2=极简圆球。
     * 设置页改动后可对已存在的悬浮窗实例即时生效。
     */
    /**
     * 悬浮窗外观样式（_65k）：0=经典卡片（默认） 1=半透明磨砂 2=幽灵描边。
     * 设置页改动后可对已存在的悬浮窗实例即时生效。
     */
    public void applyStyle() {
        int style = SettingSaver.MANUAL_PLAY_VIEW_STYLE.get();
        int cardColor;
        int strokeWidth;
        if (style == 1) {
            // 半透明磨砂：底色保留色相，透明度降到 45%
            int base = top.bogey.touch_tool.utils.DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorSurfaceContainerHighest);
            cardColor = (base & 0x00FFFFFF) | 0x73000000;
            strokeWidth = 0;
        } else if (style == 2) {
            // 幽灵描边：完全透明底 + 细边框
            cardColor = android.graphics.Color.TRANSPARENT;
            strokeWidth = (int) DisplayUtil.dp2px(getContext(), 1);
        } else {
            cardColor = top.bogey.touch_tool.utils.DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorSurfaceContainerHighest);
            strokeWidth = 0;
        }
        binding.playButtonBox.setCardBackgroundColor(cardColor);
        binding.playButtonBox.setStrokeWidth(strokeWidth);
        binding.dragSpace.setCardBackgroundColor(cardColor);
        binding.dragSpace.setStrokeWidth(strokeWidth);
        for (int i = 0; i < binding.buttonBox.getChildCount(); i++) {
            View child = binding.buttonBox.getChildAt(i);
            if (child instanceof PlayFloatItemView) ((PlayFloatItemView) child).applySurfaceStyle(style);
        }
        refreshCorner(false);
    }

    private void refreshCorner(boolean dragging) {
        boolean expand = SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.get();
        int buttonDpSize = BUTTON_DP_SIZE * 2 / 3;
        float cornerSize = DisplayUtil.dp2px(getContext(), expand ? BUTTON_DP_SIZE / 2f : buttonDpSize / 2f);
        if (dragging) {
            ShapeAppearanceModel appearanceModel = ShapeAppearanceModel.builder()
                    .setTopLeftCorner(CornerFamily.ROUNDED, cornerSize)
                    .setTopRightCorner(CornerFamily.ROUNDED, cornerSize)
                    .setBottomLeftCorner(CornerFamily.ROUNDED, cornerSize)
                    .setBottomRightCorner(CornerFamily.ROUNDED, cornerSize)
                    .build();

            if (padding == 0) binding.playButtonBox.setShapeAppearanceModel(appearanceModel);
            binding.dragSpace.setShapeAppearanceModel(appearanceModel);
        } else {
            if (inLeft()) {
                ShapeAppearanceModel appearanceModel = ShapeAppearanceModel.builder()
                        .setTopLeftCorner(CornerFamily.CUT, 0)
                        .setTopRightCorner(CornerFamily.ROUNDED, cornerSize)
                        .setBottomLeftCorner(CornerFamily.CUT, 0)
                        .setBottomRightCorner(CornerFamily.ROUNDED, cornerSize)
                        .build();
                if (padding == 0) binding.playButtonBox.setShapeAppearanceModel(appearanceModel);
                binding.dragSpace.setShapeAppearanceModel(appearanceModel);
            } else {
                ShapeAppearanceModel appearanceModel = ShapeAppearanceModel.builder()
                        .setTopLeftCorner(CornerFamily.ROUNDED, cornerSize)
                        .setTopRightCorner(CornerFamily.CUT, 0)
                        .setBottomLeftCorner(CornerFamily.ROUNDED, cornerSize)
                        .setBottomRightCorner(CornerFamily.CUT, 0)
                        .build();
                if (padding == 0) binding.playButtonBox.setShapeAppearanceModel(appearanceModel);
                binding.dragSpace.setShapeAppearanceModel(appearanceModel);
            }
        }
    }

    private void toDockSide() {
        FloatWindowHelper helper = FloatWindow.getHelper(PlayFloatView.class.getName());
        if (helper != null) helper.viewParent.toDockSide();
    }

    /** 悬浮窗修复（_65n）：供更新路径强制重新贴边，把滞留屏外的窗口钳回屏幕内 */
    public void reDockToSide() {
        if (binding.buttonBox.getChildCount() == 0) return;
        toDockSide();
    }

    private void refreshPlayButton() {
        post(() -> {
            MainAccessibilityService service = MainApplication.getInstance().getService();
            if (service != null && service.isEnabled()) {
                int count = binding.buttonBox.getChildCount();
                for (int i = 0; i < count; i++) {
                    PlayFloatItemView view = (PlayFloatItemView) binding.buttonBox.getChildAt(i);
                    if (service.isTaskRunning(view.task, view.startAction)) {
                        view.setVisibility(VISIBLE);
                    } else {
                        view.setVisibility(isHideNotRunningPlayItem() ? GONE : VISIBLE);
                    }
                }
            }
        });
    }

    private boolean isHideNotRunningPlayItem() {
        return SettingSaver.MANUAL_PLAY_VIEW_BUTTON_HIDE_WHEN_EXECUTE.get() && runningTaskCount > 0;
    }

    private boolean inLeft() {
        Size size = DisplayUtil.getScreenSize(getContext());
        // 方向修复（_65r）：方向判定优先用悬浮窗框架保存的绝对坐标（params.x 为窗口左上角的
        // 屏幕绝对位置），不依赖自身布局状态——显示瞬间 getLocationOnScreen 返回 (0,0)、保存的
        // MANUAL_PLAY_VIEW_POS 是相对锚点的偏移量（小值甚至负值），两者都会误判为左侧导致首帧方向反
        FloatWindowHelper helper = FloatWindow.getHelper(PlayFloatView.class.getName());
        if (helper != null) {
            return helper.params.x + getWidth() / 2f < size.getWidth() / 2f;
        }
        int[] location = new int[2];
        getLocationOnScreen(location);
        return location[0] < (size.getWidth() - getWidth()) / 2;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (changed) {
            // 方向修复（_65s）：首次布局时子 view 的 onLayout 先于框架父容器的 onLayout 执行，
            // 而窗口定位（setRelativePoint）发生在父容器 onLayout 里——此时 params.x 还是 0，
            // inLeft() 必然误判为左侧（首帧方向反）。检测到未定位时把刷新推迟到定位完成后执行，
            // 保证框架显示（约 50ms 后 VISIBLE）之前方向已经是正确的
            FloatWindowHelper helper = FloatWindow.getHelper(PlayFloatView.class.getName());
            boolean notPositioned = helper == null || (helper.params.x == 0 && helper.params.y == 0);
            Runnable refresh = () -> {
                refreshExpand(SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.get());
                refreshCorner(false);
                toDockSide();
            };
            if (notPositioned) post(refresh);
            else refresh.run();
        }
    }

    @Override
    public void show() {
        Point pos = SettingSaver.MANUAL_PLAY_VIEW_POS.get();
        FloatWindow.with(MainApplication.getInstance().getService())
                .setTag(PlayFloatView.class.getName())
                .setLayout(this)
                .setDockSide(FloatDockSide.HORIZONTAL)
                .setAnchor(EAnchor.TOP_LEFT)
                .setLocation(EAnchor.CENTER_RIGHT, pos.x, pos.y)
                .setCallback(new PlayFloatCallback())
                .setSpecial(true)
                .setHideByScreenshot(SettingSaver.MANUAL_PLAY_VIEW_HIDE_WHEN_SCREENSHOT.get())
                .show();
        // 方向修复（_65r）：框架在定位完成后才显示（约 50ms），显示前再刷一次箭头与切角方向，
        // 保证首帧方向正确
        postDelayed(() -> {
            refreshExpand(SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.get());
            refreshCorner(false);
        }, 120);
    }

    @Override
    public void dismiss() {
        FloatWindow.dismiss(PlayFloatView.class.getName());
    }

    public void hide(int hideType) {
        switch (hideType) {
            case 1 -> {
                TaskInfoSummary.PackageActivity packageActivity = TaskInfoSummary.getInstance().getPackageActivity();
                if (packageActivity != null) HIDE_PACKAGE = packageActivity.packageName();
                dismiss();
            }
            case 2 -> {
                HIDE_TIME = System.currentTimeMillis() + 5 * 60 * 1000;
                dismiss();
            }

            case 3 -> new PlayFloatHideChoiceView(getContext(), this::hide).show();

            default -> dismiss();
        }
    }

    private void playHide(boolean hide) {
        handler.removeCallbacksAndMessages(null);
        if (hide) {
            if (runningTaskCount == 0 && SettingSaver.MANUAL_PLAY_VIEW_NOT_USED_FADE.get()) {
                handler.postDelayed(() -> {
                    int alpha = SettingSaver.MANUAL_PLAY_VIEW_NOT_USED_FADE_LEVEL.get();
                    animate().alpha(alpha / 100f);
                    NOT_PLAY_HIDE = true;
                }, 10000);
            }
        } else {
            post(() -> animate().alpha(1f));
            NOT_PLAY_HIDE = false;
        }
    }

    @Override
    public void onStart(TaskRunnable runnable) {
        StartAction startAction = runnable.getStartAction();
        if (startAction instanceof ManualStartAction manualStartAction) {
            if (!manualStartAction.isSingleShow()) {
                runningTaskCount++;
                refreshPlayButton();
            }
        }

        handler.removeCallbacksAndMessages(null);
        post(() -> animate().alpha(1f));
        NOT_PLAY_HIDE = false;
    }

    @Override
    public void onFinish(TaskRunnable runnable) {
        StartAction startAction = runnable.getStartAction();
        if (startAction instanceof ManualStartAction manualStartAction) {
            if (!manualStartAction.isSingleShow()) {
                runningTaskCount--;
                refreshPlayButton();
            }
        }

        playHide(true);
    }

    private static class PlayFloatCallback extends FloatBaseCallback {

        @Override
        public void onShow(String tag) {

        }

        @Override
        public void onDismiss() {

        }

        @Override
        public void onDrag() {
            super.onDrag();
            View view = FloatWindow.getView(PlayFloatView.class.getName());
            if (view instanceof PlayFloatView playFloatView) {
                playFloatView.refreshCorner(true);
                playFloatView.handler.removeCallbacksAndMessages(null);
                playFloatView.playHide(false);
            }
        }

        @Override
        public void onDragEnd() {
            super.onDragEnd();
            FloatWindowHelper helper = FloatWindow.getHelper(PlayFloatView.class.getName());
            if (helper != null) {
                Point point = helper.getRelativePoint();
                SettingSaver.MANUAL_PLAY_VIEW_POS.set(point);
            }

            View view = FloatWindow.getView(PlayFloatView.class.getName());
            if (view instanceof PlayFloatView playFloatView) {
                playFloatView.refreshExpand(SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.get());
                playFloatView.refreshCorner(false);
                playFloatView.playHide(true);
            }
        }

        @Override
        public void onRotate() {
            super.onRotate();
            View view = FloatWindow.getView(PlayFloatView.class.getName());
            if (view instanceof PlayFloatView playFloatView) {
                playFloatView.postDelayed(() -> playFloatView.refreshCorner(false), 200);
            }
        }
    }
}
