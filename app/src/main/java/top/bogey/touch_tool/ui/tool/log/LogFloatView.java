package top.bogey.touch_tool.ui.tool.log;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.RectF;
import android.text.Editable;
import android.util.Size;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.ListPopupWindow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.other.log.ActionLog;
import top.bogey.touch_tool.bean.other.log.DateTimeLog;
import top.bogey.touch_tool.bean.other.log.Log;
import top.bogey.touch_tool.bean.other.log.LogInfo;
import top.bogey.touch_tool.bean.save.log.LogSave;
import top.bogey.touch_tool.bean.save.log.LogSaveListener;
import top.bogey.touch_tool.bean.save.log.LogSaver;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.databinding.FloatLogBinding;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.EAnchor;
import top.bogey.touch_tool.utils.float_window_manager.FloatInterface;
import top.bogey.touch_tool.utils.float_window_manager.FloatWindow;
import top.bogey.touch_tool.utils.listener.TextChangedListener;
import top.bogey.touch_tool.utils.tree.TreeNode;

import androidx.core.content.ContextCompat;

@SuppressLint("ViewConstructor")
public class LogFloatView extends FrameLayout implements FloatInterface, LogSaveListener {
    public static void openSmart(android.content.Context context, Task task, int unused) {
        new LogFloatView(context, task).show();
    }

    private final FloatLogBinding binding;
    private final LogFloatViewAdapter adapter;
    private final String tag = LogFloatView.class.getName();

    private final int minWidth, minHeight;
    private final int maxWidth, maxHeight;

    private Task task;
    private int originWidth = 0, originHeight = 0;
    private int width = 0, height = 0;

    private float lastX = 0, lastY = 0;
    private boolean canDrag = false;
    private boolean dragging = false;
    private boolean expanded = true;

    @SuppressLint("ClickableViewAccessibility")
    public LogFloatView(@NonNull Context context) {
        this(context, null);
    }

