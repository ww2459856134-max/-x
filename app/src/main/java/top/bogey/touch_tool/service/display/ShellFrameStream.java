package top.bogey.touch_tool.service.display;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;

/**
 * 主屏 H.264 帧流：Shizuku 拉起常驻 `screenrecord --output-format=h264 -`，系统硬件
 * 编码器把主屏合成内容连续输出为 Annex-B 裸流（MIUI 未封 screenrecord 命令本身），
 * app 端 MediaCodec 硬解到 ImageReader（Surface 直渲 RGBA），取图即最新帧——
 * 无弹窗、无频控、帧率跟随主屏。区别于被封的 createDisplay/隐藏 API：这条路走的是
 * screenrecord 的系统录屏通道。screenrecord 单次上限 180 秒，EOF 后自动重启会话。
 */
public class ShellFrameStream {
    private static volatile boolean running = false;
    private static int width = 0, height = 0;
    private static ImageReader reader;
    private static HandlerThread frameThread;
    private static Handler frameHandler;
    private static MediaCodec decoder;
    private static InputStream streamIn;
    private static Thread feedThread;
    private static final Object frameLock = new Object();
    private static Bitmap cache;
    private static long cacheTs = 0;
    private static long lastCopyTs = 0;
    private static String lastError = "";
    // 分段探针：定位「无解码帧」卡在哪一环（读流/NAL 解析/AU 喂入/解码输出）
    private static volatile long statBytes = 0, statNal = 0, statAu = 0, statOut = 0;
    private static volatile String feedStage = "";
    private static volatile String probeHead = "";  // 流头部原始字节（hex），判断是否纯 Annex-B
    private static volatile String probeTypes = ""; // 前几个 NAL 类型序列
    private static volatile boolean bannedForSession = false;

    public static boolean isRunning() {
        return running;
    }

    public static boolean isBannedForSession() {
        return bannedForSession;
    }

    public static String getLastError() {
        return lastError;
    }

    public static synchronized void banForSession() {
        bannedForSession = true;
    }

    public static synchronized void resetBanForDiag() {
        bannedForSession = false;
        lastError = "";
    }

