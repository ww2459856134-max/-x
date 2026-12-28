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
 * 主屏镜像截图：Shizuku shell 进程里用 SurfaceControl/DisplayControl 把默认屏合成内容
 * 投到本进程的 ImageReader（scrcpy 同款原理），任务识别取图的最快来源——无弹窗、无频控。
 * 链路位置：主屏镜像帧 → 录屏帧 → shell screencap → 无障碍截屏 → null。
 *
 * 帧分发（2258 重做：事件驱动的最新帧信箱）：
 *  - 只保留一个核心对象：最新只读帧快照（不可变 Bitmap + generation），所有消费者共享
 *  - 监听线程按需拷贝：有等待者/取图活跃时发布快照，无人关心时 acquire 后直接 close 丢弃，
 *    不再有心跳节流、副本池和批次共享——杜绝「取回曾经拷贝过的旧帧」
 *  - 同步取图与监听线程统一协调：取图方不再 acquire（此前两边抢同一个 ImageReader 队列，
 *    监听器把新帧拿走后取图方只能回退旧缓存——截图滞后的主因），改为等监听器发布新帧
 *  - 诊断按实际返回的那张帧记录：lastFrameLatencyMs 来自快照发布时刻，不再被丢弃帧刷新误报
 *  - 真实新帧受 VSYNC 限制（60Hz≈16.7ms/帧）：合理目标是「屏幕变化到拿到可识别位图几十 ms」，
 *    个位数 ms 只是命中已发布快照的耗时，不是实时截屏指标
 */
public class MainScreenMirror {
    private static volatile boolean running = false;
    private static int width = 0, height = 0;
    private static ImageReader reader;
    private static HandlerThread frameThread;
    private static Handler frameHandler;
    private static final Object frameLock = new Object();
    private static String lastError = "";

    /** 最新帧信箱（2258）：当前快照，发布后内容永不擦写，消费者只读共享。 */
    static final class Snapshot {
        /** 2266：原始 Image 是主存储；Bitmap 只按需材料化（第一次需要 Bitmap 的消费者才付拷贝）。 */
        final RawImageRef raw;
        volatile Bitmap bitmap;
        final long generation;
        final long imageTsNs;
        final long publishedAtMs;
        /** 发布时刻按差值补偿法算好的帧龄（ms）——被丢弃的帧不会再刷掉它。 */
        final long latencyMs;
        Snapshot(RawImageRef raw, long generation, long imageTsNs, long publishedAtMs, long latencyMs) {
            this.raw = raw;
            this.generation = generation;
            this.imageTsNs = imageTsNs;
            this.publishedAtMs = publishedAtMs;
            this.latencyMs = latencyMs;
        }
    }
    private static volatile Snapshot snapshot;
    private static volatile long generation = 0;
    /** 尚未被取走的最新一帧 Image（frameLock 保护）：空闲时不拷贝也不丢，下一次取图零等待现拷。 */
    private static Image pendingImage;
    private static final class RawImageRef {
        final Image image;
        int refs = 1;
        boolean replaced = false;
        RawImageRef(Image image) { this.image = image; }
    }
    /** 2266：该原始帧的 Image→Bitmap 拷贝耗时（只统计真正发生材料化的次数）。 */
    public static volatile long lastMaterializeCostMs = -1;
    public static volatile long materializeCount = 0;
    /** 2266：给 native 识图借用当前快照同源 Image 的短期租约；用完必须 close。 */
    public static final class RawLease {
        final RawImageRef ref;
        public final ByteBuffer buffer;
        public final int width, height, pixelStride, rowStride;
        RawLease(RawImageRef ref, ByteBuffer buffer, int width, int height, int pixelStride, int rowStride) {
            this.ref = ref;
            this.buffer = buffer;
            this.width = width;
            this.height = height;
            this.pixelStride = pixelStride;
            this.rowStride = rowStride;
        }
        public void close() {
            releaseRawRef(ref);
        }
    }
    // ===== 2264：镜像也接上原生 RGBA 直拷 + Bitmap 复用池 + 耗时诊断 =====
    private static final Object bitmapPoolLock = new Object();
    private static final java.util.ArrayList<Bitmap> bitmapPool = new java.util.ArrayList<>();
    private static final java.util.WeakHashMap<Bitmap, Boolean> ownedBitmaps = new java.util.WeakHashMap<>();
    private static final int BITMAP_POOL_MAX = 2;
    private static int poolHits = 0, poolMisses = 0;
    public static volatile long lastCopyCostMs = -1;
    public static volatile boolean lastCopyFromPool = false;
    public static volatile int lastPoolSize = 0, lastPoolHits = 0, lastPoolMisses = 0;
    private static volatile int lastPixelStrideDiag = 0, lastRowStrideDiag = 0;
    /** 输入栅栏等待上限；超过后由智能取图链改走隐藏直采/其它通道。 */
    public static final long INPUT_BARRIER_TIMEOUT_MS = 180L;
    private static final long INPUT_BARRIER_STALE_MS = 1500L;
    /** 输入动作前 armed 的栅栏 token（-1=没有）；下一次取图等 generation 跨过它。 */
    private static volatile long inputBarrierToken = -1;
    private static volatile long inputBarrierAtMs = 0;

