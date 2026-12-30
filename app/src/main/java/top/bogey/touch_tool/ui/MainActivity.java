package top.bogey.touch_tool.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;

import androidx.fragment.app.Fragment;
import androidx.navigation.NavController;
import androidx.navigation.Navigation;
import androidx.navigation.ui.NavigationUI;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.save.model.ModelSaver;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.databinding.ActivityMainBinding;
import top.bogey.touch_tool.ui.blueprint.BlueprintView;
import top.bogey.touch_tool.ui.task.TaskViewDirections;
import top.bogey.touch_tool.ui.tool.task_manager.ImportTaskDialog;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.ThreadUtil;

public class MainActivity extends FloatViewActivity {
    public static final String INTENT_KEY_OPEN_TASK = "INTENT_KEY_OPEN_TASK";


    private ActivityMainBinding binding;

    public static Fragment getCurrentFragment() {
        MainActivity activity = MainApplication.getInstance().getActivity();
        if (activity == null) return null;
        Fragment navFragment = activity.getSupportFragmentManager().getPrimaryNavigationFragment();
        if (navFragment == null || !navFragment.isAdded()) return null;
        return navFragment.getChildFragmentManager().getPrimaryNavigationFragment();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThreadUtil.execute(() -> ModelSaver.getInstance().ensureBuiltinModel(this));
        MainApplication.getInstance().setActivity(this);

        binding = ActivityMainBinding.inflate(getLayoutInflater());

        setContentView(binding.getRoot());

        SettingSaver.getInstance().init(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 麦克风前台服务（2332）：MIUI 等系统麦克风只有「仅在使用中允许」，
        // 后台无障碍服务直接用语音识别会被判为后台录音而拒绝（识别服务报权限不足）。
        // 应用在前台时启动 microphone 类型前台服务，即可保住后台录音使用权
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                startForegroundService(new Intent(this, top.bogey.touch_tool.service.VoiceMicService.class));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();

        // 应用内悬浮窗隐藏兜底（2304）：不依赖无障碍事件，回到应用主界面即更新 packageActivity
        // 并隐藏手动执行悬浮窗（安卓 17/HyperOS 上窗口状态事件链不可靠）
        top.bogey.touch_tool.service.TaskInfoSummary.getInstance().enterSelf();

        NavController controller = Navigation.findNavController(this, R.id.conView);
        NavigationUI.setupWithNavController(binding.menuView, controller);

        controller.addOnDestinationChangedListener((navController, navDestination, bundle) -> {
            int id = navDestination.getId();
            if (id == R.id.task || id == R.id.tool || id == R.id.setting) {
                showBottomNavigation();
            } else {
                hideBottomNavigation();
            }
        });

        String runningError = SettingSaver.APP_RUNNING_ERROR.get();
        if (runningError != null && !runningError.isEmpty()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.dialog_title)
                    .setMessage(R.string.running_error_tips)
                    .setPositiveButton(R.string.copy_and_join, (dialog, which) -> {
                        AppUtil.copyToClipboard(this, runningError, true);
                        AppUtil.gotoUrl(this, getString(R.string.setting_qq_group_url));
                        dialog.dismiss();
                    })
                    .setNegativeButton(R.string.copy, (dialog, which) -> {
                        AppUtil.copyToClipboard(this, runningError, true);
                        dialog.dismiss();
                    })
                    .setNeutralButton(R.string.cancel, null)
                    .show();
            SettingSaver.APP_RUNNING_ERROR.set("");
        }

        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    public void showBottomNavigation() {
        binding.menuView.setVisibility(View.VISIBLE);
    }

    public void hideBottomNavigation() {
        binding.menuView.setVisibility(View.GONE);
    }

    @Override
    public boolean onSupportNavigateUp() {
        NavController controller = Navigation.findNavController(this, R.id.conView);
        return controller.navigateUp() || super.onSupportNavigateUp();
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        setIntent(null);

        Uri uri = null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        } else if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            uri = intent.getData();
        }
        if (uri != null) {
            ImportTaskDialog.showDialog(this, uri);
        }

        if (INTENT_KEY_OPEN_TASK.equals(intent.getAction())) {
            String taskId = intent.getStringExtra(InstantActivity.TASK_ID);
            Task task = TaskSaver.getInstance().getTask(taskId);
            if (!BlueprintView.tryPushStack(task)) {
                NavController controller = Navigation.findNavController(this, R.id.conView);
                controller.navigate(R.id.task);
                controller.navigate(TaskViewDirections.actionTaskToBlueprint(taskId));
            }
        }
    }
}