package top.bogey.touch_tool.service.capture;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.nio.ByteBuffer;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.service.MainAccessibilityService;

public class CaptureService extends Service {
    public static final String DATA = "DATA";
    public static final String FOREGROUND_NOTIFICATION_CHANNEL = "FOREGROUND_NOTIFICATION_CHANNEL";

    private static final String NOTIFICATION_CHANNEL = "NOTIFICATION_CHANNEL";
    private static final int NOTIFICATION_ID = 10000;
    private static final String STOP_CAPTURE = "STOP_CAPTURE";

    private MediaProjection projection;
    private ImageReader imageReader;
    private VirtualDisplay virtualDisplay;

    private int width = 0, height = 0;
    /** 帧龄（ms，诊断用 2249）：差值补偿法——Image 时间戳时钟基准与墙钟差固定偏移，
     *  以历史最小 diff 为纯偏移，帧龄 = diff - 偏移。 */
    public static volatile long lastFrameLatencyMs = -1;
    private static long minDiffNs = Long.MAX_VALUE;

    // 新帧信号：ImageReader 满帧停摆修复（2246）。maxImages=2 且无人消费时合成器停止渲染，
    // acquireLatestImage 只能拿到上次取图后的旧帧（慢一拍）。现在取图前先排掉旧帧释放缓冲，
    // 等 onImageAvailable 通知新帧渲染进来再取，保证拿到当前画面。
    private final Object frameLock = new Object();
    private android.os.Handler frameHandler;
    private static volatile CaptureService activeService;
    /** 输入动作后等待新帧的栅栏；普通取图不等，只有 armed 后才等（最多 180ms）。 */
    private static final long INPUT_BARRIER_TIMEOUT_MS = 180L;
    private static final long INPUT_BARRIER_STALE_MS = 1500L;
    private Image pendingImage;
    private Snapshot snapshot;
    private long frameSeq = 0;
    private long snapshotSeq = 0;
    private long barrierToken = -1;
    private long barrierAtMs = 0;

    private static final class Snapshot {
        final Bitmap bitmap;
        final long tsNs;
        Snapshot(Bitmap bitmap, long tsNs) {
            this.bitmap = bitmap;
            this.tsNs = tsNs;
        }
    }

    private void ensureFrameHandler() {
        if (frameHandler == null) {
            android.os.HandlerThread ht = new android.os.HandlerThread("capture-frame");
            ht.start();
            frameHandler = new android.os.Handler(ht.getLooper());
        }
    }

    private void watchReader(ImageReader reader) {
        ensureFrameHandler();
        reader.setOnImageAvailableListener(r -> {
            Image image = null;
            try {
                image = r.acquireLatestImage();
            } catch (Throwable ignored) {
            }
            if (image == null) return;
            synchronized (frameLock) {
                if (imageReader != r) {
                    image.close();
                    return;
                }
                if (pendingImage != null) {
                    try { pendingImage.close(); } catch (Throwable ignored) { }
                }
                pendingImage = image;
                frameSeq++;
                frameLock.notifyAll();
            }
        }, frameHandler);
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        if (projection == null) {
            Intent data = intent.getParcelableExtra(DATA);
            if (data != null) {
                MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                projection = manager.getMediaProjection(Activity.RESULT_OK, data);
                if (projection != null) {
                    projection.registerCallback(new MediaProjection.Callback() {
                        @Override
                        public void onStop() {
                            stopService();
                        }

                        @Override
                        public void onCapturedContentResize(int width, int height) {
                            adjustCaptureSize(width, height);
                        }
                    }, null);
                    setVirtualDisplay();
                }
            }
        }
        return new CaptureBinder();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeService = this;
        createNotification();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (activeService == this) activeService = null;
        synchronized (frameLock) {
            if (pendingImage != null) {
                try { pendingImage.close(); } catch (Throwable ignored) { }
                pendingImage = null;
            }
            snapshot = null;
            barrierToken = -1;
            barrierAtMs = 0;
            frameLock.notifyAll();
        }
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();
        if (frameHandler != null) {
            frameHandler.getLooper().quitSafely();
            frameHandler = null;
        }
        if (projection != null) projection.stop();

        NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        notificationManager.cancel(NOTIFICATION_ID);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            if (intent.getBooleanExtra(STOP_CAPTURE, false)) {
                stopService();
            }
        }
        return super.onStartCommand(intent, flags, startId);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return;
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();

