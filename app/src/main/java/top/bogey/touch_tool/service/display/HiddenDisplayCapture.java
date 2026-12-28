package top.bogey.touch_tool.service.display;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import android.util.Size;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;
import top.bogey.touch_tool.utils.DisplayUtil;

/**
 * 隐藏 captureDisplay 按需直采（App 侧）。
 *
 * <p>Shizuku UserService 在 shell uid 中按 Android 版本反射调用系统隐藏截屏接口，把当前帧
 * 以 raw RGBA 经 ParcelFileDescriptor 管道写回 App；本类只负责协议解析、Bitmap 还原和诊断。
 * 与主屏镜像不同，它不维护常驻虚拟屏、不缓存旧帧、每次拿的都是请求时刻合成的当前帧。
 * 正常帧成功；任何失败返回 null，调用方回退现有 shell raw screencap / 其它通道。</p>
 */
public class HiddenDisplayCapture {
    /** 管道头：magic(4) version(4) width(4) height(4) rowBytes(4) format(4)，全部小端。 */
    public static final int MAGIC = 0x54544350;
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 24;
    private static final long MAX_FRAME_BYTES = 96L * 1024 * 1024;

    /** 最近一次直采从发起到还原出 Bitmap 的总耗时（ms）。 */
    public static volatile long lastCostMs = -1;
    public static volatile String lastError = "";
    public static volatile String lastDiag = "";
    /** 连续失败次数：智能模式用于避免在不支持隐藏接口的 ROM 上每次取图都白试。 */
    public static volatile int consecutiveFailures = 0;

    /** 诊断重测：清空连败/错误，允许智能模式再次尝试直采。 */
    public static void resetDiag() {
        lastError = "";
        lastDiag = "";
        lastCostMs = -1;
        consecutiveFailures = 0;
    }

    /** 智能模式是否应跳过直采（连续失败 >= 3 次；显式“仅隐藏直采”模式不受此限）。 */
    public static boolean isSmartDisabled() {
        return consecutiveFailures >= 3;
    }

    public static Bitmap capture() {
        long start = android.os.SystemClock.elapsedRealtime();
        lastCostMs = -1;
        String fail = "";
        try {
            top.bogey.touch_tool.service.super_user.ISuperUser any = SuperUser.getInstance();
            if (!(any instanceof ShizukuSuperUser)) {
                fail = "Shizuku 不可用";
                return fail(fail, start);
            }
            ShizukuSuperUser su = (ShizukuSuperUser) any;
            Size size = DisplayUtil.getScreenSize(MainApplication.getInstance());
            int wantW = Math.max(1, size.getWidth());
            int wantH = Math.max(1, size.getHeight());
            ParcelFileDescriptor pfd = su.captureDisplayRaw(wantW, wantH);
            if (pfd == null) {
                String diag = su.getDirectCaptureDiag();
                lastDiag = diag;
                fail = "服务端直采失败" + (diag == null || diag.isEmpty() ? "" : "：" + diag);
                return fail(fail, start);
            }
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                byte[] header = readFully(in, HEADER_BYTES);
                if (header == null) {
                    fail = "直采管道提前关闭（未读到帧头）";
                    return fail(fail, start);
                }
                ByteBuffer hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = hb.getInt();
                int version = hb.getInt();
                int w = hb.getInt();
                int h = hb.getInt();
                int rowBytes = hb.getInt();
                int format = hb.getInt();
                if (magic != MAGIC || version != VERSION) {
                    fail = "帧头协议不匹配 magic=" + Integer.toHexString(magic) + " version=" + version;
                    return fail(fail, start);
                }
                if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || format != 1 || rowBytes != w * 4) {
                    fail = "帧头参数非法 " + w + "x" + h + " rowBytes=" + rowBytes + " format=" + format;
                    return fail(fail, start);
                }
                long sizeL = (long) rowBytes * h;
                if (sizeL <= 0 || sizeL > MAX_FRAME_BYTES) {
                    fail = "帧字节数越界 " + sizeL;
                    return fail(fail, start);
                }
                byte[] pixels = readFully(in, (int) sizeL);
                if (pixels == null) {
                    fail = "直采管道像素读取不完整";
                    return fail(fail, start);
                }
                Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(pixels).order(ByteOrder.nativeOrder()));
                long cost = android.os.SystemClock.elapsedRealtime() - start;
                lastCostMs = cost;
                lastDiag = su.getDirectCaptureDiag();
                lastError = "";
                consecutiveFailures = 0;
                return bitmap;
            }
        } catch (Throwable t) {
            fail = "直采异常: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage());
            top.bogey.touch_tool.utils.AppLog.e(t);
            return fail(fail, start);
        }
    }

    private static Bitmap fail(String message, long start) {
        lastError = message;
        lastCostMs = android.os.SystemClock.elapsedRealtime() - start;
        consecutiveFailures = consecutiveFailures + 1;
        return null;
    }

    private static byte[] readFully(InputStream in, int len) {
        try {
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) return null;
                off += n;
            }
            return buf;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
