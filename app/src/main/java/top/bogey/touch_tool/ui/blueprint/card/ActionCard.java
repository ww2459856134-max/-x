package top.bogey.touch_tool.ui.blueprint.card;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.File;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.Space;
import android.widget.FrameLayout;
import android.widget.Toast;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import top.bogey.touch_tool.bean.other.run.ActionRunResult;
import top.bogey.touch_tool.bean.other.run.RunResultSaver;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;

import androidx.annotation.NonNull;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonGroup;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.imageview.ShapeableImageView;
import com.google.android.material.textview.MaterialTextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.action.ActionInfo;
import top.bogey.touch_tool.bean.action.ActionListener;
import top.bogey.touch_tool.bean.action.TestRunAble;
import top.bogey.touch_tool.bean.action.TestRunResult;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.PinInfo;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.ui.blueprint.BlueprintView;
import top.bogey.touch_tool.ui.blueprint.CardLayoutView;
import top.bogey.touch_tool.ui.blueprint.pin.PinView;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.DisplayUtil;

public abstract class ActionCard extends MaterialCardView implements ActionListener {
    protected final Task task;
    protected final Action action;

    protected final Map<String, PinView> pinViews = new HashMap<>();
    private boolean needDelete = false;
    private boolean needDraw = true;

    private MaterialTextView posView;
    private LinearLayout runBadgeBox;
    private MaterialButton runBadgeButton;

