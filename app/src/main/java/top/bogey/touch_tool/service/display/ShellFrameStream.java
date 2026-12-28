package top.bogey.touch_tool.service.display;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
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
 * 无弹窗、无频控、帧率跟随主屏。
 *
 * 关键点：screenrecord 实际编码分辨率可能与屏幕分辨率不同（MIUI 会缩码率），
 * 所以必须从流内 SPS 解析出真实尺寸，再用它建 ImageReader 与解码器（csd 注入），
 * 否则解码器输出与 Surface 缓冲不匹配会静默不出帧。
 * screenrecord 单次上限 180 秒，EOF 后自动重启会话。
 */
public class ShellFrameStream {
    private static volatile boolean running = false;
    private static volatile int width = 0, height = 0;
    private static volatile int displayWidth = 0, displayHeight = 0;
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
    /** 备用副本池：闲时预 copy 好的缓存副本，回退取图直接交出去（镜像同款）。 */
    private static Bitmap spare;
    /** 最近一次取图耗时（ms，诊断用）。 */
    public static volatile long lastFetchCost = 0;
    private static String lastError = "";
    // 分段探针：定位「无解码帧」卡在哪一环（读流/NAL 解析/AU 喂入/解码输出）
    private static volatile long statBytes = 0, statNal = 0, statAu = 0, statOut = 0;
    private static volatile String feedStage = "";
    private static volatile String probeHead = "";  // 流头部原始字节（hex）
    private static volatile String probeTypes = ""; // 前几个 NAL 类型序列
    private static volatile String probeSps = "";   // SPS 解析出的真实编码分辨率
    private static volatile boolean bannedForSession = false;
    private static long ptsUs = 0;
    /** 端到端链路延迟（ms，诊断用）：墙钟 pts 经解码输出端回算，含解码器流水线深度。
     *  2249 差值补偿：部分设备 pts 时钟有固定偏移，以历史最小差值为纯偏移。 */
    public static volatile long lastChainLatencyMs = -1;
    private static long minDiffUs = Long.MAX_VALUE;

    private static void noteLatencyUs(long ptsUs) {
        if (ptsUs <= 0) return;
        long diff = SystemClock.elapsedRealtimeNanos() / 1000 - ptsUs;
        if (diff >= 0 && diff < minDiffUs) minDiffUs = diff;
        if (minDiffUs != Long.MAX_VALUE)
            lastChainLatencyMs = Math.max(0, (diff - minDiffUs) / 1000);
    }
    private static byte[] lastSps, lastPps;
    private static volatile boolean surfacelessMode = false; // 当前解码器是否无 Surface
    private static volatile boolean surfaceBroken = false;   // Surface 直渲已判死：后续启动直接无 Surface
    private static volatile boolean softwareMode = false;    // 硬件解码器无输出时切软件解码器
    private static volatile String decoderName = "";         // 当前解码器名（诊断）
    private static volatile int restartCount = 0;             // 重启计数（诊断+循环保护）
    private static volatile long firstRestartTs = 0;
    private static volatile long sessionGen = 0;             // 会话代际：旧读流线程凭此识别自己已被替代，不再触发重启
    private static volatile int statInDrops = 0;             // input buffer 拿不到而保留待重试的次数（诊断）
    private static volatile int statImgFail = 0;             // 解码输出拿不到 YUV Image 的次数（诊断）
    private static volatile int lastAuSize = 0;              // 最近一次尝试喂入 AU 的字节数（诊断）
    private static String[] softDecoderNames;                // 设备上全部软件 AVC 解码器（软解链）
    private static volatile int softDecoderIdx = 0;          // 当前用的第几个软解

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
            displayWidth = real.x;
            displayHeight = real.y;
            // width/height 等流内 SPS 解析后再定（screenrecord 可能缩分辨率）

