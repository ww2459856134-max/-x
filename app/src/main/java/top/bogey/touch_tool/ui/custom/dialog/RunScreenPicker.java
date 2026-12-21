package top.bogey.touch_tool.ui.custom.dialog;

import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.display.ShizukuVirtualDisplayManager;

/**
 * 任务级运行屏幕（虚拟屏）配置弹窗，任务列表卡片与蓝图编辑器菜单共用。
 * 说明 + 单选（主屏/跟随主屏/固定预设/自定义存档/自定义…）+ 结束销毁开关。
 * 自定义规格格式 "宽x高/dpi"，与虚拟屏管理页的 createDisplay 完全兼容，
 * 创建成功后自动记入自定义存档（rememberCustom，最多 8 条）。
 */
public class RunScreenPicker {

    public interface Callback {
        /** 保存后回调（列表项刷新 / 菜单标题刷新）。 */
        void onSaved(Task task);
    }

    public static void show(Context context, Task task, Callback callback) {
        List<String> presets = new ArrayList<>();
        List<String> names = new ArrayList<>();
        presets.add("0");
        names.add("主屏");
        presets.add("");
        names.add("虚拟屏·跟随主屏");
        presets.add(ShizukuVirtualDisplayManager.PRESET_PORTRAIT_1080);
        names.add("虚拟屏·1080x1920");
        presets.add(ShizukuVirtualDisplayManager.PRESET_PORTRAIT_720);
        names.add("虚拟屏·720x1280");
        presets.add(ShizukuVirtualDisplayManager.PRESET_LANDSCAPE_900);
        names.add("虚拟屏·1600x900");
        for (String spec : ShizukuVirtualDisplayManager.customSpecs()) {
            if (presets.contains(spec)) continue;
            presets.add(spec);
            names.add("虚拟屏·自定义 " + spec);
        }
        presets.add(null);
        names.add("自定义…");
        presets.add("PARAMS");
        names.add("参数（刷新率/帧率/初始应用）…");

        int checked = 0;
        if (task.getRunScreenMode() == 1) {
            String current = task.getRunScreenPreset();
            checked = 1;
            for (int i = 2; i < presets.size() - 1; i++) {
                // "自定义…"条目的值是 null，比较时跳过，防止 NPE
                String item = presets.get(i);
                if (item != null && item.equals(current)) {
                    checked = i;
                    break;
                }
            }
        }

        float density = context.getResources().getDisplayMetrics().density;
        int padH = (int) (24 * density);
        int padV = (int) (12 * density);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);

        TextView msg = new TextView(context);
        msg.setText("任务运行期间自动创建虚拟屏，识图/点击/控件操作全部在该屏执行，主屏可另作他用。");
        msg.setTextSize(14);
        msg.setPadding(padH, padV, padH, padV / 2);
        container.addView(msg);