     public ActionCard(Context context, Task task, Action action) {
        super(context);
        this.task = task;
        this.action = action;

        setCardBackgroundColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorSurfaceVariant));
        setStrokeColor(DisplayUtil.getAttrColor(context, com.google.android.material.R.attr.colorPrimaryVariant));
        setStrokeWidth(1);
        setElevation(8);
        setPivotX(0);
        setPivotY(0);

        ViewGroup.LayoutParams params = getLayoutParams();
        if (params == null) params = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        setLayoutParams(params);

        init();
        // 显示顺序与存档顺序解耦：默认同序，个别动作可重排面板
        // 折叠态只造轻量针脚：这批卡片上被隐藏的按钮不必创建（打开大任务的主要成本就在这里）
        if (action.getExpandType() == Action.ExpandType.NONE) {
            action.getDisplayPins().forEach(pin -> lightPins.add(pin.getId()));
        }
        action.getDisplayPins().forEach(this::addPinView);
        bringRunBadgeToFront();
        action.addListener(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        action.removeListener(this);
    }

    public abstract void init();

    public abstract void refreshCardInfo();

    public abstract void refreshCardLockState();

    protected void initCardInfo(ShapeableImageView icon, MaterialTextView title, MaterialTextView des) {
        if (icon != null) {
            ActionInfo info = ActionInfo.getActionInfo(action.getType());
            if (info != null) icon.setImageResource(info.getIcon());
        }

        if (title != null) title.setText(action.getTitle());

        if (des != null) {
            // 说明文本只取一次：原来 setText 与可见性判断各取一遍，同一次初始化调用 3 次
            String description = action.getDescription();
            des.setText(description);
            des.setVisibility((description == null || description.isEmpty()) ? GONE : VISIBLE);
        }

        initRunBadge();
        initDebugButton();
    }

    // 区间调试按钮：插入按钮组最前（icon_refresh），菜单含"从此开始/重跑到此"
    private void initDebugButton() {
        // 整卡查找：card_normal 的按钮组不在 topBox 直接子级里，旧逻辑按直接子级找永远落空，
        // 导致调试按钮走了左上角覆盖层兜底、压住卡片标题
        ViewGroup buttonGroup = findViewById(R.id.buttonGroup);

        // 防重复：清掉旧调试按钮（含旧版挂错的左上角覆盖层）
        for (int i = getChildCount() - 1; i >= 0; i--) {
            if ("debug_button".equals(getChildAt(i).getTag())) removeViewAt(i);
        }

        if (buttonGroup == null) {
            // 兜底：无按钮组的卡片不显示调试按钮。
            // 旧版在这里挂左上角覆盖层，会盖住卡片标题文字；区间调试在普通卡片上仍可用
            return;
        }

        for (int i = buttonGroup.getChildCount() - 1; i >= 0; i--) {
            if ("debug_button".equals(buttonGroup.getChildAt(i).getTag())) buttonGroup.removeViewAt(i);
        }

        com.google.android.material.button.MaterialButton debugButton =
                new com.google.android.material.button.MaterialButton(getContext(), null, R.attr.iconButton);
        debugButton.setIconResource(R.drawable.icon_refresh);
        debugButton.setTag("debug_button");
        debugButton.setOnClickListener(v -> runDebug());

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.CENTER_VERTICAL;
        // MaterialButtonGroup 是水平顺序排列、不重叠：索引 0 就是最左，无需再置顶
        buttonGroup.addView(debugButton, 0, params);

        // 单卡试跑（E2）：识别类动作额外提供「试跑识别」按钮
        if (action instanceof TestRunAble) {
            MaterialButton testButton = new MaterialButton(getContext(), null, R.attr.iconButton);
            testButton.setIconResource(R.drawable.icon_search);
            testButton.setTag("test_button");
            testButton.setOnClickListener(v -> runTest());

            LinearLayout.LayoutParams testParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            testParams.gravity = Gravity.CENTER_VERTICAL;
            buttonGroup.addView(testButton, 1, testParams);
        }
    }

    // 试跑识别（E2）：点击后先收起编辑器（回到上一个应用），倒计时 5 秒让用户切到目标界面，
    // 再截屏匹配一次，最后自动拉回编辑器弹结果——否则截到的永远是编辑器自己
    private void runTest() {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null) {
            Toast.makeText(getContext(), R.string.debug_run_need_service, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!(action instanceof TestRunAble)) return;

        android.app.Activity activity = getContext() instanceof android.app.Activity ? (android.app.Activity) getContext() : null;

        Thread thread = new Thread(() -> {
            try {
                if (activity != null) {
                    // 回 UI 线程收起本应用，返回键栈里上一个应用（即目标界面）就会露出来
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> activity.moveTaskToBack(true));
                }
                Thread.sleep(5000);
            } catch (InterruptedException ignored) {
            }
            TestRunResult result = ((TestRunAble) action).testRun();

            // 截屏完成后拉回编辑器再弹结果；View 可能已 detach，用主线程 Handler 而不是 View.post
            android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            Runnable show = () -> showTestResult(result);
            if (activity != null) {
                main.post(() -> {
                    android.content.Intent launch = getContext().getPackageManager().getLaunchIntentForPackage(getContext().getPackageName());
                    if (launch != null) {
                        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                        getContext().startActivity(launch);
                    }
                    main.postDelayed(show, 500);
                });
            } else {
                main.post(show);
            }
        }, "test_run");
        thread.start();
    }

    // 试跑结果弹窗：标注截图 + 分数 + 耗时（+ 阈值建议）
    private void showTestResult(TestRunResult result) {
        if (result == null) {
            Toast.makeText(getContext(), R.string.test_run_need_capture, Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder message = new StringBuilder();
        if (result.hit) {
            message.append(getContext().getString(R.string.test_run_hit, result.score, result.threshold, result.costMs));
        } else {
            message.append(getContext().getString(R.string.test_run_miss, result.score, result.threshold, result.costMs));
        }
        if (result.suggestThreshold > 0) {
            message.append('\n').append(getContext().getString(R.string.test_run_suggest, result.suggestThreshold));
        }
        ImageView imageView = new ImageView(getContext());
        imageView.setImageBitmap(result.annotated);
        imageView.setAdjustViewBounds(true);
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(getContext())
                .setTitle(R.string.test_run_title)
                .setView(imageView)
                .setMessage(message.toString());
        if (result.suggestThreshold > 0 && action instanceof TestRunAble) {
            // 一键采纳阈值建议（LE2）：写入相似度针脚并刷新卡片
            int suggestion = result.suggestThreshold;
            builder.setPositiveButton(R.string.test_run_adopt, (dialog, which) -> {
                boolean ok = ((TestRunAble) action).adoptThreshold(task, suggestion);
                Toast.makeText(getContext(),
                        ok ? getContext().getString(R.string.test_run_adopted, suggestion)
                           : getContext().getString(R.string.test_run_adopt_failed),
                        Toast.LENGTH_SHORT).show();
            });
            builder.setNegativeButton(android.R.string.cancel, null);
        } else {
            builder.setPositiveButton(android.R.string.ok, null);
        }
        builder.show();
    }

    // 从当前动作开始执行到任务自然结束
    private void runDebug() {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null) {
            Toast.makeText(getContext(), R.string.debug_run_need_service, Toast.LENGTH_SHORT).show();
            return;
        }

        Pin entry = findEntryPin(action);
        if (entry == null) {
            Toast.makeText(getContext(), R.string.debug_run_no_link, Toast.LENGTH_SHORT).show();
            return;
        }
        TaskRunnable runnable = service.runTask(task, new top.bogey.touch_tool.bean.action.start.InnerStartAction(entry), null);
        startFocusAnim();
    }

    private Pin findEntryPin(Action target) {
        for (Pin pin : target.getPins()) {
            if (!pin.isOut() && pin.getLinkedPin(task) != null) return pin;
        }
        return null;
    }

    // 运行结果角标：MaterialButton（与标题行铅笔按钮同款，保证点击行为一致），绿✓=成功 红ⓘ=未达成 红✕=异常，左侧显示耗时
    private void initRunBadge() {
        runBadgeBox = new LinearLayout(getContext());
        LinearLayout badgeBox = runBadgeBox;
        badgeBox.setOrientation(LinearLayout.HORIZONTAL);
        badgeBox.setGravity(Gravity.CENTER_VERTICAL);
        badgeBox.setTag("run_badge");

        runBadgeButton = new MaterialButton(getContext(), null, R.attr.iconButton);
        MaterialButton badge = runBadgeButton;
        badge.setTextSize(10);
        badge.setIconGravity(MaterialButton.ICON_GRAVITY_TEXT_START);
        badge.setIconSize((int) DisplayUtil.dp2px(getContext(), 14));
        badge.setMinWidth(0);
        badge.setInsetTop(0);
        badge.setInsetBottom(0);
        badgeBox.addView(badge);

        badgeBox.setVisibility(GONE);

        // 防重复：清掉旧角标
        for (int i = getChildCount() - 1; i >= 0; i--) {
            if ("run_badge".equals(getChildAt(i).getTag())) removeViewAt(i);
        }

        // 右上角覆盖层（铅笔按钮右侧的空白角，与已验证可点击的左上角方案同机制）
        int margin = (int) DisplayUtil.dp2px(getContext(), 2);
        LayoutParams params = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, margin, margin, 0);
        params.gravity = Gravity.TOP | Gravity.END;
        addView(badgeBox, params);
        runBadgeBox = badgeBox;
        // 置顶统一由构造末尾的 bringRunBadgeToFront() 同步完成；
        // 这里不再 post(bringToFront)——那是 removeView + addView，每卡白搭一次布局请求

        badge.setOnClickListener(v -> showRunResultDialog());
        refreshRunBadge();
    }

    // 重新读取运行结果并更新角标显示（结果落库时由画布通知刷新）    // 残留检测：结果代号与任务当前运行代号不一致 = 本次运行未执行该动作，显示灰色
    public void refreshRunBadge() {
        if (runBadgeBox == null || runBadgeButton == null) return;
        if (task.hasFlag(Task.FLAG_HIDE_RUN_BADGE)) {
            runBadgeBox.setVisibility(GONE);
            return;
        }
        ActionRunResult result = RunResultSaver.getInstance().get(action.getId());
        if (result == null) {
            runBadgeBox.setVisibility(GONE);
            return;
        }
        runBadgeBox.setVisibility(VISIBLE);
        boolean stale = result.timestamp < RunResultSaver.getInstance().getRunBeginTime(task.getId());
        if (stale) {
            runBadgeButton.setText("");
            runBadgeButton.setIconResource(R.drawable.icon_visibility_off);
            runBadgeButton.setIconTint(android.content.res.ColorStateList.valueOf(0xFF888780));
            runBadgeButton.setTextColor(android.content.res.ColorStateList.valueOf(0xFF888780));
            runBadgeButton.setAlpha(0.45f);
            return;
        }
        runBadgeButton.setAlpha(1f);
        runBadgeButton.setText(" " + formatDuration(result.duration));
        switch (result.status) {
            case ActionRunResult.STATUS_RUNNING -> {
                runBadgeButton.setText("");
                runBadgeButton.setIconResource(R.drawable.icon_autoplay);
                runBadgeButton.setIconTint(android.content.res.ColorStateList.valueOf(0xFF1565C0));
                runBadgeButton.setTextColor(android.content.res.ColorStateList.valueOf(0xFF1565C0));
            }
            case ActionRunResult.STATUS_SUCCESS -> {
                // 样式分级精简：成功是常态，弱化显示（浅色小对勾 + 半透明耗时），
                // 让失败/未达成的红色角标一眼跳出来
                runBadgeButton.setIconResource(R.drawable.icon_check_circle);
                runBadgeButton.setIconTint(android.content.res.ColorStateList.valueOf(0xFF7BAF86));
                runBadgeButton.setTextColor(android.content.res.ColorStateList.valueOf(0xFF7BAF86));
                runBadgeButton.setAlpha(0.55f);
            }
            case ActionRunResult.STATUS_UNACHIEVED -> {
                runBadgeButton.setIconResource(R.drawable.icon_info);
                runBadgeButton.setIconTint(android.content.res.ColorStateList.valueOf(0xFFE24B4A));
                runBadgeButton.setTextColor(android.content.res.ColorStateList.valueOf(0xFFE24B4A));
                runBadgeButton.setAlpha(1f);
            }
            default -> {
                runBadgeButton.setIconResource(R.drawable.icon_cancel);
                runBadgeButton.setIconTint(android.content.res.ColorStateList.valueOf(0xFFE24B4A));
                runBadgeButton.setTextColor(android.content.res.ColorStateList.valueOf(0xFFE24B4A));
                runBadgeButton.setAlpha(1f);
            }
        }
    }

    private String formatDuration(long ms) {
        if (ms >= 1000) return String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0);
        return ms + "ms";
    }

    public void showRunResultDialog() {
        ActionRunResult result = RunResultSaver.getInstance().get(action.getId());
        if (result == null) {
            Toast.makeText(getContext(), R.string.run_result_none, Toast.LENGTH_SHORT).show();
            return;
        }

        StringBuilder message = new StringBuilder();
        if (result.timestamp < RunResultSaver.getInstance().getRunBeginTime(task.getId())) {
            message.append(getContext().getString(R.string.run_result_stale)).append("\n\n");
        }
        message.append(getContext().getString(switch (result.status) {
            case ActionRunResult.STATUS_RUNNING -> R.string.run_result_running;
            case ActionRunResult.STATUS_SUCCESS -> R.string.run_result_success;
            case ActionRunResult.STATUS_UNACHIEVED -> R.string.run_result_unachieved;
            default -> R.string.run_result_failed;
        }));
        message.append(" · ").append(getContext().getString(R.string.run_result_duration)).append(" ").append(formatDuration(result.duration));

        // 失败原因：异常信息直接给出，不用翻运行日志
        if (result.errorMessage != null && !result.errorMessage.isEmpty()) {
            message.append("\n\n失败原因：").append(result.errorMessage);
        }

        // 累计统计：本任务运行序号 + 该卡片累计执行次数/平均/最大耗时
        top.bogey.touch_tool.bean.other.run.RunResultSaver.TaskStats stats =
                RunResultSaver.getInstance().getStats(task.getId());
        Integer runNo = RunResultSaver.getInstance().getRunCount(task.getId());
        long[] agg = stats.actionAgg.get(action.getId());
        if (runNo != null && runNo > 0) {
            message.append("\n\n本次是任务第 ").append(runNo).append(" 次运行");
        }
        if (agg != null && agg[0] > 0) {
            message.append("\n累计执行 ").append(agg[0]).append(" 次 · 平均 ")
                    .append(formatDuration(agg[1] / agg[0])).append(" · 最大 ").append(formatDuration(agg[2]));
        }

        if (!result.outputs.isEmpty()) {
            message.append("\n\n");
            for (String[] output : result.outputs) {
                message.append(output[0]).append(": ").append(output[1]).append("\n");
            }
        } else {
            message.append("\n\n").append(getContext().getString(R.string.run_result_no_output));
        }

        LinearLayout layout = new LinearLayout(getContext());
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) DisplayUtil.dp2px(getContext(), 20);
        layout.setPadding(pad, pad, pad, 0);

        TextView messageView = new TextView(getContext());
        messageView.setText(message.toString());
        messageView.setTextSize(13);
        layout.addView(messageView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 失败截图缩略图
        if (result.screenshotPath != null && new File(result.screenshotPath).exists()) {
            TextView shotHint = new TextView(getContext());
            shotHint.setText(R.string.run_result_screenshot);
            shotHint.setTextSize(12);
            shotHint.setPadding(0, (int) DisplayUtil.dp2px(getContext(), 10), 0, 4);
            layout.addView(shotHint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            ImageView shotView = new ImageView(getContext());
            shotView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(result.screenshotPath, options);
            options.inSampleSize = 1;
            while (options.outWidth / options.inSampleSize > 1024) options.inSampleSize *= 2;
            options.inJustDecodeBounds = false;
            Bitmap bitmap = BitmapFactory.decodeFile(result.screenshotPath, options);
            if (bitmap != null) shotView.setImageBitmap(bitmap);
            LinearLayout.LayoutParams imageParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) DisplayUtil.dp2px(getContext(), 240));
            imageParams.topMargin = (int) DisplayUtil.dp2px(getContext(), 4);
            layout.addView(shotView, imageParams);
        }

        new MaterialAlertDialogBuilder(getContext())
                .setTitle(action.getTitle())
                .setView(layout)
                .setPositiveButton(R.string.cancel, null)
                .show();
    }

    // 使用说明按钮：所有动作卡片通用，说明文案按动作类型/分类解析；内容较长，放入可滚动视图
    protected void initHelp(View button) {
        button.setOnClickListener(v -> {
            android.widget.ScrollView scrollView = new android.widget.ScrollView(getContext());
            android.widget.TextView textView = new android.widget.TextView(getContext());
            textView.setText(ActionHelp.getHelpRes(action));
            textView.setTextIsSelectable(true);
            textView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
            textView.setLineSpacing(DisplayUtil.dp2px(getContext(), 2), 1.1f);
            int padding = (int) DisplayUtil.dp2px(getContext(), 20);
            textView.setPadding(padding, padding, padding, padding);
            textView.setTextColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorOnSurface));
            scrollView.addView(textView);
            new MaterialAlertDialogBuilder(getContext())
                    .setTitle(action.getTitle())
                    .setView(scrollView)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        });
    }

    protected void initEditDesc(MaterialButton button, MaterialTextView des) {
        button.setOnClickListener(v -> AppUtil.showEditDialog(getContext(), R.string.action_add_des, action.getDescription(), result -> {
            action.setDescription(result);
            des.setText(result);
            des.setVisibility((result == null || result.isEmpty()) ? GONE : VISIBLE);
        }));
    }

    protected void initDelete(MaterialButton button) {
        button.setOnClickListener(v -> {
            if (needDelete) {
                ((CardLayoutView) getParent()).removeCard(this);
            } else {
                button.setChecked(true);
                needDelete = true;
                postDelayed(() -> {
                    button.setChecked(false);
                    needDelete = false;
                }, 1500);
            }
        });
    }

    protected void initCopy(MaterialButton button) {
        button.setOnClickListener(v -> {
            Action copy = action.newCopy();
            copy.setUid(UUID.randomUUID().toString());
            ((CardLayoutView) getParent()).addCard(copy);
        });
    }

    protected void initLock(MaterialButton button) {
        button.setIconResource(action.isLocked() ? R.drawable.icon_lock : R.drawable.icon_lock_open);
        button.setChecked(action.isLocked());

        button.setOnClickListener(v -> {
            action.setLocked(!action.isLocked());
            button.setIconResource(action.isLocked() ? R.drawable.icon_lock : R.drawable.icon_lock_open);
            button.setChecked(action.isLocked());
        });
    }

    protected void initExpand(MaterialButton button) {
        setExpandType(action.getExpandType());
        refreshExpandButton(button);
        button.setOnClickListener(v -> {
            expand();
            refreshExpandButton(button);
        });
    }

    // 翻页按钮状态：第2页时高亮选中，一眼区分当前页
    private void refreshExpandButton(MaterialButton button) {
        button.setIconResource(switch (action.getExpandType()) {
            case NONE -> R.drawable.icon_visibility_off;
            case HALF -> R.drawable.icon_symptoms;
            case FULL -> R.drawable.icon_visibility;
        });
        button.setChecked(action.getExpandType() == Action.ExpandType.FULL);
    }

    protected void initPosView(MaterialTextView posView) {
        this.posView = posView;
    }

    public abstract boolean check();

    public void addPin(Pin pin) {
        action.addPin(pin);
    }

    public void addPin(Pin flag, Pin pin) {
        action.addPin(flag, pin);
    }

    public void addPinView(Pin pin) {
        addPinView(pin, 0);
    }

    /**
     * @param offset 添加到列表中的位置
     */
    public void addPin(Pin pin, int offset) {
        action.addPin(action.getPins().size() - offset, pin);
    }

    /**
     * @param offset 添加到上下左右各区域得偏移，不是添加到列表中的位置
     */
    public abstract void addPinView(Pin pin, int offset);

    public void removePin(Pin pin) {
        action.removePin(task, pin);
    }

    // 软删除：只打标记并从面板隐藏，针脚仍在列表原位，值和连线都保留
    public void softRemovePin(Pin pin) {
        if (!pin.canRemove()) return;
        pin.setRemoved(true);
        // 借用已有回调链路：PinView.onValueUpdated 里会触发卡片刷新与任务保存
        pin.notifyValueUpdated(task);
        refreshPinsExpand();
    }

    // 恢复被软删除的针脚
    public void restorePin(Pin pin) {
        pin.setRemoved(false);
        pin.notifyValueUpdated(task);
        refreshPinsExpand();
    }

    // 用户折叠/展开某个针脚后，按当前展开态重新刷新所有针脚的可见性并重绘卡片
    public void refreshPinsExpand() {
        pinViews.forEach((id, pinView) -> pinView.expand(action.getExpandType()));
        check();
        // 折叠后卡片高度变了，重新测量布局
        requestLayout();
        invalidate();
        // 画布需要重算连线端点，否则线会停在旧位置
        BlueprintView.tryRefreshPinView();
    }

    /**
     * 本地重排：只处理本卡的针脚可见性与布局，不触发全画布 refreshPinView。
     * 值更新走这条路径——showAble 可能随值变化需要重排本卡，
     * 但全图刷 copy 按钮没必要（编辑器专项 #1）。
     */
    public void refreshPinsExpandLocal() {
        pinViews.forEach((id, pinView) -> pinView.expand(action.getExpandType()));
        check();
        requestLayout();
        invalidate();
    }

    public void removePinView(Pin pin) {
        PinView view = pinViews.remove(pin.getId());
        if (view != null) ((ViewGroup) view.getParent()).removeView(view);
    }

    private String lastPosText;

    @SuppressLint("SetTextI18n")
    public void updateCardPos(float x, float y) {
        setX(x);
        setY(y);
        // 位置文案只有拖动卡片时才会变，但画布每次缩放/平移都会全量调到这里；
        // 相同文案不再重复 setText，避免每次全画布平移都触发一轮文字重排
        if (posView != null) {
            String text = action.getPos().x + "," + action.getPos().y;
            if (!text.equals(lastPosText)) {
                lastPosText = text;
                posView.setText(text);
            }
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        // 触摸点落在运行角标上时强制优先分发给角标，防止被针脚槽触控区抢走
        if (runBadgeBox != null && runBadgeBox.getVisibility() == VISIBLE && runBadgeBox.getParent() == this) {
            android.graphics.Rect badgeRect = new android.graphics.Rect();
            runBadgeBox.getHitRect(badgeRect);
            if (badgeRect.contains((int) ev.getX(), (int) ev.getY())) {
                return runBadgeBox.dispatchTouchEvent(ev);
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public void draw(@NonNull Canvas canvas) {
        if (!needDraw) return;
        super.draw(canvas);
    }

    public void startFocusAnim() {
        AlphaAnimation animation = new AlphaAnimation(1f, 0.5f);
        animation.setDuration(200);
        animation.setRepeatCount(3);
        animation.setRepeatMode(Animation.REVERSE);
        startAnimation(animation);
    }

    public void setSelected(boolean selected) {
        if (selected) {
            setStrokeWidth((int) DisplayUtil.dp2px(getContext(), 1));
            setCardBackgroundColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorSecondaryContainer));
        } else {
            setStrokeWidth(1);
            setCardBackgroundColor(DisplayUtil.getAttrColor(getContext(), com.google.android.material.R.attr.colorSurfaceVariant));
        }
    }

    public void setDescription(String description) {
        action.setDescription(description);
    }

    public void setExpandType(Action.ExpandType expandType) {
        if (expandType == Action.ExpandType.HALF && !action.canExpand()) {
            expandType = Action.ExpandType.FULL;
        }
        action.setExpandType(expandType);
        syncPinWeight(expandType);
        pinViews.forEach((id, pinView) -> pinView.expand(action.getExpandType()));
    }

    // 折叠态用轻量针脚，展开态用完整针脚；切换时逐个针脚换视图
    private void syncPinWeight(Action.ExpandType expandType) {
        if (expandType == Action.ExpandType.NONE) applyLightPins();
        else restoreFullPins();
    }

    public void expand() {
        Action.ExpandType expandType = action.getExpandType();
        if (action.canExpand()) {
            // 有隐藏针脚的卡片：两页切换（第1页基本=HALF，第2页高级=FULL）
            action.setExpandType(expandType == Action.ExpandType.FULL ? Action.ExpandType.HALF : Action.ExpandType.FULL);
        } else {
            switch (expandType) {
                case NONE -> action.setExpandType(Action.ExpandType.FULL);
                case HALF, FULL -> action.setExpandType(Action.ExpandType.NONE);
            }
        }
        syncPinWeight(action.getExpandType());
        pinViews.forEach((id, pinView) -> pinView.expand(action.getExpandType()));
    }

    public PinView getPinView(String pinId) {
        return pinViews.get(pinId);
    }

    public PinView getLinkAblePinView(float x, float y) {
        float scale = getScaleX();

        for (Map.Entry<String, PinView> entry : pinViews.entrySet()) {
            PinView pinView = entry.getValue();
            if (pinView.getVisibility() != VISIBLE) continue;
            if (!pinView.getPin().linkAble()) continue;

            PointF pos = DisplayUtil.getLocationRelativeToView(pinView, this);
            float px = pos.x * scale;
            float py = pos.y * scale;
            float width = pinView.getWidth() * scale;
            float height = pinView.getHeight() * scale;

            if (pinView.getPin().isVertical()) {
                // 上下的针脚取24dp的高度
                float offset = DisplayUtil.dp2px(getContext(), 24 * scale);
                if (pinView.getPin().isOut()) py = py + height - offset;
                height = offset;
            } else {
                // 左右的针脚取32dp的宽度
                float offset = DisplayUtil.dp2px(getContext(), 32 * scale);
                if (pinView.getPin().isOut()) px = px + width - offset;
                width = offset;
            }

            if (new RectF(px, py, px + width, py + height).contains(x, y)) return pinView;
        }

        return null;
    }

    // 值预览命中：整行针脚（含标题文字），排除没有文本值的针脚（纯执行线、图片模板）
    public PinView getValuePinView(float x, float y) {
        float scale = getScaleX();
        for (Map.Entry<String, PinView> entry : pinViews.entrySet()) {
            PinView pinView = entry.getValue();
            if (pinView.getVisibility() != VISIBLE) continue;
            if (top.bogey.touch_tool.bean.pin.PinDescribe.describe(pinView.getPin().getValue()) == null) continue;

            PointF pos = DisplayUtil.getLocationRelativeToView(pinView, this);
            float px = pos.x * scale;
            float py = pos.y * scale;
            float width = pinView.getWidth() * scale;
            float height = pinView.getHeight() * scale;
            if (new RectF(px, py, px + width, py + height).contains(x, y)) return pinView;
        }
        return null;
    }

    // 触摸点是否落在运行结果角标上（卡片相对坐标，与画布命中测试同一坐标系）
    public boolean isRunBadgeHit(float x, float y) {
        if (runBadgeBox == null || runBadgeBox.getVisibility() != VISIBLE || runBadgeBox.getWidth() <= 0) return false;
        float scale = getScaleX();
        float pad = DisplayUtil.dp2px(getContext(), 4);
        float bx = runBadgeBox.getX() * scale - pad;
        float by = runBadgeBox.getY() * scale - pad;
        float bw = runBadgeBox.getWidth() * scale + pad * 2;
        float bh = runBadgeBox.getHeight() * scale + pad * 2;
        return new RectF(bx, by, bx + bw, by + bh).contains(x, y);
    }

    // 命中测试复用的矩形：onInterceptTouchEvent 每次触摸都会走到这里，其中基类这部分
    // 对每张卡按针脚数分配 RectF，借用一个成员对象消掉这些临时分配
    private final RectF hitRect = new RectF();

    public boolean isEmptyPosition(float x, float y) {
        float scale = getScaleX();

        if (isRunBadgeHit(x, y)) return false;

        for (Map.Entry<String, PinView> entry : pinViews.entrySet()) {
            PinView pinView = entry.getValue();
            PointF pointF = DisplayUtil.getLocationRelativeToView(pinView, this);
            float px = pointF.x * scale;
            float py = pointF.y * scale;
            float width = pinView.getWidth() * scale;
            float height = pinView.getHeight() * scale;
            hitRect.set(px, py, px + width, py + height);
            if (hitRect.contains(x, y)) return false;
        }
        return true;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // 测量最大值
        int widthSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        int heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        super.onMeasure(widthSpec, heightSpec);

        // 对齐网格宽度，高度不用
        float gridSize = DisplayUtil.dp2px(getContext(), CardLayoutView.GRID_DP_SIZE);
        int measureWidth = getMeasuredWidth();
        int measureHeight = getMeasuredHeight();
        int gridWidth = (int) (Math.ceil(measureWidth / gridSize) * gridSize);
        setMeasuredDimension(gridWidth, measureHeight);

        // 使用新的测量参数重新测量
        widthSpec = MeasureSpec.makeMeasureSpec(gridWidth, MeasureSpec.EXACTLY);
        heightSpec = MeasureSpec.makeMeasureSpec(measureHeight, MeasureSpec.EXACTLY);
        super.onMeasure(widthSpec, heightSpec);
    }

    @SuppressLint("WrongCall")
    protected void originOnMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    // 角标必须保持在卡片子视图的最顶层：针脚槽在角标之后加入（z序更高），
    // 右缘针脚槽的触控区会一直延伸到标题行高度，不置顶就会吞掉角标点击
    public void bringRunBadgeToFront() {
        for (int i = getChildCount() - 1; i >= 0; i--) {
            if ("run_badge".equals(getChildAt(i).getTag())) {
                // 已经在最上层就什么都不做：bringToFront 是 removeView + addView，
                // 会触发一次完整 requestLayout，而角标本来就是卡片最后一个直接子 View
                if (i == getChildCount() - 1) return;
                getChildAt(i).bringToFront();
                return;
            }
        }
    }

    @Override
    public void onPinAdded(Pin pin, int index) {
        List<Pin> pins = new ArrayList<>();
        // 找到pin方向方位一致的所有pin
        for (Pin currPin : action.getPins()) {
            // 方向一致 且 方位一致
            if (pin.isOut() == currPin.isOut() && pin.isVertical() == currPin.isVertical()) {
                pins.add(currPin);
            }
        }
        int idx = pins.indexOf(pin);
        addPinView(pin, pins.size() - 1 - idx);
        bringRunBadgeToFront();
    }

    @Override
    public void onPinRemoved(Pin pin) {
        removePinView(pin);
    }

    @Override
    public void onPinChanged(Pin pin) {
        pinViews.forEach((id, pinView) -> pinView.expand(action.getExpandType()));
        check();
    }

    public void setNeedDraw(boolean needDraw) {
        this.needDraw = needDraw;
    }

    public boolean isNeedDraw() {
        return needDraw;
    }

    public Task getTask() {
        return task;
    }

    public Action getAction() {
        return action;
    }

    public Map<String, PinView> getPinViews() {
        return pinViews;
    }

    // ===== 折叠态轻量针脚（v136）=====
    // 卡片被折叠成一排接口（ExpandType.NONE）时，针脚上的「复制 / 删除 / 拖拽」按钮本来
    // 就是隐藏的，却仍要为每个针脚创建多个 MaterialButton。这里在折叠态把针脚换成一套
    // 极简视图（2~3 个 View），展开时再换回完整视图；针脚在面板中的位置与顺序保持不变。
    private final Set<String> lightPins = new HashSet<>();

    public boolean isLightPin(String pinId) {
        return lightPins.contains(pinId);
    }

    /** 折叠态：把已造出来的针脚换成轻量视图 */
    public void applyLightPins() {
        for (String id : new ArrayList<>(pinViews.keySet())) {
            swapPinView(id, true);
        }
    }

    /** 任何展开态：轻量针脚换回完整视图 */
    public void restoreFullPins() {
        for (String id : new ArrayList<>(lightPins)) {
            swapPinView(id, false);
        }
    }

    private void swapPinView(String pinId, boolean light) {
        if (lightPins.contains(pinId) == light) return;
        Pin pin = action.getPinById(pinId);
        if (pin == null) return;
        // 动态针脚由列表适配器托管，替换会打断拖动排序，保持原样
        if (pin.isDynamic()) return;
        PinView old = pinViews.remove(pinId);
        if (old == null) return;
        int index = 0;
        int visibility = old.getVisibility();
        ViewGroup parent = (ViewGroup) old.getParent();
        if (parent != null) {
            index = Math.max(0, Math.min(parent.indexOfChild(old), parent.getChildCount() - 1));
            parent.removeView(old);
        }
        if (light) lightPins.add(pinId);
        else lightPins.remove(pinId);

        addPinView(pin, 0);
        PinView now = pinViews.get(pinId);
        if (now == null) return;
        now.setVisibility(visibility);
        ViewGroup nowParent = (ViewGroup) now.getParent();
        if (nowParent != null) {
            // 重建后监听随挂载自动补齐，这里只需把顺序摆回原位
            int target = Math.max(0, Math.min(index, nowParent.getChildCount() - 1));
            if (nowParent.indexOfChild(now) != target) {
                nowParent.removeView(now);
                nowParent.addView(now, target);
            }
        }
        now.expand(action.getExpandType());
    }
}
