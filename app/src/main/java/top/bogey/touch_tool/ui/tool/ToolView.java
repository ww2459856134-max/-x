package top.bogey.touch_tool.ui.tool;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.Navigation;

import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.ui.MainActivity;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinColor;
import top.bogey.touch_tool.databinding.ViewToolBinding;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.ui.blueprint.picker.ColorPickerPreview;
import top.bogey.touch_tool.ui.blueprint.picker.NodePickerPreview;
import top.bogey.touch_tool.ui.tool.app_info.AppInfoFloatView;
import top.bogey.touch_tool.ui.tool.log.LogFloatView;

public class ToolView extends Fragment {
    public static final String TOOL_CAPTURE_SERVICE = "capture_service";
    public static final String TOOL_MAIN_SHOT_MODE = "main_shot_mode";
    public static final String TOOL_PACKAGE_ACTIVITY = "package_activity";
    public static final String TOOL_NODE_PICKER = "node_picker";
    public static final String TOOL_COLOR_PICKER = "color_picker";
    public static final String TOOL_RUNNING_LOG = "running_log";
    public static final String TOOL_MODEL_MANAGER = "model_manager";
    public static final String TOOL_VIRTUAL_DISPLAY = "virtual_display";
    public static final String TOOL_IMAGE_RECOGNITION = "image_recognition";
    public static final String TOOL_MEMORY_DIAG = "memory_diag";
    public static final String TOOL_DIAG_CENTER = "diag_center";
    public static final String TOOL_REMOTE_CONTROL = "remote_control";
    public static final String TOOL_REMOTE_CONTROLLER = "remote_controller";

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        ViewToolBinding binding = ViewToolBinding.inflate(inflater, container, false);

        List<ToolItem> items = new ArrayList<>();
        items.add(new ToolItem(TOOL_CAPTURE_SERVICE, R.drawable.icon_videocam, R.string.capture_service));
        items.add(new ToolItem(TOOL_MAIN_SHOT_MODE, R.drawable.icon_document_scanner, R.string.main_shot_mode_tool));
        items.add(new ToolItem(TOOL_DIAG_CENTER, R.drawable.icon_data_array, R.string.diag_center));
        items.add(new ToolItem(TOOL_NODE_PICKER, R.drawable.icon_widgets, R.string.node_picker));
        items.add(new ToolItem(TOOL_COLOR_PICKER, R.drawable.icon_palette, R.string.color_picker));
        items.add(new ToolItem(TOOL_VIRTUAL_DISPLAY, R.drawable.icon_virtual_display, R.string.virtual_display_tool));
        items.add(new ToolItem(TOOL_REMOTE_CONTROL, R.drawable.icon_virtual_display, R.string.remote_control_tool));
        items.add(new ToolItem(TOOL_REMOTE_CONTROLLER, R.drawable.icon_apps, R.string.remote_controller_tool));

        ToolViewAdapter adapter = new ToolViewAdapter(items);
        binding.toolList.setAdapter(adapter);

