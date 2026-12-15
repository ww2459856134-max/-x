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
 * screencap 无参输出格式：头 = uint32 宽 + uint32 高 + uint32 像素格式（12 字节，
 * 部分版本为 16 字节），随后是 w*h*4 的 RGBA_8888 像素，主机字节序（小端）。
 */
public class ShellScreencap {

    /** 取一帧主屏截图。失败返回 null（调用方回退 PNG/录屏/无障碍）。 */
    public static Bitmap capture() {
        if (!(SuperUser.getInstance() instanceof ShizukuSuperUser)) return null;
        Process process;
        try {
            // Shizuku.newProcess 在部分新版本被移出公开 API，反射调用以兼容
            Class<?> shizuku = Class.forName("rikka.shizuku.Shizuku");
            process = (Process) shizuku.getMethod("newProcess", String[].class, String[].class, String.class)
                    .invoke(null, (Object) new String[]{"screencap"}, null, null);
        } catch (Throwable ignored) {
            return null;
        }
        try (InputStream in = process.getInputStream()) {
            byte[] header = readFully(in, 12);
            if (header == null) return null;
            int w = le(header, 0), h = le(header, 4);
            // 头参数异常说明版本差异（16 字节头），重读
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192) {
                byte[] h16 = readFully(in, 4);
                if (h16 == null) return null;
                byte[] merged = new byte[16];
                System.arraycopy(header, 0, merged, 0, 12);
                System.arraycopy(h16, 0, merged, 12, 4);
                w = le(merged, 0);
                h = le(merged, 4);
                if (w <= 0 || h <= 0 || w > 8192 || h > 8192) return null;
                // 16 字节头时宽高在偏移 0/4 未变，仅格式字段多一个，无需再动
            }
            long pixels = (long) w * h * 4;
            if (pixels > 96L * 1024 * 1024) return null;
            byte[] data = readFully(in, (int) pixels);
            if (data == null) return null;
            try {
                process.waitFor();
            } catch (InterruptedException ignored) {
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