    /** 取图活跃窗口：窗口内监听器每帧都发布快照（供 latest 等新帧），超时回归纯排水模式。 */
    private static volatile long fetchActiveUntil = 0;
    /** 当前等待新帧的消费者数（frameLock 保护）：>0 时监听器立即发布最新帧。 */
    private static int waiterCount = 0;
    /** 发布上限 30fps：动画期防全速拷贝（60fps×12.8MB 分配压力），等待者最多等 2 帧拿到。 */
    private static final long COPY_MIN_INTERVAL_MS = 33L;
    private static long lastCopyTs = 0;
    /** 最近一次任务取图时间（诊断/活跃判定用）。 */
    private static volatile long lastFetchTs = 0;

    /** 旋转跟随（#1）：主屏宽高变化（横竖屏切换）时自动重建镜像。 */
    private static android.hardware.display.DisplayManager regDm;
    private static android.hardware.display.DisplayManager.DisplayListener rotListener;
    /**
     * 会话级黑名单：无帧看门狗触发过一次即判定本 ROM 不给 shell 虚拟屏合成内容，
     * 之后取图直接跳过镜像（不再反复建屏白等），进程重启才重置。
     */
    private static volatile boolean bannedForSession = false;

    /** 共享帧令牌兼容层：只有当前信箱快照有效（令牌相同 ⇒ 内容相同，实例唯一且只读）。 */
    public static long frameTokenOf(Bitmap frame) {
        Snapshot s = snapshot;
        return frame != null && s != null && frame == s.bitmap ? s.generation : 0L;
    }

    /** 2258 新增：输入动作（点击/滑动）后等待下一张内容帧。返回 null=超时（镜像可能停帧，
     *  调用方应回退直采/screencap，而不是拿越来越旧的缓存）。 */
    public static Bitmap awaitNewFrameAfter(long token, long timeoutMs) {
        Snapshot s = awaitSnapshotAfter(token, timeoutMs);
        return s == null ? null : s.bitmap;
    }