            frameThread = new HandlerThread("shell-h264");
            frameThread.start();
            frameHandler = new Handler(frameThread.getLooper());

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
                probeSps = "";
                restartCount = 0;
                firstRestartTs = 0;
                top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "启动", displayWidth + "x" + displayHeight);
                // 无帧看门狗：要覆盖 Surface 失败→切无 Surface→切软解重启→IDR 出帧全程
                scheduleNoFrameWatchdog("启动后 15 秒无解码帧");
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

    /** 无帧看门狗：到点仍没有任何解码帧则判死停机（每次启动/重启都要重新调度）。 */
    private static void scheduleNoFrameWatchdog(String message) {
        if (frameHandler == null) return;
        frameHandler.postDelayed(() -> {
            if (running && cacheTs == 0) {
                lastError = message;
                bannedForSession = true;
                top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "无帧停机", message);
                stop();
            }
        }, 15000L);
    }

    /** 拉起 screenrecord 进程并启动解码喂流线程。 */
    private static boolean launch() {
        String[] cmd = new String[]{"screenrecord", "--output-format=h264", "--time-limit", "180", "-"};
        // 权限通道可在运行中被切换，instanceof 与强转必须用同一次 getInstance() 快照
        top.bogey.touch_tool.service.super_user.ISuperUser suCheck = SuperUser.getInstance();
        if (!(suCheck instanceof ShizukuSuperUser)) {
            lastError = "Shizuku 不可用";
            return false;
        }
        ShizukuSuperUser su = (ShizukuSuperUser) suCheck;
        android.os.ParcelFileDescriptor pfd = su.startProcessStream(cmd, "screenrecord");
        if (pfd == null) {
            lastError = "拉起 screenrecord 失败: " + su.lastProcError;
            return false;
        }
        try {
            streamIn = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
        } catch (Throwable t) {
            lastError = "管道包装失败: " + t;
            su.stopProcessStream("screenrecord");
            return false;
        }
        if (streamIn == null) {
            lastError = "screenrecord 流为空";
            return false;
        }
        sessionGen++; // 新一代会话：旧读流线程对比代际号后自行退出，不会误杀新会话
        // 每代重置统计，诊断行只反映当前一代（否则重启后 AU 计数跨代累计会误读）
        statBytes = statNal = statAu = statOut = 0;
        statInDrops = 0;
        lastAuSize = 0;
        probeTypes = "";
        feedThread = new Thread(ShellFrameStream::feedLoop, "h264-feed");
        feedThread.setDaemon(true);
        feedThread.start();
        return true;
    }    /** 读 stdout → Annex-B 分包 → 喂硬件解码器（Surface 直渲到 ImageReader）。 */
    private static void feedLoop() {
        long myGen = sessionGen;
        // 偏移量式累积缓冲：固定大缓冲 + 有效长度，原位扫描，每 chunk 只做一次残留压缩。
        // 旧实现每收一块就 toByteArray() 全量复制——高码率下每秒几百次 12.8MB 级拷贝
        byte[] accBuf = new byte[1024 * 1024];
        int accLen = 0;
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
                    if (accLen + n > accBuf.length) { // IDR 巨帧兜底扩容
                        byte[] bigger = new byte[Math.max(accBuf.length * 2, accLen + n)];
                        System.arraycopy(accBuf, 0, bigger, 0, accLen);
                        accBuf = bigger;
                    }
                    System.arraycopy(chunk, 0, accBuf, accLen, n);
                    accLen += n;
                    int pos = 0;
                    while (true) {
                        int sc = findStartCode(accBuf, pos, accLen);
                        if (sc < 0) break;
                        int nalStart = sc + (accBuf[sc + 2] == 1 ? 3 : 4);
                        if (nalStart >= accLen) { // NAL 头都还没收全
                            pos = sc;
                            break;
                        }
                        int next = findStartCode(accBuf, nalStart, accLen);
                        if (next < 0) {
                            // NAL 跨 chunk 未收完：保留从起始码起的字节等下一块，
                            // 绝不能把残缺 NAL 当完整的喂给解码器（会把流打烂）
                            pos = sc;
                            break;
                        }
                        int nalEnd = next;
                        int nalLen = nalEnd - nalStart;
                        int type = accBuf[nalStart] & 0x1F;
                        statNal++;
                        if (probeTypes.split(",").length <= 12) probeTypes = probeTypes + type + ",";
                        // 抓第一组 SPS/PPS：解析真实尺寸，作为 csd 注入解码器
                        if (type == 7 && sps == null) {
                            sps = new byte[nalLen];
                            System.arraycopy(accBuf, nalStart, sps, 0, nalLen);
                        }
                        if (type == 8 && pps == null && sps != null) {
                            pps = new byte[nalLen];
                            System.arraycopy(accBuf, nalStart, pps, 0, nalLen);
                        }
                        if (sps != null && pps != null && decoder == null && running) {
                            lastSps = sps;
                            lastPps = pps;
                            // 统一无 Surface 解码：不走 ImageReader（MIUI 上硬解渲进 RGBA ImageReader
                            // 曾静默不出帧、时好时坏），直接从解码器取 YUV 转 Bitmap，链路确定可探针
                            surfacelessMode = true;
                            int[] size = parseSpsSize(sps);
                            if (size != null) {
                                width = size[0];
                                height = size[1];
                                probeSps = "SPS " + width + "x" + height;
                            } else { // 解析失败按屏幕尺寸兜底
                                width = displayWidth;
                                height = displayHeight;
                                probeSps = "SPS 解析失败，按屏幕尺寸";
                            }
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
                            pendingAu.write(accBuf, sc, nalEnd - sc);
                        } else if (type == 8 || type == 6) { // PPS/SEI：跟随当前 AU
                            pendingAu.write(accBuf, sc, nalEnd - sc);
                        } else if (type >= 1 && type <= 5) { // VCL
                            if (prevVcl) flushAu(pendingAu, info);
                            prevVcl = true;
                            pendingAu.write(accBuf, sc, nalEnd - sc);
                        } else if (type == 9) { // AUD：帧边界
                            flushAu(pendingAu, info);
                            prevVcl = false;
                            pendingAu.write(accBuf, sc, nalEnd - sc);
                        } else {
                            pendingAu.write(accBuf, sc, nalEnd - sc);
                        }
                        pos = nalEnd;
                    }
                    if (pos > 0) { // 一次压缩残留，替代旧实现的整段复制
                        System.arraycopy(accBuf, pos, accBuf, 0, accLen - pos);
                        accLen -= pos;
                    }
                    feedStage = "读流 " + (statBytes / 1024) + "KB / NAL " + statNal + " / AU " + statAu + " / 解码输出 " + statOut
                            + (probeSps.isEmpty() ? "" : "，" + probeSps);
                }
            }
            flushAu(pendingAu, info);
            // EOF：180 秒上限到（或流被关闭），若会话仍在则自动重启
            if (running && sessionGen == myGen) {
                feedStage = "EOF 重启 #" + (restartCount + 1);
                if (frameHandler != null) frameHandler.post(() -> restartSession(myGen));
            }
        } catch (Throwable t) {
            // 只有当前代际的流异常才重启；旧代际流被重启主动关闭（Stream Closed）时
            // 静默退出，绝不能再触发重启去杀新会话（曾致 30 秒 5 次重启循环）
            if (running && sessionGen == myGen) {
                lastError = "喂流中断: " + t;
                feedStage = "喂流中断(" + (statBytes / 1024) + "KB/NAL " + statNal + "): " + t;
                if (frameHandler != null) frameHandler.post(() -> restartSession(myGen));
            }
        }
    }

    private static void flushAu(ByteArrayOutputStream pendingAu, MediaCodec.BufferInfo info) {
        if (pendingAu.size() < 4 || decoder == null) return;
        byte[] au = pendingAu.toByteArray();
        lastAuSize = au.length;
        try {
            // 软解较慢，多等几轮；拿不到 input buffer 时保留 pendingAu 下次重试——
            // 绝不能先清空再发现没队成功（曾把 AU 静默丢掉，流缺参考帧后解码器永远不出帧）
            int idx = -1;
            int waits = softwareMode ? 4 : 3;
            int timeout = softwareMode ? 25_000 : 10_000;
            for (int i = 0; i < waits && idx < 0; i++) idx = decoder.dequeueInputBuffer(timeout);
            ByteBuffer in = idx >= 0 ? decoder.getInputBuffer(idx) : null;
            if (idx < 0 || in == null || in.capacity() < au.length) {
                statInDrops++;
                return; // pendingAu 保留，下个 AU 边界连着新 NAL 一起重试
            }
            in.clear();
            in.put(au);
            ptsUs = SystemClock.elapsedRealtimeNanos() / 1000; // 2247：直接用墙钟做 pts，解码输出端即可算端到端链路延迟
            decoder.queueInputBuffer(idx, 0, au.length, ptsUs, 0);
            pendingAu.reset(); // 仅在成功入队后才清空
            statAu++;
            // 硬件解码器无 Surface 也无输出（喂 20 个 AU 含 IDR 仍 0）：切软件解码器。
            // 软解必须从流首 IDR 开始——screenrecord 只在流头发关键帧，中途切入只能拿到
            // 参考帧已丢失的 P 帧，永远不出帧，所以切完必须重启取流
            if (surfacelessMode && !softwareMode && statAu >= 20 && statOut == 0) {
                softwareMode = true;
                softDecoderIdx = 0;
                releaseDecoder();
                long myGen = sessionGen;
                feedStage = "硬解无输出，切软件解码器并重启取流（AU " + statAu + "）";
                top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "切软解", "重启取流，从 IDR 开始");
                if (frameHandler != null) frameHandler.post(() -> restartSession(myGen));
                return;
            }
            // 软解从流首 IDR 喂了 30 个 AU 仍 0 输出：换下一个软件解码器再重启（c2 → OMX.google）
            if (softwareMode && softDecoderNames != null && softDecoderIdx < softDecoderNames.length - 1
                    && statAu >= 30 && statOut == 0) {
                softDecoderIdx++;
                releaseDecoder();
                long myGen = sessionGen;
                feedStage = "软解无输出，换 " + softDecoderNames[softDecoderIdx] + " 重启取流（AU " + statAu + "）";
                top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "换软解", softDecoderNames[softDecoderIdx]);
                if (frameHandler != null) frameHandler.post(() -> restartSession(myGen));
                return;
            }
            // Surface 直渲喂了 6 个 AU 仍 0 输出：就地切无 Surface 模式（不重启进程），
            // 等流内下一个 IDR 关键帧即出帧
            if (!surfacelessMode && statAu >= 6 && statOut == 0) {
                surfaceBroken = true;
                surfacelessMode = true;
                releaseDecoder();
                try {
                    createDecoder();
                } catch (Throwable t) {
                    lastError = "无 Surface 解码器创建失败: " + t;
                    bannedForSession = true;
                    stop();
                    return;
                }
                feedStage = "Surface 无输出，已切无 Surface 模式，等下一关键帧（AU " + statAu + "）";
            }
        } catch (Throwable t) {
            // 不再静默吞掉：记录到探针，异常会解释为什么不出帧
            feedStage = "喂入异常: " + t + "（AU " + statAu + "/输出 " + statOut + "/丢入 " + statInDrops + "）";
        }
        drainOutput(info);
    }

    /** 排水解码输出（无 Surface 转 YUV 位图，有 Surface 直渲）；每次喂入后都要跑。 */
    private static void drainOutput(MediaCodec.BufferInfo info) {
        if (decoder == null) return;
        try {
            while (true) {
                int o = decoder.dequeueOutputBuffer(info, 0);
                if (o == -2) { // INFO_OUTPUT_FORMAT_CHANGED
                    try {
                        MediaFormat of = decoder.getOutputFormat();
                        probeSps = "解码输出 " + of.getInteger(MediaFormat.KEY_WIDTH) + "x"
                                + of.getInteger(MediaFormat.KEY_HEIGHT);
                    } catch (Throwable ignored) {
                    }
                    continue;
                }
                if (o == -3) continue; // INFO_OUTPUT_BUFFERS_CHANGED：直接重试
                if (o < 0) break;
                if (surfacelessMode) {
                    // 无 Surface：getOutputImage 拿 YUV 裸帧，限频转 Bitmap 进缓存
                    long now = SystemClock.elapsedRealtime();
                    Image img = null;
                    try {
                        img = decoder.getOutputImage(o);
                    } catch (Throwable ignored) {
                    }
                    if (img == null) {
                        // 拿不到 YUV（vendor 私有格式等）：不算有效输出，凑够次数触发软解兜底
                        statImgFail++;
                        decoder.releaseOutputBuffer(o, false);
                        continue;
                    }
                    noteLatencyUs(info.presentationTimeUs);
                    if (now - lastCopyTs >= 150L) {
                        lastCopyTs = now;
                        Bitmap fresh = yuvImageToBitmap(img);
                        if (fresh != null) {
                            synchronized (frameLock) {
                                cache = fresh;
                                cacheTs = SystemClock.elapsedRealtime();
                            }
                        }
                    }
                    img.close();
                    decoder.releaseOutputBuffer(o, false);
                } else {
                    // Surface 直渲：输出瞬间回算墙钟差即端到端链路延迟（含解码排队）
                    noteLatencyUs(info.presentationTimeUs);
                    decoder.releaseOutputBuffer(o, true);
                }
                statOut++;
            }
        } catch (Throwable t) {
            feedStage = "排水异常: " + t + "（AU " + statAu + "/输出 " + statOut + "）";
        }
    }

    private static void createDecoder(byte[] sps, byte[] pps) throws Throwable {
        lastSps = sps;
        lastPps = pps;
        createDecoder();
    }

    private static void createDecoder() throws Throwable {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(lastSps));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(lastPps));
        // IDR 帧 1200x2670 可达数 MB，输入 buffer 给足，避免 put 溢出丢首帧
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(2 * 1024 * 1024, width * height));
        // 无 Surface 解码必须显式要灵活 YUV 输出，getOutputImage 才能拿到标准 YUV_420_888
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        // 低延迟（2247）：vendor 解码器默认会在输出端流水线排队数帧，屏幕持续变化时
        // 积压叠加造成秒级滞后。KEY_LATENCY=0 + KEY_LOW_LATENCY=1 请求解码器逐帧直出
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23) format.setInteger(MediaFormat.KEY_LATENCY, 0);
        } catch (Throwable ignored) {
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        } catch (Throwable ignored) {
        }
        if (softwareMode) {
            if (softDecoderNames == null) softDecoderNames = findSoftwareDecoders();
            if (softDecoderNames == null || softDecoderIdx >= softDecoderNames.length)
                throw new IllegalStateException("设备无可用软件 AVC 解码器");
            decoderName = softDecoderNames[softDecoderIdx];
            decoder = MediaCodec.createByCodecName(decoderName);
        } else {
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            decoderName = decoder.getName();
        }
        decoder.configure(format, (!surfacelessMode && reader != null) ? reader.getSurface() : null, null, 0);
        decoder.start();
    }

    /** 找设备上全部软件 AVC 解码器（c2.android.avc.decoder / OMX.google.h264.decoder 等）。 */
    private static String[] findSoftwareDecoders() {
        java.util.List<String> names = new java.util.ArrayList<>();
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(type)) {
                        String n = info.getName().toLowerCase();
                        if (n.startsWith("c2.android") || n.startsWith("omx.google")
                                || n.contains("google") || n.contains("sw.")) names.add(info.getName());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return names.toArray(new String[0]);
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

    /** EOF/中断后重启会话（保留 ImageReader，重建进程与解码器）。gen 为发起方所属代际，过期则忽略。 */
    private static synchronized void restartSession(long gen) {
        if (!running || gen != sessionGen) return;
        // 30 秒内重启超过 4 次：新进程秒退（如 MIUI screenrecord 单实例限制），判死回退
        long now = SystemClock.elapsedRealtime();
        if (firstRestartTs == 0 || now - firstRestartTs > 30_000L) {
            firstRestartTs = now;
            restartCount = 0;
        }
        restartCount++;
        if (restartCount > 4) {
            lastError = "重启循环（30 秒内 " + restartCount + " 次，疑似新进程秒退）";
            bannedForSession = true;
            top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "重启循环停机", lastError);
            stop();
            return;
        }
        feedStage = "重启中 #" + restartCount;
        releaseDecoder();
        // 清掉旧进程，避免每次重启泄漏一个 screenrecord
        if (SuperUser.getInstance() instanceof ShizukuSuperUser) {
            ((ShizukuSuperUser) SuperUser.getInstance()).stopProcessStream("screenrecord");
        }
        if (streamIn != null) {
            try {
                streamIn.close();
            } catch (Throwable ignored) {
            }
        }

        synchronized (frameLock) {
            cache = null;
            cacheTs = 0;
        }
        if (launch()) {
            top.bogey.touch_tool.utils.AppLog.add("H.264帧流", "重启", "代际 " + sessionGen);
            scheduleNoFrameWatchdog("重启后 15 秒仍无解码帧");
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

    /** 任务取图入口：优先同步 acquire 最新帧，否则回退缓存。 */
    public static Bitmap getLatestMainFrame() {
        long t0 = SystemClock.elapsedRealtime();
        Bitmap result = null;
        if (!running) return null;
        if (reader != null) {
            try {
                Image image = reader.acquireLatestImage();
                if (image != null) {
                    Bitmap fresh = toSoftwareBitmap(image);
                    image.close();
                    if (fresh != null) {
                        // 新帧直接返回、不进缓存：调用方（replaceScreenShot 链）会 recycle，
                        // 若与缓存同对象会污染缓存（镜像通道同款修复）
                        lastFetchCost = SystemClock.elapsedRealtime() - t0;
                        return fresh;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        synchronized (frameLock) {
            // 只要流在跑，缓存就是最近一次解码帧，直接可用（副本防外部 recycle 污染）：
            // MIUI screenrecord 静止画面出帧稀疏、重启取流也会清缓存，按帧龄判断会误回退
            if (cache != null && !cache.isRecycled()) {
                if (spare != null && !spare.isRecycled()) {
                    result = spare;
                    spare = null;
                } else {
                    result = cache.copy(Bitmap.Config.ARGB_8888, false);
                }
                refillSpare();
            }
        }
        lastFetchCost = SystemClock.elapsedRealtime() - t0;
        return result;
    }

    /** 闲时预 copy 备用副本：不占取图线程，取走一份立刻补货（镜像同款）。 */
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

    /** YUV bulk 缓冲（复用，避免每帧分配 4MB+ 数组）。 */
    private static byte[] yBuf, uBuf, vBuf;
    private static int[] outBuf;

    /** 无 Surface 模式：解码输出 Image(YUV_420_888) → ARGB 位图（兼容各 stride 布局）。
     *  性能关键：三个平面整块 bulk 拷进 byte[]（一次 JNI 批量搬运），内循环走纯数组访问——
     *  逐像素 ByteBuffer.get() 每次都是一次 JNI 调用，1200x2670 每帧 320 万+次，单帧 100ms+。 */
    private static Bitmap yuvImageToBitmap(Image img) {
        try {
            int w = img.getWidth(), h = img.getHeight();
            Image.Plane py = img.getPlanes()[0], pu = img.getPlanes()[1], pv = img.getPlanes()[2];
            ByteBuffer yb = py.getBuffer(), ub = pu.getBuffer(), vb = pv.getBuffer();
            int yRow = py.getRowStride(), yPix = py.getPixelStride();
            int uRow = pu.getRowStride(), uPix = pu.getPixelStride();
            int vRow = pv.getRowStride(), vPix = pv.getPixelStride();
            int yLen = yb.remaining(), uLen = ub.remaining(), vLen = vb.remaining();
            if (yBuf == null || yBuf.length < yLen) yBuf = new byte[yLen];
            if (uBuf == null || uBuf.length < uLen) uBuf = new byte[uLen];
            if (vBuf == null || vBuf.length < vLen) vBuf = new byte[vLen];
            if (outBuf == null || outBuf.length < w * h) outBuf = new int[w * h];
            yb.get(yBuf, 0, yLen);
            ub.get(uBuf, 0, uLen);
            vb.get(vBuf, 0, vLen);
            int[] out = outBuf;
            for (int row = 0; row < h; row++) {
                int yBase = row * yRow;
                int uvRow = (row >> 1) * uRow;
                int vvRow = (row >> 1) * vRow;
                int o = row * w;
                for (int col = 0; col < w; col++) {
                    int yy = (yBuf[yBase + col * yPix] & 0xFF) - 16;
                    int uu = (uBuf[uvRow + (col >> 1) * uPix] & 0xFF) - 128;
                    int vv = (vBuf[vvRow + (col >> 1) * vPix] & 0xFF) - 128;
                    int r = (1192 * yy + 1634 * vv) >> 10;
                    int g = (1192 * yy - 833 * vv - 400 * uu) >> 10;
                    int b = (1192 * yy + 2066 * uu) >> 10;
                    out[o + col] = 0xFF000000
                            | (r < 0 ? 0 : r > 255 ? 255 : r) << 16
                            | (g < 0 ? 0 : g > 255 ? 255 : g) << 8
                            | (b < 0 ? 0 : b > 255 ? 255 : b);
                }
            }
            return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 找 Annex-B 起始码（0,0,0,1 或 0,0,1），返回起始码首字节下标，没有返回 -1。len 为有效数据长度。 */
    private static int findStartCode(byte[] data, int from, int len) {
        // 从 0 起扫：流最开头的 00000001，其 000001 模式在 i=1，从 2 起扫会漏掉首个 SPS
        for (int i = Math.max(from, 0); i < len - 2; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                if (i > 0 && data[i - 1] == 0) return i - 1;
                return i;
            }
        }
        return -1;
    }

    /** 解析 SPS 得到真实编码分辨率 [w,h]，失败返回 null。 */
    private static int[] parseSpsSize(byte[] sps) {
        try {
            // 去 emulation prevention（00 00 03 → 00 00）
            ByteArrayOutputStream rbsp = new ByteArrayOutputStream(sps.length);
            for (int i = 0; i < sps.length; i++) {
                if (i + 2 < sps.length && sps[i] == 0 && sps[i + 1] == 0 && sps[i + 2] == 3) {
                    rbsp.write(0);
                    rbsp.write(0);
                    i += 2;
                } else rbsp.write(sps[i]);
            }
            byte[] b = rbsp.toByteArray();
            Bits r = new Bits(b);
            r.u(8); // nal header(67)
            int profileIdc = r.u(8);
            r.u(8); // constraint flags
            r.u(8); // level_idc
            r.ue(); // seq_parameter_set_id
            if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 || profileIdc == 244
                    || profileIdc == 44 || profileIdc == 83 || profileIdc == 86 || profileIdc == 118
                    || profileIdc == 128 || profileIdc == 138 || profileIdc == 139 || profileIdc == 134
                    || profileIdc == 135) {
                int chromaIdc = r.ue();
                if (chromaIdc == 3) r.u(1); // separate_colour_plane
                r.ue(); // bit_depth_luma_minus8
                r.ue(); // bit_depth_chroma_minus8
                r.u(1); // qpprime_y_zero_transform_bypass_flag
                if (r.u(1) == 1) { // seq_scaling_matrix_present
                    int lists = chromaIdc != 3 ? 8 : 12;
                    for (int i = 0; i < lists; i++) {
                        if (r.u(1) == 1) {
                            int size = i < 6 ? 16 : 64;
                            int last = 8, nextL = 8;
                            for (int j = 0; j < size && nextL != 0; j++) {
                                nextL = (last != 0) ? r.ueDelta() : r.u(1);
                                last = nextL;
                            }
                        }
                    }
                }
                r.ue(); // log2_max_frame_num_minus4
                int pocType = r.ue();
                if (pocType == 0) r.ue();
                else if (pocType == 1) {
                    r.u(1);
                    r.ue(); // log2_max_pic_order_abs
                    r.ue(); // num_ref_frames_in_poc_cycle
                }
                r.ue(); // max_num_ref_frames
                r.u(1); // gaps_in_frame_num
                int pw = r.ue(), ph = r.ue();
                boolean frameMbsOnly = r.u(1) == 1;
                if (!frameMbsOnly) r.u(1);
                r.u(1); // direct_8x8
                boolean cropped = r.u(1) == 1;
                int cl = 0, cr = 0, ct = 0, cb = 0;
                if (cropped) {
                    cl = r.ue();
                    cr = r.ue();
                    ct = r.ue();
                    cb = r.ue();
                }
                int w = (pw + 1) * 16, h = (ph + 1) * 16 * (frameMbsOnly ? 1 : 2);
                int cux = 2, cuy = 2 * (frameMbsOnly ? 1 : 2);
                if (chromaIdc == 0) {
                    cux = 1;
                    cuy = frameMbsOnly ? 1 : 2;
                } else if (chromaIdc == 2) cux = 1;
                else if (chromaIdc == 3) {
                    cux = 1;
                    cuy = 1;
                }
                w -= (cl + cr) * cux;
                h -= (ct + cb) * cuy;
                if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null;
                return new int[]{w, h};
            }
            return null; // 基线等 profile 不带 chroma 字段，交给调用方按屏幕尺寸兜底
        } catch (Throwable t) {
            return null;
        }
    }

    /** SPS 位流读取器（u(n) 定长 + ue() 无符号 exp-Golomb）。 */
    private static class Bits {
        final byte[] d;
        int bit;

        Bits(byte[] d) {
            this.d = d;
        }

        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                v = (v << 1) | ((d[bit >> 3] >> (7 - (bit & 7))) & 1);
                bit++;
            }
            return v;
        }

        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                zeros++;
                if (zeros > 31) return 0;
            }
            if (zeros == 0) return 0;
            return (1 << zeros) - 1 + u(zeros);
        }

        /** se(v)：带符号 exp-Golomb（缩放列表 delta_scale 用）。 */
        int ueDelta() {
            int k = ue();
            return ((k + 1) / 2) * ((k & 1) == 1 ? 1 : -1);
        }
    }

    public static synchronized void stop() {
        if (!running && streamIn == null && decoder == null) return;
        running = false;
        if (SuperUser.getInstance() instanceof ShizukuSuperUser) {
            ((ShizukuSuperUser) SuperUser.getInstance()).stopProcessStream("screenrecord");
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
            spare = null;
        }
    }

    /** 内存诊断（_52）：帧流帧内存估算（解码缓存 + 备用帧，字节） */
    public static long frameBytes() {
        synchronized (frameLock) {
            long b = 0;
            if (cache != null && !cache.isRecycled()) b += (long) cache.getRowBytes() * cache.getHeight();
            if (spare != null && !spare.isRecycled()) b += (long) spare.getRowBytes() * spare.getHeight();
            return b;
        }
    }

    public static String diagSnapshot() {
        if (!running) return "H.264帧流：未运行" + (lastError.isEmpty() ? "" : "（" + lastError + "）");
        long age = SystemClock.elapsedRealtime() - cacheTs;
        if (cacheTs == 0)
            return "H.264帧流：运行中 " + displayWidth + "x" + displayHeight + "，从未收到解码帧（" + feedStage
                    + " / 丢入 " + statInDrops + " / YUV失败 " + statImgFail + " / AU " + lastAuSize + "B，" + probeSps
                    + (surfacelessMode ? "｜无Surface" : "") + (softwareMode ? "｜软解" : "")
                    + (decoderName.isEmpty() ? "" : "｜解码器 " + decoderName) + "｜重启 " + restartCount
                    + (probeTypes.isEmpty() ? "" : "｜类型 " + probeTypes) + "）";
        return "H.264帧流：运行中，编码 " + width + "x" + height + (surfacelessMode ? "（无Surface）" : "")
                + "，缓存帧龄 " + age + "ms，链路延迟 " + lastChainLatencyMs + "ms";
    }
}