        ListView list = new ListView(context);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        list.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_list_item_single_choice, names));
        list.setItemChecked(checked, true);

        // Material 对话框 setMessage + setSingleChoiceItems 同用时选项列表会被吞掉
        // （与 VirtualMirrorActivity 同坑）：改用自定义视图承载说明+选项
        final android.app.Dialog[] holder = new android.app.Dialog[1];

        list.setOnItemClickListener((parent, view, position, id) -> {
            String preset = presets.get(position);
            if (preset == null) {
                showCustomInput(context, task, callback);
                if (holder[0] != null) holder[0].dismiss();
                return;
            }
            if ("PARAMS".equals(preset)) {
                showParams(context, task);
                if (holder[0] != null) holder[0].dismiss();
                return;
            }
            if ("0".equals(preset)) {
                task.setRunScreenMode(0);
            } else {
                task.setRunScreenMode(1);
                task.setRunScreenPreset(preset);
            }
            task.saveAsync();
            Toast.makeText(context, title(task), Toast.LENGTH_SHORT).show();
            if (callback != null) callback.onSaved(task);
            if (holder[0] != null) holder[0].dismiss();
        });
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        listParams.setMargins(padH, 0, padH, padV);
        list.setLayoutParams(listParams);
        container.addView(list);

        // 全局设置入口（三个开关：悬浮窗 / 强制注销 / 切回主屏应用）
        com.google.android.material.button.MaterialButton settingsBtn = new com.google.android.material.button.MaterialButton(context);
        settingsBtn.setText("全局设置…");
        settingsBtn.setTextSize(13);
        settingsBtn.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        settingsBtn.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        settingsBtn.setTextColor(com.google.android.material.color.MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, 0));
        settingsBtn.setPadding(padH, 0, padH, padV);
        LinearLayout.LayoutParams sParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        settingsBtn.setLayoutParams(sParams);
        settingsBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            showSettings(context);
        });
        container.addView(settingsBtn);

        holder[0] = new MaterialAlertDialogBuilder(context)
                .setTitle("运行屏幕")
                .setView(container)
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 运行屏幕全局设置：悬浮窗预览 / 结束强制注销 / 结束切回主屏应用（即时保存）。 */
    public static void showSettings(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        CheckBox floatWin = new CheckBox(context);
        floatWin.setText("运行时显示悬浮窗预览");
        floatWin.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_FLOAT_WINDOW.get());
        floatWin.setOnCheckedChangeListener((b, v) -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_FLOAT_WINDOW.set(v);
            Toast.makeText(context, v ? "已开启悬浮窗预览" : "已关闭悬浮窗预览", Toast.LENGTH_SHORT).show();
        });
        box.addView(floatWin);

        TextView floatHint = new TextView(context);
        floatHint.setText("建屏后自动弹出虚拟屏悬浮预览小窗，便于确认虚拟屏状态；任务结束时自动收起。");
        floatHint.setTextSize(12);
        box.addView(floatHint);

        CheckBox destroyAll = new CheckBox(context);
        destroyAll.setText("任务结束后注销虚拟屏（关闭则保留驻后台）");
        destroyAll.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_DESTROY_ON_END.get());
        destroyAll.setOnCheckedChangeListener((b, v) -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_DESTROY_ON_END.set(v);
            Toast.makeText(context, v ? "已开启：结束即注销" : "已关闭：保留驻后台", Toast.LENGTH_SHORT).show();
        });
        box.addView(destroyAll);

        TextView destroyHint = new TextView(context);
        destroyHint.setText("对所有运行屏幕任务生效：运行结束立即注销，或保留待系统自动回收。");
        destroyHint.setTextSize(12);
        box.addView(destroyHint);

        CheckBox backApp = new CheckBox(context);
        backApp.setText("结束副屏后切回主屏原应用");
        backApp.setChecked(top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_BACK_TO_MAIN_APP.get());
        backApp.setOnCheckedChangeListener((b, v) -> {
            top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_RUN_BACK_TO_MAIN_APP.set(v);
            Toast.makeText(context, v ? "已开启：切回主屏应用" : "已关闭：留在当前画面", Toast.LENGTH_SHORT).show();
        });
        box.addView(backApp);

        TextView backHint = new TextView(context);
        backHint.setText("记录运行前主屏前台应用，任务结束后自动切回（仅销毁虚拟屏时生效）。");
        backHint.setTextSize(12);
        box.addView(backHint);

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle("运行屏幕：全局设置")
                .setView(box)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    /** 运行屏幕参数弹窗：刷新率 / 帧率 / 初始启动应用（带应用选择器）。 */
    public static void showParams(Context context, Task task) {
        float density = context.getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        int padSmall = (int) (4 * density);

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        // 每个输入框上方带标签行，不再依赖 hint（填值后 hint 会被盖住）
        EditText refreshEdit = labeledInput(context, box, "刷新率 (Hz)，留空 = 跟随主屏最高",
                task.getRunScreenRefreshHz() > 0 ? String.valueOf(task.getRunScreenRefreshHz()) : "");
        EditText fpsEdit = labeledInput(context, box, "帧率 (fps)，留空 = 默认 120",
                task.getRunScreenFrameRate() > 0 ? String.valueOf(task.getRunScreenFrameRate()) : "");

        // 初始应用：输入框 + 选择按钮
        TextView pkgLabel = new TextView(context);
        pkgLabel.setText("初始启动应用（选择应用或留空不启动）");
        pkgLabel.setTextSize(12);
        pkgLabel.setPadding(0, padSmall * 3, 0, padSmall);
        box.addView(pkgLabel);

        LinearLayout pkgRow = new LinearLayout(context);
        pkgRow.setOrientation(LinearLayout.HORIZONTAL);
        pkgRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText pkgEdit = new EditText(context);
        pkgEdit.setText(task.getRunScreenLaunchPkg());
        pkgEdit.setTextSize(14);
        pkgEdit.setHint("包名");
        pkgRow.addView(pkgEdit, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        com.google.android.material.button.MaterialButton pickButton = new com.google.android.material.button.MaterialButton(context);
        pickButton.setText("选择");
        LinearLayout.LayoutParams pickParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pickParams.setMargins(padSmall * 2, 0, 0, 0);
        pickButton.setLayoutParams(pickParams);
        pickButton.setOnClickListener(v -> {
            // 复用"打开应用"卡片的应用选择器（底部弹层、图标网格、带搜索/系统应用切换）
            top.bogey.touch_tool.bean.pin.pin_objects.pin_list.PinApplications applications =
                    new top.bogey.touch_tool.bean.pin.pin_objects.pin_list.PinApplications(
                            top.bogey.touch_tool.bean.pin.pin_objects.PinSubType.SINGLE_APP);
            new top.bogey.touch_tool.ui.blueprint.selecter.select_app.SelectAppDialog(context, applications, result -> {
                java.util.List<String> names = applications.getPackageNames();
                pkgEdit.setText(names.isEmpty() ? "" : names.get(0));
            }).show();
        });
        pkgRow.addView(pickButton);
        box.addView(pkgRow);

        TextView hint = new TextView(context);
        hint.setText("初始应用在建屏后自动拉起到虚拟屏，失败不影响任务运行。");
        hint.setTextSize(12);
        hint.setPadding(0, pad, 0, 0);
        box.addView(hint);

        new MaterialAlertDialogBuilder(context)
                .setTitle("运行屏幕：参数")
                .setView(box)
                .setPositiveButton("确定", (dialog, which) -> {
                    String refresh = refreshEdit.getText().toString().trim();
                    if (refresh.isEmpty()) task.setRunScreenRefreshHz(0);
                    else {
                        try {
                            task.setRunScreenRefreshHz(Math.max(0, Math.min(Integer.parseInt(refresh), 240)));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    String fps = fpsEdit.getText().toString().trim();
                    if (fps.isEmpty()) task.setRunScreenFrameRate(0);
                    else {
                        try {
                            task.setRunScreenFrameRate(Math.max(0, Math.min(Integer.parseInt(fps), 240)));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    task.setRunScreenLaunchPkg(pkgEdit.getText().toString().trim());
                    task.saveAsync();
                    Toast.makeText(context, paramsTitle(task), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 带上方标签的单行输入框，返回输入框本身。 */
    private static EditText labeledInput(Context context, LinearLayout parent, String label, String text) {
        TextView view = new TextView(context);
        view.setText(label);
        view.setTextSize(12);
        view.setPadding(0, 0, 0, (int) (4 * densityOf(context)));
        parent.addView(view);
        EditText edit = new EditText(context);
        edit.setText(text);
        edit.setInputType(InputType.TYPE_CLASS_NUMBER);
        edit.setTextSize(14);
        edit.setHint("留空");
        parent.addView(edit);
        return edit;
    }

    private static float densityOf(Context context) {
        return context.getResources().getDisplayMetrics().density;
    }

    /** 参数摘要，用于菜单项标题与保存确认。 */
    public static String paramsTitle(Task task) {
        StringBuilder sb = new StringBuilder("运行屏幕参数：");
        sb.append(task.getRunScreenRefreshHz() > 0 ? task.getRunScreenRefreshHz() + "Hz" : "默认刷新率");
        sb.append(" / ");
        sb.append(task.getRunScreenFrameRate() > 0 ? task.getRunScreenFrameRate() + "fps" : "默认帧率");
        String pkg = task.getRunScreenLaunchPkg();
        sb.append(" / ").append(pkg == null || pkg.isEmpty() ? "不启动应用" : pkg);
        return sb.toString();
    }

    /** 自定义参数输入：宽 / 高 / DPI 三项，校验通过后记档并应用。 */
    private static void showCustomInput(Context context, Task task, Callback callback) {
        float density = context.getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(pad, pad / 2, pad, 0);
        row.setGravity(Gravity.CENTER_VERTICAL);

        // 三列各自带标签，避免填值后 hint 被盖住分不清
        EditText w = labeledInput(context, columnOf(context, row), "宽", "1080");
        w.setSelectAllOnFocus(true);
        EditText h = labeledInput(context, columnOf(context, row), "高", "1920");
        h.setSelectAllOnFocus(true);
        EditText dpi = labeledInput(context, columnOf(context, row), "DPI", "320");
        dpi.setSelectAllOnFocus(true);

        TextView hint = new TextView(context);
        hint.setText("格式：宽 x 高 / 密度。宽高 100~4096，DPI 80~640。\n常用的自定义分辨率会自动记住，下次直接从列表选择。");
        hint.setTextSize(12);
        hint.setPadding(pad, pad, pad, 0);

        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.addView(row);
        container.addView(hint);

        new MaterialAlertDialogBuilder(context)
                .setTitle("自定义虚拟屏")
                .setView(container)
                .setPositiveButton("确定", (dialog, which) -> {
                    String preset = w.getText().toString().trim() + "x" + h.getText().toString().trim()
                            + "/" + dpi.getText().toString().trim();
                    if (!preset.matches("[1-9]\\d{2,3}x[1-9]\\d{2,3}/\\d{2,3}")) {
                        Toast.makeText(context, "参数格式不对，请检查宽高和 DPI", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    int wi = Integer.parseInt(w.getText().toString().trim());
                    int hi = Integer.parseInt(h.getText().toString().trim());
                    int di = Integer.parseInt(dpi.getText().toString().trim());
                    if (wi < 100 || wi > 4096 || hi < 100 || hi > 4096 || di < 80 || di > 640) {
                        Toast.makeText(context, "超出范围：宽高 100~4096，DPI 80~640", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ShizukuVirtualDisplayManager.rememberCustom(preset);
                    task.setRunScreenMode(1);
                    task.setRunScreenPreset(preset);
                    task.saveAsync();
                    Toast.makeText(context, "运行屏幕：虚拟屏·" + preset, Toast.LENGTH_SHORT).show();
                    if (callback != null) callback.onSaved(task);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 横向布局里新增一列（等宽）并返回该列容器。 */
    private static LinearLayout columnOf(Context context, LinearLayout row) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding((int) (4 * densityOf(context)), 0, (int) (4 * densityOf(context)), 0);
        row.addView(column, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return column;
    }

    private static String title(Task task) {
        if (task.getRunScreenMode() == 0) return "运行屏幕：主屏";
        String preset = task.getRunScreenPreset();
        if (preset == null || preset.isEmpty()) return "运行屏幕：虚拟屏·跟随主屏";
        return "运行屏幕：虚拟屏·" + preset;
    }
}