    @SuppressLint("ClickableViewAccessibility")
    public LogFloatView(@NonNull Context context, @Nullable Task task) {
        super(context);
        this.task = task;

        minWidth = (int) DisplayUtil.dp2px(context, 168);
        minHeight = (int) DisplayUtil.dp2px(context, 128);
        Size size = DisplayUtil.getScreenSize(context);
        maxWidth = size.getWidth();
        maxHeight = (int) (size.getHeight() * 0.8f);

        binding = FloatLogBinding.inflate(LayoutInflater.from(context), this, true);
        adapter = new LogFloatViewAdapter();

        binding.title.setOnClickListener(v -> {
            ListPopupWindow popup = new ListPopupWindow(context);
            ArrayAdapter<String> arrayAdapter = new ArrayAdapter<>(context, R.layout.widget_textview_item);
            List<Task> tasks = TaskSaver.getInstance().getTasks();
            List<Task> validTasks = new ArrayList<>();
            tasks.forEach(t -> {
                if (t.isEnable()) {
                    validTasks.add(t);
                    arrayAdapter.add(t.getTitle());
                }
            });
            popup.setAdapter(arrayAdapter);
            popup.setAnchorView(binding.title);
            popup.setOnItemClickListener((parent, view, position, id) -> {
                this.task = validTasks.get(position);
                binding.title.setText(this.task.getTitle());
                adapter.setLogSave(LogSaver.getInstance().getLogSave(this.task.getId()));
                popup.dismiss();
            });
            popup.setModal(true);
            popup.show();

            post(() -> DisplayUtil.setListPopupWindowAutoHeight(popup));
        });

        binding.closeButton.setOnClickListener(v -> dismiss());

        binding.copyAllButton.setOnClickListener(v -> AppUtil.copyToClipboard(context, buildLogText()));

        binding.exportButton.setOnClickListener(v -> AppUtil.shareText(context, buildLogText()));

        binding.timelineButton.setOnClickListener(v -> toggleTimeline());
        binding.timelineView.setOnEntrySelectListener(entry -> showTimelineDetail(entry));

        binding.expandButton.setOnClickListener(v -> {
            expanded = !expanded;
            if (expanded) {
                binding.contentBox.setVisibility(VISIBLE);
                int margin = (int) DisplayUtil.dp2px(context, 8);
                DisplayUtil.setViewMargin(binding.expandButton, margin, 0, 0, 0);
                ViewGroup.LayoutParams params = binding.getRoot().getLayoutParams();
                params.width = width;
                params.height = height;
                binding.getRoot().setLayoutParams(params);
                binding.expandButton.setIconResource(R.drawable.icon_zoom_in_map);
            } else {
                binding.contentBox.setVisibility(GONE);
                DisplayUtil.setViewMargin(binding.expandButton, 0, 0, 0, 0);
                ViewGroup.LayoutParams params = binding.getRoot().getLayoutParams();
                width = params.width;
                height = params.height;
                params.width = binding.expandButton.getWidth();
                params.height = binding.expandButton.getHeight();
                binding.getRoot().setLayoutParams(params);
                binding.expandButton.setIconResource(R.drawable.icon_zoom_out_map);

            }
            FloatWindow.updateLayoutParam(tag);
        });

        binding.recyclerView.setAdapter(adapter);

        if (task != null) {
            binding.title.setText(task.getTitle());
            adapter.setLogSave(LogSaver.getInstance().getLogSave(task.getId()));
            binding.recyclerView.scrollToPosition(adapter.getItemCount() - 1);
        }

        binding.searchEdit.addTextChangedListener(new TextChangedListener() {
            @Override
            public void afterTextChanged(Editable s) {
                if (adapter.searchIndex >= 0 && adapter.searchIndex < adapter.getItemCount() - 1) {
                    int index = adapter.searchIndex;
                    adapter.searchIndex = -1;
                    adapter.notifyItemChanged(index);
                }
            }
        });

        binding.preButton.setOnClickListener(v -> searchLog(false));
        binding.nextButton.setOnClickListener(v -> searchLog(true));
        binding.pinyinCheck.addOnCheckedChangeListener((buttonView, isChecked) -> SettingSaver.BLUEPRINT_SEARCH_WITH_PINYIN.set(isChecked));
        binding.pinyinCheck.setChecked(SettingSaver.BLUEPRINT_SEARCH_WITH_PINYIN.get());
        binding.posCheck.addOnCheckedChangeListener((buttonView, isChecked) -> SettingSaver.BLUEPRINT_SEARCH_WITH_POSITION.set(isChecked));
        binding.posCheck.setChecked(SettingSaver.BLUEPRINT_SEARCH_WITH_POSITION.get());
        binding.caseCheck.addOnCheckedChangeListener((buttonView, isChecked) -> SettingSaver.BLUEPRINT_SEARCH_WITH_CASE.set(isChecked));
        binding.caseCheck.setChecked(SettingSaver.BLUEPRINT_SEARCH_WITH_CASE.get());
        binding.regCheck.addOnCheckedChangeListener((buttonView, isChecked) -> SettingSaver.BLUEPRINT_SEARCH_WITH_REGEX.set(isChecked));
        binding.regCheck.setChecked(SettingSaver.BLUEPRINT_SEARCH_WITH_REGEX.get());

        binding.clearButton.setOnClickListener(v -> {
            if (this.task == null) return;
            LogSaver.getInstance().clearLog(this.task.getId());
            adapter.setLogSave(LogSaver.getInstance().getLogSave(this.task.getId()));
            if (timelineMode) binding.timelineView.setEntries(buildTimelineEntries());
            binding.timelineDetail.setVisibility(GONE);
        });
    }

    // ===== 时间线视图（_66d）=====

    private boolean timelineMode = false;

    private void toggleTimeline() {
        timelineMode = !timelineMode;
        if (timelineMode) {
            binding.timelineView.setEntries(buildTimelineEntries());
            binding.recyclerView.setVisibility(GONE);
            binding.timelineScroll.setVisibility(VISIBLE);
        } else {
            binding.recyclerView.setVisibility(VISIBLE);
            binding.timelineScroll.setVisibility(GONE);
            binding.timelineDetail.setVisibility(GONE);
        }
    }

