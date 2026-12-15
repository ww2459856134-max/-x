package top.bogey.touch_tool.utils;

import android.graphics.Bitmap;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.service.super_user.SuperUser;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;

/**
 * shell 原始截屏（screencap raw 流）：参考「屏译」实现——不走 binder 的 runCommand
 * （受 1MB 事务限制，被迫 PNG 编码 + base64 分块），而是 Shizuku.newProcess 直接
 * fork 进程、app 端直读 stdout 的未压缩 RGBA 帧，省掉 PNG 编码与多次 binder 往返，
 * 单次约 150~300ms（PNG 方案 300~700ms）。无弹窗、无频控，帧率上限约 5 FPS。
 *
 * screencap 无参输出格式（Android 10+，见 screencap.cpp）：头 = uint32 宽 + uint32 高 +
 * uint32 像素格式 + uint32 dataspace（16 字节），随后像素按每行 w*Bpp 紧凑写出
 * （无 stride padding），RGBA_8888，主机字节序（小端）。老版本为 12 字节头。
 */
public class ShellScreencap {

    /** 最近一次 spawn 失败的描述（诊断用）。 */
    public static String lastSpawnError = "";

    /**
     * Shizuku 拉起 shell 进程（自适应重载）：不同版本 Shizuku 的 newProcess
     * 签名不同（(String[]) / (String[],String[],String) 等），逐个尝试。
     */
    public static Process spawn(String[] cmd) {
        lastSpawnError = "";
        try {
            Class<?> shizuku = Class.forName("rikka.shizuku.Shizuku");
            for (java.lang.reflect.Method m : shizuku.getMethods()) {
                if (!"newProcess".equals(m.getName())) continue;
                Class<?>[] pts = m.getParameterTypes();
                try {
                    if (pts.length == 1 && pts[0] == String[].class) {
                        return (Process) m.invoke(null, (Object) cmd);
                    }
                    if (pts.length == 2 && pts[0] == String[].class) {
                        return (Process) m.invoke(null, cmd, null);
                    }
                    if (pts.length == 3 && pts[0] == String[].class) {
                        return (Process) m.invoke(null, cmd, null, null);
                    }
                } catch (Throwable ignored) {
                }
            }
            StringBuilder sig = new StringBuilder();
            for (java.lang.reflect.Method m : shizuku.getMethods()) {
                if ("newProcess".equals(m.getName())) {
                    sig.append(m.toString()).append("; ");
                }
            }
            lastSpawnError = sig.length() == 0 ? "Shizuku 无 newProcess 方法" : "签名不匹配: " + sig;
        } catch (Throwable t) {
            lastSpawnError = "Shizuku 类不可用: " + t;
        }
        return null;
    }

    /** 取一帧主屏截图。失败返回 null（调用方回退 PNG/录屏/无障碍）。 */
    public static Bitmap capture() {
        if (!(SuperUser.getInstance() instanceof ShizukuSuperUser)) return null;
        Process process = null;
        java.io.InputStream pipeIn = null;
        if (SuperUser.getInstance() instanceof ShizukuSuperUser) {
            ShizukuSuperUser su = (ShizukuSuperUser) SuperUser.getInstance();
            android.os.ParcelFileDescriptor pfd = su.startProcessStream(new String[]{"screencap"}, "screencap");
            if (pfd != null) {
                try {
                    pipeIn = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
                } catch (Throwable ignored) {
                }
            } else {
                lastSpawnError = "管道拉起失败: " + su.lastProcError;
            }
        }
        if (pipeIn == null) {
            process = spawn(new String[]{"screencap"});
            if (process == null) return null;
        }
        try (InputStream in = pipeIn != null ? pipeIn : process.getInputStream()) {
            byte[] header = readFully(in, 16);
            if (header == null) return null;
            int w = le(header, 0), h = le(header, 4), format = le(header, 8);
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null;
            // 仅 RGBA_8888(1)/RGBX_8888(2) 按 4Bpp 处理，其他格式交回退链
            if (format != 1 && format != 2) return null;
            long pixels = (long) w * h * 4;
            if (pixels > 96L * 1024 * 1024) return null;
            byte[] data = readFully(in, (int) pixels);
            if (data == null) return null;
            if (process != null) {
                try {
                    process.waitFor();
                } catch (InterruptedException ignored) {
                }
            }

            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()));
            return bitmap;
        } catch (Throwable ignored) {
            if (process != null) process.destroy();
            return null;
        }
    }

    private static int le(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static byte[] readFully(InputStream in, int len) {
        try {
            byte[] buf = new byte[len];
            int read = 0;
            while (read < len) {
                int n = in.read(buf, read, len - read);
                if (n < 0) return null;
                read += n;
            }
            return buf;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