    /**
     * 输入动作前调用：下一次取图必须等到动作前快照之后发布的新帧（generation 增长）。
     * 网关等待 INPUT_BARRIER_TIMEOUT_MS；超时置 lastFetchWaitTimedOut 并返回当前最新
     * （调用方可据此转隐藏直采/其它通道）。目标为副屏的任务不 arm，避免误伤主屏取图。
     */
    public static void armInputBarrier() {
        try {
            if (top.bogey.touch_tool.bean.save.setting.SettingSaver.TARGET_DISPLAY_ID.get() > 0) return;
        } catch (Throwable ignored) {
        }
        synchronized (frameLock) {
            // 丢弃输入前留下的 pending，避免旧帧被当成动作后的新帧。
            closePendingLocked();
            lastCopyTs = 0;
            Snapshot s = snapshot;
            inputBarrierToken = s != null ? s.generation : generation;
            inputBarrierAtMs = SystemClock.elapsedRealtime();
            fetchActiveUntil = inputBarrierAtMs + 1000L;
        }
        // 录屏通道也同步 arm 输入栅栏：模式 1 或智能降级到录屏时，动作后的下一次取图同样等新帧。
        try {
            top.bogey.touch_tool.service.capture.CaptureService.armInputBarrier();
        } catch (Throwable ignored) {
        }
    }

    /** 建屏失败/无帧后调用：本会话不再尝试镜像（2257：ban 生效时打日志，失败原因显形）。 */
    public static synchronized void banForSession() {
        if (!bannedForSession && lastError != null && !lastError.isEmpty()) {
            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "会话禁用", lastError);
        }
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
        // 权限通道可在任务运行中被切换，两次 getInstance() 可能拿到不同实例，必须复用同一快照
        top.bogey.touch_tool.service.super_user.ISuperUser suCheck = SuperUser.getInstance();
        if (!(suCheck instanceof ShizukuSuperUser)) {
            lastError = "Shizuku 不可用";
            // 2257：失败原因显形（此前建屏失败完全静默，日志里查不到原因）
            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "启动失败", lastError);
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

