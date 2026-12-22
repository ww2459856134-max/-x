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
            diagLog(actions, "被「在该应用中隐藏」拦截（长按隐藏过）");
            return;
        }
        if (System.currentTimeMillis() < HIDE_TIME) {
            diagLog(actions, "被「隐藏5分钟」计时拦截");
            return;
        }
        HIDE_PACKAGE = null;
        HIDE_TIME = 0;

        KeepAliveFloatView keepView = (KeepAliveFloatView) FloatWindow.getView(KeepAliveFloatView.class.getName());
        if (keepView == null) {
            diagLog(actions, "KeepAliveFloatView 不存在，无法挂载悬浮窗");
            return;
        }
        // 悬浮窗诊断（_65m）：放行路径也记录，定位「匹配成功但按钮不出现」
        Point pos = SettingSaver.MANUAL_PLAY_VIEW_POS.get();
        diagLog(actions, "过滤放行 → 任务数=" + actions.size() + "，清单=" + taskNames(actions)
                + "，记录位置=(" + pos.x + "," + pos.y + ")，悬浮窗"
                + (FloatWindow.getView(PlayFloatView.class.getName()) == null ? "不存在将新建" : "已存在将更新"));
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

    /** 悬浮窗诊断（_65l）：把拦截原因写进相关任务的日志（_65q 起跟随「详细日志」开关） */
    private static void diagLog(List<TaskInfoSummary.ManualExecuteInfo> actions, String reason) {
        if (!SettingSaver.TASK_DETAIL_LOG.get()) return;
        for (TaskInfoSummary.ManualExecuteInfo info : actions) {
            LogSaver.getInstance().addLog(info.task().getId(), new LogInfo(new NormalLog("[悬浮窗诊断] " + reason)), true);
        }
    }

    /** 悬浮窗诊断（_65o）：匹配任务清单 */
    private static String taskNames(List<TaskInfoSummary.ManualExecuteInfo> actions) {
        StringBuilder sb = new StringBuilder();
        for (TaskInfoSummary.ManualExecuteInfo info : actions) sb.append("[").append(info.task().getTitle()).append("]");
        return sb.toString();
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
        StringBuilder diag = new StringBuilder();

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
                    diag.append(" [保留]").append(task.getTitle());
                    break;
                }
            }
            if (flag) {
                needRemove.add(itemView);
                diag.append(" [移除旧按钮]").append(itemView.getTask().getTitle());
            }
        }

        boolean expand = false;
        for (TaskInfoSummary.ManualExecuteInfo info : actions) {
            Task task = info.task();
            ManualStartAction action = info.action();
            if (action.isExpand()) expand = true;
            if (already.contains(dedupKey(task, action))) {
                diag.append(" [跳过-已存在]").append(task.getTitle());
                continue;
            }
            PlayFloatItemView itemView = new PlayFloatItemView(getContext(), task, action);
            itemView.applySurfaceStyle(SettingSaver.MANUAL_PLAY_VIEW_STYLE.get());
            itemView.setVisibility(isHideNotRunningPlayItem() ? View.GONE : View.VISIBLE);
            binding.buttonBox.addView(itemView);
            already.add(dedupKey(task, action));
            diag.append(" [新增]").append(task.getTitle());
        }
        if (expand) refreshExpand(true);

        needRemove.forEach(PlayFloatItemView::tryRemoveFromParent);

        // 悬浮窗诊断（_65m/_65n/_65o）：更新完成后输出每个按钮的处置与最终数量，写入所有匹配任务的日志（跟随「详细日志」开关）
        if (SettingSaver.TASK_DETAIL_LOG.get()) {
            for (TaskInfoSummary.ManualExecuteInfo info : actions) {
                LogSaver.getInstance().addLog(info.task().getId(),
                        new LogInfo(new NormalLog("[悬浮窗诊断] setActions 完成 →" + diag + "，最终按钮数=" + binding.buttonBox.getChildCount()
                                + "，展开态=" + SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.get()
                                + "，隐藏未运行=" + isHideNotRunningPlayItem())), true);
            }
        }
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
        int[] location = new int[2];
        getLocationOnScreen(location);
        Size size = DisplayUtil.getScreenSize(getContext());
        return location[0] < (size.getWidth() - getWidth()) / 2;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (changed) {
            refreshExpand(SettingSaver.MANUAL_PLAY_VIEW_EXPAND_STATE.get());
            toDockSide();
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
        // 悬浮窗诊断（_65m）：确认 show() 是否真正挂载（写入第一个按钮对应任务的日志，跟随「详细日志」开关）
        if (!SettingSaver.TASK_DETAIL_LOG.get()) return;
        postDelayed(() -> {
            if (binding.buttonBox.getChildCount() == 0) return;
            PlayFloatItemView item = (PlayFloatItemView) binding.buttonBox.getChildAt(0);
            LogSaver.getInstance().addLog(item.getTask().getId(),
                    new LogInfo(new NormalLog("[悬浮窗诊断] show() 执行 → 位置=(" + pos.x + "," + pos.y
                            + ")，窗口" + (FloatWindow.getView(PlayFloatView.class.getName()) != null ? "已挂载" : "未挂载！")
                            + "，可见性=" + (getParent() == null ? "无父容器" : Integer.toString(getVisibility())))), true);
        }, 300);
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
