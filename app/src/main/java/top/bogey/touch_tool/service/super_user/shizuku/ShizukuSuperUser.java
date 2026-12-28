package top.bogey.touch_tool.service.super_user.shizuku;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.RemoteException;

import androidx.annotation.Keep;

import java.util.concurrent.atomic.AtomicReference;

import rikka.shizuku.Shizuku;
import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.service.super_user.CmdResult;
import top.bogey.touch_tool.service.super_user.ISuperUser;
import top.bogey.touch_tool.utils.AppLog;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.callback.BooleanResultCallback;

public class ShizukuSuperUser implements ISuperUser {
    private final static int SHIZUKU_CODE = 16777114;
    private final static String SHIZUKU_SUFFIX = "UserService";

    private volatile IShizukuService shizukuService = null;
    private Shizuku.UserServiceArgs ARGS;

    /**
     * Shizuku 库 bind/unbind 的主线程收敛器（2230）：
     * ShizukuServiceConnection.connected() 会在主线程遍历内部的 listeners HashMap，
     * 而库本身不加锁——我们从任务线程/探活线程同时 bind/unbind 就是
     * ConcurrentModificationException 崩溃的根源。所有库级 bind/unbind 调用
     * 统一 post 到主线程执行，与库的遍历线程串行化。
     */
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    private boolean isMainThread() {
        return android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
    }

    private BooleanResultCallback callback;

    /** 绑定状态诊断（_64e）：绑定/断连/死亡事件的轨迹，排障时直接可见。 */
    public String lastBindDiag = "（尚无绑定事件）";
    /** 直读诊断日志节流（3 秒一条，防弱信号密集调用刷屏） */
    private long lastReadDiagAt = 0;

    /** 连接成功的时间戳（elapsedRealtime），计算存活时长用。 */
    private volatile long connectMs = 0L;

    /** 连接后探活的结果（独立字段，避免被断连消息覆盖）。 */
    public String lastProbeDiag = "";

