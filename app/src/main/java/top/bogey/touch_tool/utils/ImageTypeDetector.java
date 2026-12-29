package top.bogey.touch_tool.utils;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * 图片格式魔数校验（借鉴 ClipShare 的 ImageTypeDetector）：
 * 按文件头字节判断真实格式，而不是信 MIME/扩展名。
 * 来源 App 谎报 MIME 或 URI 给的是损坏数据时，落盘文件会被识别出来拒交付。
 */
public final class ImageTypeDetector {

    private ImageTypeDetector() {
    }

    /**
     * 检测文件的真实图片格式，返回规范扩展名（jpg/png/gif/webp/bmp/heic/tiff），无法识别返回 null。
     */
    public static String detect(File file) {
        if (file == null || !file.exists() || file.length() < 12) return null;
        try (InputStream in = new FileInputStream(file)) {
            return detect(in);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从流头检测格式（读前 16 字节，不影响流后续读取）。
     */
    public static String detect(InputStream in) {
        try {
            byte[] h = new byte[16];
            int off = 0;
            while (off < h.length) {
                int n = in.read(h, off, h.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off < 12) return null;
            return detect(h, off);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String detect(byte[] h, int len) {
        // JPEG: FF D8 FF
        if ((h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) return "jpg";
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if ((h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return "png";
        // GIF: GIF8
        if (h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8') return "gif";
        // BMP: 42 4D
        if (h[0] == 'B' && h[1] == 'M') return "bmp";
        // TIFF: II*\0 或 MM\0*
        if ((h[0] == 'I' && h[1] == 'I' && h[2] == '*' && h[3] == 0)
                || (h[0] == 'M' && h[1] == 'M' && h[2] == 0 && h[3] == '*')) return "tiff";
        // WebP: RIFF....WEBP
        if (h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') return "webp";
        // HEIC/HEIF: ....ftypheic/heif/avif
        if (h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
            String brand = new String(h, 8, 4, java.nio.charset.StandardCharsets.US_ASCII).toLowerCase();
            if (brand.startsWith("hei") || brand.startsWith("mif") || brand.startsWith("msf")) return "heic";
            if (brand.startsWith("avi")) return "avif";
        }
        return null;
    }
}
