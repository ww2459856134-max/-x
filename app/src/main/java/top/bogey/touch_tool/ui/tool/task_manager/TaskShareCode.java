package top.bogey.touch_tool.ui.tool.task_manager;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import androidx.annotation.Nullable;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.GsonUtil;

// 任务分享码：把任务记录压缩编码成一段可复制粘贴的文本码，粘贴即可导入
//
// 格式：
//   TT1.<Base64URL>(GZIP(JSON))                —— 初版格式，继续支持解码
//   TT2.<Base64URL>(GZIP(JSON) + CRC32)        —— 完整性版：包尾 4 字节 CRC32，
//                                                 传输截断/篡改时明确报「已损坏」，不导入半截脏数据
//   TT3.<i>/<n>.<Base64URL>(GZIP(JSON) + CRC32 的第 i 段)  —— 分段版（_46）：
//                                                 长码在微信里易被截断/换行弄坏，整码拆成 n 段，
//                                                 接收端把 n 段收齐（支持乱序）自动拼接还原。
//                                                 第 1 段可带人类可读摘要（任务名/数量），段内不允许出现 '.'
//   生成用 TT2（短码）或 TT3（长码自动分段）；解码自动识别版本，旧码（TT1）互通。
//   TT3 是 2333 新增格式，旧版应用不认识（会报无效）——但旧版本本就无法可靠传输长码。
// 版本标记（_46）：编码时把生成端 versionCode 包进 {"ver":x,"r":记录} 包装层，
//   低版本导入高版本的码可明确提示「先升级再导入」，避免新卡片被 Gson 静默丢弃。
// 粘贴容错：允许从带表情/说明文字/换行的文本中自动提取码段（定位 TT 前缀，剔除空白，
// 截断到 Base64URL 字母表结束），微信/QQ 转发带壳也能直接导。
// 字典符号化的教训（已实测否决）：对字段名/UUID 建字典映射短码的方案，被 GZIP 的 LZ77
// 覆盖——重复 token 已被 LZ77 近零成本拷贝，字典反成纯开销（实测小任务 -22%，大任务 -7%）。
// UUID 重映射的教训（已实测否决，_46）：把 UUID 换成顺序短 ID 看似省 68%，但解码端必须
// 随码携带 UUID 清单（熵守恒），算上清单反而胖 7%。
// GZIP 最高压缩级别的教训（已实测否决，_46）：级别 6→9 仅省 0.1%。
// 图片重压缩（_44）：分享码体积的大头是内嵌 WebP 模板图（PinImage 以 WEBP q100 落盘，
// 225px 截图约 19KB，占一个识图任务码长的 80%）。encode 时把模板图重编码为 q90，
// 实测 32K→12K 字符（-62%）；q90 与 q100 像素平均差 1/255，NCC 相似度影响 <0.01
// （阈值 0.8，余量巨大）。SHARE_IMAGE_LOSSY=false 时原图直出。
// 解码端无需感知：重编码产物仍是合法 WebP，PinImage 原逻辑照常加载。
public class TaskShareCode {
    public static final String PREFIX = "TT1.";
    public static final String PREFIX_TT2 = "TT2.";
    public static final String PREFIX_TT3 = "TT3.";
    // Base64URL 字母表（不含 '='，码里不允许出现其他字符）
    static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    // 分段目标长度（Base64 字符）：微信单条消息安全量级，太大易截断
    public static final int SEGMENT_SIZE = 1800;
    // 摘要最长字符数
    private static final int META_MAX = 20;

    // ---- 最近一次 decode 的诊断信息（供导入端给出精确提示，成功时清零） ----
    // null=成功；ERR_INVALID=码无效；ERR_BROKEN=CRC 校验失败（截断/损坏）；ERR_SEGMENT=分段不完整
    public static final String ERR_INVALID = "invalid";
    public static final String ERR_BROKEN = "broken";
    public static final String ERR_SEGMENT = "segment";
    @Nullable
    public static String lastError = null;
    // 分段不完整时的明细（共几段/已收到几段/缺哪几段），配合 ERR_SEGMENT 使用
    public static int segTotal = 0;
    public static int segHave = 0;
    public static String segMissing = "";
    // 码来源版本：编码端应用 versionCode（旧格式无版本时为 0）
    public static long lastSourceVersion = 0;
    // 码体指纹（payload 的 CRC32），用于重复导入提醒
    public static long lastFingerprint = 0;

    // 任务记录转分享码（TT2 带校验 + 来源版本标记），失败返回 null
    @Nullable
    public static String encode(TaskRecord record) {
        try {
            // 版本标记（_46）：记录生成端 versionCode，低版本导入高版本的码可明确提示先升级，
            // 避免新卡片被旧版 Gson 静默丢弃。ver 字段对旧版是无害的未知字段（自动忽略），双向兼容
            TaskRecord versioned = new TaskRecord(record.tasks(), record.variables(),
                    AppUtil.getAppVersionCode(MainApplication.getInstance().getApplicationContext()));
            String json = GsonUtil.toJson(versioned);
            JsonElement root = JsonParser.parseString(json);
            recompressImages(root);
            byte[] gz = gzip(root.toString().getBytes(StandardCharsets.UTF_8));
            return PREFIX_TT2 + encodeBody(gz);
        } catch (Exception e) {
            return null;
        }
    }

