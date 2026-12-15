package top.bogey.touch_tool.service.display;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;

/**
 * 主屏镜像截图：Shizuku shell 进程里用 SurfaceControl 把默认屏合成内容投到本进程的
 * ImageReader（scrcpy 同款原理），任务识别取图的最快来源——无弹窗、无频控、延迟 ~8ms 级。
 * 链路位置：主屏镜像帧 → 录屏帧 → shell screencap → 无障碍截屏 → null。
 *
 * 帧策略（复用副屏镜像的成熟纪律）：
 *  - 心跳 2fps 低频拷贝进缓存（排水防 ImageReader 缓冲堵死合成器）
 *  - 按需取帧：getLatestMainFrame 同步 acquire 拿最新帧，拿不到回退缓存
 *  - 单线程帧锁：拷贝/换新/取用互斥，杜绝跨线程 recycle（261213 崩溃同款竞态）
 */
public class MainScreenMirror {
    private static volatile boolean running = false;
    private static int width = 0, height = 0;
    private static ImageReader reader;
    private static HandlerThread frameThread;
    private static Handler frameHandler;
    private static final Object frameLock = new Object();
    private static Bitmap cache;
    private static long cacheTs = 0;
    private static long lastCopyTs = 0;
    private static String lastError = "";
    /** 最近一次任务取图时间：5 秒内取过图 → 心跳全速 2fps；否则降 0.5fps 省电（#3）。 */
    private static volatile long lastFetchTs = 0;
    /** 备用副本池（#2）：闲时预 copy 好的缓存副本，取图直接交出去，免 10-20ms 现场拷贝。 */
    private static Bitmap spare;
    /** 心跳复用位图（#5）：rowPadding==0 时固定一张反复擦写，消除每 500ms 一次的大分配。 */
    private static Bitmap heartBitmap;
    /** 旋转跟随（#1）：主屏宽高变化（横竖屏切换）时自动重建镜像。 */
    private static android.hardware.display.DisplayManager regDm;
    private static android.hardware.display.DisplayManager.DisplayListener rotListener;
    /**
     * 会话级黑名单：无帧看门狗触发过一次即判定本 ROM 不给 shell 虚拟屏合成内容，
     * 之后取图直接跳过镜像（不再反复建屏白等），进程重启才重置。
     */
    private static volatile boolean bannedForSession = false;

    /** 建屏失败/无帧后调用：本会话不再尝试镜像。 */
    public static synchronized void banForSession() {
        bannedForSession = true;
    }

    /** 仅供截图诊断重测用：清掉黑名单与错误，恢复可尝试状态。 */
    public static synchronized void resetBanForDiag() {
        bannedForSession = false;
        lastError = "";
    }

    public static boolean isBannedForSession() {
        return bannedForSession;
    }

    public static boolean isRunning() {
        return running;
    }

    public static String getLastError() {
        return lastError;
    }

