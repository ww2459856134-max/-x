package top.bogey.touch_tool.service.super_user.shizuku;

import android.content.Context;
import android.os.Binder;
import android.os.SystemClock;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.Surface;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import androidx.annotation.Keep;

import top.bogey.touch_tool.service.super_user.CmdResult;
import top.bogey.touch_tool.service.super_user.shell.CommandShellSession;
import top.bogey.touch_tool.utils.AppLog;

public class ShizukuService extends IShizukuService.Stub {
    private static final String TAG = "VDShellService";
    private final Map<Integer, Object> displays = new java.util.concurrent.ConcurrentHashMap<>();
    /** 建屏唯一名计数器 */
    private int displaySeq = 1;
    /** displayId → 建屏回调（IVirtualDisplayCallback 代理）：setVirtualDisplaySurface 需要 token */
    private final Map<Integer, Object> displayTokens = new java.util.concurrent.ConcurrentHashMap<>();
    private Object displayManagerProxy;
    private String lastDisplayError = "";
    private CommandShellSession commandShellSession;
    /** 主屏镜像 display token（SurfaceControl.createDisplay，scrcpy 同款），releaseMainMirror 用。 */
    private IBinder mainMirrorToken;
    /** 回退通道：DisplayManager 虚拟屏（部分 ROM 允许 shell 建镜像屏）。 */
    private android.hardware.display.VirtualDisplay mainMirrorFallbackVD;
    /** Shizuku 用户服务的 Context（shell uid），DisplayManager 镜像通道用它建屏。 */
    private Context serviceContext;

    public ShizukuService() {
        try {
            commandShellSession = new CommandShellSession("sh");
        } catch (Exception e) {
            AppLog.e(e);
        }
    }

    @Keep
    public ShizukuService(Context context) {
        this();
        this.serviceContext = context;
    }

    @Override
    public void destory() {
        if (commandShellSession != null) {
            commandShellSession.close();
            commandShellSession = null;
        }

        System.exit(0);
    }

    @Override
    public CmdResult runCommand(String cmd) {
        if (commandShellSession == null) return null;
        return commandShellSession.runCommand(cmd);
    }

    /**
     * 在 shell 权限下用隐藏 API 建一块虚拟屏，画面输出到传入的 Surface。
     * 反射方式与参考实现一致：IDisplayManager.asInterface + VirtualDisplayConfig。
     * requestedRefreshRate 由 app 进程算好传入——shell 用户服务进程里读不到可靠的主屏模式，
     * 之前就地取值抓到 LTPO 降频后的 60，副屏被永久锁在低帧率（实测实锤）。
     */
    @Override
    public int createVirtualDisplay(int width, int height, int dpi, int flags, Surface surface) {
        // 兼容旧 AIDL 事务：无外部刷新率时退回进程内取值（不准，仅兜底）
        return createVirtualDisplay2(width, height, dpi, flags, surface, 0f);
    }

    @Override
    public int createVirtualDisplay2(int width, int height, int dpi, int flags, Surface surface, float requestedRefreshRate) {

        try {
            Object displayManager = getDisplayManagerProxy();
            Object config = buildConfig(width, height, dpi, flags, surface, requestedRefreshRate);
            Object callback = newVirtualDisplayCallback();
            Method method = findCreateMethod(displayManager.getClass());
            Object result = method.invoke(displayManager, config, callback, null, "com.android.shell");
            if (!(result instanceof Integer)) {
                Log.w(TAG, "createVirtualDisplay 返回异常：" + result);
                return -1;
            }
            int displayId = (Integer) result;
            if (displayId > 0) {
                displays.put(displayId, result);
                displayTokens.put(displayId, callback);
                lastDisplayError = "";
                // 建屏后回读该 display 的真实模式：确认 requestedRefreshRate 是否被 ROM 采纳
                new Thread(() -> {
                    for (int i = 0; i < 5; i++) {
                        try {
                            Thread.sleep(400L);
                            android.hardware.display.DisplayManager dm =
                                    (android.hardware.display.DisplayManager) top.bogey.touch_tool.MainApplication.getInstance()
                                            .getSystemService(android.content.Context.DISPLAY_SERVICE);
                            if (dm == null) return;
                            android.view.Display d = dm.getDisplay(displayId);
                            if (d == null) continue;
                            StringBuilder modes = new StringBuilder();
                            for (android.view.Display.Mode m : d.getSupportedModes()) {
                                if (modes.length() > 0) modes.append(", ");
                                modes.append((int) m.getRefreshRate()).append("Hz");
                            }
                            lastRefreshRateDiag += "；回读 #" + displayId + " 模式=[" + modes
                                    + "] 当前=" + (int) d.getRefreshRate() + "Hz"
                                    + (d.getRefreshRate() >= lastRequestedRate - 1f ? "（请求已生效 ✓）" : "（ROM 未采纳请求 ✗）");
                            Log.i(TAG, lastRefreshRateDiag);
                            return;
                        } catch (Throwable ignored) {
                        }
                    }
                }, "vd-mode-readback").start();
            } else {
                lastDisplayError = "返回非正数 " + displayId;
            }
            Log.i(TAG, "建屏成功 displayId=" + displayId + " " + width + "x" + height);
            shellLog("建屏 displayId=" + displayId + " " + width + "x" + height + " flags=" + flags);
            return displayId;
        } catch (Throwable throwable) {
            lastDisplayError = throwable.toString();
            Log.e(TAG, "建屏失败", throwable);
            shellLog("建屏失败 flags=" + flags, throwable);
            return -1;
        }
    }

    @Override
    public String getLastVirtualDisplayError() {
        return lastDisplayError == null ? "" : lastDisplayError;
    }

    @Override
    public void releaseAllVirtualDisplays() {
        shellLog("释放全部虚拟屏：" + displays.keySet());
        for (Integer id : new java.util.ArrayList<>(displays.keySet())) {
            releaseVirtualDisplay(id);
        }
        displays.clear();
        displayTokens.clear();
    }

    /**
     * 热替换虚拟屏的输出 Surface（DisplayManagerGlobal.setVirtualDisplaySurface）。
     * 预览页用 SurfaceTexture 直渲时把输出切到预览 Surface，退出时换回 ImageReader。
     * 返回空串表示成功，否则为错误描述。
     */
    @Override
    public String setVirtualDisplaySurface(int displayId, Surface surface) {
        try {
            Object callback = displayTokens.get(displayId);
            if (callback == null) return "display " + displayId + " 不存在或已释放";
            Object displayManager = getDisplayManagerProxy();
            // IDisplayManager.setVirtualDisplaySurface(IVirtualDisplayCallback, Surface)——
            // 第一参数是回调接口（非 IBinder），直接传建屏时保存的 callback 代理
            for (Method method : displayManager.getClass().getMethods()) {
                if (!"setVirtualDisplaySurface".equals(method.getName())) continue;
                Class<?>[] types = method.getParameterTypes();
                if (types.length != 2 || types[1] != Surface.class) continue;
                method.setAccessible(true);
                method.invoke(displayManager, callback, surface);
                Log.i(TAG, "display " + displayId + " Surface 已切换");
                shellLog("display " + displayId + " Surface 已切换");
                return "";
            }
            return "ROM 未提供 setVirtualDisplaySurface";
        } catch (Throwable throwable) {
            Log.w(TAG, "切换 Surface 失败", throwable);
            return String.valueOf(throwable);
        }
    }

