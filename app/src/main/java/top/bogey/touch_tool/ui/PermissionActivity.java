package top.bogey.touch_tool.ui;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.service.MainAccessibilityService;

public class PermissionActivity extends BaseActivity {
    public static final String CAPTURE_PERMISSION = "CAPTURE_PERMISSION";
    // 语音触发（_6l）：申请麦克风权限
    public static final String VOICE_PERMISSION = "VOICE_PERMISSION";
    private static final int VOICE_PERMISSION_CODE = 1001;

    @Override
    protected void onStart() {
        super.onStart();

        Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }

        boolean voice = intent.getBooleanExtra(VOICE_PERMISSION, false);
        if (voice) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                notifyVoicePermission(true);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, VOICE_PERMISSION_CODE);
            } else {
                notifyVoicePermission(false);
            }
            return;
        }

        boolean capture = intent.getBooleanExtra(CAPTURE_PERMISSION, false);
        if (capture) {
            MainAccessibilityService service = MainApplication.getInstance().getService();
            if (service == null || !service.isEnabled()) {
                finish();
                return;
            }

            launchNotification((notifyCode, notifyIntent) -> {
                if (notifyCode == Activity.RESULT_OK) {
                    launchCapture((code, data) -> {
                        service.bindCapture(code == Activity.RESULT_OK, data);
                        finish();
                    });
                } else {
                    service.bindCapture(false, null);
                    finish();
                }
            });
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == VOICE_PERMISSION_CODE) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            notifyVoicePermission(granted);
        }
    }

    private void notifyVoicePermission(boolean granted) {
        // 授权成功（本界面在前台，满足"使用中"条件）：立即启动麦克风前台服务，
        // 保住后台录音使用权，否则回后台后语音识别仍会被系统拦
        if (granted) {
            try {
                startForegroundService(new Intent(this, top.bogey.touch_tool.service.VoiceMicService.class));
            } catch (Exception ignored) {
            }
        }
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service != null) service.onVoicePermissionResult(granted);
        finish();
    }
}