    /**
     * 构建时间线数据：链式推进（_66j）——从 0 开始，每个动作接在上一个结束的位置，
     * 形成连续的执行序列。内部时间单位为微秒。
     * 耗时优先用高精度纳秒时钟（新任务，微秒级），旧日志退回下一条日志墙钟差值（毫秒精度），不人为兜底。
     * 父流程动作长条延伸到最后一个子动作结束。
     */
    private List<LogTimelineView.Entry> buildTimelineEntries() {
        List<Object[]> flat = new ArrayList<>(); // [LogInfo, depth]
        flattenLogs(adapter.getRootNodes(), 0, flat);

        List<LogTimelineView.Entry> entries = new ArrayList<>();
        ArrayDeque<LogTimelineView.Entry> parents = new ArrayDeque<>();
        long cursor = 0; // 微秒
        for (int i = 0; i < flat.size(); i++) {
            LogInfo logInfo = (LogInfo) flat.get(i)[0];
            int depth = (Integer) flat.get(i)[1];
            Log log = logInfo.getLogObject();

            // 当前节点回到本层或更上层：说明栈里更深的父动作子树已结束，回填其结束时刻
            while (!parents.isEmpty() && parents.peek().depth >= depth) {
                LogTimelineView.Entry p = parents.pop();
                if (cursor > p.end) p.end = cursor;
            }

            // 父动作（下一条日志层级更深）自身开销 = 到第一个子动作开始的间隔（真实分派时间），
            // 不包含子动作时长——否则链式游标会先跳过整段子动作区间，造成时间倒退
            boolean isParent = i + 1 < flat.size() && (Integer) flat.get(i + 1)[1] > depth;
            long duration = isParent
                    ? gapMicros(logInfo, (LogInfo) flat.get(i + 1)[0])
                    : resolveDurationMicros(logInfo, i, flat);

            LogTimelineView.Entry entry = new LogTimelineView.Entry();
            entry.start = cursor;
            entry.depth = depth;
            entry.end = cursor + duration;
            cursor = entry.end;

            if (log instanceof ActionLog actionLog) {
                entry.name = actionLog.getLog();
                entry.color = classifyColor(actionLog);
            } else {
                entry.name = log.getLog();
                entry.fail = entry.name.contains("失败") || entry.name.contains("异常")
                        || entry.name.contains("Exception") || entry.name.contains("错误");
                entry.color = entry.fail
                        ? ContextCompat.getColor(getContext(), R.color.timeline_fail)
                        : ContextCompat.getColor(getContext(), R.color.timeline_flow);
            }
            entries.add(entry);
            parents.push(entry);
        }
        // 回填剩余顶层父动作的结束时刻
        while (!parents.isEmpty()) {
            LogTimelineView.Entry p = parents.pop();
            if (cursor > p.end) p.end = cursor;
        }
        return entries;
    }

    /** 按执行顺序（DFS）展开日志树，跳过无数据和时间戳类型 */
    private void flattenLogs(List<TreeNode> nodes, int depth, List<Object[]> out) {
        for (TreeNode treeNode : nodes) {
            LogInfo logInfo = (LogInfo) treeNode.getData();
            if (logInfo != null && !(logInfo.getLogObject() instanceof DateTimeLog)) {
                out.add(new Object[]{logInfo, depth});
            }
            flattenLogs(treeNode.getChildren(), depth + 1, out);
        }
    }

    /** 耗时解析（微秒）：高精度纳秒时钟优先 → 旧日志用下一条日志墙钟差值（毫秒精度） */
    private long resolveDurationMicros(LogInfo logInfo, int index, List<Object[]> flat) {
        long startNanos = logInfo.getStartNanos(), endNanos = logInfo.getEndNanos();
        if (startNanos > 0 && endNanos > startNanos) return (endNanos - startNanos) / 1000;
        for (int j = index + 1; j < flat.size(); j++) {
            LogInfo next = (LogInfo) flat.get(j)[0];
            if (next.getTime() > logInfo.getTime()) return (next.getTime() - logInfo.getTime()) * 1000;
        }
        return 0;
    }

