package top.bogey.touch_tool.ui.tool;

import android.content.Context;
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
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinColor;
import top.bogey.touch_tool.databinding.ViewToolBinding;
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

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        ViewToolBinding binding = ViewToolBinding.inflate(inflater, container, false);

        List<ToolItem> items = new ArrayList<>();
        items.add(new ToolItem(TOOL_CAPTURE_SERVICE, R.drawable.icon_videocam, R.string.capture_service));
        items.add(new ToolItem(TOOL_MAIN_SHOT_MODE, R.drawable.icon_document_scanner, R.string.main_shot_mode_tool));
        items.add(new ToolItem(TOOL_MODEL_MANAGER, R.drawable.icon_detection_and_zone, R.string.model_manager));
        items.add(new ToolItem(TOOL_PACKAGE_ACTIVITY, R.drawable.icon_apps, R.string.package_activity));
        items.add(new ToolItem(TOOL_NODE_PICKER, R.drawable.icon_widgets, R.string.node_picker));
        items.add(new ToolItem(TOOL_COLOR_PICKER, R.drawable.icon_palette, R.string.color_picker));
        items.add(new ToolItem(TOOL_RUNNING_LOG, R.drawable.icon_draw, R.string.running_log));
        items.add(new ToolItem(TOOL_VIRTUAL_DISPLAY, R.drawable.icon_virtual_display, R.string.virtual_display_tool));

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
                NavController controller = Navigation.findNavController(MainApplication.getInstance().getActivity(), R.id.conView);
                controller.navigate(ToolViewDirections.actionToolToModelManagerView());
            }
            case TOOL_PACKAGE_ACTIVITY -> new AppInfoFloatView(context).show();
            case TOOL_NODE_PICKER -> new NodePickerPreview(context, null, null).show();
            case TOOL_COLOR_PICKER -> new ColorPickerPreview(context, null, new PinColor.ColorInfo(0, 0, 0)).show();
            case TOOL_RUNNING_LOG -> new LogFloatView(context).show();
            case TOOL_VIRTUAL_DISPLAY -> context.startActivity(new android.content.Intent(context, top.bogey.touch_tool.ui.display.VirtualDisplayActivity.class));
        }
    }

    /** 主屏截图模式七选一：智能 + 每条通道均可单独选（失败不回退，便于对比测试）。 */
    private static void showMainShotModeDialog(android.content.Context context) {
        int current = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.get();
        String[] modes = {"智能（主屏镜像→H.264帧流→无障碍→shell→录屏，毫秒级，推荐）",
                "仅录屏（MediaProjection，需授权，失败回退无障碍）",
                "仅无障碍截屏（约 1 秒频控，原始实现）",
                "仅主屏镜像（Shizuku，毫秒级）",
                "仅 H.264 帧流（screenrecord 软/硬解）",
                "仅 shell 截屏（screencap，无频控）",
                "仅隐藏 API 直取（SurfaceControl.screenshot，~70ms）",
                "仅无障碍1（预截巡逻，命中缓存 ~0ms，后台 1 秒一拍）"};
        String[] labels = {"智能", "录屏", "无障碍截屏", "主屏镜像", "H.264帧流", "shell 截屏", "隐藏API直取", "无障碍1"};
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("主屏截图模式（当前：" + labels[Math.max(0, Math.min(labels.length - 1, current))] + "）")
                .setSingleChoiceItems(modes, current, (d, which) -> {
                    top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_MAIN_SHOT_MODE.set(which);
                    android.widget.Toast.makeText(context, "已切换：" + labels[which], android.widget.Toast.LENGTH_SHORT).show();
                    // 切到无障碍1模式时立即启动巡逻预热（第一帧落缓存后取图即 ~0ms）
                    if (which == 7) {
                        MainAccessibilityService service = MainApplication.getInstance().getService();
                        if (service != null && service.isEnabled()) service.startShotPatrol();
                    }
                    // 切到录屏模式时主动弹 MediaProjection 授权
                    if (which == 1) {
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
