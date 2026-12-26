package top.bogey.touch_tool.service.cloud;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.action.start.CloudStartAction;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 巴法云 TCP 客户端（纯 Java Socket，零第三方依赖）。
 * 协议（cloud.bemfa.com/docs/src/tcp.html，已实测验证）：
 * - 服务器 bemfa.com:8344，指令以 \r\n 结尾，字段 & 分隔
 * - 订阅：cmd=1&uid=私钥&topic=主题1,主题2（单次最多 8 个）
 * - 心跳：ping\r\n（60 秒一次，65 秒不发会掉线），应答 cmd=0&res=1
 * - 推送：cmd=2&uid=...&topic=xxx&msg=内容（UTF-8，中文可直接收）
 * - 建主题：POST https://pro.bemfa.com/v1/createTopic {"uid":..,"topic":..,"type":3}
 * 仅当存在启用中的 CloudStartAction 时由无障碍服务启动，配置变化时重建。
 */
public final class CloudClient {
    private static final String HOST = "bemfa.com";
    private static final int PORT = 8344;
    private static final String CREATE_TOPIC_API = "https://pro.bemfa.com/v1/createTopic";
    private static final java.util.regex.Pattern TOPIC_PATTERN = java.util.regex.Pattern.compile("^[A-Za-z0-9]{1,32}$");
    private static final int MAX_MSG_LENGTH = 1024;

    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static volatile Thread workerThread;
    private static volatile Socket socket;

    private CloudClient() {
    }

    public static boolean isRunning() {
        return running.get();
    }