    /** 两个动作之间的真实间隔（微秒）：纳秒时钟优先，墙钟差值兜底 */
    private long gapMicros(LogInfo from, LogInfo to) {
        if (from.getStartNanos() > 0 && to.getStartNanos() > from.getStartNanos()) {
            return (to.getStartNanos() - from.getStartNanos()) / 1000;
        }
        if (to.getTime() > from.getTime()) return (to.getTime() - from.getTime()) * 1000;
        return 0;
    }

    /** 按动作类型分类着色：识图（青）/触摸（橙）/应用（蓝）/流程等待（灰）/其他（主题色） */
    private int classifyColor(ActionLog actionLog) {
        Action action = null;
        Task topTask = TaskSaver.getInstance().getTask(actionLog.getTopTaskId());
        if (topTask != null) {
            Task currTask = topTask.downFindTask(actionLog.getTaskId());
            if (currTask != null) action = currTask.getAction(actionLog.getActionId());
        }
        String cls = action == null ? "" : action.getClass().getSimpleName();

        Context context = getContext();
        if (cls.contains("FindImage") || cls.contains("IsImage") || cls.contains("FindColor")
                || cls.contains("IsColor") || cls.contains("Yolo") || cls.contains("Detect")) {
            return ContextCompat.getColor(context, R.color.timeline_detect);
        }
        if (cls.contains("Click") || cls.contains("Touch") || cls.contains("Swipe")
                || cls.contains("Gesture") || cls.contains("Press") || cls.contains("Key")) {
            return ContextCompat.getColor(context, R.color.timeline_touch);
        }
        if (cls.contains("App") || cls.contains("Activity") || cls.contains("Launch") || cls.contains("Package")) {
            return ContextCompat.getColor(context, R.color.timeline_app);
        }
        if (cls.contains("Wait") || cls.contains("Delay") || cls.contains("Loop") || cls.contains("If")
                || cls.contains("Else") || cls.contains("Condition") || cls.contains("Branch")
                || cls.contains("Stop") || cls.contains("Return")) {
            return ContextCompat.getColor(context, R.color.timeline_flow);
        }
        return DisplayUtil.getAttrColor(context, androidx.appcompat.R.attr.colorPrimary);
    }

    private void showTimelineDetail(LogTimelineView.Entry entry) {
        long duration = entry.end - entry.start;
        binding.timelineDetailText.setText(
                relMicros(entry.start) + " 开始 · 耗时 " + relMicros(duration)
                        + (entry.fail ? " · 失败" : ""));
        binding.timelineDetail.setVisibility(VISIBLE);
    }

    /** 相对时间格式化（微秒入参）：1ms 内显示 µs，100ms 内显示 ms，60s 内显示秒，以上分秒 */
    private String relMicros(long us) {
        if (us < 1000) return us + "µs";
        if (us < 100000) return String.format("%.2fms", us / 1000f);
        if (us < 60000000) return String.format("%.2fs", us / 1000000f);
        return (us / 60000000) + " 分 " + (us % 60000000 / 1000000) + " 秒";
    }

    /**
     * 构建整个任务运行过程的完整日志文本（_66b），供复制全部/导出使用
     */
    private String buildLogText() {
        Context context = getContext();
        StringBuilder builder = new StringBuilder();
        for (LogInfo log : adapter.getLogs()) {
            builder.append("[").append(AppUtil.formatDateTime(context, log.getTime(), false, false)).append("] ");
            if (log.getLogObject() instanceof ActionLog actionLog) {
                builder.append("[").append(actionLog.isExecute() ? "->" : "<-").append("] ");
            }
            builder.append(log.getLog());
            if (log.getLogObject() instanceof ActionLog actionLog) {
                builder.append(" ").append(actionLog.getValues().values());
            }
            builder.append("\n");
        }
        return builder.toString();
    }