    /** 主屏镜像建屏失败的分步诊断。 */
    private String mirrorDiag = "";

    /** 服务进程是否已设隐藏 API 全量豁免（MIUI 上 HiddenApiBypass.invoke 曾查不到隐藏方法）。 */
    private static volatile boolean hiddenApiExempted = false;

    /** 隐藏 API 全量豁免（"L" 前缀覆盖所有类），豁免后普通反射即可访问隐藏方法。 */
    private void ensureHiddenApiExemptions() {
        if (hiddenApiExempted) return;
        try {
            org.lsposed.hiddenapibypass.HiddenApiBypass.setHiddenApiExemptions(new String[]{"L"});
            hiddenApiExempted = true;
            Log.i(TAG, "已设置隐藏 API 全量豁免");
        } catch (Throwable t) {
            Log.w(TAG, "setHiddenApiExemptions 失败: " + t);
        }
    }

    /** 普通反射优先（豁免后可用），失败退回 HiddenApiBypass。 */
    private Object invokeHidden(Class<?> clazz, Object thiz, String name, Class<?>[] types, Object... args) throws Throwable {
        try {
            java.lang.reflect.Method m = clazz.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m.invoke(thiz, args);
        } catch (Throwable t) {
            return org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(clazz, thiz, name, args);
        }
    }

    @Override
    public String getMainMirrorDiag() {
        return mirrorDiag;
    }

    public int createMainMirror(int width, int height, Surface surface) {
        mirrorDiag = "";
        try {
            ensureHiddenApiExemptions();
            releaseMainMirror();
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            // 探针：这个 ROM 的 SurfaceControl / Transaction 到底还剩哪些 Display 相关方法
            StringBuilder avail = new StringBuilder();
            for (java.lang.reflect.Method m : sc.getDeclaredMethods()) {
                if (m.getName().toLowerCase().contains("display")) avail.append(m.getName()).append(' ');
            }
            for (Class<?> c : sc.getDeclaredClasses()) {
                if (c.getSimpleName().equals("Transaction")) {
                    avail.append("｜Transaction: ");
                    for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                        if (m.getName().toLowerCase().contains("display")) avail.append(m.getName()).append(' ');
                    }
                }
            }
            mirrorDiag = "Display相关方法: " + (avail.length() == 0 ? "（无匹配）" : avail.toString());
            // scrcpy 首选路径（wrappers/DisplayManager.java 同款）：隐藏重载
            // DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface)
            // ——DisplayManagerService 在服务端直接镜像指定 displayId，无需手动建屏挂 Surface，
            // 链路最短且不依赖 SurfaceControl/DisplayControl 的建屏 API（Android 15 常被删）。
            // 隐藏重载带 displayIdToMirror 语义，与公开 API 的 AUTO_MIRROR（需 CAPTURE 权限语义）不同
            try {
                Context ctx = serviceContext;
                if (ctx != null) {
                    android.hardware.display.DisplayManager dm =
                            (android.hardware.display.DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                    java.lang.reflect.Method hidden = null;
                    for (java.lang.reflect.Executable e : org.lsposed.hiddenapibypass.HiddenApiBypass
                            .getDeclaredMethods(android.hardware.display.DisplayManager.class)) {
                        if (!(e instanceof java.lang.reflect.Method)) continue;
                        java.lang.reflect.Method m = (java.lang.reflect.Method) e;
                        Class<?>[] ps = m.getParameterTypes();
                        if (m.getName().equals("createVirtualDisplay") && ps.length == 5
                                && ps[0] == String.class && ps[1] == int.class && ps[2] == int.class
                                && ps[3] == int.class && ps[4] == Surface.class) {
                            hidden = m;
                            break;
                        }
                    }
                    if (hidden != null) {
                        Object vd = hidden.invoke(dm, "TouchToolMainMirror", Math.max(1, width),
                                Math.max(1, height), android.view.Display.DEFAULT_DISPLAY, surface);
                        if (vd instanceof android.hardware.display.VirtualDisplay) {
                            mainMirrorToken = null;
                            mainMirrorFallbackVD = (android.hardware.display.VirtualDisplay) vd;
                            int id = mainMirrorFallbackVD.getDisplay() != null
                                    ? mainMirrorFallbackVD.getDisplay().getDisplayId() : -1;
                            mirrorDiag += "｜隐藏DM镜像: 成功 displayId=" + id;
                            Log.i(TAG, "主屏镜像已建立（隐藏 DisplayManager 直镜像）displayId=" + id);
                            return Math.max(1, id);
                        }
                        mirrorDiag += "｜隐藏DM镜像: 返回非 VirtualDisplay";
                    } else {
                        mirrorDiag += "｜隐藏DM镜像: 无 5 参隐藏重载";
                    }
                } else {
                    mirrorDiag += "｜隐藏DM镜像: 无 serviceContext";
                }
            } catch (Throwable t) {
                mirrorDiag += "｜隐藏DM镜像: " + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ":" + t.getMessage());
            }
            // scrcpy 同款：SurfaceFlinger 层直建虚拟显示（screenrecord 同一通道，shell uid
            // 天然有权，不受 DisplayManager/ROM 应用层拦截），再把主屏内容挂到应用传入的 Surface
            Object token;
            try {
                token = invokeHidden(sc, null, "createDisplay",
                        new Class<?>[]{String.class, boolean.class}, "TouchToolMainMirror", false);
            } catch (Throwable t) {
                mirrorDiag += "｜createDisplay 异常: " + t;
                token = null;
            }
            // SurfaceControl.createDisplay 被删的 ROM（Android 15）：DisplayControl 接管建屏
            if (token == null) {
                Class<?> dc = loadDisplayControl();
                if (dc != null) {
                    StringBuilder names = new StringBuilder();
                    for (java.lang.reflect.Method m : dc.getDeclaredMethods()) {
                        String n = m.getName().toLowerCase();
                        if (n.contains("display") || n.contains("reate")) names.append(m.getName()).append(' ');
                    }
                    mirrorDiag += "｜DisplayControl方法: " + (names.length() == 0 ? "（无）" : names);
                    for (String mn : new String[]{"createDisplay", "createVirtualDisplay"}) {
                        try {
                            token = invokeHidden(dc, null, mn,
                                    new Class<?>[]{String.class, boolean.class}, "TouchToolMainMirror", false);
                            if (token != null) {
                                displayControlCreateMethod = mn;
                                break;
                            }
                        } catch (Throwable t) {
                            mirrorDiag += "｜" + mn + ": " + t.getClass().getSimpleName();
                        }
                    }
                } else {
                    mirrorDiag += "｜DisplayControl: 未找到";
                }
            }
            if (token != null) {
                android.graphics.Rect layerRect =
                        new android.graphics.Rect(0, 0, Math.max(1, width), Math.max(1, height));
                boolean attached = attachMirrorSurface(sc, token, surface, layerRect);
                if (attached) {
                    mainMirrorToken = (IBinder) token;
                    Log.i(TAG, "主屏镜像已建立（SurfaceControl 直建）" + width + "x" + height);
                    return 1;
                }
                // 事务设置失败：销毁刚建的 display，防止泄漏
                try {
                    org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(sc, null, "destroyDisplay", token);
                } catch (Throwable ignored) {
                }
            }
            // 回退：DisplayManager 通道（部分 ROM 允许 shell 建镜像虚拟屏）
            Context ctx = serviceContext;
            if (ctx != null) {
                android.hardware.display.DisplayManager dm =
                        (android.hardware.display.DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
                android.hardware.display.VirtualDisplay vd = dm.createVirtualDisplay(
                        "TouchToolMainMirror", width, height, 480, surface,
                        android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                                | android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                        (android.hardware.display.VirtualDisplay.Callback) null, null);
                if (vd != null) {
                    mainMirrorToken = null;
                    mainMirrorFallbackVD = vd;
                    int id = vd.getDisplay() != null ? vd.getDisplay().getDisplayId() : -1;
                    Log.i(TAG, "主屏镜像已建立（DisplayManager 回退）displayId=" + id);
                    return Math.max(1, id);
                }
            }
            return -1;
        } catch (Throwable throwable) {
            if (mirrorDiag.isEmpty()) mirrorDiag = "异常: " + throwable;
            Log.e(TAG, "createMainMirror 失败", throwable);
            return -1;
        }
    }

