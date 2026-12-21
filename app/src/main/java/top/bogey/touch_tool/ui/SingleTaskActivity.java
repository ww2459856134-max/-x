package top.bogey.touch_tool.ui;

import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.action.Action;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.save.variable.VariableSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.bean.task.Variable;
import top.bogey.touch_tool.bean.action.start.StartAction;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.ui.tool.task_manager.TaskRecord;
import top.bogey.touch_tool.ui.tool.task_manager.TaskShareCode;
import top.bogey.touch_tool.utils.ThreadUtil;

/**
 * 单任务版启动器（独立 APK 模式）：点击图标即运行内嵌任务，不进编辑界面。
 * 内嵌数据由构建时打包进 assets/single_task/（分享码 + 任务ID + 应用名）。
 * 首次启动若未开启无障碍服务，展示极简引导页；开启后自动启动任务。
 */
public class SingleTaskActivity extends AppCompatActivity {
    private TextView statusView;
    private Button actionButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String appName = getApplicationInfo().loadLabel(getPackageManager()).toString();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(96, 0, 96, 0);

        TextView titleView = new TextView(this);
        titleView.setText(appName);
        titleView.setTextSize(26);
        titleView.setGravity(Gravity.CENTER);
        root.addView(titleView);

        statusView = new TextView(this);
        statusView.setTextSize(15);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, 48, 0, 64);
        root.addView(statusView);

        actionButton = new Button(this);
        actionButton.setText("去开启无障碍服务");
        actionButton.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(actionButton);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service == null) {
            statusView.setText("首次使用需要开启无障碍服务：\n点击下方按钮，在服务列表中找到本应用并打开开关，返回后任务会自动开始运行");
            actionButton.setEnabled(true);
            return;
        }
        actionButton.setEnabled(false);
        statusView.setText("正在启动任务…");
        ThreadUtil.execute(() -> {
            String error = importAndRun();
            runOnUiThread(() -> {
                if (error != null) {
                    statusView.setText(error);
                    actionButton.setEnabled(true);
                } else {
                    Toast.makeText(this, "任务已启动", Toast.LENGTH_SHORT).show();
                    finish();
                }
            });
        });
    }

    private String importAndRun() {
        try {
            // 首次启动：把内嵌任务导入本地存储（已存在则不覆盖，保留运行数据）
            TaskRecord record = TaskShareCode.decode(readAsset("single_task/task.txt"));
            if (record == null || record.tasks() == null || record.tasks().isEmpty()) return "内嵌任务数据解析失败";
            TaskSaver saver = TaskSaver.getInstance();
            for (Task task : record.tasks()) {
                if (saver.getTask(task.getId()) == null) saver.saveTask(task);
            }
            if (record.variables() != null) {
                for (Variable var : record.variables()) {
                    VariableSaver.getInstance().saveVar(var);
                }
            }

            String taskId = readAsset("single_task/id.txt").trim();
            Task task = saver.getTask(taskId);
            if (task == null) return "任务导入失败";

            StartAction start = null;
            for (Action action : task.getActions(StartAction.class)) {
                start = (StartAction) action;
                break;
            }
            if (start == null) return "任务缺少启动节点";

            MainAccessibilityService service = MainApplication.getInstance().getService();
            if (service == null) return "无障碍服务未开启";
            TaskRunnable runnable = service.runTask(task, start, null, false);
            if (runnable == null) return "任务未能启动（可能已在运行或服务未就绪）";
            return null;
        } catch (Exception e) {
            return "启动异常: " + e.getMessage();
        }
    }

    private String readAsset(String path) throws Exception {
        try (var in = getAssets().open(path); var out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int len;
            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }
}