            ImageReader newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
            ShizukuSuperUser su = (ShizukuSuperUser) suCheck; // 复用上方快照，避免二次 getInstance 竞态
            String err = su.createMainMirror(width, height, newReader.getSurface());
            if (err != null) {
                newReader.close();
                lastError = err;
                // 2257：失败原因显形——err 里已含 Shizuku 服务端完整 mirrorDiag（门控检测/DisplayControl 方法表/各路径结果）
                top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "启动失败", err);
                return err;
            }

            reader = newReader;
            frameThread = new HandlerThread("main-mirror");
            frameThread.start();
            frameHandler = new Handler(frameThread.getLooper());
            reader.setOnImageAvailableListener(MainScreenMirror::onImageAvailable, frameHandler);
            running = true;
            snapshot = null;
            generation = 0;
            lastCopyTs = 0;
            fetchActiveUntil = 0;
            waiterCount = 0;
            inputBarrierToken = -1;
            inputBarrierAtMs = 0;
            lastFetchWaitTimedOut = false;
            synchronized (frameLock) {
                closePendingLocked();
            }
            startedAtMs = SystemClock.elapsedRealtime();
            lastImageTsNs = 0;
            newFrameCount = 0;
            lastNewFrameAtMs = startedAtMs;
            minDiffNs = Long.MAX_VALUE;
            lastFrameLatencyMs = -1;
            frozenSkipped = false;
            lastMiRetryAtMs = 0;
            lastError = "";
            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "启动", width + "x" + height);
            // 无帧看门狗：建屏成功但 SurfaceFlinger 一直不合成（部分 ROM 拦截 shell 虚拟屏
            // 合成）时，2.5 秒后主动停掉并记错误，避免空跑占资源、让调用方明确回退
            frameHandler.postDelayed(() -> {
                if (running && snapshot == null) {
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
        // 快照 Bitmap 不 recycle：可能有消费者还在只读使用，交给 GC 兜底（与旧批次帧同纪律）
        synchronized (frameLock) {
            closePendingLocked();
            Snapshot old = snapshot;
            snapshot = null;
            if (old != null) {
                old.raw.replaced = true;
                releaseRawRefLocked(old.raw);
            }
            inputBarrierToken = -1;
            inputBarrierAtMs = 0;
            frameLock.notifyAll();
        }
        synchronized (bitmapPoolLock) {
            for (Bitmap b : bitmapPool) {
                try { if (!b.isRecycled()) b.recycle(); } catch (Throwable ignored) { }
            }
            bitmapPool.clear();
            ownedBitmaps.clear();
            lastPoolSize = 0;
        }
    }

    /**
     * 监听路径：ImageReader 回调线程。2266 raw-first：发布快照只登记原始 Image 引用，
     * 不再为每次新帧预拷贝 Bitmap；只有调用 getLatestMainFrame() 的旧消费者才在需要时材料化。
     */
    private static void onImageAvailable(ImageReader r) {
        try {
            Image image = r.acquireLatestImage();
            if (image == null) return;
            noteImageTs(image);
            long now = SystemClock.elapsedRealtime();
            synchronized (frameLock) {
                boolean hasWaiter = waiterCount > 0;
                boolean active = snapshot == null || now < fetchActiveUntil;
                if (!hasWaiter && !active) {
                    // 空闲：保存最新一帧等待下次取图现拷（替换更旧的 pending），不做定时拷贝。
                    closePendingLocked();
                    pendingImage = image;
                    frameLock.notifyAll();
                    return;
                }
                closePendingLocked();
                long tsNs = image.getTimestamp();
                publishRawLocked(image, tsNs, now);
                lastCopyTs = now;
            }
        } catch (Throwable ignored) {
        }
    }

    /** 必须在 frameLock 内调用。发布新只读原始帧快照并唤醒等待者；Bitmap 延迟到旧接口需要时生成。 */
    private static Snapshot publishRawLocked(Image image, long tsNs, long nowMs) {
        long diff = SystemClock.elapsedRealtimeNanos() - tsNs;
        long latency = minDiffNs == Long.MAX_VALUE ? -1
                : Math.max(0, (diff - minDiffNs) / 1_000_000L);
        generation++;
        RawImageRef ref = new RawImageRef(image); // refs=1，由快照持有
        Snapshot s = new Snapshot(ref, generation, tsNs, nowMs, latency);
        Snapshot old = snapshot;
        snapshot = s;
        if (old != null) {
            old.raw.replaced = true;
            releaseRawRefLocked(old.raw);
        }
        frameLock.notifyAll();
        return s;
    }

    private static void closePendingLocked() {
        if (pendingImage != null) {
            try { pendingImage.close(); } catch (Throwable ignored) { }
            pendingImage = null;
        }
    }

    /** 必须在 frameLock 内调用：被替换的旧快照 Image 若有租约，延迟到最后一个使用者释放再关。 */
    private static void releaseRawRefLocked(RawImageRef ref) {
        if (ref == null) return;
        ref.refs--;
        if (ref.refs <= 0 && ref.replaced) {
            try { ref.image.close(); } catch (Throwable ignored) { }
        }
    }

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
                lastCopyFromPool = false;
            } else {
                poolHits++;
                lastCopyFromPool = true;
            }
            ownedBitmaps.put(chosen, Boolean.TRUE);
            lastPoolHits = poolHits;
            lastPoolMisses = poolMisses;
            lastPoolSize = bitmapPool.size();
            return chosen;
        }
    }

    /** 截图两代缓存淘汰时调用：归还镜像创建的位图到镜像复用池；其它来源返回 false 由调用方 recycle。 */
    public static boolean recycleOrReuse(Bitmap bitmap) {
        if (bitmap == null) return true;
        synchronized (bitmapPoolLock) {
            if (!running || ownedBitmaps.remove(bitmap) == null) return false;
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

    private static void releaseOwnedUnused(Bitmap bitmap) {
        if (bitmap == null) return;
        if (!recycleOrReuse(bitmap)) {
            try { bitmap.recycle(); } catch (Throwable ignored) { }
        }
    }

    /** 必须在 frameLock 内调用：只有旧 Bitmap API 真需要像素时才做 Image→Bitmap 材料化。 */
    private static Bitmap materializeLocked(Snapshot s) {
        if (s == null) return null;
        Bitmap b = s.bitmap;
        if (b != null && !b.isRecycled()) return b;
        long c0 = SystemClock.elapsedRealtime();
        b = toSoftwareBitmap(s.raw.image);
        if (b != null) {
            s.bitmap = b;
            lastMaterializeCostMs = SystemClock.elapsedRealtime() - c0;
            lastCopyCostMs = lastMaterializeCostMs;
            materializeCount++;
        }
        return b;
    }

    /** 等待一张 generation > gen0 的新快照；超时返回 null（不回退旧帧）。 */
    private static Snapshot awaitSnapshotAfter(long gen0, long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (frameLock) {
            waiterCount++;
            try {
                while (true) {
                    Snapshot s = snapshot;
                    if (s != null && s.generation > gen0) {
                        // 调用方要的是 Bitmap（旧 API）：在锁内材料化，避免返回后快照被替换导致 raw 已关闭。
                        materializeLocked(s);
                        return s;
                    }
                    long remain = deadline - SystemClock.elapsedRealtime();
                    if (remain <= 0) return null;
                    try {
                        frameLock.wait(remain);
                    } catch (InterruptedException e) {
                        return null;
                    }
                }
            } finally {
                waiterCount--;
            }
        }
    }

    /** 内存诊断：旧副本池已随 2258 信箱化移除（恒 0），保留签名兼容外部诊断卡。 */
    public static int sparesCount() {
        return 0;
    }

    /** 内存诊断：镜像是否在运行 + 上次取图距今秒数（-1=从未取图） */
    public static String diagState() {
        if (!running) return "未运行";
        long idle = lastFetchTs == 0 ? -1 : (SystemClock.elapsedRealtime() - lastFetchTs) / 1000;
        return "运行中，上次取图 " + (idle < 0 ? "从未" : idle + "s 前");
    }

    /** 内存诊断（_52）：镜像帧内存估算（当前快照，字节） */
    public static long frameBytes() {
        Snapshot s = snapshot;
        if (s != null && s.bitmap != null && !s.bitmap.isRecycled()) {
            return (long) s.bitmap.getRowBytes() * s.bitmap.getHeight();
        }
        return 0;
    }

    /** Image(RGBA_8888) → 软件 ARGB 位图：2264 原生整块拷贝 + 复用池，只读共享。 */
    private static Bitmap toSoftwareBitmap(Image image) {
        Bitmap bitmap = null;
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer().order(ByteOrder.nativeOrder());
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int w = image.getWidth(), h = image.getHeight();
            lastPixelStrideDiag = pixelStride;
            lastRowStrideDiag = rowStride;
            int rowPadding = rowStride - pixelStride * w;
            bitmap = acquireOwnedBitmap(w, h);
            try {
                int rc = top.bogey.touch_tool.utils.DisplayUtil.nativeCopyRgbaToBitmap(
                        bitmap, buffer, w, h, pixelStride, rowStride);
                if (rc == 0) return bitmap;
            } catch (Throwable ignored) {
            }
            // native 兜底（极少走）：保持原 Java 路径
            buffer.rewind();
            if (rowPadding == 0) {
                bitmap.copyPixelsFromBuffer(buffer);
                return bitmap;
            }
            Bitmap wide = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
            wide.copyPixelsFromBuffer(buffer);
            Bitmap trimmed = Bitmap.createBitmap(wide, 0, 0, w, h);
            wide.recycle();
            releaseOwnedUnused(bitmap);
            bitmap = null;
            return trimmed;
        } catch (Throwable throwable) {
            if (bitmap != null) releaseOwnedUnused(bitmap);
            return null;
        }
    }

    /** 最近一次取图耗时（ms，诊断用）。 */
    public static volatile long lastFetchCost = 0;
    /** 本次取图在输入新帧栅栏上是否等到超时（智能模式据此尝试隐藏直采）。 */
    public static volatile boolean lastFetchWaitTimedOut = false;
    /** 帧龄（ms，诊断用）：最近一次**实际返回**的快照的帧龄（2258：不再被丢弃帧刷新误报）。 */
    public static volatile long lastFrameLatencyMs = -1;
    // ===== 冻结检测（2249）：实测部分 ROM 对 shell 镜像虚拟屏只合成一帧就停——
    // 之后取回的全是启动瞬间的旧画面（时间戳恒定不变），越晚取滞后越大。
    // 以「是否收到过内容变化的新帧」判定：启动 5 秒后新帧计数仍 <=1 即冻结。
    private static long startedAtMs = 0;
    private static long lastImageTsNs = 0;
    private static int newFrameCount = 0;
    /** 是否已观察到冻结（仅记录，不干预取图）。 */
    public static volatile boolean frozenSkipped = false;
    // 时钟偏移补偿（2249）：部分 ROM 的 Image 时间戳时钟基准与 elapsedRealtimeNanos
    // 差一个固定偏移。帧龄 = diff - min(diff)（diff 的历史最小值即纯时钟偏移）。
    private static long minDiffNs = Long.MAX_VALUE;

    /** 记录 Image 时间戳并更新冻结检测计数（差值补偿基准）；帧龄只在发布快照时算。 */
    private static void noteImageTs(Image image) {
        try {
            long ts = image.getTimestamp();
            if (ts == 0) return;
            if (ts != lastImageTsNs) {
                lastImageTsNs = ts;
                newFrameCount++;
                lastNewFrameAtMs = SystemClock.elapsedRealtime();
            }
            long diff = SystemClock.elapsedRealtimeNanos() - ts;
            if (diff >= 0 && diff < minDiffNs) minDiffNs = diff;
        } catch (Throwable ignored) {
        }
    }
    private static long lastNewFrameAtMs = 0;
    /** 上次 MIUI 可见性重试时间（2251，限流 2s 一次）。 */
    private static long lastMiRetryAtMs = 0;

    /**
     * 任务取图入口（2258 信箱版）：
     *  - 不再自己 acquire（旧版与监听器抢 ImageReader 队列，新帧被监听器拿走后只能回退旧缓存）
     *  - 先激活监听器发布窗口，再等一张比当前新的快照（画面有变化时立即到手）
     *  - 静止画面等不到新帧：当前快照内容即当前屏，直接返回（时间戳旧但内容新，非滞后）
     *  - 等待超时且无快照：返回 null，调用方按通道规则回退（绝不返回越来越旧的帧）
     * 返回的 Bitmap 是信箱快照本体：只读、不得 recycle、不得改写（多消费者共享同一实例）。
     */
    public static Bitmap getLatestMainFrame() {
        long t0 = SystemClock.elapsedRealtime();
        lastFetchTs = t0;
        lastFetchWaitTimedOut = false;

        // 冻结观察（2250，方案 C 诊断期）：只记录不干预。ROM 只合成一帧时这里会
        // 打一行观察日志，配合「启动诊断」的建屏路径一起发回来，用于精准修对应路径
        if (startedAtMs > 0 && t0 - startedAtMs > 5000L && newFrameCount <= 1 && !frozenSkipped) {
            frozenSkipped = true;
            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "冻结观察",
                    "启动 5s+ 仅收到 " + newFrameCount + " 个内容帧（仅记录，不干预）");
        }

        // HyperOS 可见性自愈（2251）：停帧 >1200ms 时重新标记镜像屏为可见（MIUI 门控解锁）。
        // 每 2s 最多一次，不跳过通道——标记生效后合成恢复，帧龄自动回落。
        if (startedAtMs > 0 && t0 - startedAtMs > 5000L
                && t0 - lastNewFrameAtMs > 1200L && t0 - lastMiRetryAtMs > 2000L) {
            lastMiRetryAtMs = t0;
            try {
                top.bogey.touch_tool.service.super_user.ISuperUser suR = SuperUser.getInstance();
                if (suR instanceof ShizukuSuperUser) {
                    String r = ((ShizukuSuperUser) suR).assertMainMirrorVisible();
                    top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "MIUI可见性",
                            "停帧 " + (t0 - lastNewFrameAtMs) + "ms 重试 → " + r);
                }
            } catch (Throwable ignored) {
            }
        }

        fetchActiveUntil = t0 + 1000L; // 激活监听器发布窗口

        // 输入后栅栏：必须等到动作前快照之后发布的新帧；等不到不回退旧帧，只标记超时。
        long barrier = inputBarrierToken;
        if (barrier >= 0 && t0 - inputBarrierAtMs > INPUT_BARRIER_STALE_MS) {
            inputBarrierToken = -1;
            inputBarrierAtMs = 0;
            barrier = -1;
        }
        if (barrier >= 0) {
            Snapshot fresh = snapshot;
            if (fresh == null || fresh.generation <= barrier) {
                long waitMs = inputBarrierAtMs + INPUT_BARRIER_TIMEOUT_MS - SystemClock.elapsedRealtime();
                fresh = waitMs > 0 ? awaitSnapshotAfter(barrier, waitMs) : null;
            }
            inputBarrierToken = -1;
            inputBarrierAtMs = 0;
            Snapshot out = fresh != null ? fresh : snapshot;
            if (fresh == null) lastFetchWaitTimedOut = true;
            Bitmap outBmp = fresh != null ? fresh.bitmap : null;
            if (outBmp == null) {
                synchronized (frameLock) {
                    outBmp = materializeLocked(snapshot);
                }
            }
            lastFrameLatencyMs = out != null ? out.latencyMs : -1;
            lastFetchCost = SystemClock.elapsedRealtime() - t0;
            return outBmp;
        }

        // 普通取图：raw-first。pending 只发布为原始快照，不预先拷贝 Bitmap；
        // 只有这个返回 Bitmap 的旧接口才在锁内按需材料化（raw 找色/模板不会走到这里）。
        synchronized (frameLock) {
            if (pendingImage != null) {
                Image p = pendingImage;
                pendingImage = null;
                long tsNs = 0;
                try { tsNs = p.getTimestamp(); } catch (Throwable ignored) { }
                long now = SystemClock.elapsedRealtime();
                lastCopyTs = now;
                Snapshot s = publishRawLocked(p, tsNs, now);
                Bitmap bmp = materializeLocked(s);
                lastFrameLatencyMs = s.latencyMs;
                lastFetchCost = SystemClock.elapsedRealtime() - t0;
                return bmp;
            }
            Snapshot cur = snapshot;
            if (cur != null) {
                Bitmap bmp = materializeLocked(cur);
                lastFrameLatencyMs = cur.latencyMs;
                lastFetchCost = SystemClock.elapsedRealtime() - t0;
                return bmp;
            }
        }
        // 极早期冷启动（刚建屏还没收到第一帧）：短暂等首帧，之后绝不再等。
        Snapshot first = awaitSnapshotAfter(0, 300L);
        if (first != null) {
            lastFrameLatencyMs = first.latencyMs;
            lastFetchCost = SystemClock.elapsedRealtime() - t0;
            return first.bitmap;
        }
        lastFetchCost = SystemClock.elapsedRealtime() - t0;
        return null;
    }

    private static void releaseRawRef(RawImageRef ref) {
        if (ref == null) return;
        synchronized (frameLock) {
            ref.refs--;
            if (ref.refs <= 0 && ref.replaced) {
                try { ref.image.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 2266：给定主屏镜像当前快照 Bitmap，借用与它同源、同内容的原始 RGBA Image。
     * 返回 null 表示该 Bitmap 不是当前镜像快照（可能是旧缓存/录屏/无障碍/裁剪副本），
     * 调用方继续走原 Bitmap 路径。必须保证 Bitmap 与该快照 raw Image 内容一致才返回。
     */
    public static RawLease leaseRawForBitmap(Bitmap bitmap) {
        if (bitmap == null) return null;
        synchronized (frameLock) {
            Snapshot s = snapshot;
            if (s == null || s.bitmap != bitmap || s.raw == null) return null;
            Image img = s.raw.image;
            try {
                if (img.getFormat() != PixelFormat.RGBA_8888) return null;
                Image.Plane plane = img.getPlanes()[0];
                int pixelStride = plane.getPixelStride();
                if (pixelStride != 4) return null;
                s.raw.refs++;
                return new RawLease(s.raw, plane.getBuffer(), img.getWidth(), img.getHeight(),
                        pixelStride, plane.getRowStride());
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    /**
     * 2265：识图直读原始 Image（不经过 Bitmap）。只读租赁当前已发布同源 Image，原生 cv::Mat
     * 直接包住其 RGBA 指针找色；识别完成立即释放租约。返回 null 表示本通道当前不可用，
     * 调用方应回退普通 Bitmap 取图（不使用旧帧冒充）。
     */
    public static java.util.List<android.graphics.Rect> matchColorRaw(
            int color, android.graphics.Rect area, int similarity) {
        RawImageRef ref = null;
        boolean avoidedMaterialize = false;
        long t0 = SystemClock.elapsedRealtime();
        synchronized (frameLock) {
            if (pendingImage != null) {
                // raw 消费者直接发布原始帧，绝不为找色材料化 Bitmap。
                Image p = pendingImage;
                pendingImage = null;
                long tsNs = 0;
                try { tsNs = p.getTimestamp(); } catch (Throwable ignored) { }
                publishRawLocked(p, tsNs, SystemClock.elapsedRealtime());
            }
            Snapshot s = snapshot;
            if (s == null || s.raw == null) return null;
            ref = s.raw;
            ref.refs++;
            avoidedMaterialize = s.bitmap == null || s.bitmap.isRecycled();
            try {
                Image img = ref.image;
                if (img.getFormat() != PixelFormat.RGBA_8888) { releaseRawRefLocked(ref); return null; }
                Image.Plane plane = img.getPlanes()[0];
                int pixelStride = plane.getPixelStride();
                if (pixelStride != 4) { releaseRawRefLocked(ref); return null; }
                top.bogey.touch_tool.utils.ShotPerf.rawDirectUsed(img.getWidth(), img.getHeight(), avoidedMaterialize);
                // 在锁外识别：先确保引用计数，再释放锁。
            } catch (Throwable ignored) {
                releaseRawRefLocked(ref);
                return null;
            }
        }
        try {
            Image img = ref.image;
            Image.Plane plane = img.getPlanes()[0];
            int pixelStride = plane.getPixelStride();
            ByteBuffer buffer = plane.getBuffer();
            return top.bogey.touch_tool.utils.DisplayUtil.matchColorRaw(
                    buffer, img.getWidth(), img.getHeight(), pixelStride, plane.getRowStride(),
                    color, area, similarity);
        } catch (Throwable ignored) {
            return null;
        } finally {
            releaseRawRef(ref);
            lastFetchCost = SystemClock.elapsedRealtime() - t0;
        }
    }

    public static String diagSnapshot() {
        if (!running) return "主屏镜像：未运行" + (lastError.isEmpty() ? "" : "（" + lastError + "）");
        Snapshot s = snapshot;
        if (s == null) return "主屏镜像：运行中 " + width + "x" + height + "，从未收到帧";
        long age = SystemClock.elapsedRealtime() - s.publishedAtMs;
        return "主屏镜像：运行中 " + width + "x" + height + "，快照龄 " + age + "ms（generation "
                + s.generation + "），镜像帧龄 " + lastFrameLatencyMs + "ms｜拷贝 " + lastCopyCostMs
                + "ms｜stride=" + lastRowStrideDiag + "/" + lastPixelStrideDiag
                + "｜池 " + lastPoolSize + " 张，命中 " + lastPoolHits + "，新建 " + lastPoolMisses;
    }
}