        return binding.getRoot();
    }

    public static void openTool(Context context, String toolName) {
        if (toolName == null || toolName.isEmpty()) return;

        switch (toolName) {
            case TOOL_CAPTURE_SERVICE -> {
                MainAccessibilityService service = MainApplication.getInstance().getService();
                if (service != null && service.isEnabled()) {
                    if (service.isCaptureEnabled()) {
                        service.stopCapture();
                    } else {
                        service.startCapture(null);
                    }
                }
            }
            case TOOL_MAIN_SHOT_MODE -> showMainShotModeDialog(context);
            case TOOL_MODEL_MANAGER -> {
                // 深链入口（tt://open_tool）在 MainActivity 未运行时 activity 为 null，直接导航必崩
                MainActivity activity = MainApplication.getInstance().getActivity();
                if (activity != null) {
                    NavController controller = Navigation.findNavController(activity, R.id.conView);
                    controller.navigate(ToolViewDirections.actionToolToModelManagerView());
                }
            }
            case TOOL_PACKAGE_ACTIVITY -> new AppInfoFloatView(context).show();
            case TOOL_NODE_PICKER -> new NodePickerPreview(context, null, null).show();
            case TOOL_COLOR_PICKER -> new ColorPickerPreview(context, null, new PinColor.ColorInfo(0, 0, 0)).show();
            case TOOL_RUNNING_LOG -> new LogFloatView(context).show();
            case TOOL_VIRTUAL_DISPLAY -> context.startActivity(new android.content.Intent(context, top.bogey.touch_tool.ui.display.VirtualDisplayActivity.class));
            case TOOL_DIAG_CENTER -> showDiagCenterDialog(context);
            case TOOL_IMAGE_RECOGNITION -> showImageConfigDialog(context);
            case TOOL_MEMORY_DIAG -> showMemoryDiagDialog(context);
            case TOOL_REMOTE_CONTROLLER -> {
                if (android.os.Build.VERSION.SDK_INT < 26) {
                    android.widget.Toast.makeText(context, "控制端需要 Android 8.0 及以上", android.widget.Toast.LENGTH_SHORT).show();
                    break;
                }
                try {
                    Intent intent = new Intent();
                    intent.setClassName(context.getPackageName(), "com.ybblab.ddremote.controller.MainActivity");
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                } catch (Throwable t) {
                    MainApplication.dumpCrashToFile(t);
                    new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                            .setTitle("远程控制端启动失败")
                            .setMessage(android.util.Log.getStackTraceString(t))
                            .setPositiveButton("确定", null)
                            .show();
                }
            }
            case TOOL_REMOTE_CONTROL -> {
                if (android.os.Build.VERSION.SDK_INT < 33) {
                    android.widget.Toast.makeText(context, "远程控制需要 Android 13 及以上", android.widget.Toast.LENGTH_SHORT).show();
                    break;
                }
                try {
                    MainApplication.getInstance().initRemote();
                    Intent intent = new Intent();
                    intent.setClassName(context.getPackageName(), "com.ybblab.ddremote.MainActivity");
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                } catch (Throwable t) {
                    MainApplication.dumpCrashToFile(t);
                    new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                            .setTitle("远程控制初始化失败")
                            .setMessage(android.util.Log.getStackTraceString(t))
                            .setPositiveButton("确定", null)
                            .show();
                }
            }
        }
    }

    /** 图片识别配置：识别性能相关开关集中在此（从设置页迁移），Switch 行即时生效，档位行点开单选 */
    /** 诊断中心：把散在工具面板各处的诊断/识别类入口聚合到一个面板，面板本身只留一个按键（_6a）。
     *  原按键的 openTool 分支与深链 tt://open_tool?<id> 全部保留兼容 */
    private static void showDiagCenterDialog(android.content.Context context) {
        // {toolId, 标题, 说明, 图标}
        Object[][] entries = {
                {TOOL_MEMORY_DIAG, "内存诊断", "进程内存/线程/CPU/GC/取图识图耗时/磁盘，定位「跑多了变卡」", R.drawable.icon_data_array},
                {TOOL_RUNNING_LOG, "任务日志", "运行日志与活动类事件（桌面识别、窗口变化兜底等诊断）", R.drawable.icon_draw},
                {TOOL_PACKAGE_ACTIVITY, "应用信息", "当前前台应用/活动悬浮窗，验证桌面与任务识别", R.drawable.icon_apps},
                {TOOL_IMAGE_RECOGNITION, "图片识别", "识别引擎/匹配阈值等识图配置", R.drawable.icon_graph_2},
                {TOOL_MODEL_MANAGER, "模型管理", "OCR/检测模型导入与标签管理", R.drawable.icon_detection_and_zone},
        };
        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        android.widget.LinearLayout root = new android.widget.LinearLayout(context);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (12 * context.getResources().getDisplayMetrics().density);
        root.setPadding(pad * 3 / 2, pad, pad * 3 / 2, pad);
        scroll.addView(root);

        float density = context.getResources().getDisplayMetrics().density;
        final android.app.Dialog[] holder = new android.app.Dialog[1];
        for (Object[] entry : entries) {
            String toolId = (String) entry[0];
            String title = (String) entry[1];
            String desc = (String) entry[2];
            int icon = (int) entry[3];

            android.widget.LinearLayout row = new android.widget.LinearLayout(context);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, (int) (10 * density), 0, (int) (10 * density));
            android.util.TypedValue out = new android.util.TypedValue();
            context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
            row.setBackgroundResource(out.resourceId);
            row.setClickable(true);
            row.setFocusable(true);

            android.widget.ImageView iv = new android.widget.ImageView(context);
            iv.setImageResource(icon);
            iv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                    (int) (26 * density), (int) (26 * density)));
            row.addView(iv);

            android.widget.LinearLayout textCol = new android.widget.LinearLayout(context);
            textCol.setOrientation(android.widget.LinearLayout.VERTICAL);
            android.widget.TextView titleView = new android.widget.TextView(context);
            titleView.setText(title);
            titleView.setTextSize(15);
            titleView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            android.widget.TextView descView = new android.widget.TextView(context);
            descView.setText(desc);
            descView.setTextSize(11.5f);
            descView.setAlpha(0.6f);
            textCol.addView(titleView);
            textCol.addView(descView);
            android.widget.LinearLayout.LayoutParams textParams = new android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textParams.leftMargin = (int) (14 * density);
            textCol.setLayoutParams(textParams);
            row.addView(textCol);

            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                openTool(context, toolId);
            });
            root.addView(row);
        }

        android.app.Dialog diagDialog = new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("诊断中心")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .show();
        holder[0] = diagDialog;
    }

    private static void showImageConfigDialog(android.content.Context context) {
        var ss = top.bogey.touch_tool.bean.save.setting.SettingSaver.class;
        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        android.widget.LinearLayout root = new android.widget.LinearLayout(context);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (18 * context.getResources().getDisplayMetrics().density);
        int padH = (int) (24 * context.getResources().getDisplayMetrics().density);
        root.setPadding(padH, pad, padH, 0);
        scroll.addView(root);

        // ---- Switch 行 ----
        root.addView(switchRow(context, "识别学习器", "识图卡自动积累命中位置热度、失败干扰样本与分数分布，越用越快越准",
                SettingSaver.IMAGE_LEARNER_ENABLE));
        root.addView(switchRow(context, "热度快扫", "先扫历史命中集中的小区域（毫秒级），命中即省掉全图扫描",
                SettingSaver.IMAGE_LEARNER_HOTROI));
        root.addView(switchRow(context, "跟踪快扫", "记住识图卡上次命中的位置，下一轮先只在该位置附近的小区域快扫（毫秒级），未命中再升级全图；元素位置相对固定时单卡可从几十毫秒降到几毫秒",
                SettingSaver.IMAGE_TRACK_LAST_HIT));
        root.addView(switchRow(context, "重试缓存", "等待重试时画面与上轮一致则直接沿用上轮结论，单轮识别接近零耗时",
                SettingSaver.IMAGE_RETRY_CACHE));
        root.addView(switchRow(context, "模板缓存", "模板的灰度图、自动蒙版、特征点描述子提前生成好，匹配时直接复用",
                SettingSaver.IMAGE_TPL_CACHE));
        root.addView(switchRow(context, "特征点兜底", "智能链最后一级，对旋转/缩放/形变鲁棒但最贵",
                SettingSaver.IMAGE_ORB_FALLBACK));
        root.addView(switchRow(context, "多尺度扫描", "模板按多个缩放档逐档扫描，仅模板与屏幕 DPI 不一致排查时临时打开",
                SettingSaver.IMAGE_MULTI_SCALE));

        // ---- 档位行（点开单选）----
        root.addView(selectRow(context, "金字塔粗筛档位",
                new String[]{"自动（推荐）", "关闭（全图直扫）", "K=4（小模板兜底）", "K=8（最快）"},
                SettingSaver.IMAGE_PYRAMID_K, v -> { }));
        root.addView(selectRow(context, "并发保险丝",
                new String[]{"限 2 路（推荐）", "关闭（不限流）", "限 3 路", "限 4 路"},
                SettingSaver.IMAGE_FUSE_GATE, v -> { }));
        root.addView(selectRow(context, "GPU 加速",
                new String[]{"自动（推荐）", "强制开", "强制关"},
                SettingSaver.IMAGE_GPU_MODE, v -> top.bogey.touch_tool.utils.DisplayUtil.setGpuMode(v)));

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("图片识别")
                .setView(scroll)
                .setPositiveButton("完成", null)
                .show();
    }

    /** 内存诊断：实时展示进程内存与各识别缓存占用，定位「跑多了变卡」是 CPU 满载还是内存高 */
    private static void showMemoryDiagDialog(android.content.Context context) {
        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        android.widget.LinearLayout root = new android.widget.LinearLayout(context);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (18 * context.getResources().getDisplayMetrics().density);
        root.setPadding(pad * 2, pad, pad * 2, pad);
        scroll.addView(root);

        android.widget.TextView body = new android.widget.TextView(context);
        body.setTextSize(13);
        body.setTypeface(android.graphics.Typeface.MONOSPACE);
        body.setLineSpacing(2f, 1f);
        root.addView(body);

        android.widget.TextView tip = new android.widget.TextView(context);
        tip.setTextSize(12);
        tip.setAlpha(0.65f);
        tip.setText((top.bogey.touch_tool.bean.save.setting.SettingSaver.DIAG_ENABLED.get() ? ""
                : "⚠️ 诊断采集已关闭：以下为打开瞬间的快照（不自动刷新，数值静止）；打开底部开关后恢复每秒刷新。\n\n")
                + "\n判读：任务跑着时线程多、CPU 高属正常满载；任务停了驻留还持续上涨（对比 1 分钟前），才是缓存/泄漏问题。CPU% 为两次刷新差分（含全部线程，可超 100%）；取图/识图耗时为各通道最近 50 个样本的 P50/P95/最大值。帧内存与 Native 明细为字节级估算（宽×高×像素字节数），不含系统侧 GraphicBuffer。条目数上限：模板 64、帧缩图 8 槽。");
        tip.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(tip);

        // 诊断采集总开关（_61）：控制后台采样与看门狗，诊断卡本身仍可手动打开
        root.addView(switchRow(context, "诊断采集", "关闭后停止取图/识图耗时采样与卡顿看门狗（零后台开销）；诊断卡仍可手动打开，已有样本保留可回看",
                SettingSaver.DIAG_ENABLED));

        java.text.DecimalFormat df = new java.text.DecimalFormat("0.0");
        // 磁盘占用：目录遍历较重，打开对话框时算一次，不做每秒轮询
        final String diskStat = top.bogey.touch_tool.utils.DevDiag.diskUsage(context);
        // 设备静态信息：型号/系统/屏幕，一次即可
        final String deviceInfo;
        {
            android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
            // 不强转 Activity：用系统服务拿 WindowManager，任意上下文都安全；getDefaultDisplay 可能返回 null
            Object wm = context.getSystemService(android.content.Context.WINDOW_SERVICE);
            android.view.Display display = wm instanceof android.view.WindowManager
                    ? ((android.view.WindowManager) wm).getDefaultDisplay() : null;
            deviceInfo = android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                    + "，Android " + android.os.Build.VERSION.RELEASE + "（SDK " + android.os.Build.VERSION.SDK_INT + "）"
                    + "，屏幕 " + dm.widthPixels + "x" + dm.heightPixels
                    + " @" + (display != null ? String.valueOf(display.getRefreshRate()) : "?") + "Hz";
        }
        Runnable[] sampler = new Runnable[1];
        // 分配速率状态：优先 art 累计分配字节数（不受 GC 干扰），退化用堆占用差分，EMA 平滑
        final long[] allocPrev = {0};
        final double[] allocAvg = {-1};
        Runnable sample = new Runnable() {
            @Override
            public void run() {
                Runtime rt = Runtime.getRuntime();
                long javaUsed = rt.totalMemory() - rt.freeMemory();
                long nativeUsed = android.os.Debug.getNativeHeapAllocatedSize();
                long pss = android.os.Debug.getPss();
                int[] scaled = top.bogey.touch_tool.utils.DisplayUtil.scaledCacheStats();
                long[] tpl = top.bogey.touch_tool.utils.DisplayUtil.tplNativeStats();
                long[] fsmall = top.bogey.touch_tool.utils.DisplayUtil.frameSmallStats();
                long mirrorBytes = top.bogey.touch_tool.service.display.MainScreenMirror.frameBytes();
                long streamBytes = top.bogey.touch_tool.service.display.ShellFrameStream.frameBytes();
                top.bogey.touch_tool.service.MainAccessibilityService svc = top.bogey.touch_tool.MainApplication.getInstance().getService();
                long[] shotCache = svc != null ? svc.screenshotCacheStats() : new long[]{0, 0, 0};
                int vdSessions = top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager.sessionCount();
                int[] logStat = top.bogey.touch_tool.utils.AppLog.logStats();
                // 分配速率（_60）：art 累计分配字节差分不受 GC 干扰；退化时用堆占用正差分 + EMA 平滑
                try {
                    String ba = android.os.Build.VERSION.SDK_INT >= 23 ? android.os.Debug.getRuntimeStat("art.gc.bytes-allocated") : null;
                    long allocNow = ba != null ? Long.parseLong(ba) : javaUsed;
                    double dAlloc = allocPrev[0] == 0 ? 0 : Math.max(0, (double) (allocNow - allocPrev[0]));
                    allocPrev[0] = allocNow;
                    allocAvg[0] = allocAvg[0] < 0 ? dAlloc : allocAvg[0] * 0.8 + dAlloc * 0.2;
                } catch (Throwable ignored) {
                    allocAvg[0] = -1;
                }

                StringBuilder sb = new StringBuilder();
                sb.append("── 进程内存 ──\n");
                int cpu = top.bogey.touch_tool.utils.ShotPerf.cpuPercent();                sb.append("总 PSS：").append(df.format(pss / 1024.0)).append(" MB\n");
                sb.append("Java 堆：").append(df.format(javaUsed / 1048576.0)).append(" / ").append(df.format(rt.maxMemory() / 1048576.0)).append(" MB\n");
                sb.append("Java 分配：").append(allocAvg[0] <= 0 ? "—（采样中…）" : df.format(allocAvg[0] / 1048576.0) + " MB/s（滑动平均，高值→GC 频繁→卡顿）\n");
                sb.append("Native 堆：").append(df.format(nativeUsed / 1048576.0)).append(" MB（明细差值≈系统侧 GraphicBuffer/解码器）\n");
                sb.append("CPU：").append(cpu < 0 ? "采样中…" : cpu + "%").append("（自上次刷新，本进程全部线程）\n");
                // GC 统计（art 官方运行时指标，API 23+）：阻塞 GC 会停所有线程，是「内存还够却卡」的头号嫌疑
                if (android.os.Build.VERSION.SDK_INT >= 23) {
                    String gcCount = android.os.Debug.getRuntimeStat("art.gc.gc-count");
                    String gcTime = android.os.Debug.getRuntimeStat("art.gc.gc-time-ms");
                    String blockCount = android.os.Debug.getRuntimeStat("art.gc.blocking-gc-count");
                    String blockTime = android.os.Debug.getRuntimeStat("art.gc.blocking-gc-time-ms");
                    if (gcCount != null) {
                        sb.append("GC：总 ").append(gcCount).append(" 次 / ").append(gcTime == null ? "?" : gcTime).append("ms");
                        sb.append("，其中阻塞 ").append(blockCount == null ? "?" : blockCount).append(" 次 / ").append(blockTime == null ? "?" : blockTime).append("ms\n");
                    }
                }
                sb.append("线程数：").append(Thread.getAllStackTraces().size()).append("\n");
                sb.append("\n── 帧内存（估算） ──\n");
                sb.append("主屏镜像帧：").append(df.format(mirrorBytes / 1048576.0)).append(" MB（最新只读快照 + 待取 Image，事件驱动信箱）\n");
                sb.append("H.264 帧流帧：").append(df.format(streamBytes / 1048576.0)).append(" MB（解码缓存+备用帧）\n");
                sb.append("\n── 截图缓存（估算） ──\n");
                sb.append("无障碍现役 2 代：").append(df.format(shotCache[0] / 1048576.0)).append(" MB\n");
                sb.append("巡逻历史 4 代：").append(df.format(shotCache[1] / 1048576.0)).append(" MB\n");
                sb.append("eco 硬件缓存：").append(df.format(shotCache[2] / 1048576.0)).append(" MB\n");
                sb.append("\n── 识别缓存（Native 估算） ──\n");
                sb.append("模板预生成缓存：").append(top.bogey.touch_tool.utils.DisplayUtil.tplCacheSize()).append(" / 64 个模板，Native ").append(df.format(tpl[0] / 1048576.0)).append(" MB\n");
                sb.append("模板缩图（smallByK）：").append((int) tpl[1]).append(" 张，Native ").append(df.format(tpl[2] / 1048576.0)).append(" MB\n");
                sb.append("帧缩图环形缓存：").append((int) fsmall[0]).append(" / 8 槽，Native ").append(df.format(fsmall[1] / 1048576.0)).append(" MB\n");
                sb.append("多尺度缩放缓存：").append(scaled[0]).append(" 个模板 / ").append(scaled[1]).append(" 张缩图\n");
                sb.append("墓碑待释放句柄：").append((int) tpl[3]).append(" 个（逐出后 30s 延迟释放）\n");
                sb.append("\n── 取图/识图耗时（最近 50 次） ──\n");
                sb.append(top.bogey.touch_tool.utils.ShotPerf.snapshot()).append("\n");
                sb.append("\n── 运行环境 ──\n");
                sb.append("虚拟副屏会话：").append(vdSessions).append(" 个\n");
                sb.append("日志缓冲：").append(logStat[0]).append(" / 200 条，").append(df.format(logStat[1] / 1024.0)).append(" KB\n");
                String mirror = top.bogey.touch_tool.service.display.MainScreenMirror.diagState();
                sb.append("主屏镜像信箱：").append(mirror).append("\n");
                sb.append("\n── 任务引擎 ──\n");
                sb.append("运行中任务：").append(svc != null ? svc.getRunningTask().size() : 0).append(" 个\n");
                sb.append("线程池（活跃/待办/峰值）：").append(top.bogey.touch_tool.utils.ThreadUtil.poolStats()).append("\n");
                sb.append("\n── 线程明细（按名聚合，Top 6） ──\n");
                sb.append(top.bogey.touch_tool.utils.DevDiag.threadGroups(6)).append("\n");
                sb.append("\n── 磁盘占用 ──\n");
                sb.append(diskStat).append("\n");

                // 整机内存压力 + 电池（轻量，随秒刷）
                android.app.ActivityManager am = (android.app.ActivityManager) context.getSystemService(android.content.Context.ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mem = new android.app.ActivityManager.MemoryInfo();
                if (am != null) am.getMemoryInfo(mem);
                android.content.Intent batt = context.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                int level = batt != null ? batt.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) : -1;
                int scale = batt != null ? batt.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) : -1;
                int status = batt != null ? batt.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) : -1;
                float temp = batt != null ? batt.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0f : 0;
                sb.append("\n── 设备与系统 ──\n");
                sb.append(deviceInfo).append("\n");
                if (am != null) {
                    sb.append("整机内存：可用 ").append(df.format(mem.availMem / 1073741824.0)).append(" / ").append(df.format(mem.totalMem / 1073741824.0)).append(" GB");
                    if (mem.lowMemory) sb.append("（⚠️ 系统低内存，后台可能被杀）");
                    sb.append("\n");
                }
                if (level >= 0 && scale > 0) {
                    sb.append("电池：").append(level * 100 / scale).append("%，").append(temp).append("℃")
                            .append(status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL ? "，充电中" : "").append("\n");
                }
                sb.append("\n── 服务状态 ──\n");
                sb.append("无障碍服务：").append(svc != null && svc.isConnected() ? "✅ 已连接" : "❌ 未连接").append("\n");
                boolean shizuku = false;
                try {
                    shizuku = rikka.shizuku.Shizuku.pingBinder();
                } catch (Throwable ignored) {
                }
                sb.append("Shizuku：").append(shizuku ? "✅ 活跃" : "❌ 未运行").append("，通道：").append(top.bogey.touch_tool.service.super_user.SuperUser.getInstance().getClass().getSimpleName()).append("\n");
                sb.append(top.bogey.touch_tool.service.display.ShellFrameStream.diagSnapshot()).append("\n");

                sb.append("\n── 最近事件（最新 5 条） ──\n");
                java.util.List<top.bogey.touch_tool.utils.AppLog.Entry> recent = top.bogey.touch_tool.utils.AppLog.getLogs();
                for (int i = 0; i < recent.size() && i < 5; i++) {
                    top.bogey.touch_tool.utils.AppLog.Entry e = recent.get(i);
                    String msg = e.message();
                    if (msg != null && msg.length() > 120) msg = msg.substring(0, 120) + "…";
                    if (msg != null) msg = msg.replace("\n", " ↵ ");
                    sb.append(e.time()).append(" [").append(e.category()).append("/").append(e.tag()).append("] ").append(msg).append("\n");
                }
                if (recent.isEmpty()) sb.append("（暂无）\n");
                body.setText(sb.toString());
            }
        };
        sampler[0] = sample;

        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                sample.run();
                handler.postDelayed(this, 1000);
            }
        };

        com.google.android.material.dialog.MaterialAlertDialogBuilder builder =
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                        .setTitle("内存诊断")
                        .setView(scroll)
                        .setPositiveButton("完成", null)
                        .setNeutralButton("复制", (d, w) -> {
                            String text = body.getText().toString();
                            android.content.ClipboardManager cm = (android.content.ClipboardManager) context.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("内存诊断", text));
                            android.widget.Toast.makeText(context, "诊断已复制", android.widget.Toast.LENGTH_SHORT).show();
                        });
        // 对话框关闭即停止刷新，避免泄漏 Handler
        android.app.Dialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            // 诊断采集关闭（_61）：只出一次快照不自动刷新，数值完全静止；开启后恢复每秒刷新
            if (top.bogey.touch_tool.bean.save.setting.SettingSaver.DIAG_ENABLED.get()) {
                handler.post(tick);
            } else {
                sample.run();
            }
        });
        dialog.setOnDismissListener(d -> handler.removeCallbacksAndMessages(null));
        dialog.show();
    }

    /** Switch 行：标题+说明+开关，点击切换即时写入设置 */    private static android.view.View switchRow(android.content.Context context, String title, String desc,
                                               top.bogey.touch_tool.bean.save.setting.SettingSave<Boolean> setting) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(context);
        row.setOrientation(android.widget.LinearLayout.VERTICAL);
        int padV = (int) (10 * context.getResources().getDisplayMetrics().density);
        row.setPadding(0, padV, 0, padV);

        android.widget.LinearLayout head = new android.widget.LinearLayout(context);
        head.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);

        android.widget.TextView tv = new android.widget.TextView(context);
        tv.setText(title);
        tv.setTextSize(16);
        tv.setTextColor(context.getColor(android.R.color.primary_text_light));
        tv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(tv);

        com.google.android.material.materialswitch.MaterialSwitch sw = new com.google.android.material.materialswitch.MaterialSwitch(context);
        sw.setChecked(setting.get());
        sw.setOnCheckedChangeListener((b, v) -> setting.set(v));
        head.addView(sw);

        row.addView(head);

        android.widget.TextView dv = new android.widget.TextView(context);
        dv.setText(desc);
        dv.setTextSize(12);
        dv.setAlpha(0.65f);
        dv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(dv);
        return row;
    }

    /** 档位行：标题+当前值，点开单选对话框 */
    private static android.view.View selectRow(android.content.Context context, String title, String[] labels,
                                               top.bogey.touch_tool.bean.save.setting.SettingSave<Integer> setting,
                                               java.util.function.IntConsumer after) {
        int padV = (int) (10 * context.getResources().getDisplayMetrics().density);
        android.widget.LinearLayout row = new android.widget.LinearLayout(context);
        row.setOrientation(android.widget.LinearLayout.VERTICAL);
        row.setPadding(0, padV, 0, padV);

        android.widget.TextView tv = new android.widget.TextView(context);
        tv.setTextSize(16);
        tv.setTextColor(context.getColor(android.R.color.primary_text_light));
        Runnable refresh = () -> tv.setText(title + "：" + labels[Math.max(0, Math.min(labels.length - 1, setting.get()))]);
        refresh.run();
        row.addView(tv);

        android.widget.TextView dv = new android.widget.TextView(context);
        dv.setText("点击选择档位");
        dv.setTextSize(12);
        dv.setAlpha(0.65f);
        row.addView(dv);

        row.setOnClickListener(v -> new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle(title)
                .setSingleChoiceItems(labels, setting.get(), (d, which) -> {
                    setting.set(which);
                    after.accept(which);
                    refresh.run();
                    d.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show());
        return row;
    }

    /** 主屏截图模式：智能 + 每条通道均可单独选（失败不回退，便于对比测试）。
     *  存储值与旧版兼容：7 保持原义；8=隐藏 captureDisplay 按需直采（失败回退 shell raw）；
     *  旧存量 5/6（已取消的 shell 模式/旧隐藏 API 直取）归位智能档。 */
    private static final int[] SHOT_MODE_VALUES = {0, 8, 3, 4, 7, 2, 1};

    private static void showMainShotModeDialog(android.content.Context context) {
        int current = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.get();
        if (current == 5 || current == 6) current = 0; // 已取消模式归位智能
        int currentPos = 0;
        for (int i = 0; i < SHOT_MODE_VALUES.length; i++) {
            if (SHOT_MODE_VALUES[i] == current) {
                currentPos = i;
                break;
            }
        }
        // 文案一行一条：场景名 · 核心特点；实现细节不进弹窗，避免折行挤成段落
        String[] modes = {"智能 · 自动选最快通道，失败自动回退（推荐）",
                "隐藏直采 · 现截现取无缓存，最抗滞后",
                "主屏镜像 · 常驻虚拟屏，连续盯屏最快",
                "H.264 帧流 · 常驻视频流，高频取图",
                "无障碍1 · 后台每秒预截，命中≈0ms",
                "无障碍截屏 · 系统原生兜底，1 秒一帧",
                "录屏 · 需授权一次，失败退无障碍"};
        String[] labels = {"智能", "隐藏直采", "主屏镜像", "H.264帧流", "无障碍1", "无障碍截屏", "录屏"};
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("主屏截图模式")
                .setSingleChoiceItems(modes, currentPos, (d, which) -> {
                    int value = SHOT_MODE_VALUES[which];
                    top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.set(value);
                    android.widget.Toast.makeText(context, "已切换：" + labels[which], android.widget.Toast.LENGTH_SHORT).show();
                    // 切到无障碍1模式时立即启动巡逻预热（第一帧落缓存后取图即 ~0ms）
                    if (value == 7) {
                        MainAccessibilityService service = MainApplication.getInstance().getService();
                        if (service != null && service.isEnabled()) service.startShotPatrol();
                    }
                    // 切到录屏模式（value=1）时主动弹 MediaProjection 授权
                    if (value == 1) {
                        MainAccessibilityService service = MainApplication.getInstance().getService();
                        if (service != null && service.isEnabled() && !service.isCaptureEnabled()) {
                            service.startCapture(result -> android.widget.Toast.makeText(context,
                                    result ? "录屏授权成功" : "未授权录屏，截图将走无障碍截屏",
                                    android.widget.Toast.LENGTH_SHORT).show());
                        }
                    }
                    d.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

}