    private void searchLog(boolean isNext) {
        String s = "";
        Editable text = binding.searchEdit.getText();
        if (text != null) s = text.toString();
        int index = adapter.searchLog(s, isNext);
        if (index > 0) binding.recyclerView.scrollToPosition(index);
        else binding.recyclerView.scrollToPosition(adapter.getItemCount() - 1);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (originWidth == 0 || originHeight == 0) {
            originWidth = binding.getRoot().getWidth();
            originHeight = binding.getRoot().getHeight();
            originWidth = Math.max(1, originWidth);
            originHeight = Math.max(1, originHeight);

            width = binding.expandButton.getWidth();
            height = binding.expandButton.getHeight();
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        float x = event.getRawX();
        float y = event.getRawY();
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            canDrag = false;
            int[] location = new int[2];
            binding.recyclerView.getLocationOnScreen(location);
            if (new RectF(location[0], location[1], location[0] + binding.recyclerView.getWidth(), location[1] + binding.recyclerView.getHeight()).contains(x, y)) {
                FloatWindow.setDragAble(tag, false);
                return super.onInterceptTouchEvent(event);
            }

            location = new int[2];
            binding.dragImage.getLocationOnScreen(location);
            if (new RectF(location[0], location[1], location[0] + binding.dragImage.getWidth(), location[1] + binding.dragImage.getHeight()).contains(x, y)) {
                FloatWindow.setDragAble(tag, false);
                lastX = 0;
                lastY = 0;
                canDrag = true;
                return super.onInterceptTouchEvent(event);
            }
            FloatWindow.setDragAble(tag, true);
        } else if (event.getAction() == MotionEvent.ACTION_MOVE) {
            if (!canDrag) return false;
            if ((lastX == 0 && lastY == 0) || (lastX == x && lastY == y)) {
                lastX = x;
                lastY = y;
                return false;
            }
            dragging = true;
            return true;
        }
        return super.onInterceptTouchEvent(event);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getRawX();
        float y = event.getRawY();
        switch (event.getAction()) {
            case MotionEvent.ACTION_MOVE -> {
                float dx = x - lastX;
                float dy = y - lastY;
                ViewGroup.LayoutParams params = binding.getRoot().getLayoutParams();
                if (params.width <= 0) params.width = originWidth;
                if (params.height <= 0) params.height = originHeight;
                params.width += (int) dx;
                params.height += (int) dy;
                params.width = Math.clamp(params.width, minWidth, maxWidth);
                params.height = Math.clamp(params.height, minHeight, maxHeight);
                binding.getRoot().setLayoutParams(params);
                FloatWindow.updateLayoutParam(tag);
                lastX = x;
                lastY = y;
                return true;
            }

            case MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false;
                    FloatWindow.setDragAble(tag, true);
                }
                return true;
            }
        }
        return false;
    }

    @Override
    public void show() {
        Size size = DisplayUtil.getScreenSize(getContext());
        FloatWindow.with(MainApplication.getInstance().getService())
                .setLayout(this)
                .setTag(tag)
                .setSpecial(true)
                .setLocation(EAnchor.BOTTOM_CENTER, 0, -size.getHeight() / 4)
                .setExistEditText(true)
                .show();
        LogSaver.getInstance().addListener(this);
    }

    @Override
    public void dismiss() {
        LogSaver.getInstance().removeListener(this);
        FloatWindow.dismiss(tag);
    }

    @Override
    public void onNewLog(LogSave logSave, LogInfo log) {
        if (task == null) return;
        post(() -> {
            if (logSave.getKey().equals(task.getId())) {
                adapter.addLog(logSave, log);
                if (timelineMode) binding.timelineView.setEntries(buildTimelineEntries());
                binding.recyclerView.scrollToPosition(adapter.getItemCount() - 1);
            }
        });
    }
}