    /**
     * 把应用 Surface 挂到 display token：优先 Transaction（Android 10+ 标准路径），
     * 失败再走静态 openTransaction/setDisplaySurface/closeTransaction（旧版路径）。
     */
    private boolean attachMirrorSurface(Class<?> sc, Object token, Surface surface, android.graphics.Rect rect) {
        // 路径 A：SurfaceControl.Transaction
        try {
            Class<?> txnClass = null;
            for (Class<?> c : sc.getDeclaredClasses()) {
                if (c.getSimpleName().equals("Transaction")) txnClass = c;
            }
            if (txnClass != null) {
                Object txn = org.lsposed.hiddenapibypass.HiddenApiBypass.newInstance(txnClass);
                invokeHidden(txnClass, txn, "setDisplayLayerStack",
                        new Class<?>[]{IBinder.class, int.class}, token, 0);
                invokeHidden(txnClass, txn, "setDisplayProjection",
                        new Class<?>[]{IBinder.class, int.class, android.graphics.Rect.class, android.graphics.Rect.class},
                        token, 0, rect, rect);
                invokeHidden(txnClass, txn, "setDisplaySurface",
                        new Class<?>[]{IBinder.class, Surface.class}, token, surface);
                invokeHidden(txnClass, txn, "apply", new Class<?>[]{});
                return true;
            }
            mirrorDiag += "｜Transaction类未找到";
        } catch (Throwable t) {
            mirrorDiag += "｜Transaction挂载失败: " + t;
            Log.w(TAG, "Transaction 挂 Surface 失败，回退静态事务: " + t);
        }
        // 路径 B：静态 openTransaction/closeTransaction（scrcpy 旧版同款）
        try {
            invokeHidden(sc, null, "openTransaction", new Class<?>[]{});
            try {
                invokeHidden(sc, null, "setDisplayLayerStack",
                        new Class<?>[]{IBinder.class, int.class}, token, 0);
                invokeHidden(sc, null, "setDisplayProjection",
                        new Class<?>[]{IBinder.class, int.class, android.graphics.Rect.class, android.graphics.Rect.class},
                        token, 0, rect, rect);
                invokeHidden(sc, null, "setDisplaySurface",
                        new Class<?>[]{IBinder.class, Surface.class}, token, surface);
            } finally {
                invokeHidden(sc, null, "closeTransaction", new Class<?>[]{});
            }
            return true;
        } catch (Throwable t) {
            mirrorDiag += "｜静态事务挂载失败: " + t;
            Log.e(TAG, "静态事务挂 Surface 失败", t);
            return false;
        }
    }

    @Override
    public void releaseMainMirror() {
        if (mainMirrorToken != null) {
            try {
                if (!displayControlCreateMethod.isEmpty()) {
                    Class<?> dc = loadDisplayControl();
                    if (dc != null) {
                        String destroy = displayControlCreateMethod.equals("createVirtualDisplay")
                                ? "destroyVirtualDisplay" : "destroyDisplay";
                        invokeHidden(dc, null, destroy, new Class<?>[]{IBinder.class}, mainMirrorToken);
                    }
                } else {
                    Class<?> sc = Class.forName("android.view.SurfaceControl");
                    org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(sc, null, "destroyDisplay", mainMirrorToken);
                }
            } catch (Throwable ignored) {
            }
            mainMirrorToken = null;
            Log.i(TAG, "主屏镜像已释放");
        }
        if (mainMirrorFallbackVD != null) {
            try {
                mainMirrorFallbackVD.release();
            } catch (Throwable ignored) {
            }
            mainMirrorFallbackVD = null;
        }
    }

    /**
     * 隐藏 API 直取主屏：shell uid 持有 READ_FRAME_BUFFER，SurfaceFlinger 合成端
     * 直接出 HardwareBuffer（screencap 同款内核路径），但免去 fork 进程与 13MB
     * stdout 管道传输，单次预期 100~300ms。按系统版本依次尝试三种签名：
     * Android 12+ ScreenCapture.captureDisplay / SurfaceControl.screenshot(Rect,int,int,int)
     * / 旧版 (Rect,int,int,int,int,boolean,int)。
     */
    private String captureDiag = "";