        if (projection != null) setVirtualDisplay();
        else stopService();
    }

    private void stopService() {
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service != null) {
            service.stopCapture();
        } else {
            stopSelf();
        }
    }

    private void createNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

            NotificationChannel runningChannel = notificationManager.getNotificationChannel(FOREGROUND_NOTIFICATION_CHANNEL);
            if (runningChannel == null) {
                runningChannel = new NotificationChannel(FOREGROUND_NOTIFICATION_CHANNEL, getString(R.string.app_setting_forge_service_channel_title), NotificationManager.IMPORTANCE_DEFAULT);
                runningChannel.setDescription(getString(R.string.app_setting_forge_service_channel_desc));
                notificationManager.createNotificationChannel(runningChannel);
            }

            Notification foregroundNotification = new NotificationCompat.Builder(this, FOREGROUND_NOTIFICATION_CHANNEL).build();
            startForeground((int) (Math.random() * Integer.MAX_VALUE), foregroundNotification);

            NotificationChannel channel = new NotificationChannel(NOTIFICATION_CHANNEL, getString(R.string.permission_setting_capture_channel_name), NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription(getString(R.string.permission_setting_capture_channel_tips));
            notificationManager.createNotificationChannel(channel);

            Intent intent = new Intent(this, CaptureService.class);
            intent.putExtra(STOP_CAPTURE, true);
            PendingIntent pendingIntent = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

            Notification closeNotification = new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
                    .setAutoCancel(true)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(getString(R.string.permission_setting_capture_channel_title))
                    .setContentText(getString(R.string.permission_setting_capture_channel_desc))
                    .setContentIntent(pendingIntent)
                    .setOngoing(true)
                    .build();

            closeNotification.flags |= Notification.FLAG_NO_CLEAR;
            notificationManager.notify(NOTIFICATION_ID, closeNotification);
        }
    }

    private void setVirtualDisplay() {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        resetMailbox();
        imageReader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 4);
        watchReader(imageReader);
        virtualDisplay = projection.createVirtualDisplay("CaptureService", metrics.widthPixels, metrics.heightPixels, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader.getSurface(), null, null);
    }

    private void resetMailbox() {
        synchronized (frameLock) {
            if (pendingImage != null) {
                try { pendingImage.close(); } catch (Throwable ignored) { }
                pendingImage = null;
            }
            snapshot = null;
            frameSeq = 0;
            snapshotSeq = 0;
            barrierToken = -1;
            barrierAtMs = 0;
            frameLock.notifyAll();
        }
    }

    private void adjustCaptureSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        if (virtualDisplay == null || imageReader == null) return;
        if (width == this.width && height == this.height) return;
        this.width = width;
        this.height = height;
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        int densityDpi = metrics.densityDpi;
        resetMailbox();
        imageReader.close();
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
        watchReader(imageReader);
        virtualDisplay.resize(width, height, densityDpi);
        virtualDisplay.setSurface(imageReader.getSurface());
    }

    /** 主屏输入前由 MainScreenMirror.armInputBarrier 一并调用：下一次录屏取图等动作后的新帧。 */
    public static void armInputBarrier() {
        CaptureService service = activeService;
        if (service == null) return;
        synchronized (service.frameLock) {
            // 丢弃动作前的 pending；frameSeq 当前值作为 token，动作后新帧到达才放行。
            if (service.pendingImage != null) {
                try { service.pendingImage.close(); } catch (Throwable ignored) { }
                service.pendingImage = null;
            }
            service.barrierToken = service.frameSeq;
            service.barrierAtMs = android.os.SystemClock.elapsedRealtime();
            service.frameLock.notifyAll();
        }
    }

    public class CaptureBinder extends Binder {

        public synchronized Bitmap getScreenShot() {
            long t0 = android.os.SystemClock.elapsedRealtime();
            Image chosen = null;
            try {
                // 2262：监听的 pendingImage 始终保留最新一帧、回调立即释放队列缓冲——
                // 不再每次先 drain 再固定 wait(80ms)（静止画面无新帧必等满 80ms 的元凶）。
                synchronized (frameLock) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (barrierToken >= 0 && now - barrierAtMs > INPUT_BARRIER_STALE_MS) {
                        barrierToken = -1;
                        barrierAtMs = 0;
                    }
                    if (barrierToken >= 0) {
                        long deadline = barrierAtMs + INPUT_BARRIER_TIMEOUT_MS;
                        while (frameSeq <= barrierToken) {
                            long remain = deadline - android.os.SystemClock.elapsedRealtime();
                            if (remain <= 0) break;
                            frameLock.wait(remain);
                        }
                        barrierToken = -1;
                        barrierAtMs = 0;
                    }
                    if (pendingImage == null && snapshot == null) {
                        // 刚启动的冷启动：短暂等第一帧，正常取图绝不再等固定时间。
                        long deadline = android.os.SystemClock.elapsedRealtime() + 300L;
                        while (pendingImage == null && snapshot == null) {
                            long remain = deadline - android.os.SystemClock.elapsedRealtime();
                            if (remain <= 0) break;
                            frameLock.wait(remain);
                        }
                    }
                    if (pendingImage != null) {
                        chosen = pendingImage;
                        pendingImage = null;
                    } else if (snapshot != null) {
                        // 没有新帧：snapshot 就是当前内容，立即返回（共享只读，调用方不得 recycle/改写）。
                        updateLatency(snapshot.tsNs);
                        return snapshot.bitmap;
                    }
                }
                if (chosen == null) return null;
                long tsNs = 0;
                try { tsNs = chosen.getTimestamp(); } catch (Throwable ignored) { }
                Bitmap bitmap;
                try {
                    bitmap = rgba8888ImageToBitmap(chosen);
                } finally {
                    try { chosen.close(); } catch (Throwable ignored) { }
                }
                if (bitmap == null) return null;
                synchronized (frameLock) {
                    snapshot = new Snapshot(bitmap, tsNs);
                    snapshotSeq++;
                    frameLock.notifyAll();
                }
                updateLatency(tsNs);
                lastFrameLatencyMs = Math.max(lastFrameLatencyMs, 0);
                return bitmap;
            } catch (Exception | Error e) {
                if (chosen != null) {
                    try { chosen.close(); } catch (Throwable ignored) { }
                }
                e.printStackTrace();
                return null;
            }
        }
    }

    private static void updateLatency(long tsNs) {
        try {
            long diff = android.os.SystemClock.elapsedRealtimeNanos() - tsNs;
            if (diff >= 0 && diff < minDiffNs) minDiffNs = diff;
            if (minDiffNs != Long.MAX_VALUE)
                lastFrameLatencyMs = Math.max(0, (diff - minDiffNs) / 1_000_000L);
        } catch (Throwable ignored) {
        }
    }

    private static Bitmap rgba8888ImageToBitmap(Image image) {
        if (image.getFormat() != PixelFormat.RGBA_8888) {
            throw new IllegalArgumentException("Image format must be RGBA_8888");
        }

        Image.Plane plane = image.getPlanes()[0]; // RGBA 只有 1 个 Plane
        ByteBuffer buffer = plane.getBuffer();
        int width = image.getWidth();
        int height = image.getHeight();
        int pixelStride = plane.getPixelStride(); // 通常为 4（RGBA=4字节）
        int rowStride = plane.getRowStride();     // 每行的字节数（可能包含 padding）

        // 创建 Bitmap（ARGB_8888 格式）
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);

        // 检查是否有行填充（rowStride != width * pixelStride）
        if (rowStride == width * pixelStride) {
            // 无填充：直接复制整个缓冲区
            bitmap.copyPixelsFromBuffer(buffer);
        } else {
            // 有填充：按行整块搬运（性能优化 #2）。
            // 原实现逐像素解包 RGBA 再 setPixels，1080p 约 260 万次 Java 循环 ≈ 100ms，
            // 且发生在 synchronized 截屏路径上，并发截屏全部串行排队。
            // 现改为：每行只做一次 arraycopy 去掉尾部 padding，最后一次性 copyPixelsFromBuffer，
            // 热点机上实测 ~10ms，锁持有时间同步缩短一个数量级。
            int rowBytes = width * pixelStride;
            byte[] packed = new byte[rowBytes * height];
            byte[] rowBuf = new byte[rowStride];
            buffer.rewind();
            for (int y = 0; y < height; y++) {
                buffer.get(rowBuf); // 一次取整行（含 padding）
                System.arraycopy(rowBuf, 0, packed, y * rowBytes, rowBytes);
            }
            bitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(packed));
        }

        return bitmap;
    }
}
