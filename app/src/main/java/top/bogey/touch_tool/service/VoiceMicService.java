package top.bogey.touch_tool.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;

/**
 * 麦克风前台服务（2332，_6l）：MIUI 等系统的麦克风权限只有「仅在使用中允许」一档，
 * 后台无障碍服务直接调用语音识别会被系统判定为后台录音而拒绝（识别服务报权限不足）。
 * 本服务在应用处于前台时启动（满足"使用中"条件），以 microphone 类型前台服务的身份
 * 保住应用的后台麦克风使用权，让无障碍服务里的语音监听能持续工作。
 */
public class VoiceMicService extends Service {
    private static final String CHANNEL_ID = "voice_mic_channel";
    private static final int NOTIFICATION_ID = 2101;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 先占前台（必须在 startForegroundService 后 5 秒内完成），再判断是否真的需要
        try {
            startMicForeground();
        } catch (Exception e) {
            // 前台服务启动失败（如系统拒绝 microphone 类型），静默退出，不影响语音触发本身的逻辑
            stopSelf();
            return START_NOT_STICKY;
        }
        MainAccessibilityService service = MainApplication.getInstance().getService();
        boolean need = service != null && service.hasEnabledVoiceActions();
        if (!need) {
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private void startMicForeground() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.voice_mic_channel_title), NotificationManager.IMPORTANCE_MIN);
            channel.setDescription(getString(R.string.voice_mic_channel_desc));
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.icon_mic)
                .setContentTitle(getString(R.string.voice_mic_notification_title))
                .setContentText(getString(R.string.voice_mic_notification_text))
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
