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
    private long barrierToken = -1;
    private long barrierAtMs = 0;
    private int convertingCount = 0;

    // ===== 2263 提速诊断 + Bitmap 复用池 =====
    public static volatile long lastTotalMs = -1;
    public static volatile long lastWaitMs = -1;
    public static volatile long lastConvertMs = -1;
    public static volatile boolean lastFresh = false;
    public static volatile boolean lastBarrierTimedOut = false;
    public static volatile boolean lastFromPool = false;
    public static volatile int lastPixelStride = 0;
    public static volatile int lastRowStride = 0;
    public static volatile int lastPoolSize = 0;
    public static volatile int lastPoolHits = 0;
    public static volatile int lastPoolMisses = 0;
    private static final ThreadLocal<Boolean> T_LAST_FRESH = new ThreadLocal<>();
    private static final Object bitmapPoolLock = new Object();
    private static final java.util.ArrayList<Bitmap> bitmapPool = new java.util.ArrayList<>();
    private static final java.util.WeakHashMap<Bitmap, Boolean> ownedBitmaps = new java.util.WeakHashMap<>();
    private static final int BITMAP_POOL_MAX = 2;
    private static int poolHits = 0, poolMisses = 0;

    /** 供录屏调用线程判断本次 getScreenShot 是否拿到了新帧（ThreadLocal 避免并发互相覆盖）。 */
    public static boolean wasLastCallFresh() {
        return Boolean.TRUE.equals(T_LAST_FRESH.get());
    }

    private static final class Snapshot {
        final Bitmap bitmap;
        final long tsNs;
        final long seq;
        Snapshot(Bitmap bitmap, long tsNs, long seq) {
            this.bitmap = bitmap;
            this.tsNs = tsNs;
            this.seq = seq;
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
        synchronized (bitmapPoolLock) {
            for (Bitmap b : bitmapPool) {
                try { if (!b.isRecycled()) b.recycle(); } catch (Throwable ignored) { }
            }
            bitmapPool.clear();
            ownedBitmaps.clear();
            lastPoolSize = 0;
        }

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
            minDiffNs = Long.MAX_VALUE;
            lastFrameLatencyMs = -1;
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

    /** 从复用池拿一块与尺寸匹配的 ARGB_8888 Bitmap；没有才新建。 */
    private static Bitmap acquireOwnedBitmap(int w, int h) {
        synchronized (bitmapPoolLock) {
            Bitmap chosen = null;
            for (int i = bitmapPool.size() - 1; i >= 0; i--) {
                Bitmap b = bitmapPool.remove(i);
                if (b == null || b.isRecycled()) continue;
                if (b.getConfig() == Bitmap.Config.ARGB_8888 && b.getWidth() == w && b.getHeight() == h) {
                    chosen = b;
                    break;
                }
                try { b.recycle(); } catch (Throwable ignored) { }
            }
            if (chosen == null) {
                chosen = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                poolMisses++;
                lastFromPool = false;
            } else {
                poolHits++;
                lastFromPool = true;
            }
            ownedBitmaps.put(chosen, Boolean.TRUE);
            lastPoolHits = poolHits;
            lastPoolMisses = poolMisses;
            lastPoolSize = bitmapPool.size();
            return chosen;
        }
    }

    /**
     * 录屏截图两代缓存淘汰旧 Bitmap 时调用：只回收「本录屏通道创建过」的 Bitmap 进复用池，
     * 其它通道的 Bitmap 返回 false 由调用方按原逻辑 recycle。服务停止后不接受回收。
     */
    public static boolean recycleOrReuse(Bitmap bitmap) {
        if (bitmap == null) return true;
        synchronized (bitmapPoolLock) {
            if (activeService == null || ownedBitmaps.remove(bitmap) == null) return false;
            if (bitmap.isRecycled()) return true;
            if (bitmap.getConfig() == Bitmap.Config.ARGB_8888 && bitmapPool.size() < BITMAP_POOL_MAX) {
                bitmapPool.add(bitmap);
            } else {
                try { bitmap.recycle(); } catch (Throwable ignored) { }
            }
            lastPoolSize = bitmapPool.size();
            return true;
        }
    }

    public static String diagSnapshot() {
        return "等待 " + lastWaitMs + "ms｜转换 " + lastConvertMs + "ms｜总计 " + lastTotalMs + "ms"
                + "｜" + (lastFresh ? "新帧" : "复用快照")
                + (lastBarrierTimedOut ? "（输入栅栏超时）" : "")
                + "｜stride=" + lastRowStride + "/" + lastPixelStride
                + "｜池 " + lastPoolSize + " 张，命中 " + lastPoolHits + "，新建 " + lastPoolMisses;
    }

    public class CaptureBinder extends Binder {

        public Bitmap getScreenShot() {
            long t0 = android.os.SystemClock.elapsedRealtime();
            Image chosen = null;
            long chosenSeq = 0;
            long coldDeadline = 0;
            boolean countHeld = false;
            lastBarrierTimedOut = false;
            try {
                // 2263：所有等待/交换只在 frameLock 内完成；RGBA→Bitmap 大拷贝移到锁外，
                // 其它线程取图/监听器收新帧不再被 12.8MB 的转换堵住。普通取图不等固定时间。
                while (true) {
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
                                if (remain <= 0) {
                                    // 2263：输入后没等到新帧就不拿旧快照充数，返回 null 让上层换通道。
                                    barrierToken = -1;
                                    barrierAtMs = 0;
                                    lastBarrierTimedOut = true;
                                    lastWaitMs = android.os.SystemClock.elapsedRealtime() - t0;
                                    lastConvertMs = 0;
                                    lastTotalMs = android.os.SystemClock.elapsedRealtime() - t0;
                                    lastFresh = false;
                                    T_LAST_FRESH.set(false);
                                    return null;
                                }
                                frameLock.wait(remain);
                            }
                            barrierToken = -1;
                            barrierAtMs = 0;
                        }
                        if (pendingImage != null) {
                            chosen = pendingImage;
                            pendingImage = null;
                            chosenSeq = frameSeq;
                            convertingCount++;
                            countHeld = true;
                            break;
                        }
                        // 别的线程正在转换：若期间无新帧，等它发布后复用；有新帧则直接拿新 pending。
                        if (convertingCount > 0) {
                            frameLock.wait(20);
                            continue;
                        }
                        if (snapshot != null) {
                            lastWaitMs = android.os.SystemClock.elapsedRealtime() - t0;
                            lastConvertMs = 0;
                            lastTotalMs = android.os.SystemClock.elapsedRealtime() - t0;
                            lastFresh = false;
                            T_LAST_FRESH.set(false);
                            updateLatency(snapshot.tsNs);
                            return snapshot.bitmap;
                        }
                        if (coldDeadline == 0) coldDeadline = now + 300L;
                        long remain = coldDeadline - now;
                        if (remain <= 0) {
                            lastWaitMs = android.os.SystemClock.elapsedRealtime() - t0;
                            lastConvertMs = 0;
                            lastTotalMs = android.os.SystemClock.elapsedRealtime() - t0;
                            lastFresh = false;
                            T_LAST_FRESH.set(false);
                            return null;
                        }
                        frameLock.wait(remain);
                    }
                }
                long waitMs = android.os.SystemClock.elapsedRealtime() - t0;
                long convertStart = android.os.SystemClock.elapsedRealtime();
                long tsNs = 0;
                try { tsNs = chosen.getTimestamp(); } catch (Throwable ignored) { }
                int iw = chosen.getWidth(), ih = chosen.getHeight();
                Bitmap dst = acquireOwnedBitmap(iw, ih);
                Bitmap bitmap;
                try {
                    bitmap = rgba8888ImageToBitmap(chosen, dst);
                } finally {
                    try { chosen.close(); } catch (Throwable ignored) { }
                }
                long convertMs = android.os.SystemClock.elapsedRealtime() - convertStart;
                if (bitmap == null) {
                    releaseOwnedUnused(dst);
                    if (countHeld) {
                        synchronized (frameLock) {
                            convertingCount--;
                            countHeld = false;
                            frameLock.notifyAll();
                        }
                    }
                    lastWaitMs = waitMs;
                    lastConvertMs = convertMs;
                    lastTotalMs = android.os.SystemClock.elapsedRealtime() - t0;
                    lastFresh = false;
                    T_LAST_FRESH.set(false);
                    return null;
                }
                Bitmap result = bitmap;
                long resultTs = tsNs;
                boolean superseded = false;
                synchronized (frameLock) {
                    convertingCount--;
                    countHeld = false;
                    if (snapshot != null && snapshot.seq > chosenSeq) {
                        // 转换期间另一线程已发布更新快照：不覆盖它，返回更新那张。
                        superseded = true;
                        result = snapshot.bitmap;
                        resultTs = snapshot.tsNs;
                    } else {
                        snapshot = new Snapshot(bitmap, tsNs, chosenSeq);
                    }
                    frameLock.notifyAll();
                }
                if (superseded) recycleOrReuse(bitmap);
                updateLatency(resultTs);
                lastWaitMs = waitMs;
                lastConvertMs = convertMs;
                lastTotalMs = android.os.SystemClock.elapsedRealtime() - t0;
                lastFresh = true;
                T_LAST_FRESH.set(true);
                return result;
            } catch (Exception | Error e) {
                if (chosen != null) {
                    try { chosen.close(); } catch (Throwable ignored) { }
                }
                if (countHeld) {
                    synchronized (frameLock) {
                        convertingCount--;
                        frameLock.notifyAll();
                    }
                }
                e.printStackTrace();
                lastFresh = false;
                T_LAST_FRESH.set(false);
                return null;
            }
        }
    }

    /** 转换失败或未采用的已拥有 Bitmap：交回复用池（服务已停时直接 recycle）。 */
    private static void releaseOwnedUnused(Bitmap bitmap) {
        if (bitmap == null) return;
        if (!recycleOrReuse(bitmap)) {
            try { bitmap.recycle(); } catch (Throwable ignored) { }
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

    /**
     * RGBA_8888 Image → 已拥有的可复用 Bitmap。2263：优先 native 整块拷贝（可处理任意
     * rowStride/pixelStride，无 Java 大数组）；native 失败才走 Java 兜底。
     */
    private static Bitmap rgba8888ImageToBitmap(Image image, Bitmap dst) {
        if (image.getFormat() != PixelFormat.RGBA_8888) {
            throw new IllegalArgumentException("Image format must be RGBA_8888");
        }
        int width = image.getWidth();
        int height = image.getHeight();
        if (dst == null || dst.isRecycled() || dst.getWidth() != width || dst.getHeight() != height) {
            return null;
        }
        Image.Plane plane = image.getPlanes()[0]; // RGBA 只有 1 个 Plane
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride(); // 通常为 4（RGBA=4字节）
        int rowStride = plane.getRowStride();     // 每行字节数（可能含 padding）
        lastPixelStride = pixelStride;
        lastRowStride = rowStride;
        try {
            int rc = top.bogey.touch_tool.utils.DisplayUtil.nativeCopyRgbaToBitmap(
                    dst, buffer, width, height, pixelStride, rowStride);
            if (rc == 0) return dst;
        } catch (Throwable ignored) {
        }
        // native 兜底（极少走）：旧 Java 路径，填充时仍会分配中间数组。
        buffer.rewind();
        if (rowStride == width * pixelStride) {
            dst.copyPixelsFromBuffer(buffer);
        } else {
            int rowBytes = width * pixelStride;
            byte[] packed = new byte[rowBytes * height];
            byte[] rowBuf = new byte[rowStride];
            for (int y = 0; y < height; y++) {
                buffer.get(rowBuf);
                System.arraycopy(rowBuf, 0, packed, y * rowBytes, rowBytes);
            }
            dst.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(packed));
        }
        return dst;
    }
}