    private final ServiceConnection USER_SERVICE_CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            IShizukuService svc = IShizukuService.Stub.asInterface(service);
            shizukuService = svc;
            connectMs = android.os.SystemClock.elapsedRealtime();
            lastBindDiag = "onServiceConnected ✅ " + permDiag();
            top.bogey.touch_tool.utils.AppLog.add("Shizuku", "绑定", "用户服务已连接");
            // 探活（_64k）：连上后立刻调一次最轻的 AIDL 方法，区分
            // 「binder 通但进程随后被杀」还是「连上即死、调用都不通」
            new Thread(() -> {
                try {
                    Thread.sleep(150L);
                    long t0 = android.os.SystemClock.elapsedRealtime();
                    svc.getDumpDiag();
                    lastProbeDiag = "探活(" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms) ✅";
                } catch (Throwable t) {
                    lastProbeDiag = "探活 ✗ " + t.getClass().getSimpleName();
                }
                lastBindDiag += "｜" + lastProbeDiag;
            }, "shizuku-probe").start();
            if (callback != null) callback.onResult(true);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shizukuService = null;
            long alive = connectMs > 0 ? android.os.SystemClock.elapsedRealtime() - connectMs : -1;
            lastBindDiag = "onServiceDisconnected（服务进程断连，存活 " + (alive >= 0 ? alive + "ms" : "?") + "）";
            top.bogey.touch_tool.utils.AppLog.add("Shizuku", "断连", "用户服务进程断连，等待重绑");
        }

        @Override
        public void onBindingDied(ComponentName name) {
            // 关键补漏（_64e）：宿主进程死亡时必须主动清空并强制重绑，
            // 否则旧 binder 残留，后续调用全部 DeadObject
            shizukuService = null;
            lastBindDiag = "onBindingDied（宿主进程死亡）→ 强制重绑";
            top.bogey.touch_tool.utils.AppLog.add("Shizuku", "死亡", "绑定死亡，强制重绑");
            try {
                unbindForceOnMain();
            } catch (Throwable ignored) {
            }
            bindShizukuService();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            shizukuService = null;
            lastBindDiag = "onNullBinding（服务未启动成功）";
            top.bogey.touch_tool.utils.AppLog.add("Shizuku", "空绑定", "服务未启动成功");
        }
    };

    /**
     * Shizuku UserService 显式版本号：服务端代码变更时必须 +1（Shizuku 按 version 决定
     * 是否复用旧服务进程；用 APK versionCode 会导致装新包后旧服务一直被复用，改动不生效）。
     * v2：SurfaceControl 直建主屏镜像 + getMainMirrorDiag 分步诊断。
     * v7：移除隐藏 API 直取截屏（captureScreenHidden/getCaptureDiag）。
     * v19：新增剪贴板反射监听（registerClipListener/unregisterClipListener，shell uid 注册系统监听器）。
     */
    public static final int USER_SERVICE_VERSION = appVersionCode();

    /** 服务进程版本 = APK versionCode（2254）：以前是手写常量 21 永不变化，
     *  APK 更新后 Shizuku 复用旧服务进程跑旧代码（本轮多次「改了没生效」的根因）。
     *  绑定后每次版本不符自动强杀重启，恢复服务端代码随 APK 更新生效。 */
    private static int appVersionCode() {
        try {
            android.content.Context c = top.bogey.touch_tool.MainApplication.getInstance();
            return (int) c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (Throwable t) {
            return 21;
        }
    }

    /** 剪贴板直读专用单例：与全局提权渠道设置无关，反射监听模式下独立绑定 UserService 读剪贴板 */
    private static volatile ShizukuSuperUser clipInstance;

    public static ShizukuSuperUser getClipInstance() {
        if (clipInstance == null) {
            synchronized (ShizukuSuperUser.class) {
                if (clipInstance == null) clipInstance = new ShizukuSuperUser();
            }
        }
        return clipInstance;
    }

    @Keep
    public ShizukuSuperUser() {
        Context context = MainApplication.getInstance();
        ARGS = new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), ShizukuService.class.getName()))
                .processNameSuffix(SHIZUKU_SUFFIX)
                .debuggable(!AppUtil.isRelease(context))
                .version(USER_SERVICE_VERSION);
    }

    @Override
    public void init(BooleanResultCallback callback) {
        if (isValid()) {
            callback.onResult(true);
        } else {
            if (existShizuku()) requestShizukuPermission(result -> {
                if (result) {
                    this.callback = callback;
                    bindShizukuService();
                } else {
                    callback.onResult(false);
                }
            });
            else {
                // Shizuku 未安装/服务未启动：必须回调 false，否则 ensureShizuku 的
                // latch 会白等满超时时间（此前丢失回调导致阻塞 30 秒）
                callback.onResult(false);
            }
        }
    }

    @Override
    public void exit() {
        if (existShizuku()) {
            try {
                unbindForceOnMain();
            } catch (Exception ignored) {
            }
        }
        shizukuService = null;
    }

    @Override
    public boolean isValid() {
        return shizukuService != null;
    }

    /** 在 shell 进程里建一块虚拟屏，画面输出到传入的 Surface。 */
    public int createVirtualDisplay(int width, int height, int dpi, int flags, android.view.Surface surface) {
        return createVirtualDisplay(width, height, dpi, flags, surface, 0f);
    }

    /** requestedRefreshRate：app 进程里算好的主屏最高刷新率（shell 进程里读不准）。 */
    public int createVirtualDisplay(int width, int height, int dpi, int flags, android.view.Surface surface, float requestedRefreshRate) {
        IShizukuService svc = shizukuService; if (svc == null) return -1;
        try {
            return svc.createVirtualDisplay2(width, height, dpi, flags, surface, requestedRefreshRate);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return -1;
        }
    }

    public boolean injectTap(int displayId, float x, float y) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectTap(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectSwipe(int displayId, float x1, float y1, float x2, float y2, int durationMs) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectSwipe(displayId, x1, y1, x2, y2, durationMs);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectMotion(int displayId, int action, float x, float y) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectMotion(displayId, action, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectDown(int displayId, float x, float y) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectDown(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectMove(int displayId, float x, float y) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectMove(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectUp(int displayId, float x, float y) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectUp(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectKey(int displayId, int keyCode) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectKey(displayId, keyCode);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    /** 结束用户服务进程：它创建的虚拟屏会随进程一起被系统回收，用于清理历史残留。 */
    public void restartUserService() {
        IShizukuService svc = shizukuService; if (svc == null) return;
        try {
            svc.destory();
        } catch (Throwable ignored) {
        }
        shizukuService = null;
    }

    public boolean injectMoves(int displayId, float[] xs, float[] ys) {
        IShizukuService svc = shizukuService; if (svc == null) return false;
        try {
            return svc.injectMoves(displayId, xs, ys);
        } catch (Throwable throwable) {
            return false;
        }
    }

    public String getLastVirtualDisplayError() {
        IShizukuService svc = shizukuService; if (svc == null) return "";
        try {
            return svc.getLastVirtualDisplayError();
        } catch (Throwable throwable) {
            return "";
        }
    }

    public String diagnoseInjection() {
        IShizukuService svc = shizukuService; if (svc == null) return "服务未连接";
        try {
            return svc.diagnoseInjection();
        } catch (Throwable throwable) {
            return "诊断异常：" + throwable;
        }
    }

    public void releaseAllVirtualDisplays() {
        IShizukuService svc = shizukuService; if (svc == null) return;
        try {
            svc.releaseAllVirtualDisplays();
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
        }
    }

    public void releaseVirtualDisplay(int displayId) {
        IShizukuService svc = shizukuService; if (svc == null) return;
        try {
            svc.releaseVirtualDisplay(displayId);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
        }
    }

    /** 热替换虚拟屏输出 Surface（直渲预览用），返回空串表示成功。 */
    public String setVirtualDisplaySurface(int displayId, android.view.Surface surface) {
        IShizukuService svc = shizukuService; if (svc == null) return "Shizuku 未连接";
        try {
            return svc.setVirtualDisplaySurface(displayId, surface);
        } catch (Throwable throwable) {
            return String.valueOf(throwable);
        }
    }

    /** 最近一次 dump 失败的诊断串（未连接/服务端 shell 输出/异常）。 */
    public String lastDumpDiag = "";

    /** 页面控件树（_64）：uiautomator dump XML 文本，displayId<=0 主屏；失败/未连接返回 null。
     *  升级重装后旧服务进程被强杀/新连接握手未完时首调常报 DeadObjectException：
     *  自动重连重试最多 3 次（0.6s/1.5s/3s 退避），期间 pingBinder 区分 Shizuku 本体失活。 */
    public String dumpWindowHierarchy(int displayId) {
        long[] waits = {600L, 1500L, 3000L};
        String bootLog = null; // 服务进程存活窗口内捞到的启动日志（死因排查）
        for (int attempt = 0; attempt <= waits.length; attempt++) {
            IShizukuService svc = shizukuService;
            if (svc == null) {
                lastDumpDiag = "Shizuku 用户服务未连接，正在重连…（第 " + (attempt + 1) + " 次）\n绑定状态: " + lastBindDiag;
                bindShizukuService();
            } else {
                try {
                    if (attempt > 0 && bootLog == null) bootLog = readBootLog();
                    String xml = svc.dumpWindowHierarchy(displayId);
                    lastDumpDiag = xml != null ? "" : svc.getDumpDiag();
                    return xml;
                } catch (android.os.DeadObjectException e) {
                    lastDumpDiag = "Shizuku 用户服务进程失活（DeadObject），正在重连…（第 " + (attempt + 1) + " 次）\n绑定状态: " + lastBindDiag;
                    // 强制清掉可能残留的死 binder 再重绑
                    unbindForceOnMain();
                    bindShizukuService();
                } catch (Throwable t) {
                    lastDumpDiag = "binder 调用异常: " + t;
                    top.bogey.touch_tool.utils.AppLog.e(t);
                    return null;
                }
            }
            if (attempt < waits.length) {
                try {
                    Thread.sleep(waits[attempt]);
                } catch (InterruptedException ignored) {
                    return null;
                }
                if (!rikka.shizuku.Shizuku.pingBinder()) {
                    lastDumpDiag = "Shizuku 本体未运行（pingBinder 失败）：请打开 Shizuku App 确认服务状态";
                    return null;
                }
            }
        }
        lastDumpDiag += "\n绑定轨迹: " + lastBindDiag;
        if (!lastProbeDiag.isEmpty()) lastDumpDiag += "\n连接后探活: " + lastProbeDiag;
        if (bootLog != null) {
            lastDumpDiag += "\n── 服务进程启动日志（/data/local/tmp/vd-shell.log 尾部）──\n" + bootLog;
        }
        // 兜底抢救（_64q）：uiautomator dump 每次都成功落盘 /sdcard/window_dump.xml，
        // 只是读回之前服务进程被连带杀死——服务死了数据还在，直接从 Shizuku 服务端
        // 独立通道把 60 秒内的新鲜产物抢回来
        String rescued = recoverDumpViaServer();
        if (rescued != null) {
            lastDumpDiag = "（服务进程被 uiautomator 连带杀死，已从独立通道抢救 dump 数据）";
            return rescued;
        }
        String death = collectDeathEvidence();
        if (death != null) lastDumpDiag += "\n── 死亡证据（Shizuku 服务端独立通道采集）──\n" + death;
        if (lastBindDiag.contains("授权 ❌")) {
            lastDumpDiag += "\n💡 重装 APK 后 Shizuku 授权可能失效，请重新授权后再试";
        } else {
            lastDumpDiag += "\n💡 建议：在 Shizuku App 里停止服务后重新启动（或重启手机），再回 App 重试";
        }
        // 对照测试：重试耗尽后用 runCommand 探一次服务进程是否整体失活——
        // id 可通 → 只有 dump 会杀死服务进程（uiautomator 与服务进程互斥类问题）；
        // id 也 DeadObject → 用户服务进程整体没活过，问题在 Shizuku 服务端
        lastDumpDiag += "\n── 对照测试 ──";
        try {
            top.bogey.touch_tool.service.super_user.CmdResult r = runCommand("id");
            lastDumpDiag += "\nrunCommand(id): " + (r == null ? "null（服务未连接）" : (r.getOutput() == null || r.getOutput().isEmpty() ? "（空输出）" : r.getOutput().trim()));
        } catch (Throwable t) {
            lastDumpDiag += "\nrunCommand(id): 异常 " + t;
        }
        return null;
    }

    public CmdResult runCommand(String cmd) {
        IShizukuService svc = shizukuService;
        if (svc != null) {
            try {
                return svc.runCommand(cmd);
            } catch (Throwable e) {
                // 与其它方法保持一致：binder 异常（含 RemoteException/DeadObject）返回安全值，
                // 不上抛 RuntimeException——避免打断整条任务链
                top.bogey.touch_tool.utils.AppLog.e(e);
                shizukuService = null;
                return null;
            }
        }
        return null;
    }

    /** Shizuku（shell uid）读剪贴板：绕开 MIUI「智能允许」对三方应用后台读取的拦截。null=未连接/失败 */
    @Override
    public String getClipboardTextDirect() {
        return getClipboardText();
    }

    /** Shizuku（shell uid）读剪贴板：绕开 MIUI「智能允许」对三方应用后台读取的拦截。null=未连接/失败 */
    /** 剪贴板专用实例的 binder 是否已连接（未连接时弱信号需回退弹窗路径） */
    public boolean isClipServiceBound() {
        return shizukuService != null;
    }

    public String getClipboardText() {
        IShizukuService svc = shizukuService;
        if (svc == null) {
            bindShizukuService();
            // 诊断：绑定状态进 Shizuku 日志（3 秒节流防刷屏），便于定位直读不可用的原因
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastReadDiagAt > 3000L) {
                lastReadDiagAt = now;
                AppLog.add("Shizuku", "直读", "失败：服务未绑定，绑定状态=" + lastBindDiag);
            }
            return null;
        }
        try {
            String text = svc.getClipboardText();
            if (text == null) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastReadDiagAt > 3000L) {
                    lastReadDiagAt = now;
                    AppLog.add("Shizuku", "直读", "返回 null：服务端读取被拒或剪贴板为空（详见 Shizuku 日志「剪贴板读取」条目）");
                }
            }
            return text;
        } catch (Throwable t) {
            shizukuService = null;
            AppLog.add("Shizuku", "直读", "异常（binder 断开）: " + t);
            return null;
        }
    }

    /** 主屏镜像：DisplayManager.createVirtualDisplay（shell uid，无弹窗、无频控）。 */
    public String createMainMirror(int width, int height, android.view.Surface surface) {
        IShizukuService svc = shizukuService; if (svc == null) return "Shizuku 服务未连接";
        try {
            int id = svc.createMainMirror(width, height, surface);
            if (id >= 0) {
                // 建屏成功也要回读诊断（2250）：用户 ROM 冻结镜像时，只有这里有建屏路径信息
                try {
                    String diag = svc.getMainMirrorDiag();
                    top.bogey.touch_tool.utils.AppLog.add("主屏镜像", "启动诊断",
                            "displayId=" + id + (diag == null || diag.isEmpty() ? "" : "｜" + diag));
                } catch (Throwable ignored) {
                }
                return null;
            }
            try {
                String diag = svc.getMainMirrorDiag();
                return "主屏镜像建立失败（SurfaceControl 直建与 DisplayManager 均被拒绝）"
                        + (diag == null || diag.isEmpty() ? "" : "｜" + diag);
            } catch (Throwable ignored) {
                return "主屏镜像建立失败（SurfaceControl 直建与 DisplayManager 均被拒绝）";
            }
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return throwable.getMessage();
        }
    }

    /** HyperOS 可见性保活：重新把镜像屏标记为可见（MIUI 门控解锁）。返回 "OK" 开头=成功。 */
    public String assertMainMirrorVisible() {
        IShizukuService svc = shizukuService; if (svc == null) return "Shizuku 服务未连接";
        try {
            return svc.assertMainMirrorVisible();
        } catch (Throwable t) {
            return "调用失败: " + t.getClass().getSimpleName();
        }
    }

    public void releaseMainMirror() {
        IShizukuService svc = shizukuService; if (svc == null) return;
        try {
            svc.releaseMainMirror();
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
        }
    }

    /** 隐藏 captureDisplay 直采：返回 raw RGBA 管道读端；失败返回 null，详细原因见 getDirectCaptureDiag。 */
    public android.os.ParcelFileDescriptor captureDisplayRaw(int width, int height) {
        IShizukuService svc = shizukuService;
        if (svc == null) return null;
        try {
            return svc.captureDisplayRaw(width, height);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return null;
        }
    }

    public String getDirectCaptureDiag() {
        IShizukuService svc = shizukuService;
        if (svc == null) return "Shizuku 服务未连接";
        try {
            String d = svc.getDirectCaptureDiag();
            return d == null ? "" : d;
        } catch (Throwable throwable) {
            return "读取直采诊断失败: " + throwable.getClass().getSimpleName();
        }
    }

    public String lastProcError = "";

    /** 在 shell uid 服务进程内拉起命令，返回 stdout 管道（key 隔离：screenrecord/screencap 互不顶杀）。 */
    public android.os.ParcelFileDescriptor startProcessStream(String[] cmd, String key) {
        lastProcError = "";
        IShizukuService svc = shizukuService;
        if (svc == null) {
            lastProcError = "Shizuku 服务未连接";
            return null;
        }
        try {
            android.os.ParcelFileDescriptor pfd = svc.startProcessStream2(cmd, key);
            if (pfd == null) lastProcError = "服务端拉起失败";
            return pfd;
        } catch (Throwable throwable) {
            lastProcError = "binder: " + throwable;
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return null;
        }
    }

    public void stopProcessStream(String key) {
        IShizukuService svc = shizukuService; if (svc == null) return;
        try {
            svc.stopProcessStream2(key);
        } catch (Throwable ignored) {
        }
    }

    /** 授权状态诊断（_64j）：重装 APK 后 Shizuku 授权可能被撤销，连接成功也会立即被拒。 */
    private String permDiag() {
        try {
            int g = Shizuku.checkSelfPermission();
            return g == PackageManager.PERMISSION_GRANTED ? "（授权 ✅）" : "（授权 ❌ code=" + g + "，重装后可能被撤销，请在 Shizuku App 里重新授权）";
        } catch (Throwable t) {
            return "（授权状态未知: " + t.getMessage() + "）";
        }
    }

    /** 上次发起 bind 的时间戳：限制重绑频率，避免 bind 风暴把刚启动的服务进程顶掉。 */
    private volatile long lastBindMs = 0L;

    /** 主线程收敛的强制解绑（2230）：CME 修复，见 mainHandler 注释。 */
    private void unbindForceOnMain() {
        // 已在主线程（如 bindShizukuService 内部）：同步执行，保证与紧随的 bind 顺序一致
        if (isMainThread()) {
            try {
                Shizuku.unbindUserService(ARGS, USER_SERVICE_CONNECTION, true);
            } catch (Throwable ignored) {
            }
            return;
        }
        mainHandler.post(() -> {
            try {
                Shizuku.unbindUserService(ARGS, USER_SERVICE_CONNECTION, true);
            } catch (Throwable ignored) {
            }
        });
    }

    /** 服务进程自身的落盘日志尾部（shellLog 写 /data/local/tmp/vd-shell.log），死因排查用。 */
    private String readBootLog() {
        try {
            CmdResult r = runCommand("tail -n 30 /data/local/tmp/vd-shell.log 2>/dev/null");
            return (r == null || r.getOutput() == null || r.getOutput().isEmpty()) ? null : r.getOutput().trim();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 死亡证据采集（_64l）：用户服务死后，走 Shizuku.newProcess（跑在 Shizuku 服务端进程，
     * 与用户服务生命周期无关）读系统 crash 缓冲区和进程表——
     * 崩溃栈（如 SIGSEGV/UncaughtException）会留在 crash 缓冲区，即使进程已死。
     */
    /** 经 Shizuku 服务端独立通道抢救 /sdcard/window_dump.xml（60 秒内的新鲜产物），失败返回 null。 */
    private String recoverDumpViaServer() {
        try {
            String ageOut = serverCmd(new String[]{"sh", "-c", "echo $(( $(date +%s) - $(stat -c %Y /sdcard/window_dump.xml 2>/dev/null || echo 0) ))"});
            int age = -1;
            if (ageOut != null) {
                try {
                    age = Integer.parseInt(ageOut.trim().split("\n")[0].trim());
                } catch (NumberFormatException ignored) {
                }
            }
            // stat 不可用时（age=-1）不放弃，直接尝试读——uiautomator 刚 dump 成功的概率很高
            if (age > 60) return null;
            // 读产物：gzip|base64 输出（tr 去换行，兼容无 -w 参数的 base64 实现）
            java.lang.reflect.Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null, new String[]{"sh", "-c", "gzip -c /sdcard/window_dump.xml | base64 | tr -d '\\n'"}, null, null);
            String b64 = new String(p.getInputStream().readAllBytes()).trim();
            p.destroy();
            StringBuilder sb = new StringBuilder(b64.length());
            for (char c : b64.toCharArray()) {
                if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=') {
                    sb.append(c);
                }
            }
            String s = sb.toString();
            if (s.length() % 4 != 0) s = s.substring(0, s.length() - s.length() % 4);
            byte[] gz = java.util.Base64.getMimeDecoder().decode(s);
            byte[] buf;
            try (java.util.zip.GZIPInputStream gzis = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
                buf = gzis.readAllBytes();
            }
            if (buf.length < 20) return null;
            if (buf[0] == (byte) 0xFF && buf[1] == (byte) 0xFE) {
                return new String(buf, java.nio.charset.StandardCharsets.UTF_16LE);
            }
            return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }

    private String collectDeathEvidence() {
        if (!rikka.shizuku.Shizuku.pingBinder()) return null;
        StringBuilder sb = new StringBuilder();
        // 取最后一段完整崩溃（含异常头，tail 50 行会把异常头截掉只剩栈尾）
        String crash = serverCmd(new String[]{"sh", "-c", "logcat -b crash -d 2>/dev/null | grep -E 'AndroidRuntime|FATAL' | tail -n 100"});
        sb.append("crash 缓冲区: ").append(crash == null || crash.isEmpty() ? "（空，无崩溃记录）" : crash);
        // events 缓冲区的 am_kill/am_proc_died 会记录谁杀的进程、什么原因（_64o）
        String kill = serverCmd(new String[]{"sh", "-c", "logcat -b events -d -t 300 2>/dev/null | grep -iE 'UserService|tombstone' | tail -n 20"});
        sb.append("\n事件缓冲区(杀进程记录): ").append(kill == null || kill.isEmpty() ? "（无）" : kill);
        // tombstone（native 崩溃不进 crash 缓冲区）
        String tomb = serverCmd(new String[]{"sh", "-c", "ls -t /data/tombstones 2>/dev/null | head -n 3"});
        sb.append("\ntombstones: ").append(tomb == null || tomb.isEmpty() ? "（无权限或无记录）" : tomb);
        // 服务进程相关的 logcat main/system 残留（崩溃前的最后遗言）
        String main = serverCmd(new String[]{"sh", "-c", "logcat -d -t 800 2>/dev/null | grep -iE 'shizuku|:UserService|app_process' | tail -n 25"});
        sb.append("\nlogcat 残留: ").append(main == null || main.isEmpty() ? "（无）" : main);
        String ps = serverCmd(new String[]{"sh", "-c", "ps -A 2>/dev/null | grep -iE 'UserService|uiautomator|shizuku|touch_tool' | head -n 15"});
        sb.append("\n相关进程: ").append(ps == null || ps.isEmpty() ? "（无）" : ps);
        // 关键：vd-shell.log 走独立通道读——用户服务一断，runCommand 通道就废了，
        // dump 全程落盘的记录（cmd accessibility 输出/uiautomator 回退）只能从这里捞
        String shellLog = serverCmd(new String[]{"sh", "-c", "tail -n 40 /data/local/tmp/vd-shell.log 2>/dev/null"});
        sb.append("\nvd-shell.log 尾部: ").append(shellLog == null || shellLog.isEmpty() ? "（读不到）" : shellLog);
        return sb.toString();
    }

    /** 在 Shizuku 服务端进程里跑命令（独立于用户服务），读 stdout，最多 50 行。 */
    private String serverCmd(String[] cmd) {
        try {
            // bundled shizuku-api 里 newProcess 是 private，但运行时 binder 通道可用，反射调用
            java.lang.reflect.Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null, cmd, null, null);
            java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            StringBuilder sb = new StringBuilder();
            String line;
            int n = 0;
            while ((line = reader.readLine()) != null && n < 110) {
                sb.append(line).append("\n");
                n++;
            }
            reader.close();
            p.destroy();
            return sb.toString().trim();
        } catch (Throwable t) {
            return "（采集失败: " + t.getMessage() + "）";
        }
    }

    private void bindShizukuService() {
        // 主线程收敛（2230）：库的 connected() 在主线程遍历 listeners map，
        // 任何线程的 bind 都可能与之并发 → CME。非主线程统一 post 回主线程执行。
        if (!isMainThread()) {
            mainHandler.post(this::bindShizukuService);
            return;
        }
        if (shizukuService != null) return;
        // bind 风暴防护（_64j）：重试循环里每次都 unbind(force)+bind 会把刚拉起的进程强杀，
        // 两次 bind 之间至少间隔 3 秒
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastBindMs < 3000L) return;
        lastBindMs = now;
        try {
            if (Shizuku.getVersion() < 12) {
                Shizuku.bindUserService(ARGS, USER_SERVICE_CONNECTION);
                lastBindDiag = "bindUserService（旧版 API）";
            } else {
                int version = Shizuku.peekUserService(ARGS, USER_SERVICE_CONNECTION);
                if (version == -1) {
                    // 关键修正（_64j）：peek=-1 只表示"Shizuku 侧当前没有运行中的用户服务"，
                    // 首次绑定前是正常状态——直接 bind 即可，绝不能 force unbind，
                    // 否则刚拉起的服务进程会被自己杀掉（连上即死的根因）
                    lastBindDiag = "peek 版本=-1（服务未运行，正常首次绑定）";
                    Shizuku.bindUserService(ARGS, USER_SERVICE_CONNECTION);
                } else if (version != USER_SERVICE_VERSION) {
                    // 真正的版本不符（旧服务进程还在跑旧代码）：解绑并强制重启服务
                    try {
                        unbindForceOnMain();
                        lastBindDiag = "peek 版本=" + version + " ≠ " + USER_SERVICE_VERSION + " → 强制重启服务进程";
                    } catch (Exception e) {
                        lastBindDiag = "peek 版本=" + version + "，unbind 异常: " + e;
                    }
                    Shizuku.bindUserService(ARGS, USER_SERVICE_CONNECTION);
                } else {
                    lastBindDiag = "peek 版本=" + version + " ✅，bindUserService";
                    Shizuku.bindUserService(ARGS, USER_SERVICE_CONNECTION);
                }
                lastBindDiag += permDiag();
            }
        } catch (Throwable t) {
            lastBindDiag = "bind 异常: " + t + permDiag();
            top.bogey.touch_tool.utils.AppLog.e(t);
        }
    }

    private void requestShizukuPermission(BooleanResultCallback callback) {
        if (!isValid()) {
            AtomicReference<Shizuku.OnRequestPermissionResultListener> listener = new AtomicReference<>();
            listener.set((requestCode, grantResult) -> {
                Shizuku.removeRequestPermissionResultListener(listener.get());
                callback.onResult(grantResult == PackageManager.PERMISSION_GRANTED);
            });
            Shizuku.addRequestPermissionResultListener(listener.get());
            Shizuku.requestPermission(SHIZUKU_CODE);
        }
    }

    public static boolean existShizuku() {
        return Shizuku.pingBinder();
    }
}
