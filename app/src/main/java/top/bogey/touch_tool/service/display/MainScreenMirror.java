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
    /** 备用副本池（#2）：闲时预 copy 好的缓存副本，取图直接交出去，免 10-20ms 现场拷贝。
     *  261221 扩容 1→8：并行 10 分支 1 领队 9 领副本，池容量不足时池空分支锁内现场
     *  copy 且多路拷贝互抢内存带宽（单路被拖到 ~100ms）。 */
    private static final int SPARE_MAX = 8;
    /** 闲时收缩（_40）：30 秒无人取图就把池子缩到 2 张——8 张全帧 ≈80MB 白占 Native 堆，
     *  是「跑完任务强杀后台才流畅」的主因之一。保留 2 张防刚恢复任务时的冷启动拷贝。 */
    private static final int SPARE_IDLE_KEEP = 2;
    private static final long SPARE_IDLE_MS = 30_000L;
    private static final java.util.ArrayList<Bitmap> spares = new java.util.ArrayList<>();
    /** 副本池闲时收缩巡检（_40）：镜像运行期间每 10 秒自检一次，stop 时统一 removeCallbacks */
    private static final Runnable spareShrinkTask = new Runnable() {
        @Override
        public void run() {
            shrinkSparesIfIdle();
            Handler h = frameHandler;
            if (running && h != null) h.postDelayed(this, 10_000L);
        }
    };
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

    /** 批次单飞（#①，261221）：并发取图合并——首个分支真实 acquire（领队），
     *  其余分支跳过 acquire 直取副本池。10 个分支识的是同一时刻同一块屏，各做一次
     *  12.8MB 全帧拷贝纯属浪费；合并后批次内只有领队一次真实取帧。
     *  窗长 400ms：261221 实测分支错峰启动 ~120ms + 每分支连跑两张识图卡（第二轮
     *  起始 ~+110ms，末端 ~290ms），150ms 窗外全部跌回领队真取、十路拷贝互抢内存带宽
     *  （单路 90-110ms）。副本内容新鲜度由心跳节拍（全速 500ms）兜底，与窗长无关。 */
    private static final long BATCH_WINDOW_MS = 400L;
    private static volatile long batchLeadTs = 0;
    /** 最近一批次共享份数（诊断用）：领队后有多少分支走了副本池。 */
    public static volatile int lastBatchShared = 0;

    /** 共享批次帧（261222）：领队取到的独占新帧作为只读对象直接共享给同批 joiner，零拷贝。
     *  纪律与录屏通道一致（getScreenShotByCapture 窗内共享同一缓存位图多年无事故）：
     *  前提 = 调用方只读、不 recycle、不改写。该对象永不进 cache、永不与 heartBitmap 混用。 */
    private static volatile Bitmap batchFrame = null;
    private static volatile long batchFrameTs = 0;
    /// 共享批次帧换代计数：领队每次 acquire 新帧时递增。
    /// 配合金字塔粗筛的同帧缩图缓存——令牌相同 ⇒ 帧内容相同（batchFrame 换代必换新实例，
    /// 旧实例只读不擦写；副本池副本/heartBitmap 复用擦写实例拿不到令牌，不参与缓存）
    private static volatile long frameEpoch = 0;

    /** 共享批次帧令牌：只有当前 batchFrame 有效；其他来源（副本池副本、heartBitmap 等
     *  可能同实例换内容的帧）返回 0，调用方按「不可缓存」处理 */
    public static long frameTokenOf(Bitmap frame) {
        return frame != null && frame == batchFrame ? frameEpoch : 0L;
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

            // 缓冲 4 张：镜像合成节奏快（60fps）时 3 张易在取图/心跳交汇瞬间打满队列丢帧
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
            cache = null;
            cacheTs = 0;
            lastCopyTs = 0;
            batchLeadTs = 0;
            startedAtMs = SystemClock.elapsedRealtime();
            lastImageTsNs = 0;
            newFrameCount = 0;
            lastNewFrameAtMs = startedAtMs;
            minDiffNs = Long.MAX_VALUE;
            lastFrameLatencyMs = -1;
            frozenSkipped = false;
            lastMiRetryAtMs = 0;
            batchFrame = null;
            batchFrameTs = 0;
            lastBatchShared = 0;
            lastError = "";
            top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "启动", width + "x" + height);
            // 副本池闲时收缩巡检（_40）：每 10 秒自检，30 秒无人取图缩池还内存
            frameHandler.postDelayed(spareShrinkTask, 10_000L);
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
            if (frameHandler != null) frameHandler.removeCallbacks(spareShrinkTask);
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
            for (Bitmap b : spares) {
                if (b != null && !b.isRecycled()) b.recycle();
            }
            spares.clear();
            heartBitmap = null;
        }
        // 共享批次帧不 recycle：可能有分支还在只读使用，交给 GC 兜底
        batchFrame = null;
        batchFrameTs = 0;
    }

    /** 心跳路径：ImageReader 回调线程。动态节拍拷贝进缓存，其余排水防缓冲堵死。 */
    private static void onImageAvailable(ImageReader r) {
        try {
            Image image = r.acquireLatestImage();
            if (image == null) return;
            noteImageTs(image);
            long now = SystemClock.elapsedRealtime();
            // #3 自适应节拍（2247 收紧）：有人取图 → 100ms 拷贝节拍。原 500ms 节拍下，
            // 领队 acquireLatestImage 与本监听器赛跑——动画期间帧一到就被监听器拿走，
            // 未到节拍的帧被直接 close 丢弃，领队大概率 acquire 到 null 而回退
            // 500ms~2000ms 前的旧缓存，表现为截图明显滞后。收紧到 100ms 后缓存
            // 最坏落后 100ms；长时间无人取图 → 2000ms 省电（静止画面缓存内容即当前画面）
            long throttle = (now - lastFetchTs < 5000L) ? 100L : 2000L;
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
            // _40 修正：心跳不再补货副本池——原「闲时预 copy」设计会每 0.5~2s 把池子
            // 补回 8 张（~80MB），与闲时收缩直接打架（收缩刚释放，心跳立刻重造）。
            // 补货只跟取图走：take 后 refillSpare 补满，空闲收缩到 2 张保持不变。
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

    /** 闲时预 copy 备用副本（#2 后半）：取图方拿走一份后立刻补货，不占取图线程。补到 SPARE_MAX 份。 */
    private static void refillSpare() {
        Handler h = frameHandler;
        if (h == null) return;
        h.post(() -> {
            synchronized (frameLock) {
                if (cache == null || cache.isRecycled()) return;
                while (spares.size() < SPARE_MAX) {
                    try {
                        Bitmap copy = cache.copy(Bitmap.Config.ARGB_8888, false);
                        if (copy == null) break;
                        spares.add(copy);
                    } catch (Throwable ignored) {
                        break;
                    }
                }
            }
        });
    }

    /** 闲时收缩（_40）：30 秒无人取图（上次任务取图已远）时把副本池缩到 SPARE_IDLE_KEEP 张，
     *  释放的多余 Bitmap 直接 recycle 还内存；下次取图 refillSpare 自动补回满员。
     *  仅在镜像帧线程的 spareShrinkTask 巡检里调用，无并发触发点。 */
    private static void shrinkSparesIfIdle() {
        Handler h = frameHandler;
        if (h == null) return;
        h.post(() -> {
            synchronized (frameLock) {
                if (!running) return;
                long now = SystemClock.elapsedRealtime();
                long idle = now - lastFetchTs;
                if (idle < SPARE_IDLE_MS) {
                    // 行车记录仪：把每次巡检的判定写进日志，空闲不达标也留痕（前 10 次防刷屏）
                    if (shrinkLogCount < 10 && spares.size() > SPARE_IDLE_KEEP) {
                        shrinkLogCount++;
                        top.bogey.touch_tool.utils.AppLog.add("副本池巡检", "未收缩",
                                "空闲 " + idle / 1000 + "s（阈值 30s），池 " + spares.size() + " 张");
                    }
                    return;
                }
                while (spares.size() > SPARE_IDLE_KEEP) {
                    Bitmap b = spares.remove(spares.size() - 1);
                    if (b != null && !b.isRecycled()) b.recycle();
                }
                top.bogey.touch_tool.utils.AppLog.add("副本池巡检", "已收缩",
                        "空闲 " + idle / 1000 + "s，池余 " + spares.size() + " 张");
            }
        });
    }

    private static int shrinkLogCount = 0;

    /** 从副本池领一份（须持 frameLock），池空返回 null。 */
    private static Bitmap takeSpareLocked() {
        while (!spares.isEmpty()) {
            Bitmap b = spares.remove(spares.size() - 1);
            if (b != null && !b.isRecycled()) return b;
        }
        return null;
    }

    /** 内存诊断：当前副本池存量（张数），供工具页「内存诊断」卡展示 */
    public static int sparesCount() {
        synchronized (frameLock) {
            int n = 0;
            for (Bitmap b : spares) {
                if (b != null && !b.isRecycled()) n++;
            }
            return n;
        }
    }

    /** 内存诊断：镜像是否在运行 + 上次取图距今秒数（收缩判定数据源，-1=从未取图） */
    public static String diagState() {
        if (!running) return "未运行";
        long idle = lastFetchTs == 0 ? -1 : (SystemClock.elapsedRealtime() - lastFetchTs) / 1000;
        return "运行中，上次取图 " + (idle < 0 ? "从未" : idle + "s 前");
    }

    /** 内存诊断（_52）：镜像帧内存估算（最新帧 + 副本池 + 心跳复用位图，字节） */
    public static long frameBytes() {
        long b = 0;
        synchronized (frameLock) {
            if (cache != null && !cache.isRecycled()) b += (long) cache.getRowBytes() * cache.getHeight();
            for (Bitmap s : spares) {
                if (s != null && !s.isRecycled()) b += (long) s.getRowBytes() * s.getHeight();
            }
        }
        Bitmap hb = heartBitmap;
        if (hb != null && !hb.isRecycled()) b += (long) hb.getRowBytes() * hb.getHeight();
        return b;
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
    /** 帧龄（ms，诊断用 2247）：最近一次真实 acquire 的 Image 时间戳与当前墙钟差，
     *  反映镜像合成链路的真实端到端延迟。-1=从未取到带时间戳的帧。 */
    public static volatile long lastFrameLatencyMs = -1;
    // ===== 冻结检测（2249）：实测部分 ROM 对 shell 镜像虚拟屏只合成一帧就停——
    // 之后取回的全是启动瞬间的旧画面（时间戳恒定不变），越晚取滞后越大。
    // 以「是否收到过内容变化的新帧」判定：启动 5 秒后新帧计数仍 <=1 即冻结，
    // 智能取图链路跳过镜像落到下一通道。
    private static long startedAtMs = 0;
    private static long lastImageTsNs = 0;
    private static int newFrameCount = 0;
    /** 是否已观察到冻结（仅记录，不干预取图）。 */
    public static volatile boolean frozenSkipped = false;
    // 时钟偏移补偿（2249）：部分 ROM 的 Image 时间戳时钟基准与 elapsedRealtimeNanos
    // 差一个固定偏移。帧龄 = diff - min(diff)（diff 的历史最小值即纯时钟偏移）。
    private static long minDiffNs = Long.MAX_VALUE;

    /** 记录 Image 时间戳并更新帧龄（差值补偿法）；新内容帧计数供冻结检测。 */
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
            lastFrameLatencyMs = minDiffNs == Long.MAX_VALUE ? -1
                    : Math.max(0, (diff - minDiffNs) / 1_000_000L);
        } catch (Throwable ignored) {
        }
    }
    private static long lastNewFrameAtMs = 0;
    /** 上次 MIUI 可见性重试时间（2251，限流 2s 一次）。 */
    private static long lastMiRetryAtMs = 0;

    /**
     * 任务取图入口（261221 并发优化版）：
     *  #① 批次单飞——150ms 窗口内第一个调用者做真实 acquire（领队），后续调用者跳过
     *      acquire 直取副本池，避免并行分支各自做 12.8MB 全帧拷贝 + 互抢 ImageReader 缓冲；
     *  #③ 帧龄跳过——缓存帧龄 <50ms（心跳刚拷过，画面极新）时也优先副本池，
     *      减少 acquireLatestImage 与心跳回调的缓冲争抢；
     *  其余情况领队 acquire 最新帧（内容有变化时才有新缓冲），拿不到回退缓存副本。
     * 返回 null 表示镜像里没有任何可用帧（刚启动/主屏静止且无缓存）。
     */
    public static Bitmap getLatestMainFrame() {
        long t0 = SystemClock.elapsedRealtime();
        lastFetchTs = t0; // #3：有人取图，心跳恢复全速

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

        // 共享批次帧（#⓪，默认开）：领队新帧只读共享，joiner 零拷贝。
        // 2246：joiner 只复用帧龄 <120ms 的共享帧；批次内但帧已超龄时不再跟随
        // （原先 batchJoin 一律跟随，最坏拿 400ms 前的旧帧导致截图滞后），转为领队真实 acquire。
        // 开关回退：关掉时 joiner 走副本池独占副本（261221 行为）
        boolean sharedOn = top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_MIRROR_SHARED_FRAME.get();
        Bitmap shared = sharedOn ? batchFrame : null;
        boolean batchJoin = t0 - batchLeadTs < BATCH_WINDOW_MS;
        if (shared != null && !shared.isRecycled() && t0 - batchFrameTs < 120L) {
            lastBatchShared = lastBatchShared + 1;
            lastFetchCost = SystemClock.elapsedRealtime() - t0;
            return shared;
        }
        if (!batchJoin) {
            lastBatchShared = 0;
        }

        if (!batchJoin) {
            batchLeadTs = t0;
        }
        try {
            Image image = reader.acquireLatestImage();
            if (image != null) {
                noteImageTs(image);
                long now = SystemClock.elapsedRealtime();
                lastCopyTs = now;
                Bitmap fresh = toSoftwareBitmap(image);
                image.close();
                if (fresh != null) {
                    // 领队：新帧自己返回（作为共享批次帧，同批 joiner 零拷贝直用），
                    // 同时 copy 一份入缓存并立即补货副本池（关共享开关时的回退通道）。
                    // 缓存不能直接引用 fresh：心跳纪律要求 cache 与外发对象隔离
                    frameEpoch++;
                    batchFrame = fresh;
                    batchFrameTs = now;
                    Bitmap cacheCopy = fresh.copy(Bitmap.Config.ARGB_8888, false);
                    if (cacheCopy != null) {
                        synchronized (frameLock) {
                            cache = cacheCopy;
                            cacheTs = now;
                        }
                        refillSpare();
                    }
                    lastFetchCost = SystemClock.elapsedRealtime() - t0;
                    return fresh;
                }
            }
        } catch (Throwable ignored) {
        }

        return takeSpareFrame(t0);
    }

    /** 副本池取帧 + 池空锁内现场 copy 兜底（同时触发后台补货）。 */
    private static Bitmap takeSpareFrame(long t0) {
        Bitmap result = null;
        synchronized (frameLock) {
            if (cache != null && !cache.isRecycled()) {
                result = takeSpareLocked();
                if (result == null) {
                    result = cache.copy(Bitmap.Config.ARGB_8888, false);
                }
                refillSpare();
            }
        }
        lastFetchCost = SystemClock.elapsedRealtime() - t0;
        return result;
    }

    public static String diagSnapshot() {
        if (!running) return "主屏镜像：未运行" + (lastError.isEmpty() ? "" : "（" + lastError + "）");
        if (cacheTs == 0) return "主屏镜像：运行中 " + width + "x" + height + "，从未收到帧";
        long age = SystemClock.elapsedRealtime() - cacheTs;
        return "主屏镜像：运行中 " + width + "x" + height + "，缓存帧龄 " + age + "ms，镜像帧龄 " + lastFrameLatencyMs
                + "ms，上次批次共享 " + lastBatchShared + " 份";
    }
}