    /** 幂等启动。返回 null 成功，否则错误描述。 */
    public static synchronized String start() {
        if (running) return null;
        if (bannedForSession) {
            lastError = "本会话已判定不可用（无帧/失败过）";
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
            width = real.x;
            height = real.y;

            ImageReader newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
            frameThread = new HandlerThread("shell-h264");
            frameThread.start();
            frameHandler = new Handler(frameThread.getLooper());
            newReader.setOnImageAvailableListener(ShellFrameStream::onImageAvailable, frameHandler);
            reader = newReader;

            if (launch()) {
                running = true;
                cache = null;
                cacheTs = 0;
                lastCopyTs = 0;
                lastError = "";
                statBytes = statNal = statAu = statOut = 0;
                feedStage = "";
                probeHead = "";
                probeTypes = "";
                top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "启动", width + "x" + height);
                // 无帧看门狗：screenrecord 首帧要 1~3 秒（MIUI 更慢），8 秒仍无帧才判死回退
                frameHandler.postDelayed(() -> {
                    if (running && cacheTs == 0) {
                        lastError = "启动后 8 秒无解码帧";
                        bannedForSession = true;
                        top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "无帧停机", lastError);
                        stop();
                    }
                }, 8000L);
                return null;
            }
            cleanup();
            return lastError.isEmpty() ? "screenrecord 启动失败" : lastError;
        } catch (Throwable throwable) {
            lastError = String.valueOf(throwable);
            cleanup();
            return lastError;
        }
    }

    /** 拉起 screenrecord 进程并启动解码喂流线程。 */
    private static boolean launch() {
        String[] cmd = new String[]{"screenrecord", "--output-format=h264", "--time-limit", "180", "-"};
        if (!(SuperUser.getInstance() instanceof ShizukuSuperUser)) {
            lastError = "Shizuku 不可用";
            return false;
        }
        ShizukuSuperUser su = (ShizukuSuperUser) SuperUser.getInstance();
        android.os.ParcelFileDescriptor pfd = su.startProcessStream(cmd);
        if (pfd == null) {
            lastError = "拉起 screenrecord 失败: " + su.lastProcError;
            return false;
        }
        try {
            streamIn = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
        } catch (Throwable t) {
            lastError = "管道包装失败: " + t;
            su.stopProcessStream();
            return false;
        }
        if (streamIn == null) {
            lastError = "screenrecord 流为空";
            return false;
        }
        feedThread = new Thread(ShellFrameStream::feedLoop, "h264-feed");
        feedThread.setDaemon(true);
        feedThread.start();
        return true;
    }

    /** 读 stdout → Annex-B 分包 → 喂硬件解码器（Surface 直渲到 ImageReader）。 */
    private static void feedLoop() {
        ByteArrayOutputStream acc = new ByteArrayOutputStream(64 * 1024);
        ByteArrayOutputStream pendingAu = new ByteArrayOutputStream(64 * 1024);
        boolean prevVcl = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] chunk = new byte[16384];
        byte[] sps = null, pps = null;
        try (InputStream in = streamIn) {
            int n;
            boolean eof = false;
            while (running && !eof) {
                n = in.read(chunk);
                if (n < 0) {
                    eof = true;
                } else if (n > 0) {
                    statBytes += n;
                    if (probeHead.length() < 56) {
                        StringBuilder sb = new StringBuilder(probeHead);
                        for (int i = 0; i < n && probeHead.length() + 2 < 56; i++)
                            sb.append(String.format("%02X", chunk[i]));
                        probeHead = sb.toString();
                    }
                    acc.write(chunk, 0, n);
                    byte[] data = acc.toByteArray();
                    int pos = 0;
                    while (true) {
                        int sc = findStartCode(data, pos);
                        if (sc < 0) break;
                        int nalStart = sc + (data[sc + 2] == 1 ? 3 : 4);
                        int next = findStartCode(data, nalStart);
                        int nalEnd = next < 0 ? data.length : next;
                        if (next < 0 && nalEnd - nalStart < 2) break; // 半个 NAL，等下次
                        byte[] nal = new byte[nalEnd - nalStart];
                        System.arraycopy(data, nalStart, nal, 0, nal.length);
                        int type = nal[0] & 0x1F;
                        statNal++;
                        if (probeTypes.split(",").length <= 12) probeTypes = probeTypes + type + ",";
                        // 抓第一组 SPS/PPS：作为 csd 注入解码器（盲配分辨率很多机型静默不出帧）
                        if (type == 7 && sps == null) sps = nal;
                        if (type == 8 && pps == null && sps != null) pps = nal;
                        if (sps != null && pps != null && decoder == null && running) {
                            try {
                                createDecoder(sps, pps);
                            } catch (Throwable t) {
                                if (running) {
                                    lastError = "解码器创建失败: " + t;
                                    bannedForSession = true;
                                    top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "解码器失败", lastError);
                                    stop();
                                }
                                return;
                            }
                        }
                        if (type == 7) { // SPS：新帧边界
                            flushAu(pendingAu, info);
                            prevVcl = false;
                            pendingAu.write(data, sc, nal.length);
                        } else if (type == 8 || type == 6) { // PPS/SEI：跟随当前 AU
                            pendingAu.write(data, sc, nal.length);
                        } else if (type >= 1 && type <= 5) { // VCL
                            if (prevVcl) flushAu(pendingAu, info);
                            prevVcl = true;
                            pendingAu.write(data, sc, nal.length);
                        } else if (type == 9) { // AUD：帧边界
                            flushAu(pendingAu, info);
                            prevVcl = false;
                            pendingAu.write(data, sc, nal.length);
                        } else {
                            pendingAu.write(data, sc, nal.length);
                        }
                        pos = nalEnd;
                    }
                    if (pos > 0) {
                        byte[] rest = new byte[data.length - pos];
                        System.arraycopy(data, pos, rest, 0, rest.length);
                        acc.reset();
                        acc.write(rest, 0, rest.length);
                    }
                    feedStage = "读流 " + (statBytes / 1024) + "KB / NAL " + statNal + " / AU " + statAu + " / 解码输出 " + statOut;
                }
            }
            flushAu(pendingAu, info);
            // EOF：180 秒上限到，若会话仍在则自动重启
            if (running) {
                if (frameHandler != null) frameHandler.post(ShellFrameStream::restartSession);
            }
        } catch (Throwable t) {
            if (running) {
                lastError = "喂流中断: " + t;
                feedStage = "喂流中断(" + (statBytes / 1024) + "KB/NAL " + statNal + "): " + t;
                if (frameHandler != null) frameHandler.post(ShellFrameStream::restartSession);
            }
        }
    }

    private static void flushAu(ByteArrayOutputStream pendingAu, MediaCodec.BufferInfo info) {
        byte[] au = pendingAu.toByteArray();
        pendingAu.reset();
        if (au.length < 4 || decoder == null) return;
        try {
            // 拿不到 input buffer 时重试，避免 SPS/PPS/IDR 被丢导致黑屏到下一个 I 帧
            int idx = -1;
            for (int i = 0; i < 3 && idx < 0; i++) idx = decoder.dequeueInputBuffer(10_000);
            if (idx >= 0) {
                ByteBuffer in = decoder.getInputBuffer(idx);
                if (in != null) {
                    in.clear();
                    in.put(au);
                    decoder.queueInputBuffer(idx, 0, au.length, 0, 0);
                    statAu++;
                }
            }
            // 排水输出：Surface 模式直接 render，帧进 ImageReader
            while (true) {
                int o = decoder.dequeueOutputBuffer(info, 0);
                if (o == -2) { // INFO_OUTPUT_FORMAT_CHANGED：流的真实分辨率在这里
                    try {
                        MediaFormat of = decoder.getOutputFormat();
                        feedStage = "解码格式变更 " + of.getInteger(MediaFormat.KEY_WIDTH) + "x"
                                + of.getInteger(MediaFormat.KEY_HEIGHT) + "，输出 " + statOut;
                    } catch (Throwable ignored) {
                        feedStage = "解码格式变更，输出 " + statOut;
                    }
                    continue;
                }
                if (o < 0) break;
                decoder.releaseOutputBuffer(o, true);
                statOut++;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void createDecoder(byte[] sps, byte[] pps) throws Throwable {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        decoder.configure(format, reader.getSurface(), null, 0);
        decoder.start();
    }

    private static void releaseDecoder() {
        if (decoder != null) {
            try {
                decoder.stop();
            } catch (Throwable ignored) {
            }
            try {
                decoder.release();
            } catch (Throwable ignored) {
            }
            decoder = null;
        }
    }

    /** 180 秒 EOF 后重启会话（保留 ImageReader，重建进程与解码器）。 */
    private static synchronized void restartSession() {
        if (!running) return;
        releaseDecoder();

        synchronized (frameLock) {
            cache = null;
            cacheTs = 0;
        }
        if (launch()) {
            top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "重启", "180s 到期");
        } else {
            lastError = lastError.isEmpty() ? "重启失败" : lastError;
            bannedForSession = true;
            top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "重启失败停机", lastError);
            stop();
        }
    }

    /** 帧回调：1fps 心跳拷贝进缓存，其余排水。 */
    private static void onImageAvailable(ImageReader r) {
        try {
            Image image = r.acquireLatestImage();
            if (image == null) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastCopyTs < 1000L) {
                image.close();
                return;
            }
            lastCopyTs = now;
            Bitmap fresh = toSoftwareBitmap(image);
            image.close();
            if (fresh == null) return;
            synchronized (frameLock) {
                cache = fresh;
                cacheTs = SystemClock.elapsedRealtime();
            }
        } catch (Throwable ignored) {
        }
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
        } catch (Throwable t) {
            return null;
        }
    }

    /** 任务取图入口：优先同步 acquire 最新帧，否则回退 1 秒内缓存。 */
    public static Bitmap getLatestMainFrame() {
        if (!running || reader == null) return null;
        try {
            Image image = reader.acquireLatestImage();
            if (image != null) {
                Bitmap fresh = toSoftwareBitmap(image);
                image.close();
                if (fresh != null) {
                    synchronized (frameLock) {
                        cache = fresh;
                        cacheTs = SystemClock.elapsedRealtime();
                    }
                    return fresh;
                }
            }
        } catch (Throwable ignored) {
        }
        synchronized (frameLock) {
            if (cache != null && SystemClock.elapsedRealtime() - cacheTs < 1000L) return cache;
        }
        return null;
    }

    /** 找 Annex-B 起始码（0,0,0,1 或 0,0,1），返回起始码首字节下标，没有返回 -1。 */
    private static int findStartCode(byte[] data, int from) {
        // 从 0 起扫：流最开头的 00000001，其 000001 模式在 i=1，从 2 起扫会漏掉首个 SPS
        for (int i = Math.max(from, 0); i < data.length - 2; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                if (i > 0 && data[i - 1] == 0) return i - 1;
                return i;
            }
        }
        return -1;
    }

    public static synchronized void stop() {
        if (!running && streamIn == null && decoder == null) return;
        running = false;
        if (SuperUser.getInstance() instanceof ShizukuSuperUser) {
            ((ShizukuSuperUser) SuperUser.getInstance()).stopProcessStream();
        }
        cleanup();
        top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "停止", "");
    }

    private static synchronized void cleanup() {
        releaseDecoder();
        feedThread = null;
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
        synchronized (frameLock) {
            cache = null;
            cacheTs = 0;
        }
    }

    public static String diagSnapshot() {
        if (!running) return "H.264帧流：未运行" + (lastError.isEmpty() ? "" : "（" + lastError + "）");
        long age = SystemClock.elapsedRealtime() - cacheTs;
        if (cacheTs == 0)
            return "H.264帧流：运行中 " + width + "x" + height + "，从未收到解码帧（" + feedStage
                    + "｜头部 " + probeHead + "｜NAL类型 " + probeTypes + "）";
        return "H.264帧流：运行中 " + width + "x" + height + "，缓存帧龄 " + age + "ms";
    }
}
