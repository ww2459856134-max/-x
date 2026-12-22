package top.bogey.touch_tool.ui.tool.task_manager;

import android.util.Base64;

import androidx.annotation.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import top.bogey.touch_tool.utils.GsonUtil;

// 任务分享码：把任务记录压缩编码成一段可复制粘贴的文本码，粘贴即可导入
//
// 格式：
//   TT1.<Base64URL>(GZIP(JSON))                —— 初版格式，继续支持解码
//   TT2.<Base64URL>(GZIP(JSON) + CRC32)        —— 完整性版：包尾 4 字节 CRC32，
//                                                 传输截断/篡改时明确报「已损坏」，不导入半截脏数据
//   生成用 TT2；解码自动识别版本，旧码（TT1）与新码互通。
// 粘贴容错：允许从带表情/说明文字/换行的文本中自动提取码段（定位 TT 前缀，剔除空白，
// 截断到 Base64URL 字母表结束），微信/QQ 转发带壳也能直接导。
// 字典符号化的教训（已实测否决）：对字段名/UUID 建字典映射短码的方案，被 GZIP 的 LZ77
// 覆盖——重复 token 已被 LZ77 近零成本拷贝，字典反成纯开销（实测小任务 -22%，大任务 -7%）。
public class TaskShareCode {
    public static final String PREFIX = "TT1.";
    public static final String PREFIX_TT2 = "TT2.";
    // Base64URL 字母表（不含 '='，码里不允许出现其他字符）
    static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    // 任务记录转分享码（TT2 带校验），失败返回 null
    @Nullable
    public static String encode(TaskRecord record) {
        try {
            String json = GsonUtil.toJson(record);
            byte[] gz = gzip(json.getBytes(StandardCharsets.UTF_8));
            return PREFIX_TT2 + encodeBody(gz);
        } catch (Exception e) {
            return null;
        }
    }

    // 分享码转任务记录：支持任意粘贴文本（自动提取码段），格式不对返回 null
    @Nullable
    public static TaskRecord decode(String text) {
        if (text == null) return null;
        // 粘贴容错：从任意文本中定位码段（取最早出现的 TT 前缀）
        int idx1 = text.indexOf(PREFIX);
        int idx2 = text.indexOf(PREFIX_TT2);
        String payload;
        boolean tt2;
        if (idx2 >= 0 && (idx1 < 0 || idx2 <= idx1)) {
            payload = extractPayload(text.substring(idx2 + PREFIX_TT2.length()));
            tt2 = true;
        } else if (idx1 >= 0) {
            payload = extractPayload(text.substring(idx1 + PREFIX.length()));
            tt2 = false;
        } else {
            // 没有前缀：也许用户手动去掉了，试着把整段（去空白）当码解
            payload = extractPayload(text);
            tt2 = false;
            if (payload.isEmpty()) return null;
        }
        try {
            byte[] bytes = Base64.decode(payload, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (tt2) {
                byte[] gz = verifyAndStripCrc(bytes);
                if (gz == null) return null;
                bytes = gz;
            }
            return GsonUtil.getAsObject(ungzip(bytes), TaskRecord.class, null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 从码尾文本提取有效 Base64URL 段：剔除所有空白字符，在第一个字母表外字符处截断 */
    static String extractPayload(String tail) {
        StringBuilder sb = new StringBuilder(tail.length());
        for (char c : tail.toCharArray()) {
            if (Character.isWhitespace(c)) continue;
            if (ALPHABET.indexOf(c) < 0) break;
            sb.append(c);
        }
        return sb.toString();
    }

    // ---- 压缩 / 校验 / 编码基元 ----

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(data);
        }
        return bytes.toByteArray();
    }

    private static String ungzip(byte[] bytes) throws Exception {
        StringBuilder json = new StringBuilder();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            byte[] buffer = new byte[4096];
            int len;
            while ((len = gzip.read(buffer)) > 0) {
                json.append(new String(buffer, 0, len, StandardCharsets.UTF_8));
            }
        }
        return json.toString();
    }

    /** TT2 = gzip 数据 + 包尾 CRC32（4 字节大端） */
    private static String encodeBody(byte[] gz) {
        CRC32 c = new CRC32();
        c.update(gz);
        long v = c.getValue();
        byte[] out = new byte[gz.length + 4];
        System.arraycopy(gz, 0, out, 0, gz.length);
        out[gz.length] = (byte) (v >>> 24);
        out[gz.length + 1] = (byte) (v >>> 16);
        out[gz.length + 2] = (byte) (v >>> 8);
        out[gz.length + 3] = (byte) v;
        return Base64.encodeToString(out, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /** 校验并剥掉 TT2 包尾 CRC，返回纯 gzip 数据；校验失败返回 null */
    @Nullable
    private static byte[] verifyAndStripCrc(byte[] bytes) {
        if (bytes.length <= 4) return null;
        byte[] data = new byte[bytes.length - 4];
        System.arraycopy(bytes, 0, data, 0, data.length);
        long expect = ((bytes[bytes.length - 4] & 0xFFL) << 24)
                | ((bytes[bytes.length - 3] & 0xFFL) << 16)
                | ((bytes[bytes.length - 2] & 0xFFL) << 8)
                | (bytes[bytes.length - 1] & 0xFFL);
        CRC32 c = new CRC32();
        c.update(data);
        return c.getValue() == expect ? data : null;
    }
}
