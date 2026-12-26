package top.bogey.touch_tool.ui.setting;

import android.content.res.Configuration;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import rikka.shizuku.Shizuku;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.databinding.ViewSettingClipboardViewBinding;
import top.bogey.touch_tool.service.clipboard.ClipListenerShizuku;
import top.bogey.touch_tool.ui.MainActivity;

/**
 * 剪贴板后台监听设置页：工作状态展示 + 监听模式选择。
 * 模式一「标准公开监听」：App 进程系统回调 + 无障碍信号（默认，无需提权）。
 * 模式二「Shizuku 反射监听」：shell uid 进程注册系统剪贴板监听器，变化由系统
 * 直接跨进程回调（时序精确，不依赖信号猜测）；标准监听保留兜底。
 */
public class SettingClipboardView extends Fragment {
    private ViewSettingClipboardViewBinding binding;

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        getParentFragmentManager().beginTransaction().detach(this).commitAllowingStateLoss();
        getParentFragmentManager().beginTransaction().attach(this).commitAllowingStateLoss();
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        MainActivity activity = (MainActivity) requireActivity();
        binding = ViewSettingClipboardViewBinding.inflate(inflater, container, false);
        binding.toolBar.setNavigationOnClickListener(v -> activity.getOnBackPressedDispatcher().onBackPressed());

        // 模式选择：切换即保存；切到反射模式时若监听正在运行则立即绑定
        binding.modeStandard.setChecked(SettingSaver.CLIP_LISTEN_MODE.get() == 0);
        binding.modeShizuku.setChecked(SettingSaver.CLIP_LISTEN_MODE.get() == 1);
        updateModeDesc();

        binding.modeGroup.setOnCheckedChangeListener((group, checkedId) -> {
            int mode = checkedId == R.id.modeShizuku ? 1 : 0;
            if (SettingSaver.CLIP_LISTEN_MODE.get() == mode) return;
            SettingSaver.CLIP_LISTEN_MODE.set(mode);
            updateModeDesc();
            // 让无障碍服务按新模式重挂监听（服务未运行时仅保存，下次启动生效）
            top.bogey.touch_tool.service.MainAccessibilityService service =
                    top.bogey.touch_tool.MainApplication.getInstance().getService();
            if (service != null) service.updateClipboardWatcher();
            updateStatus();
        });

        return binding.getRoot();
    }

    @Override
    public void onResume() {
        super.onResume();
        updateStatus();
    }

    private void updateModeDesc() {
        boolean shizuku = SettingSaver.CLIP_LISTEN_MODE.get() == 1;
        binding.modeDesc.setText(shizuku
                ? R.string.setting_clip_listen_mode_shizuku_desc
                : R.string.setting_clip_listen_mode_standard_desc);
    }

    private void updateStatus() {
        boolean shizukuMode = SettingSaver.CLIP_LISTEN_MODE.get() == 1;
        if (!shizukuMode) {
            binding.statusText.setText(R.string.setting_clip_status_standard);
            binding.statusDetail.setText(R.string.setting_clip_status_standard_desc);
            return;
        }
        boolean shizukuRunning = false;
        try {
            shizukuRunning = Shizuku.pingBinder();
        } catch (Throwable ignored) {
        }
        if (!shizukuRunning) {
            binding.statusText.setText(R.string.setting_clip_status_shizuku_off);
            binding.statusDetail.setText(R.string.setting_clip_status_shizuku_off_desc);
            return;
        }
        if (ClipListenerShizuku.getInstance().isConnected()) {
            binding.statusText.setText(R.string.setting_clip_status_shizuku_ok);
            binding.statusDetail.setText(R.string.setting_clip_status_shizuku_ok_desc);
        } else {
            binding.statusText.setText(R.string.setting_clip_status_shizuku_wait);
            binding.statusDetail.setText(R.string.setting_clip_status_shizuku_wait_desc);
        }
    }
}
