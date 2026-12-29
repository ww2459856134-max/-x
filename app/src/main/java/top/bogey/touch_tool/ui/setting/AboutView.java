package top.bogey.touch_tool.ui.setting;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.Calendar;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.databinding.ViewAboutBinding;
import top.bogey.touch_tool.ui.MainActivity;

/**
 * 关于页（2272）：结构与 XGesture 关于页对齐的复刻——
 * Hero（图标/名称/版本）→ 应用信息（检查更新/更新日志）→ 社区（GitHub/Issues）→
 * 开源与隐私（隐私政策/开源许可/第三方声明）→ 版权页脚。
 * 样式沿用现有 SettingWidgetNormal 卡片体系，与设置页视觉统一。
 */
public class AboutView extends Fragment {
    private static final String GITHUB_URL = "https://github.com/ww2459856134-max/-x";
    private ViewAboutBinding binding;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        MainActivity activity = (MainActivity) requireActivity();
        binding = ViewAboutBinding.inflate(inflater, container, false);
        binding.toolBar.setNavigationOnClickListener(v -> activity.getOnBackPressedDispatcher().onBackPressed());

        // 版本信息
        try {
            PackageInfo packageInfo = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            binding.versionText.setText(packageInfo.versionName + " (" + packageInfo.versionCode + ")");
        } catch (Exception ignored) {
        }
        binding.copyrightText.setText(getString(R.string.about_copyright, Calendar.getInstance().get(Calendar.YEAR)));

        // 应用信息：检查更新（复用既有 AppUpdater）
        binding.checkUpdate.setOnClickListener(v -> AppUpdater.check(activity, true));

        // 应用信息：下载后自动安装开关（默认开）
        binding.autoInstallSwitch.setChecked(AppUpdater.isAutoInstall(activity));
        binding.autoInstallSwitch.setOnSwitchClickListener(v ->
                AppUpdater.setAutoInstall(activity, binding.autoInstallSwitch.isChecked()));

        // 应用信息：更新日志 → GitHub Releases
        binding.releaseNotes.setOnClickListener(v -> openUrl(GITHUB_URL + "/releases"));

        // 社区：GitHub 仓库
        binding.starGithub.setOnClickListener(v -> openUrl(GITHUB_URL));

        // 社区：Issues 反馈
        binding.issuesFeedback.setOnClickListener(v -> openUrl(GITHUB_URL + "/issues"));

        // 开源与隐私：隐私政策（本地说明）
        binding.privacyPolicy.setOnClickListener(v -> new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.about_privacy)
                .setMessage(R.string.about_privacy_content)
                .setPositiveButton(R.string.enter, null)
                .show());

        // 开源与隐私：开源许可 → 仓库 LICENSE
        binding.openLicense.setOnClickListener(v -> openUrl(GITHUB_URL + "/blob/HEAD/LICENSE"));

        // 开源与隐私：第三方声明（本地说明）
        binding.thirdPartyNotices.setOnClickListener(v -> new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.about_third_party)
                .setMessage(R.string.about_third_party_content)
                .setPositiveButton(R.string.enter, null)
                .show());

        return binding.getRoot();
    }

    private void openUrl(String url) {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        if (intent.resolveActivity(MainApplication.getInstance().getPackageManager()) != null) {
            startActivity(intent);
        }
    }
}