    /** 幂等启动：已在跑直接成功。返回 null 成功，否则错误描述。 */
    public static synchronized String start() {
        if (running) return null;
        if (bannedForSession) {
            lastError = "本会话已判定不可用（无帧停机/建屏失败过）";
            return lastError;
        }
        if (!(SuperUser.getInstance() instanceof ShizukuSuperUser)) {
            lastError = "Shizuku 不可用";
            return lastError;
        }
        try {
            android.view.Display display = ((android.hardware.display.DisplayManager) top.bogey.touch_tool.MainApplication.getInstance()
                    .getSystemService(android.content.Context.DISPLAY_SERVICE))
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (display == null) {
                lastError = "读不到主屏";
                return lastError;
            }
            android.graphics.Point real = new android.graphics.Point();
            display.getRealSize(real);
            width = Math.max(1, real.x);
            height = Math.max(1, real.y);

            // 缓冲 4 张：镜像合成节奏快（60fps）时 3 张易在取图/心跳交汇瞬间打满队列丢帧
            ImageReader newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
            ShizukuSuperUser su = (ShizukuSuperUser) SuperUser.getInstance();
            String err = su.createMainMirror(width, height, newReader.getSurface());
            if (err != null) {
                newReader.close();
                lastError = err;
                return err;
            }

            reader = newReader;
            frameThread = new HandlerThread("main-mirror");
            frameThread.start();
            frameHandler = new Handler(frameThread.getLooper());
            reader.setOnImageAvailableListener(MainScreenMirror::onImageAvailable, frameHandler);
            running = true;
            cache = null;
            cacheTs = 0;
            lastCopyTs = 0;
            lastError = "";
            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "启动", width + "x" + height);
            // 无帧看门狗：建屏成功但 SurfaceFlinger 一直不合成（部分 ROM 拦截 shell 虚拟屏
            // 合成）时，2.5 秒后主动停掉并记错误，避免空跑占资源、让调用方明确回退
            frameHandler.postDelayed(() -> {
                if (running && cacheTs == 0) {
                    lastError = "建屏成功但 SurfaceFlinger 未合成帧（ROM 限制）";
                    bannedForSession = true;
                    top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "无帧停机", lastError + "，本会话不再尝试");
                    stop();
                }
            }, 2500L);
            registerRotationListener();
            return null;
        } catch (Throwable throwable) {
            lastError = throwable.getMessage();
            cleanup();
            return lastError;
        }
    }

    /** 旋转跟随（#1）：监听主屏变化，宽高变了（横竖屏切换/分屏）延迟 500ms 重建镜像。 */
    private static void registerRotationListener() {
        if (regDm != null || rotListener != null) return;
        try {
            regDm = (android.hardware.display.DisplayManager) top.bogey.touch_tool.MainApplication.getInstance()
                    .getSystemService(android.content.Context.DISPLAY_SERVICE);
            rotListener = new android.hardware.display.DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != android.view.Display.DEFAULT_DISPLAY || !running) return;
                    Handler h = frameHandler;
                    if (h == null) return;
                    // 延迟 500ms：旋转过程系统会连发多次 onDisplayChanged，等尺寸稳定再重建
                    h.postDelayed(() -> {
                        if (!running || regDm == null) return;
                        android.view.Display d = regDm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                        if (d == null) return;
                        android.graphics.Point real = new android.graphics.Point();
                        d.getRealSize(real);
                        if (real.x != width || real.y != height) {
                            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "旋转重建",
                                    width + "x" + height + " → " + real.x + "x" + real.y);
                            stop();
                            String err = start();
                            if (err != null) {
                                top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "旋转重建失败", err);
                            }
                        }
                    }, 500L);
                }
            };
            regDm.registerDisplayListener(rotListener, frameHandler);
        } catch (Throwable ignored) {
            regDm = null;
            rotListener = null;
        }
    }

    public static synchronized void stop() {
        if (!running) return;
        running = false;
        try {
            if (SuperUser.getInstance() instanceof ShizukuSuperUser) {
                ((ShizukuSuperUser) SuperUser.getInstance()).releaseMainMirror();
            }
        } catch (Throwable ignored) {
        }
        cleanup();
        top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "停止", "");
    }

    private static synchronized void cleanup() {
        if (reader != null) {
            try {
                reader.setOnImageAvailableListener(null, null);
                reader.close();
            } catch (Throwable ignored) {
            }
            reader = null;
        }
        if (frameThread != null) {
            frameThread.quitSafely();
            frameThread = null;
            frameHandler = null;
        }
        if (regDm != null && rotListener != null) {
            try {
                regDm.unregisterDisplayListener(rotListener);
            } catch (Throwable ignored) {
            }
            regDm = null;
            rotListener = null;
        }
        synchronized (frameLock) {
            cache = null;
            cacheTs = 0;
            spare = null;
            heartBitmap = null;
        }
    }

    /** 心跳路径：ImageReader 回调线程。动态节拍拷贝进缓存，其余排水防缓冲堵死。 */
    private static void onImageAvailable(ImageReader r) {
        try {
            Image image = r.acquireLatestImage();
            if (image == null) return;
            long now = SystemClock.elapsedRealtime();
            // #3 自适应节拍：5 秒内取过图 → 500ms 全速保证新鲜；长时间没人取 → 2000ms 省电
            long throttle = (now - lastFetchTs < 5000L) ? 500L : 2000L;
            if (now - lastCopyTs < throttle) {
                // 排水：不到拷贝节拍，关掉帧防缓冲池耗尽（主屏合成不受阻）
                image.close();
                return;
            }
            lastCopyTs = now;
            copyHeartbeat(image);
            image.close();
            synchronized (frameLock) {
                cacheTs = SystemClock.elapsedRealtime();
            }
            refillSpare();
        } catch (Throwable ignored) {
        }
    }

    /**
     * 心跳拷贝（#5）：rowPadding==0 时复用固定 heartBitmap 反复擦写（cache 永远不返回
     * 本体——取图方拿到的是 spare 或 copy，所以可以安全复用）；rowPadding>0 走老路新建。
     */
    private static void copyHeartbeat(Image image) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer().order(ByteOrder.nativeOrder());
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            int rowPadding = rowStride - pixelStride * width;
            Bitmap target;
            if (rowPadding == 0) {
                if (heartBitmap == null) {
                    heartBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                }
                buffer.rewind();
                heartBitmap.copyPixelsFromBuffer(buffer);
                target = heartBitmap;
            } else {
                target = toSoftwareBitmap(image);
            }
            if (target != null) {
                synchronized (frameLock) {
                    cache = target;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** 闲时预 copy 备用副本（#2 后半）：取图方拿走一份后立刻补货，不占取图线程。 */
    private static void refillSpare() {
        Handler h = frameHandler;
        if (h == null) return;
        h.post(() -> {
            synchronized (frameLock) {
                if (spare == null && cache != null && !cache.isRecycled()) {
                    try {
                        spare = cache.copy(Bitmap.Config.ARGB_8888, false);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /** Image(RGBA_8888) → 软件 ARGB 位图（处理行对齐 padding）。 */
    private static Bitmap toSoftwareBitmap(Image image) {
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer().order(ByteOrder.nativeOrder());
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * width;
            Bitmap bitmap = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(buffer);
            if (rowPadding > 0) {
                Bitmap trimmed = Bitmap.createBitmap(bitmap, 0, 0, width, height);
                bitmap.recycle();
                return trimmed;
            }
            return bitmap;
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 最近一次取图耗时（ms，诊断用）：新帧直取应 <5ms，回退缓存含全帧拷贝 ~10-20ms。 */
    public static volatile long lastFetchCost = 0;

    /**
     * 任务取图入口：优先同步 acquire 最新帧（内容有变化时才有新缓冲），否则回退缓存。
     * 返回 null 表示镜像里没有任何可用帧（刚启动/主屏静止且无缓存）。
     */
    public static Bitmap getLatestMainFrame() {
        long t0 = SystemClock.elapsedRealtime();
        lastFetchTs = t0; // #3：有人取图，心跳恢复全速
        try {
            Image image = reader.acquireLatestImage();
            if (image != null) {
                long now = SystemClock.elapsedRealtime();
                lastCopyTs = now;
                Bitmap fresh = toSoftwareBitmap(image);
                image.close();
                if (fresh != null) {
                    // 新帧是刚创建的独占对象，直接返回：省掉一次 12.8MB 全帧 copy
                    //（这正是以前比无障碍慢的主因——无障碍通道返回共享缓存，近乎零拷贝）。
                    // 不进缓存：调用方（replaceScreenShot 链）之后会 recycle 位图，
                    // 若与缓存同对象会污染缓存；缓存帧由心跳路径独立维护
                    lastFetchCost = SystemClock.elapsedRealtime() - t0;
                    return fresh;
                }
            }
        } catch (Throwable ignored) {
        }
        synchronized (frameLock) {
            Bitmap result = null;
            // #2 备用副本池：闲时预 copy 好的独占副本直接交出去（~0ms），
            // 池空才现场 copy（10-20ms），取完立刻让心跳线程补货
            if (cache != null && !cache.isRecycled()) {
                if (spare != null && !spare.isRecycled()) {
                    result = spare;
                    spare = null;
                } else {
                    result = cache.copy(Bitmap.Config.ARGB_8888, false);
                }
                refillSpare();
            }
            lastFetchCost = SystemClock.elapsedRealtime() - t0;
            return result;
        }
    }

    public static String diagSnapshot() {
        if (!running) return "主屏镜像：未运行" + (lastError.isEmpty() ? "" : "（" + lastError + "）");
        if (cacheTs == 0) return "主屏镜像：运行中 " + width + "x" + height + "，从未收到帧";
        long age = SystemClock.elapsedRealtime() - cacheTs;
        return "主屏镜像：运行中 " + width + "x" + height + "，缓存帧龄 " + age + "ms";
    }
}
