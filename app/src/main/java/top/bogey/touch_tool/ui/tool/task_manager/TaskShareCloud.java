package top.bogey.touch_tool.ui.tool.task_manager;

import android.content.Context;

import androidx.annotation.Nullable;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.ThreadUtil;

/**
 * 分享码云端暂存（_46）：长分享码上传到用户部署的 relay-worker.js（Cloudflare Workers），
 * 换成一条短链接；接收方粘贴链接即可拉取分享码导入，7 天自动过期。
 * 服务端实现见仓库 relay-worker.js 的 /s 接口（DO SQLite 存储，无账号体系）。
 */
public class TaskShareCloud {
    private static final int CONNECT_TIMEOUT = 8000;
    private static final int READ_TIMEOUT = 20000;

    public interface LinkCallback {
        /** link 为短链接；失败时 link 为 null，error 为可展示的原因 */
        void onResult(@Nullable String link, @Nullable String error);
    }

    public interface CodeCallback {
        void onResult(@Nullable String shareCode, @Nullable String error);
    }

    /** 是否已配置云端服务 */
    public static boolean isConfigured() {
        String url = SettingSaver.SHARE_CLOUD_URL.get();
        return url != null && url.startsWith("http");
    }

    /** 上传分享码换短链接（后台线程执行，回调切主线程）；失败自动回退由调用方处理 */
    public static void upload(Context context, String shareCode, LinkCallback callback) {
        String base = normalizeBase(SettingSaver.SHARE_CLOUD_URL.get());
        if (base == null || shareCode == null || shareCode.isEmpty()) {
            ThreadUtil.execute(() -> callback.onResult(null, "未配置分享码云端服务"));
            return;
        }
        ThreadUtil.execute(() -> {
            try {
                JsonObject body = new JsonObject();
                body.addProperty("c", shareCode);
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                HttpURLConnection conn = (HttpURLConnection) new URL(base + "/s").openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(CONNECT_TIMEOUT);
                conn.setReadTimeout(READ_TIMEOUT);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(payload.length);
                conn.setRequestProperty("Content-Type", "application/json");
                try (var out = conn.getOutputStream()) {
                    out.write(payload);
                }
                int status = conn.getResponseCode();
                String text = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (status != 200) {
                    String error = "云端服务返回 " + status;
                    try {
                        JsonObject obj = JsonParser.parseString(text).getAsJsonObject();
                        if (obj.has("error")) error = obj.get("error").getAsString();
                    } catch (Exception ignored) {
                    }
                    fail(callback, error);
                    return;
                }
                JsonObject obj = JsonParser.parseString(text).getAsJsonObject();
                if (obj.has("id")) {
                    String link = base + "/s/" + obj.get("id").getAsString();
                    runOnUi(callback, link, null);
                } else {
                    fail(callback, "云端服务响应缺少分享 ID");
                }
            } catch (Exception e) {
                fail(callback, "连接云端服务失败：" + e.getMessage());
            }
        });
    }

    /**
     * 从分享链接拉取分享码（后台线程执行，回调切主线程）。
     * 链接格式：<服务地址>/s/<id>，也兼容用户粘贴完整短链接。
     */
    public static void fetch(String link, CodeCallback callback) {
        ThreadUtil.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(link).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT);
                conn.setReadTimeout(READ_TIMEOUT);
                int status = conn.getResponseCode();
                String text = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (status != 200) {
                    String error = "链接返回 " + status;
                    try {
                        JsonObject obj = JsonParser.parseString(text).getAsJsonObject();
                        if (obj.has("error")) error = obj.get("error").getAsString();
                    } catch (Exception ignored) {
                    }
                    runOnUi(callback, null, error);
                    return;
                }
                JsonObject obj = JsonParser.parseString(text).getAsJsonObject();
                if (obj.has("c")) {
                    runOnUi(callback, obj.get("c").getAsString(), null);
                } else {
                    runOnUi(callback, null, "链接内容不是有效的分享数据");
                }
            } catch (Exception e) {
                runOnUi(callback, null, "访问链接失败：" + e.getMessage());
            }
        });
    }

    /** 文本里是否包含本服务的分享链接（<服务地址>/s/<id>），用于导入路径识别 */
    @Nullable
    public static String findLink(String text) {
        if (text == null || !text.contains("/s/")) return null;
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("https?://[A-Za-z0-9._~:/?#\\[\\]@!$&'()*+,;=%-]+/s/[A-Za-z0-9]{4,32}")
                .matcher(text);
        if (matcher.find()) return matcher.group();
        return null;
    }

    @Nullable
    private static String normalizeBase(@Nullable String url) {
        if (url == null) return null;
        String base = url.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base.startsWith("http") ? base : null;
    }

    private static void fail(LinkCallback callback, String error) {
        runOnUi(callback, null, error);
    }

    private static void runOnUi(LinkCallback callback, @Nullable String link, @Nullable String error) {
        AppUtil.runOnUiThread(() -> callback.onResult(link, error));
    }

    private static void runOnUi(CodeCallback callback, @Nullable String code, @Nullable String error) {
        AppUtil.runOnUiThread(() -> callback.onResult(code, error));
    }

    @Nullable
    private static String readAll(@Nullable InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int len;
        while ((len = in.read(buffer)) > 0) {
            out.write(buffer, 0, len);
        }
        in.close();
        return out.toString("UTF-8");
    }
}