    /** 收集所有启用中的云端触发器配置：uid -> 主题集合 */
    private static Map<String, Set<String>> collectConfigs() {
        Map<String, Set<String>> configs = new LinkedHashMap<>();
        try {
            for (var task : TaskSaver.getInstance().getTasks(CloudStartAction.class)) {
                for (var action : task.getActions(CloudStartAction.class)) {
                    if (action instanceof CloudStartAction cloud && cloud.isEnable()) {
                        String topic = cloud.getTopic();
                        if (topic == null || topic.isEmpty()) continue;
                        // 主题合法性校验：巴法云主题仅允许字母数字，非法主题会导致建主题/订阅静默失败
                        if (!TOPIC_PATTERN.matcher(topic).matches()) {
                            AppLog.d("Cloud", "任务[" + task.getTitle() + "]的主题「" + topic + "」不合法（仅允许字母和数字），已跳过");
                            continue;
                        }
                        List<String> uids = cloud.getUids();
                        if (uids.isEmpty()) {
                            AppLog.d("Cloud", "任务[" + task.getTitle() + "]启用了云端触发，但未配置巴法云私钥（设置 → 云端触发私钥），已跳过");
                            continue;
                        }
                        // 同时订阅小爱同学语音主题（006 后缀），语音消息与链接消息都能触发
                        String voice = cloud.getVoiceTopic();
                        for (String uid : uids) {
                            Set<String> topics = configs.computeIfAbsent(uid, k -> new LinkedHashSet<>());
                            topics.add(topic);
                            if (voice != null && !voice.equals(topic) && TOPIC_PATTERN.matcher(voice).matches()) {
                                topics.add(voice);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e("TAG", "CloudClient collect error", e);
        }
        return configs;
    }

    public static synchronized void start() {
        Map<String, Set<String>> configs = collectConfigs();
        if (configs.isEmpty()) return;
        if (running.get()) return;
        running.set(true);
        workerThread = new Thread(() -> workLoop(configs), "CloudClient");
        workerThread.setDaemon(true);
        workerThread.start();
        AppLog.d("Cloud", "云端触发已启动，订阅 " + configs.size() + " 个私钥下的 "
                + configs.values().stream().mapToInt(Set::size).sum() + " 个主题");
    }

    public static synchronized void stop() {
        running.set(false);
        try {
            Socket s = socket;
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
        socket = null;
        workerThread = null;
    }

    /**
     * 配置变化时调用：有启用中的触发器则保持运行（重建连接以应用新配置），否则停止。
     */
    public static synchronized void update() {
        boolean need = !collectConfigs().isEmpty();
        if (need) {
            if (running.get()) stop();
            start();
        } else if (running.get()) {
            stop();
            AppLog.d("Cloud", "云端触发已停止（无启用中的云端触发器）");
        }
    }

    private static void workLoop(Map<String, Set<String>> configs) {
        // 每个私钥一条独立连接（线程），私钥下多主题分组订阅
        for (Map.Entry<String, Set<String>> entry : configs.entrySet()) {
            String uid = entry.getKey();
            List<String> topics = new ArrayList<>(entry.getValue());
            for (String topic : topics) {
                createTopics(uid, topic);
            }
            Thread thread = new Thread(() -> {
                while (running.get()) {
                    try {
                        connectAndSubscribe(uid, topics);
                    } catch (Exception e) {
                        if (running.get()) AppLog.d("Cloud", "连接中断，5 秒后重连: " + e.getMessage());
                    }
                    if (!running.get()) return;
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "CloudClient-" + uid.substring(0, Math.min(8, uid.length())));
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static void createTopics(String uid, String topic) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new java.net.URL(CREATE_TOPIC_API).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] body = ("{\"uid\":\"" + uid + "\",\"topic\":\"" + topic + "\",\"type\":3}").getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int code = conn.getResponseCode();
            String resp = "";
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8))) {
                resp = reader.readLine();
            }
            AppLog.d("Cloud", "创建主题 " + topic + ": HTTP " + code + " " + resp);
        } catch (Exception e) {
            AppLog.d("Cloud", "创建主题 " + topic + " 失败（不影响已存在的主题）: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void connectAndSubscribe(String uid, List<String> topics) throws Exception {
        Socket sock = new Socket(HOST, PORT);
        sock.setKeepAlive(true);
        socket = sock;
        OutputStream out = sock.getOutputStream();
        BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));

        // 订阅（单次最多 8 个主题，逗号分隔）
        List<String> list = new ArrayList<>(topics);
        for (int i = 0; i < list.size(); i += 8) {
            String sub = String.join(",", list.subList(i, Math.min(i + 8, list.size())));
            out.write(("cmd=1&uid=" + uid + "&topic=" + sub + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        out.flush();
        AppLog.d("Cloud", "已连接 bemfa.com:" + PORT + "，订阅 " + list.size() + " 个主题");

        // 心跳：55 秒一次（服务器 65 秒超时）
        Thread heartbeat = new Thread(() -> {
            while (running.get() && !sock.isClosed()) {
                try {
                    synchronized (out) {
                        out.write("ping\r\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                    Thread.sleep(55000);
                } catch (Exception e) {
                    try {
                        sock.close();
                    } catch (Exception ignored) {
                    }
                    return;
                }
            }
        }, "CloudHeartbeat");
        heartbeat.setDaemon(true);
        heartbeat.start();

        // 读循环：解析推送 cmd=2&uid=..&topic=..&msg=..
        String line;
        while (running.get() && (line = reader.readLine()) != null) {
            if (!line.startsWith("cmd=")) continue;
            Map<String, String> fields = parseFields(line);
            String cmd = fields.get("cmd");
            String topic = fields.get("topic");
            if ("2".equals(cmd) && topic != null && uid.equals(fields.get("uid"))) {
                // 消息内容取 "msg=" 之后的全部原文：消息本身可能含 & 分隔符，不能按 & 切分
                int msgIdx = line.indexOf("&msg=");
                if (msgIdx < 0) continue;
                String msg = line.substring(msgIdx + 5);
                if (msg.isEmpty()) continue;
                if (msg.length() > MAX_MSG_LENGTH) msg = msg.substring(0, MAX_MSG_LENGTH);
                // 容错：主题可能带 /set /up /app 等指令后缀
                int slash = topic.indexOf('/');
                if (slash > 0) topic = topic.substring(0, slash);
                MainAccessibilityService service = MainApplication.getInstance().getService();
                if (service == null) continue;
                TaskInfoSummary.getInstance().setCloudInfo(uid, topic, msg);
                Log.d("TAG", "Cloud triggered: topic=" + topic);
            } else if ("1".equals(cmd)) {
                AppLog.d("Cloud", "订阅结果: " + line);
            }
        }
        heartbeat.interrupt();
        try {
            sock.close();
        } catch (Exception ignored) {
        }
        throw new Exception("连接被服务器关闭");
    }

    private static Map<String, String> parseFields(String line) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String pair : line.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) fields.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        return fields;
    }
}