    private static String deep(Throwable t) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        while (t != null && depth < 4) {
            if (depth > 0) sb.append(" <- ");
            sb.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
            t = t.getCause();
            depth++;
        }
        return sb.toString();
    }

    // —— captureScreenHidden 句柄缓存：反射探测与 token 获取只在首次做，热路径零探测。
    // 旧实现每次取图都全扫类/构造器 + getInternalDisplayToken（binder）+ 拼诊断串，白耗 10-20ms
    private static volatile Object cachedDisplayToken;
    private static volatile java.lang.reflect.Constructor<?> cachedTokenCtor;
    private static volatile java.lang.reflect.Method cachedBuild;
    private static volatile java.lang.reflect.Method cachedCaptureDisplay;
    private static volatile java.lang.reflect.Method cachedAsBitmap;
    private static volatile java.lang.reflect.Method cachedSetCaptureMode;
    private static volatile Integer cachedDpuMode; // Android 16+ DPU 回读模式值（不可用为 null）
    /** 负缓存：ScreenCapture 链路已判定不可用，不再每次取图重探（老设备热路径保护）。 */
    private static volatile boolean captureResolveFailed = false;
    /** 连续失败计数：缓存句柄可能 stale（ROM 状态变化），连续失败 3 次清缓存自愈。 */
    private static volatile int captureFailStreak = 0;

    /** 一次性解析 ScreenCapture 链路全部句柄（失败字段保持 null，走旧签名回退）。 */
    private synchronized void resolveCaptureHandles() {
        try {
            Class<?> sc = Class.forName("android.window.ScreenCapture");
            Class<?> argsClass = null;
            for (Class<?> c : sc.getDeclaredClasses()) {
                if (c.getSimpleName().equals("DisplayCaptureArgs")) argsClass = c;
            }
            if (argsClass == null) {
                captureDiag = "未找到 DisplayCaptureArgs 类";
                return;
            }
            Class<?> builderClass = null;
            for (Class<?> c : argsClass.getDeclaredClasses()) {
                if (c.getSimpleName().equals("Builder")) builderClass = c;
            }
            if (builderClass == null) {
                captureDiag = "未找到 DisplayCaptureArgs.Builder";
                return;
            }
            StringBuilder ctorInfo = new StringBuilder("Builder 构造器: ");
            for (java.lang.reflect.Constructor<?> c : builderClass.getDeclaredConstructors()) {
                ctorInfo.append(c.getName().substring(c.getName().lastIndexOf('$') + 1)).append("(");
                Class<?>[] pts = c.getParameterTypes();
                for (int i = 0; i < pts.length; i++) {
                    if (i > 0) ctorInfo.append(",");
                    ctorInfo.append(pts[i].getSimpleName());
                }
                ctorInfo.append(") ");
                // 全量豁免已设（ensureHiddenApiExemptions），按签名直接选：
                // 优先 Builder(IBinder displayToken)（systemui 同款），无参构造兜底
                if (cachedTokenCtor == null && pts.length == 1 && pts[0] == android.os.IBinder.class) {
                    cachedTokenCtor = c;
                }
                if (cachedTokenCtor == null && pts.length == 0) cachedTokenCtor = c;
            }
            if (cachedTokenCtor == null) {
                captureDiag = ctorInfo + "｜无法实例化 Builder";
                return;
            }
            cachedBuild = builderClass.getDeclaredMethod("build");
            cachedCaptureDisplay = sc.getDeclaredMethod("captureDisplay",
                    Class.forName("android.window.ScreenCapture$DisplayCaptureArgs"));
            cachedAsBitmap = null;
            // asBitmap 在 ScreenshotHardwareBuffer 上，captureDisplay 返回值类型即它
            Class<?> ret = cachedCaptureDisplay.getReturnType();
            for (java.lang.reflect.Method m : ret.getMethods()) {
                if (m.getName().equals("asBitmap")) cachedAsBitmap = m;
            }
            cachedDisplayToken = getInternalDisplayToken();
            if (cachedDisplayToken == null) {
                captureDiag = "getInternalDisplayToken 为 null";
                return;
            }
            // Android 16 QPR2+ DPU 回读：CAPTURE_MODE_REQUIRE_OPTIMIZED 让截图走显示
            // 处理器硬件读回（GPU 读回 ~70ms 的官方解法）。存在就缓存，OTA 后自动提速
            try {
                java.lang.reflect.Field f = argsClass.getDeclaredField("CAPTURE_MODE_REQUIRE_OPTIMIZED");
                Integer mode = (Integer) f.get(null);
                java.lang.reflect.Method setMode = null;
                for (java.lang.reflect.Method m : builderClass.getDeclaredMethods()) {
                    if ("setCaptureMode".equals(m.getName())) { setMode = m; break; }
                }
                if (setMode != null) {
                    cachedDpuMode = mode;
                    cachedSetCaptureMode = setMode;
                }
            } catch (Throwable ignored) {
            }
            captureDiag = "句柄已缓存" + (cachedDpuMode != null ? "｜DPU回读可用" : "");
        } catch (Throwable t) {
            captureDiag = "(12+) " + deep(t);
        }
    }

    @Override
    public android.graphics.Bitmap captureScreenHidden() {
        ensureHiddenApiExemptions();
        // 1) Android 12+：ScreenCapture.captureDisplay(DisplayCaptureArgs)——句柄全缓存，
        // 热路径只剩 newInstance→build→captureDisplay→asBitmap→copy 五次调用
        try {
            if (cachedCaptureDisplay == null || cachedDisplayToken == null) {
                // 负缓存生效：已判定 ScreenCapture 不可用就不再重探（老设备每次取图白扫一遍），直接走旧签名回退
                if (!captureResolveFailed) {
                    resolveCaptureHandles();
                    if (cachedCaptureDisplay == null) captureResolveFailed = true;
                }
            }
            if (cachedTokenCtor != null && cachedBuild != null && cachedCaptureDisplay != null
                    && cachedAsBitmap != null && cachedDisplayToken != null) {
                Object builder = cachedTokenCtor.getParameterCount() == 1
                        ? cachedTokenCtor.newInstance(cachedDisplayToken)
                        : cachedTokenCtor.newInstance();
                if (cachedSetCaptureMode != null && cachedDpuMode != null) {
                    try {
                        cachedSetCaptureMode.invoke(builder, cachedDpuMode);
                    } catch (Throwable ignored) {
                    }
                }
                Object args = cachedBuild.invoke(builder);
                Object buffer = cachedCaptureDisplay.invoke(null, args);
                if (buffer != null) {
                    android.graphics.Bitmap b = (android.graphics.Bitmap) cachedAsBitmap.invoke(buffer);
                    if (b != null) {
                        // hardware bitmap 跨 binder 兼容性不确定，统一拷成软件位图
                        android.graphics.Bitmap soft = b.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
                        if (!b.isRecycled()) b.recycle();
                        if (soft != null) {
                            captureFailStreak = 0;
                            return soft;
                        }
                    }
                }
                captureDiag = "captureDisplay 返回 " + buffer;
            }
        } catch (Throwable t) {
            captureDiag = captureDiag + " | (12+) " + deep(t);
            Log.w(TAG, "ScreenCapture.captureDisplay 不可用", t);
        }
        // 缓存句柄连续失败 3 次：可能 stale（ROM 状态变化），清缓存让下次取图重新解析自愈
        captureFailStreak++;
        if (cachedCaptureDisplay != null && captureFailStreak >= 3) {
            cachedDisplayToken = null;
            cachedTokenCtor = null;
            cachedBuild = null;
            cachedCaptureDisplay = null;
            cachedAsBitmap = null;
            cachedSetCaptureMode = null;
            captureResolveFailed = false;
            captureFailStreak = 0;
            captureDiag += "｜连续失败，句柄已清缓存待重解析";
        }
        // 2) Android 10/11：SurfaceControl.screenshot(Rect, int, int, int rotation)
        try {
            android.graphics.Bitmap b = (android.graphics.Bitmap) org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                    android.view.SurfaceControl.class, null, "screenshot",
                    new Class[]{android.graphics.Rect.class, int.class, int.class, int.class},
                    new android.graphics.Rect(), 0, 0, android.view.Surface.ROTATION_0);
            if (b != null) return b;
        } catch (Throwable t) {
            captureDiag = captureDiag + " | (10/11) " + t;
        }
        // 3) Android 9/10 旧签名
        try {
            android.graphics.Bitmap b = (android.graphics.Bitmap) org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                    android.view.SurfaceControl.class, null, "screenshot",
                    new Class[]{android.graphics.Rect.class, int.class, int.class,
                            int.class, int.class, boolean.class, int.class},
                    new android.graphics.Rect(), 0, 0, 0, 0, true, android.view.Surface.ROTATION_0);
            if (b != null) return b;
        } catch (Throwable t) {
            captureDiag = captureDiag + " | (旧) " + t;
        }
        return null;
    }

    /** 按键名隔离的子进程槽：screenrecord（帧流）与 screencap（截屏）各自独立，互不顶杀。 */
    private final java.util.Map<String, java.lang.Process> procProcesses = new HashMap<>();
    private final java.util.Map<String, Thread> procPumps = new HashMap<>();
    private String procDiag = "";

    @Override
    public android.os.ParcelFileDescriptor startProcessStream(String[] cmd) {
        return startProcessStream2(cmd, "legacy");
    }

    @Override
    public android.os.ParcelFileDescriptor startProcessStream2(String[] cmd, String key) {
        stopProcessStream2(key);
        try {
            java.lang.Process proc = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            android.os.ParcelFileDescriptor[] pipe = android.os.ParcelFileDescriptor.createPipe();
            java.io.InputStream in = proc.getInputStream();
            java.io.OutputStream out = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
            Thread pump = new Thread(() -> {
                byte[] b = new byte[16384];
                try {
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                } catch (Throwable ignored) {
                } finally {
                    try { out.close(); } catch (Throwable ignored) { }
                    try { in.close(); } catch (Throwable ignored) { }
                }
            }, "proc-pump-" + key);
            pump.setDaemon(true);
            pump.start();
            // stderr 排水：不读的话 screencap/命令报错写满 64KB 管道后会阻塞子进程不退出
            Thread errDrain = new Thread(() -> {
                try (java.io.InputStream err = proc.getErrorStream()) {
                    byte[] eb = new byte[4096];
                    while (err.read(eb) > 0) {
                        // 丢弃，仅防管道满阻塞
                    }
                } catch (Throwable ignored) {
                }
            }, "proc-err-" + key);
            errDrain.setDaemon(true);
            errDrain.start();
            procProcesses.put(key, proc);
            procPumps.put(key, pump);
            procDiag = "";
            Log.i(TAG, "startProcessStream2[" + key + "]: " + String.join(" ", cmd));
            return pipe[0];
        } catch (Throwable t) {
            procDiag = String.valueOf(t);
            Log.w(TAG, "startProcessStream2[" + key + "] 失败", t);
            stopProcessStream2(key);
            return null;
        }
    }

    @Override
    public void stopProcessStream() {
        stopProcessStream2("legacy");
    }

    @Override
    public void stopProcessStream2(String key) {
        java.lang.Process proc = procProcesses.remove(key);
        if (proc != null) {
            proc.destroy();
            // 等旧实例退出，避免 screenrecord 单实例限制下新进程秒退
            try {
                if (!proc.waitFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (Throwable ignored) {
            }
        }
        procPumps.remove(key);
    }

    @Override
    public String getCaptureDiag() {
        if (procDiag != null && !procDiag.isEmpty()) {
            String d = procDiag;
            procDiag = "";
            return d;
        }
        String d = captureDiag;
        captureDiag = "";
        return d;
    }

    /** 取内置主屏的 SurfaceControl token（多版本签名兼容，scrcpy 同款优先走 DisplayControl）。 */
    /** DisplayControl 类缓存。Android 14+ 该类在 services.jar 里（不在启动类路径），须专用 ClassLoader 加载（scrcpy 同款）。 */
    private static volatile Class<?> displayControlClass;
    /** DisplayControl 上实际可用的建屏方法名（createDisplay / createVirtualDisplay）。 */
    private String displayControlCreateMethod = "";

    /** 加载 DisplayControl：优先 services.jar 专用 ClassLoader（Android 14+），失败回退启动类路径直载。 */
    private Class<?> loadDisplayControl() {
        Class<?> c = displayControlClass;
        if (c != null) return c;
        synchronized (ShizukuService.class) {
            if (displayControlClass != null) return displayControlClass;
            Throwable last = null;
            for (String name : new String[]{"com.android.server.display.DisplayControl",
                    "android.os.DisplayControl", "android.hardware.display.DisplayControl"}) {
                try {
                    Class<?> clzf = Class.forName("com.android.internal.os.ClassLoaderFactory");
                    java.lang.reflect.Method create = clzf.getDeclaredMethod("createClassLoader",
                            String.class, String.class, String.class, ClassLoader.class,
                            int.class, boolean.class, String.class);
                    ClassLoader cl = (ClassLoader) create.invoke(null,
                            "/system/framework/services.jar", null, null,
                            ClassLoader.getSystemClassLoader(), 0, true, null);
                    Class<?> loaded = cl.loadClass(name);
                    java.lang.reflect.Method loadLibrary0 = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
                    loadLibrary0.setAccessible(true);
                    loadLibrary0.invoke(Runtime.getRuntime(), loaded, "android_servers");
                    displayControlClass = loaded;
                    Log.i(TAG, "DisplayControl 已加载: " + name);
                    return loaded;
                } catch (Throwable t) {
                    last = t;
                    try { // 回退：启动类路径直载（旧版本 DisplayControl 不在 services.jar）
                        displayControlClass = Class.forName(name);
                        return displayControlClass;
                    } catch (Throwable ignored) {
                    }
                }
            }
            Log.w(TAG, "DisplayControl 加载失败: " + last);
            return null;
        }
    }

    private Object getInternalDisplayToken() {
        StringBuilder err = new StringBuilder();
        // 1) scrcpy 同款：DisplayControl（Android 14+ 在 services.jar，须专用 ClassLoader）
        try {
            Class<?> dc = loadDisplayControl();
            if (dc == null) {
                err.append("DisplayControl: 未找到; ");
            } else {
                long[] ids = (long[]) invokeHidden(dc, null, "getPhysicalDisplayIds", new Class<?>[]{});
                if (ids != null && ids.length > 0) {
                    Object t = invokeHidden(dc, null, "getPhysicalDisplayToken", new Class<?>[]{long.class}, ids[0]);
                    if (t != null) return t;
                    err.append("DisplayControl token=null; ");
                } else {
                    err.append("DisplayControl ids=").append(ids == null ? "null" : ids.length).append("; ");
                }
            }
        } catch (Throwable t) {
            err.append("DisplayControl: ").append(t.getClass().getSimpleName()).append("; ");
        }
        // 2) SurfaceControl.getInternalDisplayToken
        try {
            Object t = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                    android.view.SurfaceControl.class, null, "getInternalDisplayToken");
            if (t != null) return t;
            err.append("InternalDisplayToken=null; ");
        } catch (Throwable t) {
            err.append("InternalDisplayToken: ").append(t.getClass().getSimpleName()).append("; ");
        }
        // 3) SurfaceControl.getPhysicalDisplayIds / getPhysicalDisplayToken
        try {
            long[] ids = (long[]) org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                    android.view.SurfaceControl.class, null, "getPhysicalDisplayIds");
            if (ids != null && ids.length > 0) {
                Object t = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                        android.view.SurfaceControl.class, null, "getPhysicalDisplayToken", ids[0]);
                if (t != null) return t;
            }
            err.append("SC ids=").append(ids == null ? "null" : ids.length).append("; ");
        } catch (Throwable t) {
            err.append("SC: ").append(t.getClass().getSimpleName()).append("; ");
        }
        // 3.5) Display 隐藏方法 getPhysicalDisplayId（Display 是公开类，MIUI 裁不到）
        // → SurfaceControl.getPhysicalDisplayToken(long)
        try {
            Context ctx = serviceContext;
            android.hardware.display.DisplayManager dm = ctx != null
                    ? (android.hardware.display.DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE) : null;
            android.view.Display d = dm != null ? dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
            if (d != null) {
                long pid = -1L;
                try {
                    pid = (Long) org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                            android.view.Display.class, d, "getPhysicalDisplayId");
                } catch (Throwable t) {
                    err.append("Display.getPhysicalDisplayId: ").append(t.getClass().getSimpleName()).append("; ");
                }
                if (pid >= 0) {
                    try {
                        Object t = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                                android.view.SurfaceControl.class, null, "getPhysicalDisplayToken", pid);
                        if (t != null) return t;
                        err.append("token(id=").append(pid).append(")=null; ");
                    } catch (Throwable t) {
                        err.append("getPhysicalDisplayToken: ").append(t.getClass().getSimpleName()).append("; ");
                    }
                }
            } else {
                err.append("主屏 Display=null; ");
            }
        } catch (Throwable t) {
            err.append("Display: ").append(t.getClass().getSimpleName()).append("; ");
        }
        // 4) SurfaceControl.getBuiltInDisplay(BUILT_IN_DISPLAY_ID_MAIN)
        try {
            Object t = org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(
                    android.view.SurfaceControl.class, null, "getBuiltInDisplay", 0);
            if (t != null) return t;
            err.append("BuiltInDisplay=null");
        } catch (Throwable t) {
            err.append("BuiltInDisplay: ").append(t.getClass().getSimpleName());
        }
        captureDiag = (captureDiag == null ? "" : captureDiag) + " | token 获取: " + err;
        return null;
    }

    @Override
    public void releaseVirtualDisplay(int displayId) {
        displays.remove(displayId);
        displayTokens.remove(displayId);
        // 不再注入 HOME「关闭该屏上的窗口」：display 随 Surface 释放立即销毁，按键无任何
        // 作用；且销毁前夜注入的 HOME 无处落地，MIUI 会把它路由成唤起超级小爱——
        // 用户实测每次点「关闭副屏」屏幕底部都弹出「我在听…」AI 面板（根因即此行）。
        // 应用清理由关闭流程的 force-stop（关闭副屏时关闭应用开关）负责
    }

    /**
     * 触摸注入：input -d 命令在部分机型会把事件丢掉，这里直接用 InputManager 注入，
     * 并通过隐藏方法 InputEvent.setDisplayId 指定目标屏（与参考实现一致）。
     */
    @Override
    public boolean injectTap(int displayId, float x, float y) {
        try {
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
            setDisplayId(down, displayId);
            boolean downOk = inject(down);
            shellLog("injectTap down display=" + displayId + " x=" + x + " y=" + y + " ok=" + downOk);
            down.recycle();
            Thread.sleep(40L);
            long upTime = SystemClock.uptimeMillis();
            MotionEvent up = MotionEvent.obtain(now, upTime, MotionEvent.ACTION_UP, x, y, 0);
            setDisplayId(up, displayId);
            boolean upOk = inject(up);
            up.recycle();
            shellLog("injectTap up ok=" + upOk);
            if (!downOk && !upOk) {
                return execInput("input -d " + displayId + " tap " + (int) x + " " + (int) y);
            }
            return downOk && upOk;
        } catch (Throwable throwable) {
            shellLog("injectTap 异常", throwable);
            return false;
        }
    }

    @Override
    public boolean injectSwipe(int displayId, float x1, float y1, float x2, float y2, int durationMs) {
        try {
            int steps = Math.max(4, Math.min(30, durationMs / 16));
            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0);
            setDisplayId(down, displayId);
            boolean ok = inject(down);
            down.recycle();
            for (int i = 1; i <= steps; i++) {
                float ratio = i / (float) steps;
                float x = x1 + (x2 - x1) * ratio;
                float y = y1 + (y2 - y1) * ratio;
                long eventTime = SystemClock.uptimeMillis();
                MotionEvent move = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_MOVE, x, y, 0);
                setDisplayId(move, displayId);
                ok &= inject(move);
                move.recycle();
                Thread.sleep(Math.max(4L, durationMs / (long) steps));
            }
            long upTime = SystemClock.uptimeMillis();
            MotionEvent up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x2, y2, 0);
            setDisplayId(up, displayId);
            ok &= inject(up);
            up.recycle();
            return ok;
        } catch (Throwable throwable) {
            Log.e(TAG, "injectSwipe 失败", throwable);
            return false;
        }
    }

    @Override
    public boolean injectKey(int displayId, int keyCode) {
        try {
            long now = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
            setDisplayId(down, displayId);
            boolean ok = inject(down);
            // 抬起时间戳必须固定：此前 up 取实时时钟，down/up 之间是 AIDL 往返的真实
            // 耗时，系统负载高时（建屏/启动应用并发）超过 400ms 就被判成「长按」——
            // launchAppReliable 启动前注入的 HOME 键因此变成「长按 Home」，MIUI 直接
            // 唤起超级小爱（屏幕底部弹「我在听…」AI 面板）。固定 60ms 短按消除该竞态
            KeyEvent up = new KeyEvent(now, now + 60, KeyEvent.ACTION_UP, keyCode, 0);
            setDisplayId(up, displayId);
            ok &= inject(up);
            return ok;
        } catch (Throwable throwable) {
            Log.e(TAG, "injectKey 失败", throwable);
            return false;
        }
    }

    /**
     * 分步注入走常驻 sh 里的 input motionevent：每个事件一次 shell 往返（约 20~40ms），
     * 比整段 swipe 跟手，也比每次新起进程快。
     */
    @Override
    public boolean injectMotion(int displayId, int action, float x, float y) {
        try {
            String name;
            switch (action) {
                case 0 -> name = "DOWN";
                case 1 -> name = "MOVE";
                case 2 -> name = "UP";
                default -> name = "CANCEL";
            }
            String command = "input -d " + displayId + " motionevent " + name + " " + (int) x + " " + (int) y;
            if (commandShellSession != null) {
                CmdResult result = commandShellSession.runCommand(command);
                boolean ok = result != null && result.getResult();
                if (!ok) shellLog("injectMotion 失败 " + command);
                return ok;
            }
            return execInput(command);
        } catch (Throwable throwable) {
            shellLog("injectMotion 异常", throwable);
            return false;
        }
    }

    @Override
    public boolean injectMoves(int displayId, float[] xs, float[] ys) {
        if (xs == null || ys == null || xs.length == 0 || xs.length != ys.length) return false;
        try {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < xs.length; i++) {
                if (i > 0) sb.append("; ");
                sb.append("input -d ").append(displayId).append(" motionevent MOVE ")
                        .append((int) xs[i]).append(' ').append((int) ys[i]);
            }
            if (commandShellSession != null) {
                CmdResult result = commandShellSession.runCommand(sb.toString());
                return result != null && result.getResult();
            }
            return execInput(sb.toString());
        } catch (Throwable throwable) {
            shellLog("injectMoves 异常", throwable);
            return false;
        }
    }

    private long touchDownTime = 0L;

    /** 手势分步注入：DOWN/MOVE/UP 由客户端按序调用，滑动、拖拽、长按都靠这条链。 */
    @Override
    public boolean injectDown(int displayId, float x, float y) {
        try {
            touchDownTime = SystemClock.uptimeMillis();
            MotionEvent event = MotionEvent.obtain(touchDownTime, touchDownTime, MotionEvent.ACTION_DOWN, x, y, 0);
            setDisplayId(event, displayId);
            boolean ok = inject(event);
            event.recycle();
            if (!ok) shellLog("injectDown 失败 display=" + displayId + " x=" + x + " y=" + y);
            return ok;
        } catch (Throwable throwable) {
            shellLog("injectDown 异常", throwable);
            return false;
        }
    }

    @Override
    public boolean injectMove(int displayId, float x, float y) {
        try {
            long now = SystemClock.uptimeMillis();
            if (touchDownTime == 0L) touchDownTime = now;
            MotionEvent event = MotionEvent.obtain(touchDownTime, now, MotionEvent.ACTION_MOVE, x, y, 0);
            setDisplayId(event, displayId);
            boolean ok = inject(event);
            event.recycle();
            return ok;
        } catch (Throwable throwable) {
            shellLog("injectMove 异常", throwable);
            return false;
        }
    }

    @Override
    public boolean injectUp(int displayId, float x, float y) {
        try {
            long now = SystemClock.uptimeMillis();
            if (touchDownTime == 0L) touchDownTime = now;
            MotionEvent event = MotionEvent.obtain(touchDownTime, now, MotionEvent.ACTION_UP, x, y, 0);
            setDisplayId(event, displayId);
            boolean ok = inject(event);
            event.recycle();
            touchDownTime = 0L;
            return ok;
        } catch (Throwable throwable) {
            shellLog("injectUp 异常", throwable);
            return false;
        }
    }

    /** 在服务进程里直接跑 input 命令，作为注入失败时的兜底。 */
    private boolean execInput(String command) {
        try {
            Process process = Runtime.getRuntime().exec(new String[]{"sh", "-c", command});
            int code = process.waitFor();
            shellLog("execInput code=" + code + " cmd=" + command);
            return code == 0;
        } catch (Throwable throwable) {
            shellLog("execInput 异常 cmd=" + command, throwable);
            return false;
        }
    }

    /** 逐项诊断注入链路，返回可读结论（不依赖 logcat）。 */
    @Override
    public String diagnoseInjection() {
        StringBuilder sb = new StringBuilder();
        sb.append("== 建屏刷新率诊断 ==\n").append(lastRefreshRateDiag)
                .append("\n（若反射成功但 dumpsys display 里副屏仍是 60Hz，说明 ROM 无视 requested 值锁死虚拟屏 60Hz）\n\n");
        try {
            Class<?> managerClass = Class.forName("android.hardware.input.InputManager");
            sb.append("InputManager 类可加载\n");
            Object manager = managerClass.getMethod("getInstance").invoke(null);
            sb.append("getInstance=").append(manager == null ? "null" : manager.getClass().getName()).append('\n');
            Method found = null;
            for (Method method : managerClass.getMethods()) {
                if ("injectInputEvent".equals(method.getName()) && method.getParameterTypes().length == 2) {
                    found = method;
                    break;
                }
            }
            sb.append("injectInputEvent=").append(found == null ? "未找到" : Arrays.toString(found.getParameterTypes())).append('\n');
            try {
                Method setDisplayId = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
                setDisplayId.setAccessible(true);
                sb.append("InputEvent.setDisplayId 可用\n");
            } catch (Throwable throwable) {
                sb.append("InputEvent.setDisplayId 不可用: ").append(throwable).append('\n');
            }
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0);
            down.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            Method setDisplayId = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
            setDisplayId.setAccessible(true);
            setDisplayId.invoke(down, 0);
            if (found != null) {
                Object ok = found.invoke(manager, down, 0);
                sb.append("注入主屏(display 0) 返回=").append(ok).append('\n');
                Object ok2 = found.invoke(manager, down, 1);
                sb.append("注入主屏(WAIT) 返回=").append(ok2).append('\n');
            }
            down.recycle();
            sb.append("进程 uid=").append(android.os.Process.myUid()).append('\n');
        } catch (Throwable throwable) {
            sb.append("诊断异常: ").append(throwable).append('\n');
        }
        shellLog("诊断结果:\n" + sb);
        return sb.toString();
    }

    private void setDisplayId(InputEvent event, int displayId) throws Exception {
        Method method = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
        method.setAccessible(true);
        method.invoke(event, displayId);
    }

    /** shell 进程里的日志：logcat 读不到，直接落盘方便排查。 */
    private static long lastShellLogMs = 0L;

    /** 限流：高频注入路径每秒最多写一条，避免每帧一次文件 IO。 */
    private static void shellLog(String message) {
        long now = System.currentTimeMillis();
        if (now - lastShellLogMs < 1000L) return;
        lastShellLogMs = now;
        try {
            java.io.File dir = new java.io.File("/data/local/tmp");
            if (!dir.exists()) dir.mkdirs();
            try (java.io.FileWriter writer = new java.io.FileWriter(new java.io.File(dir, "vd-shell.log"), true)) {
                writer.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date())
                        + " " + message + "\n");
            }
        } catch (Throwable ignored) {
        }
    }

    private static void shellLog(String message, Throwable throwable) {
        shellLog(message + " | " + android.util.Log.getStackTraceString(throwable));
    }

    private Object inputManager;
    private Method injectInputEvent;

    private boolean inject(InputEvent event) throws Exception {
        try {
            if (event instanceof MotionEvent motionEvent) {
                motionEvent.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            } else if (event instanceof KeyEvent keyEvent) {
                keyEvent.setSource(android.view.InputDevice.SOURCE_KEYBOARD);
            }
        } catch (Throwable ignored) {
        }
        if (inputManager == null) {
            Class<?> managerClass = Class.forName("android.hardware.input.InputManager");
            inputManager = managerClass.getMethod("getInstance").invoke(null);
            for (Method method : managerClass.getMethods()) {
                if ("injectInputEvent".equals(method.getName()) && method.getParameterTypes().length == 2) {
                    method.setAccessible(true);
                    injectInputEvent = method;
                    break;
                }
            }
        }
        if (injectInputEvent == null || inputManager == null) throw new IllegalStateException("找不到 injectInputEvent");
        Object result = injectInputEvent.invoke(inputManager, event, 0);
        boolean ok = result instanceof Boolean && (Boolean) result;
        if (!ok) {
            // 换 WAIT_FOR_RESULT 再试一次
            try {
                result = injectInputEvent.invoke(inputManager, event, 1);
                ok = result instanceof Boolean && (Boolean) result;
            } catch (Throwable ignored) {
            }
        }
        if (!ok) {
            shellLog("injectInputEvent 拒绝：返回 " + result
                    + " 方法=" + injectInputEvent.getName()
                    + " 参数=" + java.util.Arrays.toString(injectInputEvent.getParameterTypes())
                    + " manager=" + inputManager.getClass().getName());
        }
        return ok;
    }

    private Object getDisplayManagerProxy() throws Exception {
        if (displayManagerProxy != null) return displayManagerProxy;
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "display");
        if (!(binder instanceof IBinder)) throw new IllegalStateException("拿不到 display 服务");
        Method asInterface = Class.forName("android.hardware.display.IDisplayManager$Stub")
                .getDeclaredMethod("asInterface", IBinder.class);
        asInterface.setAccessible(true);
        displayManagerProxy = asInterface.invoke(null, binder);
        if (displayManagerProxy == null) throw new IllegalStateException("asInterface 返回空");
        return displayManagerProxy;
    }

    private float refreshRate() {
        // 取主屏支持的最高刷新率：此前跟随「当前刷新率」，LTPO 机型在静止页面时
        // 主屏会降到 60/30Hz，建屏瞬间抓到低值，副屏渲染就被永久锁在低帧率——
        // 表现为滑动卡顿、预览刷新率上不去
        float best = 0f;
        try {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) top.bogey.touch_tool.MainApplication.getInstance()
                            .getSystemService(android.content.Context.DISPLAY_SERVICE);
            if (dm != null) {
                android.view.Display display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                if (display != null) {
                    for (android.view.Display.Mode mode : display.getSupportedModes()) {
                        if (mode.getRefreshRate() > best) best = mode.getRefreshRate();
                    }
                    if (display.getRefreshRate() > best) best = display.getRefreshRate();
                }
            }
        } catch (Throwable ignored) {
        }
        if (best < 60f) best = 60f;
        return best;
    }

    /** 最近一次建屏的刷新率请求诊断（注入自检里展示）：确认 setRequestedRefreshRate 反射是否成功。 */
    public static volatile String lastRefreshRateDiag = "（尚未建屏）";
    /** 最近一次建屏请求的刷新率（回读校验用）。 */
    private volatile float lastRequestedRate = 0f;

    private Object buildConfig(int width, int height, int dpi, int flags, Surface surface, float requestedRate) throws Exception {
        Class<?> builderClass = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
        // 每块屏唯一名字：部分 ROM 对同名显示会顶掉旧屏（开第二个关第一个），
        // 唯一化后多副屏并存才可靠
        if (requestedRate < 60f) requestedRate = 60f;
        lastRequestedRate = requestedRate;
        Object builder = builderClass.getConstructor(String.class, int.class, int.class, int.class)
                .newInstance("TouchToolVD-" + String.format("%04x", displaySeq++), width, height, dpi);
        try {
            builderClass.getMethod("setFlags", int.class).invoke(builder, flags);
        } catch (Throwable ignored) {
        }
        try {
            builderClass.getMethod("setRequestedRefreshRate", float.class).invoke(builder, requestedRate);
            lastRefreshRateDiag = "Builder.setRequestedRefreshRate(" + requestedRate + ") 成功";
        } catch (Throwable methodMiss) {
            // 字段级兜底：部分版本 Builder 没有 setRequestedRefreshRate 方法，
            // 直接反射写 config 的 requestedRefreshRate 字段（隐藏字段，部分版本存在）
            boolean fieldOk = false;
            try {
                Object config = builderClass.getMethod("build").invoke(builder);
                for (Class<?> c = config.getClass(); c != null && !fieldOk; c = c.getSuperclass()) {
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        String name = f.getName().replace("_", "").toLowerCase();
                        if (!name.contains("requestedrefreshrate") && !name.contains("refreshrate")) continue;
                        f.setAccessible(true);
                        try {
                            if (f.getType() == float.class) {
                                f.setFloat(config, requestedRate);
                                fieldOk = true;
                            } else {
                                // Fps 之类的包装类型：尝试 float 单参构造
                                Object wrapped = f.getType().getConstructor(float.class).newInstance(requestedRate);
                                f.set(config, wrapped);
                                fieldOk = true;
                            }
                        } catch (Throwable ignored2) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            lastRefreshRateDiag = fieldOk
                    ? "Builder 无 setRequestedRefreshRate 方法，已字段级写入 requestedRefreshRate=" + requestedRate
                    : "setRequestedRefreshRate 不可用且无 requestedRefreshRate 字段（" + methodMiss + "）——请求从未发出";
        }
        if (surface != null) {
            try {
                builderClass.getMethod("setSurface", Surface.class).invoke(builder, surface);
            } catch (Throwable throwable) {
                Log.w(TAG, "Builder 不支持 setSurface", throwable);
            }
        }
        return builderClass.getMethod("build").invoke(builder);
    }

    private Object newVirtualDisplayCallback() throws Exception {
        final Binder token = new Binder() {
            @Override
            public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                return true;
            }
        };
        ClassLoader loader = ShizukuService.class.getClassLoader();
        Class<?> callbackClass = Class.forName("android.hardware.display.IVirtualDisplayCallback", false, loader);
        return Proxy.newProxyInstance(loader, new Class[]{callbackClass}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                String name = method.getName();
                if ("asBinder".equals(name)) return token;
                Class<?> returnType = method.getReturnType();
                if (returnType == boolean.class) return false;
                if (returnType == int.class) return 0;
                if (returnType == long.class) return 0L;
                return null;
            }
        });
    }

    private Method findCreateMethod(Class<?> clazz) throws Exception {
        for (Method method : clazz.getMethods()) {
            if (!"createVirtualDisplay".equals(method.getName())) continue;
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 4 && "android.hardware.display.VirtualDisplayConfig".equals(types[0].getName())) {
                method.setAccessible(true);
                return method;
            }
        }
        throw new NoSuchMethodException("找不到含 VirtualDisplayConfig 的 createVirtualDisplay");
    }
}