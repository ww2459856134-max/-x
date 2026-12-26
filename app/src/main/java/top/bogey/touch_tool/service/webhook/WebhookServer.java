package top.bogey.touch_tool.service.webhook;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.action.start.WebhookStartAction;
import top.bogey.touch_tool.bean.save.task.TaskSaver;
import top.bogey.touch_tool.service.TaskInfoSummary;
import top.bogey.touch_tool.utils.AppLog;

/**
 * 内嵌 HTTP Server：纯 Java ServerSocket 实现，零第三方依赖。
 * 端口固定 8765，仅当存在启用中的 WebhookStartAction 时由无障碍服务启动。
 * 请求格式：GET/POST http://手机IP:8765/&lt;路径&gt;?key=value
 * 行为：路径匹配到已启用任务的触发器则触发任务并注入参数；未匹配返回 404。
 */
public final class WebhookServer {
    public static final int PORT = 8765;

    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static volatile ServerSocket serverSocket;
    private static volatile ExecutorService pool;
    private static volatile Thread acceptThread;

    private WebhookServer() {
    }

    public static boolean isRunning() {
        return running.get();
    }

    public static synchronized void start() {
        if (running.get()) return;
        try {
            serverSocket = new ServerSocket(PORT);
            pool = Executors.newCachedThreadPool();
            running.set(true);
            acceptThread = new Thread(WebhookServer::acceptLoop, "WebhookServer");
            acceptThread.setDaemon(true);
            acceptThread.start();
            AppLog.d("Webhook", "HTTP 服务已启动，端口 " + PORT);
            for (String addr : getTriggerAddresses()) {
                AppLog.d("Webhook", "触发地址示例: " + addr);
            }
        } catch (Exception e) {
            Log.e("TAG", "WebhookServer start failed", e);
            AppLog.d("Webhook", "HTTP 服务启动失败（端口可能被占用）: " + e.getMessage());
            stop();
        }
    }

    public static synchronized void stop() {
        running.set(false);
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        serverSocket = null;
        if (pool != null) pool.shutdownNow();
        pool = null;
        acceptThread = null;
    }

    /**
     * 枚举网卡可用地址，生成触发地址示例：
     * 局域网 IPv4（192.168/10./172.16-31）与公网 IPv6（含方括号格式）。
     * IPv6 支持外网（流量/异网）直连，前提是路由器防火墙放行入站端口。
     */
    public static java.util.List<String> getTriggerAddresses() {
        java.util.List<String> result = new java.util.ArrayList<>();
        try {
            java.util.Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet6Address) {
                        if (addr.isLinkLocalAddress() || addr.isLoopbackAddress() || addr.isSiteLocalAddress()) continue;
                        String host = addr.getHostAddress();
                        int idx = host.indexOf('%');
                        if (idx > 0) host = host.substring(0, idx);
                        result.add("外网(IPv6): http://[" + host + "]:" + PORT + "/路径");
                    } else if (addr.isSiteLocalAddress()) {
                        result.add("局域网: http://" + addr.getHostAddress() + ":" + PORT + "/路径");
                    }
                }
            }
        } catch (Exception e) {
            Log.e("TAG", "WebhookServer address enum error", e);
        }
        return result;
    }

    private static void acceptLoop() {
        while (running.get()) {
            try {
                Socket socket = serverSocket.accept();
                if (pool != null) pool.submit(() -> handle(socket));
            } catch (IOException e) {
                if (running.get()) Log.e("TAG", "WebhookServer accept error", e);
                break;
            } catch (Exception e) {
                Log.e("TAG", "WebhookServer error", e);
            }
        }
    }

    private static void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                respond(socket, 400, "{\"code\":400,\"msg\":\"bad request\"}");
                return;
            }
            String method = parts[0];
            String uri = parts[1];

            // 读请求头，取 Content-Length
            int contentLength = 0;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                String lower = line.toLowerCase();
                if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            // 读请求体
            StringBuilder bodyBuilder = new StringBuilder();
            if (contentLength > 0) {
                char[] buf = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int r = reader.read(buf, read, contentLength - read);
                    if (r < 0) break;
                    read += r;
                }
                bodyBuilder.append(buf, 0, read);
            }
            String body = bodyBuilder.toString();

            // 解析路径与查询参数
            String path = uri;
            Map<String, String> params = new LinkedHashMap<>();
            int queryIdx = uri.indexOf('?');
            if (queryIdx >= 0) {
                path = uri.substring(0, queryIdx);
                String query = uri.substring(queryIdx + 1);
                for (String pair : query.split("&")) {
                    if (pair.isEmpty()) continue;
                    int eq = pair.indexOf('=');
                    String key = eq >= 0 ? pair.substring(0, eq) : pair;
                    String value = eq >= 0 ? pair.substring(eq + 1) : "";
                    try {
                        params.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
                    } catch (Exception ignored) {
                    }
                }
            }
            path = URLDecoder.decode(path, "UTF-8");
            if (path.startsWith("/")) path = path.substring(1);
            if (path.endsWith("/")) path = path.substring(0, path.length() - 1);

            // 仅支持有启用的 Webhook 触发器且路径匹配时触发，否则 404
            if (!hasMatchingAction(path)) {
                respond(socket, 404, "{\"code\":404,\"msg\":\"no matching webhook: " + path + "\"}");
                return;
            }

            TaskInfoSummary.getInstance().setWebhookInfo(path, params, body);
            Log.d("TAG", "Webhook triggered: " + method + " " + path + " params=" + params.size());
            respond(socket, 200, "{\"code\":0,\"msg\":\"ok\"}");
        } catch (Exception e) {
            Log.e("TAG", "WebhookServer handle error", e);
        }
    }

    private static boolean hasMatchingAction(String path) {
        try {
            for (var task : TaskSaver.getInstance().getTasks(WebhookStartAction.class)) {
                for (var action : task.getActions(WebhookStartAction.class)) {
                    WebhookStartAction webhook = (WebhookStartAction) action;
                    if (webhook.isEnable() && path.equals(webhook.getPath())) return true;
                }
            }
        } catch (Exception e) {
            Log.e("TAG", "WebhookServer match error", e);
        }
        return false;
    }

    private static void respond(Socket socket, int code, String json) {
        try {
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            OutputStream out = socket.getOutputStream();
            String header = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Not Found") + "\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Content-Length: " + bytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(header.getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.flush();
        } catch (Exception ignored) {
        }
    }
}