    // 生成可直接发送的分享文本（_46）：短码原样 TT2；长码自动拆成 TT3 分段（每段一行）
    @Nullable
    public static String encodeShareText(TaskRecord record) {
        String code = encode(record);
        if (code == null) return null;
        String payload = code.substring(PREFIX_TT2.length());
        if (payload.length() <= SEGMENT_SIZE) return code;

        int total = (payload.length() + SEGMENT_SIZE - 1) / SEGMENT_SIZE;
        String meta = buildMeta(record);
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= total; i++) {
            sb.append(PREFIX_TT3).append(i).append('/').append(total).append('.');
            // 摘要只挂在第 1 段（解码按"字母表外字符"定位摘要边界，摘要里不允许出现 '.'）
            if (i == 1 && meta != null) sb.append(meta).append('.');
            sb.append(payload, (i - 1) * SEGMENT_SIZE, Math.min(i * SEGMENT_SIZE, payload.length()));
            if (i < total) sb.append('\n');
        }
        return sb.toString();
    }

    // 人类可读摘要：单任务取任务名，多任务取数量；只保留中英文/数字/竖线，防止干扰码体解析
    @Nullable
    private static String buildMeta(TaskRecord record) {
        try {
            String meta;
            if (record.tasks() == null || record.tasks().isEmpty()) return null;
            if (record.tasks().size() == 1) {
                meta = record.tasks().iterator().next().getTitle();
            } else {
                meta = record.tasks().size() + "个任务";
            }
            meta = meta.replaceAll("[^\\p{L}\\p{N}|]", "").trim();
            if (meta.isEmpty()) return null;
            return meta.length() > META_MAX ? meta.substring(0, META_MAX) : meta;
        } catch (Exception e) {
            return null;
        }
    }

    /** WebP base64 的文件头（"RIFF....WEBP" 编码后固定为 UklGR） */
    private static final String WEBP_B64_PREFIX = "UklGR";
    /** 只重压超过此长度的 base64（太小的图省不了多少，白付解码成本） */
    private static final int MIN_IMAGE_B64_LEN = 2000;
    /** 重编码质量（q90：像素平均差 1/255，匹配相似度影响 <0.01） */
    private static final int IMAGE_QUALITY = 90;

    /**
     * 递归重压缩 JSON 树里所有内嵌 WebP 图片（_44）。
     * 解码→重编码 q90→比原 base64 短才替换；任何一步失败保留原图，绝不让码变废。
     * 返回实际重压缩的图片数。
     */
    private static int recompressImages(JsonElement element) {
        if (!SettingSaver.SHARE_IMAGE_LOSSY.get()) return 0;
        return recompressImagesInner(element, 0);
    }

    private static int recompressImagesInner(JsonElement element, int depth) {
        if (depth > 24) return 0;
        int count = 0;
        if (element.isJsonObject()) {
            JsonObject obj = element.getAsJsonObject();
            for (java.util.Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                JsonElement v = entry.getValue();
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
                    String s = v.getAsString();
                    if (s.length() > MIN_IMAGE_B64_LEN && s.startsWith(WEBP_B64_PREFIX)) {
                        String compressed = recompressWebp(s);
                        if (compressed != null && compressed.length() < s.length()) {
                            obj.addProperty(entry.getKey(), compressed);
                            count++;
                        }
                    }
                } else {
                    count += recompressImagesInner(v, depth + 1);
                }
            }
        } else if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                count += recompressImagesInner(item, depth + 1);
            }
        }
        return count;
    }

    /** 单张 WebP base64 重编码为 q90；失败返回 null（调用方保留原图） */
    @Nullable
    private static String recompressWebp(String b64) {
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            Bitmap bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bitmap == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.WEBP, IMAGE_QUALITY, out)) return null;
            bitmap.recycle();
            byte[] bytes = out.toByteArray();
            return bytes.length < raw.length
                    ? Base64.encodeToString(bytes, Base64.NO_WRAP)
                    : null;
        } catch (Exception e) {
            return null;
        }
    }

    // 分享码转任务记录：支持任意粘贴文本（自动提取码段、分段自动拼合），格式不对返回 null
    // 失败原因看 lastError（配合 segTotal/segHave/segMissing），成功后 lastSourceVersion/lastFingerprint 可用
    @Nullable
    public static TaskRecord decode(String text) {
        lastError = null;
        lastSourceVersion = 0;
        lastFingerprint = 0;
        segTotal = 0;
        segHave = 0;
        segMissing = "";
        if (text == null) {
            lastError = ERR_INVALID;
            return null;
        }
        try {
            String payload = null;
            boolean withCrc = true;
            // 1) TT3 分段优先：收齐才合成（支持乱序粘贴）
            String segmented = extractSegmented(text);
            if (segmented != null) {
                payload = segmented;
            } else if (ERR_SEGMENT.equals(lastError)) {
                // 分段存在但不完整，明确报错，不再按普通码乱解
                return null;
            } else {
                // 2) 普通码：从任意文本中定位码段（取最早出现的 TT 前缀）
                int idx1 = text.indexOf(PREFIX);
                int idx2 = text.indexOf(PREFIX_TT2);
                if (idx2 >= 0 && (idx1 < 0 || idx2 <= idx1)) {
                    payload = extractPayload(text.substring(idx2 + PREFIX_TT2.length()));
                } else if (idx1 >= 0) {
                    payload = extractPayload(text.substring(idx1 + PREFIX.length()));
                    withCrc = false;
                } else {
                    // 没有前缀：也许用户手动去掉了，试着把整段（去空白）当码解
                    payload = extractPayload(text);
                    withCrc = false;
                    if (payload.isEmpty()) {
                        lastError = ERR_INVALID;
                        return null;
                    }
                }
            }
            byte[] bytes = Base64.decode(payload, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (withCrc) {
                byte[] gz = verifyAndStripCrc(bytes);
                if (gz == null) {
                    lastError = ERR_BROKEN;
                    return null;
                }
                bytes = gz;
            }
            lastFingerprint = crc32(payload.getBytes(StandardCharsets.UTF_8));
            return parseRecord(ungzip(bytes));
        } catch (Exception e) {
            if (lastError == null) lastError = ERR_INVALID;
            return null;
        }
    }

    /**
     * 提取 TT3 分段码（_46）：文本里找出同一码的全部分段，支持乱序，
     * 全部到齐返回按序拼接的完整 payload（等价 TT2 的 Base64 体）；否则返回 null。
     * 注意：段与段之间要先按分隔符切开再取字母表——'T' 本身是合法 Base64 字符，
     * 直接从段尾向后吸会把下一段的 "TT3." 头吸进来当码体。
     */
    @Nullable
    private static String extractSegmented(String text) {
        Pattern head = Pattern.compile(Pattern.quote(PREFIX_TT3) + "(\\d+)/(\\d+)\\.");
        Matcher matcher = head.matcher(text);
        int found = 0;
        int total = 0;
        TreeMap<Integer, String> segments = new TreeMap<>();
        while (matcher.find()) {
            int index = Integer.parseInt(matcher.group(1));
            int count = Integer.parseInt(matcher.group(2));
            if (found == 0) {
                total = count;
            } else if (count != total) {
                // 两个不同码的分段混在一起，只认第一个码的段
                continue;
            }
            found++;
            if (!segments.containsKey(index)) {
                int end = matcher.end();
                // 本段的 payload 范围：从段头结束到下一个段头开始（或文本结尾）
                Matcher next = head.matcher(text);
                int sliceEnd = text.length();
                if (next.find(end)) sliceEnd = next.start();
                // 第 1 段可能带人类可读摘要：摘要非字母表字符，跳过「摘要.」再取码体
                int payloadStart = end;
                if (payloadStart < sliceEnd && ALPHABET.indexOf(text.charAt(payloadStart)) < 0) {
                    int dot = text.indexOf('.', payloadStart);
                    if (dot < 0 || dot >= sliceEnd) continue;
                    payloadStart = dot + 1;
                }
                segments.put(index, extractPayload(text.substring(payloadStart, sliceEnd)));
            }
        }
        if (found == 0) return null;
        if (total < 1 || segments.size() < total) {
            segTotal = total;
            segHave = segments.size();
            StringBuilder missing = new StringBuilder();
            for (int i = 1; i <= total; i++) {
                if (!segments.containsKey(i)) {
                    if (missing.length() > 0) missing.append("、");
                    missing.append(i);
                }
            }
            segMissing = missing.toString();
            lastError = ERR_SEGMENT;
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= total; i++) sb.append(segments.get(i));
        return sb.toString();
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

    /** 解码 JSON（ver 为来源版本标记，旧格式无此字段时保持 0） */
    private static TaskRecord parseRecord(String json) {
        JsonElement element = JsonParser.parseString(json);
        if (element.isJsonObject() && element.getAsJsonObject().has("ver") && element.getAsJsonObject().get("ver").isJsonPrimitive()) {
            try {
                lastSourceVersion = element.getAsJsonObject().get("ver").getAsLong();
            } catch (Exception ignored) {
            }
        }
        return GsonUtil.getAsObject(json, TaskRecord.class, null);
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

    private static long crc32(byte[] data) {
        CRC32 c = new CRC32();
        c.update(data);
        return c.getValue();
    }
}
