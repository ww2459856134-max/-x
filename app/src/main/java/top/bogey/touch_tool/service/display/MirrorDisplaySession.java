package top.bogey.touch_tool.service.display;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;

import top.bogey.touch_tool.service.super_user.ISuperUser;
import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;

/**
 * 真正的虚拟屏会话：在 shell 进程里用隐藏 API 建屏，画面经 ImageReader 回传。
 *
 * 与「overlay_display_devices」那套的区别是这块屏有可读的 Surface，
 * 所以能显示画面、也能被截帧；代价是需要 Shizuku 用户服务里跑反射代码。
 */
public class MirrorDisplaySession {
    public interface FrameListener {
        void onFrame(Bitmap bitmap, long timestampMs);

        void onError(String message);
    }

    /**
     * 只建“私有”屏：OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|TRUSTED|OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|TOUCH_FEEDBACK_DISABLED。
     * 不带 PUBLIC——带了会被系统当成可叠加显示，MIUI 上直接以“叠加视图”盖在主屏上。
     */
    private static final int BASE_FLAGS = 15560;
    private static final int PUBLIC_FLAG = 1;

    private static int baseFlags() {
        boolean isPublic = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_PUBLIC.get();
        return isPublic ? (BASE_FLAGS | PUBLIC_FLAG) : BASE_FLAGS;
    }

    /**
     * 建屏刷新率（app 进程内计算，随建屏请求传给 shell）。
     * 关键修复：此前在 shell 用户服务进程里就地取值，那个进程里主屏显示的是
     * LTPO 降频后的当前值（静止时 60），副屏被永久锁 60Hz——滑动卡顿的直接根源。
     * 默认取 app 进程读到的主屏 supportedModes 最高值（120）；
     * 实验开关 VD_REFRESH_HZ>0 时按指定值请求（144/165）——虚拟屏无物理面板，
     * DMS 生成模式时请求值是软约束，可能接受超主屏上限的值，回读校验为准。
     */
    private static float mainMaxRefreshRate() {
        int override = top.bogey.touch_tool.bean.save.setting.SettingSaver.VD_REFRESH_HZ.get();
        if (override >= 90) return override;
        float best = 60f;
        try {
            android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager)
                    top.bogey.touch_tool.MainApplication.getInstance()
                            .getSystemService(android.content.Context.DISPLAY_SERVICE);
            android.view.Display display = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            if (display != null) {
                for (android.view.Display.Mode mode : display.getSupportedModes()) {
                    if (mode.getRefreshRate() > best) best = mode.getRefreshRate();
                }
                if (display.getRefreshRate() > best) best = display.getRefreshRate();
            }
        } catch (Throwable ignored) {
        }
        return best;
    }
    private static final int FLAG_OWN_FOCUS = 16384;

    private ImageReader imageReader;
    private HandlerThread callbackThread;
    private int displayId = -1;
    private volatile boolean running = false;
    private long lastFrameTs = 0L;
    /** 上次快照拷贝时间：缓存拷贝与预览帧率解耦，恒 ≤10fps。 */
    private long lastCacheTs = 0L;
    private long lastAuxTs = 0L;
    private int frameCount = 0;
    private volatile FrameListener listener;
    /** 辅助监听（管理页缩略图等）：按 key 注册，收到的帧是独立软件拷贝，不影响主监听。 */
    private final java.util.Map<Integer, FrameListener> auxListeners = new java.util.concurrent.ConcurrentHashMap<>();

    /** 注册辅助帧监听（收独立拷贝，可与其他消费者并存）。 */
    public void setAuxListener(int key, FrameListener l) {
        if (l != null) auxListeners.put(key, l);
        else auxListeners.remove(key);
    }

    public void removeAuxListener(int key) {
        auxListeners.remove(key);
    }

    /** 缓存快照换新/取用的互斥锁：帧线程换新并回收旧帧，UI/截图线程拷贝取用，
     *  两边必须互斥——否则拷贝进行中旧帧被回收 → native use-after-free（同 261213 崩溃类）。 */
    private final Object cacheLock = new Object();

    /** 帧处理互斥锁：帧线程的取帧/分发与「按需取帧」（getLastFrame 的同步抓取）
     *  共用，防止 acquireLatestImage 跨线程并发消费。 */
    private final Object frameLock = new Object();

    /** 最近一帧缓存：供虚拟屏截图（任务目标屏路由）按需取用；帧位图由 GC 回收 */
    private volatile Bitmap lastFrameCache;
    /** aux（管理页缩略图）用的降采样帧缓存：只在 lastFrameCache 换新时重缩放（≤10fps），不再 15fps 重复缩放。 */
    private Bitmap auxScaled;
    private Bitmap auxScaledSrc;
    /** 静止检测：缩略帧哈希连续 20 个缓存周期（约 2 秒）不变 → 自适应降到 10fps 节能。 */
    private long lastStaticHash = Long.MIN_VALUE;
    private int staticStreak = 0;
    private volatile boolean adaptiveLowFps = false;

    /** 卡顿诊断：帧线程出帧间隔采样开关 + 样本池（诊断窗口期间收集，取完清空）。 */
    public volatile boolean diagCollectGaps = false;
    public final java.util.ArrayList<Integer> diagGapSamples = new java.util.ArrayList<>();
    public final java.util.ArrayList<Long> diagGapTs = new java.util.ArrayList<>();

    /** 松手缓存暂停：松手后短窗内跳过缓存快照拷贝/缩放——硬件位图回读 ~10ms 会
     *  抢占帧线程，恰逢应用 fling 启动的渲染 hitch 窗口，雪上加霜。缓存只服务
     *  任务截图路由，暂停几百毫秒无碍；预览直绘走 onFrame 不受影响。 */
    private volatile long cachePauseUntil = 0L;

    public void pauseCacheFor(long ms) {
        cachePauseUntil = android.os.SystemClock.elapsedRealtime() + ms;
    }

    public void clearGapSamples() {
        synchronized (diagGapSamples) {
            diagGapSamples.clear();
        }
        synchronized (diagGapTs) {
            diagGapTs.clear();
        }
    }

    public int getGapSampleCount() {
        synchronized (diagGapSamples) {
            return diagGapSamples.size();
        }
    }

    public int[] snapshotGapSamples() {
        synchronized (diagGapSamples) {
            int[] arr = new int[diagGapSamples.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = diagGapSamples.get(i);
            return arr;
        }
    }

    public long[] snapshotGapTs() {
        synchronized (diagGapTs) {
            long[] arr = new long[diagGapTs.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = diagGapTs.get(i);
            return arr;
        }
    }

    /** 画面静止检测（帧线程调用，软件缓存帧，纯 CPU）：哈希不变累计，变化即恢复全速。 */
    private void updateStatic(Bitmap snap) {
        try {
            if (snap == null || snap.isRecycled()) return;
            Bitmap small;
            try {
                small = Bitmap.createScaledBitmap(snap, 16, 32, false);
            } catch (Throwable ignored) {
                return;
            }
            long hash = 0;
            try {
                for (int y = 0; y < 32; y += 2) {
                    for (int x = 0; x < 16; x += 2) {
                        hash = hash * 31 + small.getPixel(x, y);
                    }
                }
            } finally {
                small.recycle();
            }
            if (hash == lastStaticHash) {
                if (++staticStreak >= 20 && !adaptiveLowFps) adaptiveLowFps = true;
            } else {
                lastStaticHash = hash;
                staticStreak = 0;
                adaptiveLowFps = false;
            }
        } catch (Throwable ignored) {
        }
    }
    /** 预览帧率上限，默认 12fps（ImageReader 路径每帧要拷一份 Bitmap）。 */
    private int maxFps = 30;

    /** 任务级自定义建屏刷新率（Hz，0=默认取主屏 supportedModes 最高值），start 前设置。 */
    private volatile float requestedRefreshHz = 0f;
    /** 任务级自定义帧率（fps，0=默认 120 合成提示），start 前设置。 */
    private volatile float requestedFrameRate = 0f;

    public void setRequestedRefreshHz(float hz) {
        this.requestedRefreshHz = hz;
    }

    public void setRequestedFrameRate(float fps) {
        this.requestedFrameRate = fps;
    }
    /** 是否用 HardwareBuffer 零拷贝出帧（API 29+）。 */
    private boolean hardwareBuffers = false;
    private Surface surface;
    /** ImageReader 的输出 Surface：直渲预览切换 Surface 后恢复用。 */
    private Surface readerSurface;
    private int width;
    private int height;
    private int dpi;

    public void setMaxFps(int fps) {
        this.maxFps = Math.max(1, fps);
    }

    /** AQ4：副屏独立帧率上限（0=不限）。作用于合成提示与预览/缓存节流。 */
    private volatile int fpsCap = 0;

    /** 设置本副屏帧率上限：同时提示合成器按该帧率跑，并约束预览/缓存节流。 */
    public void setFpsCap(int fps) {
        fpsCap = Math.max(0, fps);
        try {
            if (readerSurface != null && fpsCap > 0) {
                readerSurface.setFrameRate(fpsCap, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            }
        } catch (Throwable ignored) {
        }
    }

    public int getFpsCap() {
        return fpsCap;
    }

    /** 重新向合成器提示帧率：预览/悬浮窗接管、预览恢复时调用。
     *  setFrameRate 只是提示，MIUI 在省电策略/切换前台应用后会让 Surface 回落到
     *  低帧率合成组——滑动副屏应用时表现为预览帧率上不去。重发一次拉回 120。 */
    public void refreshFrameRateHint() {
        try {
            if (readerSurface != null) {
                float rate = fpsCap > 0 ? fpsCap : 120f;
                readerSurface.setFrameRate(rate, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            }
        } catch (Throwable ignored) {
        }
    }

    public void setFrameListener(FrameListener frameListener) {
        this.listener = frameListener;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getDpi() {
        return dpi;
    }

    public int getDisplayId() {
        return displayId;
    }

    public boolean isRunning() {
        return running;
    }

    public int getFrameCount() {
        return frameCount;
    }

    /** 帧率诊断计数：acquire 总次数 / 空手次数（源端没投帧）。 */
    private int acquireHitCount = 0;
    private int acquireNullCount = 0;
    /** 帧率诊断：出帧间隔统计（min/max，ms）——滑动中 min≈8ms 即 120 满速。 */
    private int diagIntervalMin = Integer.MAX_VALUE;
    private int diagIntervalMax = 0;
    private long diagLastFrameTs = 0L;

    public int getAcquireHitCount() {
        return acquireHitCount;
    }

    public int getAcquireNullCount() {
        return acquireNullCount;
    }

    public void resetAcquireStats() {
        acquireHitCount = 0;
        acquireNullCount = 0;
        diagIntervalMin = Integer.MAX_VALUE;
        diagIntervalMax = 0;
        diagLastFrameTs = 0L;
    }

    /** 出帧间隔 min/max（毫秒），无样本时 min=-1。 */
    public int getDiagIntervalMin() {
        return diagIntervalMin == Integer.MAX_VALUE ? -1 : diagIntervalMin;
    }

    public int getDiagIntervalMax() {
        return diagIntervalMax;
    }

    /** 当前生效帧率档位（预览=maxFps / 仅缩略图=3 / 挂机=2，受上限与静止降帧约束）。 */
    public int getEffectiveFps() {
        return currentEffectiveFps();
    }

    public boolean isAdaptiveLowFps() {
        return adaptiveLowFps;
    }

    public int getStaticStreak() {
        return staticStreak;
    }

    public boolean isHardwareBuffers() {
        return hardwareBuffers;
    }

    public int getMaxFps() {
        return maxFps;
    }

    public int getAuxListenerCount() {
        return auxListeners.size();
    }

    public int getDisplayWidth() {
        return width;
    }

    public int getDisplayHeight() {
        return height;
    }

    /** 会话侧帧率诊断快照（预览页「帧率诊断」用），多行文本。 */
    public String frameDiagSnapshot() {
        long now = android.os.SystemClock.elapsedRealtime();
        long sinceFrame = lastFrameTs > 0 ? now - lastFrameTs : -1;
        return String.format(java.util.Locale.US,
                "—— 会话配置 ——\n"
                        + "屏 #%d  %dx%d  硬件帧=%s\n"
                        + "预览档位上限 maxFps=%d  副屏帧率上限 fpsCap=%s\n"
                        + "当前生效档位 %d fps\n"
                        + "静止降帧=%s（连续不变 %d 周期，≥20 触发 → 压到 10fps）\n"
                        + "预览监听=%s  缩略图监听=%d 个\n"
                        + "帧线程总出帧 %d 帧  最后一帧距今 %s",
                displayId, width, height, hardwareBuffers ? "HardwareBuffer" : "软件拷贝",
                maxFps, fpsCap > 0 ? fpsCap + "fps" : "未设",
                currentEffectiveFps(),
                adaptiveLowFps ? "已触发" : "未触发", staticStreak,
                listener != null ? "已挂载" : "未挂载", auxListeners.size(),
                frameCount, sinceFrame < 0 ? "—" : sinceFrame + "ms");
    }

    /** ImageReader 输出 Surface（直渲预览退出时恢复输出用），未走 ImageReader 路径时为 null。 */
    public Surface getReaderSurface() {
        return readerSurface;
    }

    /**
     * 热替换虚拟屏输出 Surface：预览页 SurfaceTexture 直渲时切过去，退出时换回。
     * 返回空串表示成功。切换期间 ImageReader 不再出帧，listener 自动停摆；
     * 换回后帧自动恢复，无需重设 listener。
     */
    public String switchSurface(Surface target) {
        if (displayId <= 0) return "display 未创建";
        top.bogey.touch_tool.service.super_user.ISuperUser suCheck = SuperUser.getInstance();
        if (!(suCheck instanceof ShizukuSuperUser)) return "非 Shizuku 通道";
        return ((ShizukuSuperUser) suCheck).setVirtualDisplaySurface(displayId, target);
    }

    private Bitmap copySnapshot(Bitmap src) {
        return safeCopy(src);
    }

    /**
     * 硬件位图拷贝（静态复用）。SDK36 无 PixelCopy.Bitmap 源 API，仍走 Bitmap.copy——
     * 该调用同步等 RenderThread 回读完成后才返回（AOSP nativeCopy→HWUI Readback），
     * 因此调用方必须保证「拷完才回收」且同线程串行：拷贝与回收绝不能跨线程并发，
     * 否则 RenderThread 回读中源位图 SkImage 被销毁 → SIGABRT 'Pure virtual function
     * called'（dropbox 实录，copyHWBitmapInto 栈）。
     */
    public static Bitmap safeCopy(Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        try {
            return src.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 统一帧分发：主监听收原件（可 recycle），aux 监听收独立软件拷贝；
     * 有任何消费者存在时按 10fps 上限维护最近帧缓存（缩略图开局显示用），
     * 纯目标屏（无人观看）也照常维护缓存供截图路由。
     * C1：此前 start() 的回调副本漏掉 aux 分发与空检查放宽，管理页缩略图收不到新画面。
     */
    private void dispatchFrame(Bitmap bitmap, long now, boolean target) {
        if (bitmap == null || bitmap.isRecycled()) return;
        FrameListener current = listener;
        boolean anyConsumer = current != null || !auxListeners.isEmpty();
        // 缓存快照（10fps 节流）：必须在帧线程上同步拷贝、同步回收。
        // 崩溃实录：此前拷贝放 CACHE_POOL 后台线程，硬件帧的拷贝（RenderThread 回读）
        // 与回收跨线程并发，RenderThread 回读中源位图 SkImage 被回收销毁 →
        // SIGABRT 'Pure virtual function called'（copyHWBitmapInto 栈），进程连坐全灭
        //（无障碍掉线/Shizuku 断连/副屏清空全是进程死亡的连带后果）。
        // 收帧线程内「拷贝完成→立刻回收」严格串行，无任何并发窗口；
        // 10fps 节流下单次拷贝 ~10ms，不影响帧流，也不占 ImageReader 缓冲池
        if (anyConsumer || target) {
            boolean cachePaused = now < cachePauseUntil;
            // 任务目标屏维持 100ms 缓存（截图路由实时性）；
            // 纯预览（无任务）降到 2000ms——按需抓帧（getLastFrame 优先从 ImageReader 同步取）
            // 已兜底，拷贝只在静止/挂机段发生（交互期另有 pauseCacheFor 2500ms 暂停）
            if (!cachePaused && now - lastCacheTs >= (target ? 100L : 2000L)) {
                lastCacheTs = now;
                Bitmap snap = copySnapshot(bitmap);
                if (snap != null) {
                    // 换新与旧帧回收收进锁内：与 getLastFrame/getLastFrameScaled 的
                    // 拷贝取用互斥，拷贝中旧帧绝不会被回收（跨线程 native 竞态）
                    synchronized (cacheLock) {
                        Bitmap previous = lastFrameCache;
                        lastFrameCache = snap;
                        if (previous != null && previous != snap && !previous.isRecycled()) previous.recycle();
                    }
                    updateStatic(snap);
                }
            }
        }
        if (anyConsumer) {
            try {
                current.onFrame(bitmap, now);
            } catch (Throwable ignored) {
            }
            if (!auxListeners.isEmpty() && lastFrameCache != null && !lastFrameCache.isRecycled()) {
                // 辅助监听（管理页缩略图）独立限速 2fps——缩略图无需流畅，省持续缩放开销。
                // 降采样帧只在缓存换新时重做，同一个 auxScaled 位图复用下发——缩略图侧不回收，
                // 生命周期由本会话管理。软件源纯 CPU 缩放零风险
                if (now - lastAuxTs >= 500L) {
                    lastAuxTs = now;
                    if (auxScaled == null || auxScaled.isRecycled() || auxScaledSrc != lastFrameCache) {
                        Bitmap scaled = scaledSnapshot(lastFrameCache, 480);
                        if (scaled != null) {
                            // 换新不回收旧 auxScaled：它可能正被管理页 ImageView 绘制中，
                            // 后台线程回收会撞上 UI 线程 drawBitmap → 'trying to use a
                            // recycled bitmap'（崩溃实录 261213_2058）。0.5MB 小图交给 GC
                            auxScaled = scaled;
                            auxScaledSrc = lastFrameCache;
                        }
                    }
                    if (auxScaled != null && !auxScaled.isRecycled()) {
                        for (FrameListener aux : auxListeners.values()) {
                            try {
                                aux.onFrame(auxScaled, now);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }
        }
        // 帧位图统一回收：本方法内所有工作（监听直绘、缓存拷贝）均在本线程同步完成后
        // 才执行回收；缓冲即刻归还队列。绝不能把回收交给别的线程排队执行——60fps 下
        // 回收延迟会占满 ImageReader 缓冲池，虚拟屏整屏冻结（F1 版实测回归）。
        // 例外：软件路径的双缓冲位图不在此回收（否则下一帧被迫重建 12MB 位图，
        // 双缓冲复用失效），由 toBitmap 轮换覆写、releaseQuietly 交给 GC
        if (!bitmap.isRecycled() && bitmap != swBufA && bitmap != swBufB) bitmap.recycle();
    }

    /** 降采样快照：最长边 ≤ maxSide，省拷贝带宽；失败返回 null。
     *  硬件源必须先经 safeCopy 落成软件位图再缩放——createScaledBitmap 对硬件源
     *  是延后 GPU 采样源位图，源被当场回收就是又一个 native 崩溃点。 */
    private Bitmap scaledSnapshot(Bitmap src, int maxSide) {
        try {
            if (src == null || src.isRecycled()) return null;
            int w = src.getWidth(), h = src.getHeight();
            int longSide = Math.max(w, h);
            Bitmap soft = safeCopy(src);
            if (soft == null) return null;
            if (longSide <= maxSide) return soft;
            float ratio = maxSide / (float) longSide;
            Bitmap scaled = Bitmap.createScaledBitmap(soft,
                    Math.max(1, (int) (w * ratio)), Math.max(1, (int) (h * ratio)), true);
            if (scaled != soft) soft.recycle();
            return scaled;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 取最近一帧的拷贝（软件位图），调用方可安全持有/绘制。
     *  M3：优先按需从 ImageReader 同步抓最新帧（比缓存新，目标屏心跳只有 2fps，
     *  缓存可能滞后 500ms，截图路由需要新鲜画面）；抓取失败回退缓存拷贝。
     *  frameLock 内执行：与帧线程的取帧/分发串行，防跨线程并发消费 ImageReader。 */
    public Bitmap getLastFrame() {
        synchronized (frameLock) {
            Bitmap fresh = grabLatestFrame();
            if (fresh != null) return fresh;
            synchronized (cacheLock) {
                Bitmap b = lastFrameCache;
                if (b == null || b.isRecycled()) return null;
                return copySnapshot(b);
            }
        }
    }

    /** 从 ImageReader 直接取最新一帧并拷成软件位图；无新帧/失败返回 null。 */
    private Bitmap grabLatestFrame() {
        ImageReader reader = imageReader;
        if (reader == null || !running) return null;
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return null;
            Bitmap bitmap = hardwareBuffers ? wrapHardware(image) : toBitmap(image);
            if (bitmap == null) return null;
            frameCount++;
            Bitmap copy = copySnapshot(bitmap);
            if (bitmap != swBufA && bitmap != swBufB && !bitmap.isRecycled()) bitmap.recycle();
            return copy;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (image != null) image.close();
        }
    }

    /** 缩略图专用：返回缓存帧的降采样小图（≤maxSide，约 0.5MB），避免整帧 12MB 拷贝。 */
    public Bitmap getLastFrameScaled(int maxSide) {
        synchronized (cacheLock) {
            Bitmap b = lastFrameCache;
            if (b == null || b.isRecycled()) return null;
            return scaledSnapshot(b, maxSide);
        }
    }

    public long getLastFrameTs() {
        return lastFrameTs;
    }

    /**
     * 用外部 Surface 建屏（例如 TextureView 的 SurfaceTexture）。
     * 画面由系统直接渲染到这块 Surface，不经过 Bitmap 拷贝，帧率高得多。
     */
    public void startWithSurface(int width, int height, int dpi, Surface surface) {
        stop();
        this.width = width;
        this.height = height;
        this.dpi = dpi;
        this.surface = surface;
        if (!ShizukuVirtualDisplayManager.ensureShizuku(null)) {
            throw new IllegalStateException("Shizuku 未授权");
        }
        ISuperUser superUser = SuperUser.getInstance();
        if (!(superUser instanceof ShizukuSuperUser)) {
            throw new IllegalStateException("当前不是 Shizuku 通道");
        }
        int flags = baseFlags();
        if (android.os.Build.VERSION.SDK_INT >= 34) flags |= FLAG_OWN_FOCUS;
        try {
            // 提示合成器这块 Surface 期望 120Hz——此前 60Hz 提示会让 MIUI 把虚拟屏
            // 输出划进低帧率合成组，是滑动掉帧/刷新率上不去的直接原因之一
            surface.setFrameRate(120.0f, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
        } catch (Throwable ignored) {
        }
        int id = ((ShizukuSuperUser) superUser).createVirtualDisplay(width, height, dpi, flags, surface, mainMaxRefreshRate());
        if (id <= 0) {
            String reason = "";
            if (superUser instanceof ShizukuSuperUser shizuku) {
                reason = shizuku.getLastVirtualDisplayError();
            }
            throw new IllegalStateException("建屏失败 displayId=" + id + (reason.isEmpty() ? "" : "：" + reason));
        }
        this.displayId = id;
        this.running = true;
    }

    /** P1：帧处理调度器（Mika 式补帧）——来帧时不足间隔不丢帧，
     *  postDelayed 到下一个时间槽再取一次最新帧，节奏均匀不扔尾帧。 */
    private Handler frameHandler;
    private boolean framePending = false;
    private final Runnable frameProcessor = this::processLatestFrame;

    /** 按消费者情况算当前生效帧率：
     *  有主监听 → 预览档位；只有 aux（管理页缩略图）→ 3fps 足够；
     *  无人观看的目标屏 → 2fps 心跳维持缓存（此前 10fps 持续拷 12MB 帧，纯浪费）；
     *  静止检测只作用于预览路径（降到 10fps），心跳路径本来就是 2。
     */
    private int currentEffectiveFps() {
        int fps;
        if (listener != null) fps = maxFps;
        else if (!auxListeners.isEmpty()) fps = 3;
        else fps = 2;
        if (fpsCap > 0 && fpsCap < fps) fps = fpsCap;
        if (adaptiveLowFps) fps = Math.min(fps, 10);
        return Math.max(1, fps);
    }

    /** 帧线程的 Choreographer（帧线程有 Looper，可注册自己的 vsync 回调）。
     *  postDelayed 调度与主屏 vsync 不锁相：生产 ~9ms vs 消费 8.3ms 的拍频让
     *  TextureView 消费周期性跳帧（慢速惯性尾段的"卡住跳动"）。vsync 对齐后
     *  出帧与上屏消费 1:1 同拍，拍频消失。 */
    private volatile android.view.Choreographer vsyncChoreographer;
    private final android.view.Choreographer.FrameCallback frameVsyncCallback =
            new android.view.Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    processLatestFrame();
                }
            };

    private void scheduleFrameWork() {
        if (framePending || !running || frameHandler == null) return;
        // 单调毫秒时钟：currentTimeMillis 在部分设备粒度粗/会跳，wait 抖动会让
        // vsync 与 postDelayed 分支来回横跳，出帧节拍反而变差（实测回归 94%→67%）
        long now = android.os.SystemClock.elapsedRealtime();
        long minInterval = Math.round(1000.0 / currentEffectiveFps());
        long wait = Math.max(0L, lastFrameTs + minInterval - now);
        framePending = true;
        // 时间槽落进下一个 vsync（≤8ms）时走 vsync 对齐；低帧率档（心跳/缩略图）仍走 postDelayed
        android.view.Choreographer ch = vsyncChoreographer;
        if (wait <= 8L && ch != null) {
            ch.postFrameCallback(frameVsyncCallback);
        } else {
            frameHandler.postDelayed(frameProcessor, wait);
        }
    }

    /** 帧线程上取最新一帧并分发（两处 ImageReader 共用）。
     *  frameLock 内执行：与按需取帧（getLastFrame 同步抓取）串行。 */
    private void processLatestFrame() {
        framePending = false;
        synchronized (frameLock) {
            processLatestFrameLocked();
        }
    }

    private void processLatestFrameLocked() {
        ImageReader reader = imageReader;
        if (reader == null || !running) return;
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            // 帧率诊断：区分「源端投帧不足」和「我们调度/节流丢帧」
            if (image == null) {
                acquireNullCount++;
                if (!running) return;
            } else {
                acquireHitCount++;
            }
            if (image == null || !running) return;
            boolean target = ShizukuVirtualDisplayManager.isTaskTarget(displayId);
            if (listener == null && auxListeners.isEmpty() && !target) {
                // 没人看且非任务目标屏才直接丢弃；目标屏即使没开预览也要
                // 持续缓存最近帧供图像识别/截图路由使用（2fps 心跳）
                return;
            }
            long now = android.os.SystemClock.elapsedRealtime();
            int minInterval = 1000 / currentEffectiveFps();
            // 2ms 提前容差：vsync 对齐回调可能比时间槽早几毫秒，提前出帧保持 vsync 节拍
            if (now - lastFrameTs < minInterval - 2) {
                // P1：不丢帧——到下一个时间槽再取一次最新帧（acquireLatestImage 届时拿最新）
                if (frameHandler != null && running) {
                    framePending = true;
                    frameHandler.postDelayed(frameProcessor, Math.max(1L, lastFrameTs + minInterval - now));
                }
                return;
            }
            Bitmap bitmap = hardwareBuffers ? wrapHardware(image) : toBitmap(image);
            if (bitmap == null) return;
            frameCount++;
            // 帧率诊断：出帧间隔分布（帧线程取时间戳，开销可忽略）
            long diagNow = android.os.SystemClock.elapsedRealtime();
            int diagGap = diagLastFrameTs > 0 ? (int) (diagNow - diagLastFrameTs) : -1;
            if (diagGap > 0) {
                if (diagGap < diagIntervalMin) diagIntervalMin = diagGap;
                if (diagGap > diagIntervalMax) diagIntervalMax = diagGap;
                // 卡顿诊断：诊断窗口打开时收集每帧间隔样本（直方图用，最多 2000 个防膨胀）
                if (diagCollectGaps) {
                    synchronized (diagGapSamples) {
                        if (diagGapSamples.size() < 2000) {
                            diagGapSamples.add(diagGap);
                            diagGapTs.add(diagNow);
                        }
                    }
                }
            }
            diagLastFrameTs = diagNow;
            lastFrameTs = now;
            // 统一分发：主/辅监听 + 缓存（目标屏无人观看时也维护缓存）
            dispatchFrame(bitmap, now, target);
        } catch (Throwable throwable) {
            if (listener != null) listener.onError(String.valueOf(throwable));
        } finally {
            if (image != null) image.close();
        }
    }

    /** 建屏并开始收帧，必须在后台线程调用。 */
    public void start(int width, int height, int dpi, FrameListener frameListener) {
        stop();
        this.width = width;
        this.height = height;
        this.dpi = dpi;
        this.listener = frameListener;
        if (!ShizukuVirtualDisplayManager.ensureShizuku(null)) {
            if (listener != null) listener.onError("Shizuku 未授权");
            return;
        }
        ISuperUser superUser = SuperUser.getInstance();
        if (!(superUser instanceof ShizukuSuperUser)) {
            if (listener != null) listener.onError("当前不是 Shizuku 通道");
            return;
        }
        try {
            hardwareBuffers = android.os.Build.VERSION.SDK_INT >= 29;
            if (hardwareBuffers) {
                try {
                    // usage=USAGE_GPU_SAMPLED_IMAGE：帧可以直接包成硬件 Bitmap，省掉每帧 4MB 拷贝。
                    // maxImages=3：采集 1 + 在途 1 + 余量 1，12MB/帧少一块缓冲省 12MB 图形内存；
                    // F2 修复后帧当场回收归还队列，3 块足够不饿死合成器
                    imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3,
                            android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
                } catch (Throwable throwable) {
                    hardwareBuffers = false;
                }
            }
            if (imageReader == null) {
                imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            }
            Surface surface = imageReader.getSurface();
            readerSurface = surface;
            // #5：提示 SurfaceFlinger 合成帧率，避免被划进 60Hz 合成组；任务级配置优先
            float frameRate = requestedFrameRate > 0 ? requestedFrameRate : 120.0f;
            try {
                surface.setFrameRate(frameRate, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            } catch (Throwable ignored) {
            }
            callbackThread = new HandlerThread("vd-frames");
            callbackThread.start();
            frameHandler = new Handler(callbackThread.getLooper());
            // 帧线程上初始化自己的 Choreographer（Choreographer.getInstance 绑定当前线程 Looper）
            frameHandler.post(() -> {
                try {
                    vsyncChoreographer = android.view.Choreographer.getInstance();
                } catch (Throwable ignored) {
                    vsyncChoreographer = null;
                }
            });
            // #4：收帧线程提优先级，防主屏 UI 繁忙时被排后。
            int[] priorities = {android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY,
                    android.os.Process.THREAD_PRIORITY_DISPLAY,
                    android.os.Process.THREAD_PRIORITY_DEFAULT};
            for (int priority : priorities) {
                try {
                    android.os.Process.setThreadPriority(callbackThread.getThreadId(), priority);
                    break;
                } catch (Throwable ignored) {
                }
            }
            int flags = baseFlags();
            if (android.os.Build.VERSION.SDK_INT >= 34) flags |= FLAG_OWN_FOCUS;

            displayId = ((ShizukuSuperUser) superUser).createVirtualDisplay(width, height, dpi, flags, surface,
                    requestedRefreshHz >= 60f ? requestedRefreshHz : mainMaxRefreshRate());
            if (displayId <= 0) {
                String reason = ((ShizukuSuperUser) superUser).getLastVirtualDisplayError();
                releaseQuietly();
                if (listener != null) listener.onError("建屏失败 displayId=" + displayId + (reason == null || reason.isEmpty() ? "" : "：" + reason));
                throw new IllegalStateException("建屏失败 displayId=" + displayId
                        + (reason == null || reason.isEmpty() ? "" : "：" + reason));
            }
            running = true;
            frameCount = 0;

            imageReader.setOnImageAvailableListener(reader -> scheduleFrameWork(), frameHandler);
        } catch (Throwable throwable) {
            if (listener != null) listener.onError(String.valueOf(throwable));
            releaseQuietly();
        }
    }

    /**
     * AQ1：热改虚拟屏分辨率——虚拟屏尺寸跟随输出 Surface 的 buffer 尺寸，
     * 新建目标尺寸 ImageReader 后走 switchSurface 热替换即可，不销毁屏、应用不闪退。
     * DPI 无热改通道（建屏配置里固定），保持原值。必须在后台线程调用。
     * 返回空串表示成功，否则为错误信息。
     */
    public String resizeTo(int newW, int newH) {
        if (displayId <= 0 || !running) return "display 未创建";
        if (newW < 120 || newH < 120 || newW > 4096 || newH > 4096) return "分辨率超出范围";
        if (newW == width && newH == height) return "";
        ImageReader oldReader = imageReader;
        Surface oldReaderSurface = readerSurface;
        try {
            ImageReader newReader;
            boolean hw = android.os.Build.VERSION.SDK_INT >= 29;
            if (hw) {
                try {
                    newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 3,
                            android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
                } catch (Throwable throwable) {
                    hw = false;
                    newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2);
                }
            } else {
                newReader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2);
            }
            hardwareBuffers = hw;
            Surface newSurface = newReader.getSurface();
            try {
                newSurface.setFrameRate(fpsCap > 0 ? fpsCap : 120.0f, android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            } catch (Throwable ignored) {
            }
            String err = switchSurface(newSurface);
            if (err != null && !err.isEmpty()) {
                try {
                    newReader.close();
                } catch (Throwable ignored) {
                }
                return "热切换失败：" + err;
            }
            // M2：验证 ROM 是否让虚拟屏跟随新 Surface 尺寸——display metrics 更新是异步的，
            // 轮询最多 2 秒；始终不匹配说明该机型不跟随（分辨率没变但坐标基准已错），回滚
            boolean matched = false;
            for (int i = 0; i < 10 && running; i++) {
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException e) {
                    break;
                }
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                android.hardware.display.DisplayManager manager = (android.hardware.display.DisplayManager)
                        top.bogey.touch_tool.MainApplication.getInstance().getSystemService(android.content.Context.DISPLAY_SERVICE);
                android.view.Display display = manager == null ? null : manager.getDisplay(displayId);
                if (display == null) break;
                display.getRealMetrics(dm);
                if ((dm.widthPixels == newW && dm.heightPixels == newH)
                        || (dm.widthPixels == newH && dm.heightPixels == newW)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                // 回滚：切回旧 reader，引用还原，新 reader 退役
                switchSurface(oldReaderSurface);
                imageReader = oldReader;
                readerSurface = oldReaderSurface;
                try {
                    newReader.close();
                } catch (Throwable ignored) {
                }
                return "该机型不支持热调分辨率（display 尺寸未跟随），已回滚原分辨率";
            }
            // 切换成功：新 reader 接管监听，旧 reader 退役
            imageReader = newReader;
            readerSurface = newSurface;
            if (callbackThread != null) {
                newReader.setOnImageAvailableListener(reader -> scheduleFrameWork(), frameHandler);
            }
            width = newW;
            height = newH;
            try {
                if (oldReader != null) oldReader.close();
            } catch (Throwable ignored) {
            }
            frameCount = 0;
            return "";
        } catch (Throwable throwable) {
            // 失败回滚引用
            imageReader = oldReader;
            readerSurface = oldReaderSurface;
            return String.valueOf(throwable);
        }
    }

    /** 零拷贝：把 HardwareBuffer 直接包成 Bitmap，由 GPU 采样显示。 */
    private Bitmap wrapHardware(Image image) {
        try {
            android.hardware.HardwareBuffer buffer = image.getHardwareBuffer();
            if (buffer == null) return toBitmap(image);
            Bitmap bitmap = Bitmap.wrapHardwareBuffer(buffer, null);
            buffer.close();
            return bitmap;
        } catch (Throwable throwable) {
            return toBitmap(image);
        }
    }

    /** 软件帧双缓冲（帧线程专用）：轮换写入，消费者拿走一份后下一帧写另一份，
     *  被消费者 recycle 就地重建——稳态下零分配，消掉每帧 12MB createBitmap 的 GC 压力
     *  （借鉴 Mika AgentDisplay 的 fullFrame 复用）。 */
    private Bitmap swBufA;
    private Bitmap swBufB;
    private boolean swFlip = false;
    /** 末行不带行填充时垫底用的等长缓冲（复用，只在需要更大时重建）。 */
    private ByteBuffer swScratch;

    private Bitmap toBitmap(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int width = rowStride / pixelStride;
        int height = image.getHeight();
        int need = width * height * pixelStride;
        ByteBuffer src = buffer;
        // 末行可能不带填充：缓冲比整幅位图短，直接拷会越界——垫一份等长缓冲再拷（Mika 踩过的坑）
        if (buffer.remaining() < need) {
            if (swScratch == null || swScratch.capacity() < need) {
                swScratch = ByteBuffer.allocateDirect(need);
            }
            swScratch.clear();
            swScratch.put(buffer);
            while (swScratch.position() < need) swScratch.put((byte) 0);
            swScratch.flip();
            src = swScratch;
        }
        boolean useB = swFlip;
        swFlip = !swFlip;
        Bitmap b = useB ? swBufB : swBufA;
        if (b == null || b.isRecycled() || b.getWidth() != width || b.getHeight() != height) {
            b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            if (useB) swBufB = b;
            else swBufA = b;
        }
        src.rewind();
        b.copyPixelsFromBuffer(src);
        return b;
    }

    public void stop() {
        running = false;
        // 缓存帧只清引用不回收：stop 与帧线程在途帧（dispatchFrame 拷贝中）并发时，
        // 跨线程 recycle 会撞上正在进行的像素读 → native use-after-free（同 261213 类）。
        // 一帧 12MB 交给 GC，代价可忽略
        synchronized (cacheLock) {
            lastFrameCache = null;
            auxScaled = null;
            auxScaledSrc = null;
        }
        if (displayId > 0) {
            ISuperUser superUser = SuperUser.getInstance();
            if (superUser instanceof ShizukuSuperUser) {
                ((ShizukuSuperUser) superUser).releaseVirtualDisplay(displayId);
            }
            displayId = -1;
        }
        releaseQuietly();
        try {
            if (surface != null) {
                surface.release();
                surface = null;
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseQuietly() {
        try {
            if (imageReader != null) {
                imageReader.setOnImageAvailableListener(null, null);
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {
        }
        // 双缓冲只清引用不回收：quitSafely 前可能还有一帧在 toBitmap 像素拷贝中，
        // 跨线程 recycle 同样是 native 竞态（同 261213 类）。位图交给 GC
        swBufA = null;
        swBufB = null;
        swScratch = null;
        if (frameHandler != null) {
            frameHandler.removeCallbacks(frameProcessor);
            frameHandler = null;
        }
        // vsync 回调在帧线程上注销：线程即将退出，挂着的 vsync 回调不会再触发
        android.view.Choreographer ch = vsyncChoreographer;
        if (ch != null) {
            try {
                ch.removeFrameCallback(frameVsyncCallback);
            } catch (Throwable ignored) {
            }
            vsyncChoreographer = null;
        }
        framePending = false;
        try {
            if (callbackThread != null) {
                callbackThread.quitSafely();
                callbackThread = null;
            }
        } catch (Throwable ignored) {
        }
    }
}
