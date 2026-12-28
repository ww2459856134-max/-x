package top.bogey.touch_tool.service.super_user.shizuku;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Build;
import android.os.IBinder;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Shell UserService 进程内的主屏 on-demand 直采引擎（由 ShizukuService.captureDisplayRaw 调用）。
 *
 * <p>与常驻虚拟屏镜像不同，每次调用直接走系统隐藏的 display capture 接口拿到当前合成帧：
 * Android 12/13 用 SurfaceControl.DisplayCaptureArgs；Android 14+ 逐步迁到
 * android.window.ScreenCapture.DisplayCaptureArgs；Android 16 QPR2 / 17 的社区适配又出现
 * ScreenCaptureParams + 异步 capture()。不同 ROM 可能删方法/改签名，所以这里逐路径 try，
 * 全部失败返回 null，由 App 侧回退现有的 shell raw screencap。</p>
 *
 * <p>注意：本类只用反射访问隐藏类型，避免在 Android 24/25 上验证类时解析 API 26+ 的
 * HardwareBuffer/ColorSpace。</p>
 */
final class HiddenDisplayCaptureEngine {
    private HiddenDisplayCaptureEngine() {
    }

    static final class Result {
        final Bitmap bitmap;
        final String path;
        final String diag;

        Result(Bitmap bitmap, String path, String diag) {
            this.bitmap = bitmap;
            this.path = path;
            this.diag = diag;
        }
    }

    private static volatile boolean hiddenExempted = false;
    private static volatile Class<?> displayControlClass;
    private static volatile String displayControlError = "";
    /** 2269：SDK36+ 先探测新版 ScreenCaptureParams 的 DPU optimized 路径；失败过则本进程不再优先重试。 */
    private static volatile boolean asyncOptimizedUnavailable = false;

    /**
     * 串行化：直采一次只允许一个在飞，避免并发分配多个全帧位图把 shell 服务打爆。
     *
     * @param existingDisplayControl 已由 ShizukuService 的 ClassLoader 加载的 DisplayControl 类。
     *        必须复用：android_servers.so 在进程内只能被一个 ClassLoader open，另一个 ClassLoader 会
     *        UnsatisfiedLinkError("already opened by ClassLoader ...")（Android 16 / HyperOS 实测）。
     */
    static synchronized Result capture(int width, int height, Class<?> existingDisplayControl) {
        if (existingDisplayControl != null && displayControlClass == null) {
            displayControlClass = existingDisplayControl;
        }
        int sdk = Build.VERSION.SDK_INT;
        StringBuilder diag = new StringBuilder("SDK=").append(sdk);
        try {
            ensureHiddenApiExempted();
            int w = Math.max(1, width);
            int h = Math.max(1, height);

            if (sdk >= 31) {
                Bitmap b;
                if (sdk >= 36 && !asyncOptimizedUnavailable) {
                    // Android 16 QPR2 / 17 的 optimized 模式只在新 ScreenCaptureParams.Builder 上：
                    // 旧 DisplayCaptureArgs.Builder 即使 captureDisplay 成功，也不一定暴露 setCaptureMode。
                    boolean[] optimizedApplied = new boolean[1];
                    b = tryAsyncScreenCaptureOnce(diag, "asyncOptimized", true, optimizedApplied);
                    if (b != null) {
                        if (optimizedApplied[0]) return new Result(b, "asyncOptimized", diag.toString());
                        // 新 API 有 capture() 但不支持 setCaptureMode：不切路径，回到已验证的旧路径。
                    }
                    asyncOptimizedUnavailable = true;
                    b = null;
                }
                if (sdk >= 34) {
                    b = tryCaptureArgs("android.window.ScreenCapture", w, h, diag, "windowScreenCapture");
                    if (b == null) b = tryCaptureArgs("android.view.SurfaceControl", w, h, diag, "surfaceControl");
                } else {
                    b = tryCaptureArgs("android.view.SurfaceControl", w, h, diag, "surfaceControl");
                    if (b == null) b = tryCaptureArgs("android.window.ScreenCapture", w, h, diag, "windowScreenCapture");
                }
                if (b != null) return new Result(b, "captureArgs", diag.toString());
                b = tryAsyncScreenCapture(diag, "asyncScreenCapture");
                if (b != null) return new Result(b, "asyncCapture", diag.toString());
            }

            if (sdk >= 28) {
                Bitmap b = tryLegacyScreenshot(w, h, diag, true);
                if (b != null) return new Result(b, "SurfaceControl.screenshot4", diag.toString());
            }
            if (sdk >= 24) {
                Bitmap b = tryLegacyScreenshot(w, h, diag, false);
                if (b != null) return new Result(b, "SurfaceControl.screenshot2", diag.toString());
            }

            append(diag, "无可用隐藏截屏路径", null);
            return new Result(null, "fail", diag.toString());
        } catch (Throwable t) {
            append(diag, "capture", t);
            return new Result(null, "fail", diag.toString());
        }
    }

    private static void ensureHiddenApiExempted() {
        if (hiddenExempted) return;
        try {
            org.lsposed.hiddenapibypass.HiddenApiBypass.setHiddenApiExemptions(new String[]{"L"});
            hiddenExempted = true;
        } catch (Throwable ignored) {
        }
    }

    // ---------------- Android 12+ DisplayCaptureArgs 路径 ----------------

    private static Bitmap tryCaptureArgs(String className, int w, int h, StringBuilder diag, String label) {
        try {
            Class<?> captureClass = Class.forName(className);
            Class<?> argsClass = Class.forName(className + "$DisplayCaptureArgs");
            Class<?> builderClass = Class.forName(className + "$DisplayCaptureArgs$Builder");
            IBinder token = mainDisplayToken(diag);
            if (token == null) {
                append(diag, label + " 无主屏 token", null);
                return null;
            }
            // 2268：Android 16 QPR2 / 17 的 DPU 生产化回读。先请求 CAPTURE_MODE_REQUIRE_OPTIMIZED=1；
            // 系统若无法走优化路径会抛异常/返回空，必须以普通模式重试，不能直接丢掉直采。
            boolean[] optimizedApplied = new boolean[1];
            Bitmap b = captureArgsOnce(captureClass, argsClass, builderClass, token, w, h,
                    true, optimizedApplied, diag, label);
            if (b != null) return b;
            if (optimizedApplied[0]) {
                append(diag, label + " optimized失败→普通重试", null);
                return captureArgsOnce(captureClass, argsClass, builderClass, token, w, h,
                        false, new boolean[1], diag, label);
            }
            return null;
        } catch (Throwable t) {
            append(diag, label, t);
            return null;
        }
    }

    private static Bitmap captureArgsOnce(Class<?> captureClass, Class<?> argsClass, Class<?> builderClass,
                                         IBinder token, int w, int h, boolean requestOptimized,
                                         boolean[] optimizedApplied, StringBuilder diag, String label) {
        Object args = null;
        try {
            // 隐藏框架的 Builder 构造器/方法在部分 ROM 上不是 public，必须走 getDeclared* + setAccessible。
            java.lang.reflect.Constructor<?> builderCtor = builderClass.getDeclaredConstructor(IBinder.class);
            builderCtor.setAccessible(true);
            Object builder = builderCtor.newInstance(token);
            try {
                Method setSize = builderClass.getDeclaredMethod("setSize", int.class, int.class);
                setSize.setAccessible(true);
                setSize.invoke(builder, w, h);
            } catch (Throwable ignored) {
            }
            if (requestOptimized) {
                try {
                    Method setMode = builderClass.getDeclaredMethod("setCaptureMode", int.class);
                    setMode.setAccessible(true);
                    setMode.invoke(builder, 1); // CAPTURE_MODE_REQUIRE_OPTIMIZED
                    optimizedApplied[0] = true;
                } catch (Throwable ignored) {
                    // 旧系统/该 Builder 版本没有 optimized flag：不伪造成功，直接走普通 capture。
                }
            }
            Method build = builderClass.getDeclaredMethod("build");
            build.setAccessible(true);
            args = build.invoke(builder);
            Method capture = captureClass.getDeclaredMethod("captureDisplay", argsClass);
            capture.setAccessible(true);
            Object result = capture.invoke(null, args);
            Bitmap bitmap = hardwareResultToSoftware(result);
            if (bitmap == null) {
                append(diag, label + " 返回空 buffer", null);
                return null;
            }
            append(diag, label + (requestOptimized && optimizedApplied[0] ? "✅optimized" : "✅"), null);
            return bitmap;
        } catch (Throwable t) {
            append(diag, label + (requestOptimized && optimizedApplied[0] ? " optimized" : ""), t);
            return null;
        } finally {
            if (args != null) {
                try {
                    Method release = args.getClass().getDeclaredMethod("release");
                    release.setAccessible(true);
                    release.invoke(args);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Android 16 QPR2 / 17 社区适配的新异步接口：
     * ScreenCaptureParams.Builder(displayId).build() → ScreenCapture.capture(params, executor, receiver)。
     * 用动态 Proxy 实现 OutcomeReceiver，反射调用以免在旧系统上引用不存在的类型。
     */
    private static Bitmap tryAsyncScreenCapture(StringBuilder diag, String label) {
        boolean[] optimizedApplied = new boolean[1];
        Bitmap b = tryAsyncScreenCaptureOnce(diag, label, true, optimizedApplied);
        if (b != null) return b;
        if (optimizedApplied[0]) {
            append(diag, label + " optimized失败→普通重试", null);
            return tryAsyncScreenCaptureOnce(diag, label, false, new boolean[1]);
        }
        return null;
    }

    private static Bitmap tryAsyncScreenCaptureOnce(StringBuilder diag, String label,
                                                    boolean requestOptimized, boolean[] optimizedApplied) {
        try {
            Class<?> screenCaptureClass = Class.forName("android.window.ScreenCapture");
            Class<?> paramsClass = Class.forName("android.window.ScreenCapture$ScreenCaptureParams");
            Class<?> builderClass = Class.forName("android.window.ScreenCapture$ScreenCaptureParams$Builder");
            java.lang.reflect.Constructor<?> builderCtor = builderClass.getDeclaredConstructor(int.class);
            builderCtor.setAccessible(true);
            Object builder = builderCtor.newInstance(0);
            if (requestOptimized) {
                try {
                    Method setMode = builderClass.getDeclaredMethod("setCaptureMode", int.class);
                    setMode.setAccessible(true);
                    setMode.invoke(builder, 1); // CAPTURE_MODE_REQUIRE_OPTIMIZED
                    optimizedApplied[0] = true;
                } catch (Throwable ignored) {
                }
            }
            Method build = builderClass.getDeclaredMethod("build");
            build.setAccessible(true);
            Object params = build.invoke(builder);
            Class<?> receiverClass = Class.forName("android.os.OutcomeReceiver");
            final Object[] resultRef = new Object[1];
            final Throwable[] errorRef = new Throwable[1];
            final CountDownLatch latch = new CountDownLatch(1);
            Object receiver = Proxy.newProxyInstance(
                    HiddenDisplayCaptureEngine.class.getClassLoader(),
                    new Class<?>[]{receiverClass},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("onResult".equals(name)) {
                            if (args != null && args.length > 0) resultRef[0] = args[0];
                            latch.countDown();
                            return null;
                        }
                        if ("onError".equals(name)) {
                            if (args != null && args.length > 0 && args[0] instanceof Throwable) {
                                errorRef[0] = (Throwable) args[0];
                            }
                            latch.countDown();
                            return null;
                        }
                        if ("toString".equals(name)) return "HiddenDisplayCaptureReceiver";
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
                        return null;
                    });
            Method captureMethod = screenCaptureClass.getDeclaredMethod("capture", paramsClass, Executor.class, receiverClass);
            captureMethod.setAccessible(true);
            Executor inline = Runnable::run;
            Object directResult = captureMethod.invoke(null, params, inline, receiver);
            if (directResult != null) {
                // 某些版本 capture() 返回状态值/void，真正结果从 receiver 回调拿；
                // 只有返回值本身带 HardwareBuffer 时才直接采用。
                try {
                    Bitmap b = hardwareResultToSoftware(directResult);
                    if (b != null) {
                        append(diag, label + (requestOptimized && optimizedApplied[0] ? "✅optimized" : "✅"), null);
                        return b;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!latch.await(2500L, TimeUnit.MILLISECONDS)) {
                append(diag, label + " 超时", null);
                return null;
            }
            if (errorRef[0] != null) throw errorRef[0];
            if (resultRef[0] == null) {
                append(diag, label + " 返回空", null);
                return null;
            }
            Bitmap bitmap = hardwareResultToSoftware(resultRef[0]);
            if (bitmap == null) {
                append(diag, label + " 返回空 buffer", null);
                return null;
            }
            append(diag, label + (requestOptimized && optimizedApplied[0] ? "✅optimized" : "✅"), null);
            return bitmap;
        } catch (Throwable t) {
            append(diag, label + (requestOptimized && optimizedApplied[0] ? " optimized" : ""), t);
            return null;
        }
    }

    // ---------------- Android 8~11 旧 screenshot 路径 ----------------

    private static Bitmap tryLegacyScreenshot(int w, int h, StringBuilder diag, boolean modern) {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Object raw;
            if (modern) {
                Method m = sc.getDeclaredMethod("screenshot", Rect.class, int.class, int.class, int.class);
                m.setAccessible(true);
                raw = m.invoke(null, new Rect(), w, h, 0);
            } else {
                Method m = sc.getDeclaredMethod("screenshot", int.class, int.class);
                m.setAccessible(true);
                raw = m.invoke(null, w, h);
            }
            if (!(raw instanceof Bitmap)) {
                append(diag, modern ? "legacy.screenshot4 返回非 Bitmap" : "legacy.screenshot2 返回非 Bitmap", null);
                return null;
            }
            Bitmap bitmap = (Bitmap) raw;
            if (bitmap.getConfig() == Bitmap.Config.ARGB_8888) return bitmap;
            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            bitmap.recycle();
            return copy;
        } catch (Throwable t) {
            append(diag, modern ? "legacy.screenshot4" : "legacy.screenshot2", t);
            return null;
        }
    }

    // ---------------- 结果转换 / 主屏 token ----------------

    /** 把 ScreenshotHardwareBuffer（不同 Android 版本实际类名不同）转成一张软件 ARGB_8888 Bitmap。 */
    private static Bitmap hardwareResultToSoftware(Object result) throws Throwable {
        if (result == null) return null;
        Class<?> c = result.getClass();
        Method getHb = c.getMethod("getHardwareBuffer");
        getHb.setAccessible(true);
        Object hardwareBuffer = getHb.invoke(result);
        if (hardwareBuffer == null) return null;
        Object colorSpace = null;
        try {
            Method getCs = c.getMethod("getColorSpace");
            getCs.setAccessible(true);
            colorSpace = getCs.invoke(result);
        } catch (Throwable ignored) {
        }
        Bitmap hwBitmap = null;
        try {
            Class<?> hbClass = Class.forName("android.hardware.HardwareBuffer");
            Class<?> csClass = Class.forName("android.graphics.ColorSpace");
            Method wrap = Bitmap.class.getMethod("wrapHardwareBuffer", hbClass, csClass);
            hwBitmap = (Bitmap) wrap.invoke(null, hardwareBuffer, colorSpace);
            if (hwBitmap == null) return null;
            return hwBitmap.copy(Bitmap.Config.ARGB_8888, false);
        } finally {
            if (hwBitmap != null) {
                try { hwBitmap.recycle(); } catch (Throwable ignored) { }
            }
            try {
                Method close = hardwareBuffer.getClass().getMethod("close");
                close.setAccessible(true);
                close.invoke(hardwareBuffer);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 主屏 IBinder token：Android 14+ 优先从独立 ClassLoader 加载 DisplayControl 取物理屏；
     * 其它版本/失败回退 SurfaceControl.getInternalDisplayToken / getBuiltInDisplay。
     */
    private static IBinder mainDisplayToken(StringBuilder diag) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                Class<?> dc = loadDisplayControl();
                if (dc != null) {
                    Method idsM = dc.getDeclaredMethod("getPhysicalDisplayIds");
                    idsM.setAccessible(true);
                    long[] ids = (long[]) idsM.invoke(null);
                    if (ids != null && ids.length > 0) {
                        Method tokenM = dc.getDeclaredMethod("getPhysicalDisplayToken", long.class);
                        tokenM.setAccessible(true);
                        for (long id : ids) {
                            Object token = tokenM.invoke(null, id);
                            if (token instanceof IBinder) return (IBinder) token;
                        }
                    }
                } else {
                    append(diag, "DisplayControl加载失败", null);
                    if (!displayControlError.isEmpty()) {
                        diag.append("[").append(displayControlError).append("]");
                    }
                }
            } catch (Throwable t) {
                append(diag, "DisplayControl token", t);
            }
        }
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            try {
                Method m = sc.getDeclaredMethod("getInternalDisplayToken");
                m.setAccessible(true);
                Object token = m.invoke(null);
                if (token instanceof IBinder) return (IBinder) token;
            } catch (Throwable ignored) {
            }
            try {
                Method m = sc.getDeclaredMethod("getBuiltInDisplay", int.class);
                m.setAccessible(true);
                Object token = m.invoke(null, 0);
                if (token instanceof IBinder) return (IBinder) token;
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            append(diag, "SurfaceControl token", t);
        }
        return null;
    }

    private static Class<?> loadDisplayControl() {
        Class<?> c = displayControlClass;
        if (c != null) return c;
        synchronized (HiddenDisplayCaptureEngine.class) {
            if (displayControlClass != null) return displayControlClass;
            String envCp = System.getenv("SYSTEMSERVERCLASSPATH");
            String[] classpaths;
            if (envCp != null && !envCp.isEmpty() && !envCp.equals("/system/framework/services.jar")) {
                classpaths = new String[]{envCp, "/system/framework/services.jar"};
            } else {
                classpaths = new String[]{"/system/framework/services.jar"};
            }
            StringBuilder errors = new StringBuilder();
            for (String name : new String[]{"com.android.server.display.DisplayControl",
                    "android.os.DisplayControl", "android.hardware.display.DisplayControl"}) {
                for (int ci = 0; ci < classpaths.length; ci++) {
                    try {
                        Class<?> clzf = Class.forName("com.android.internal.os.ClassLoaderFactory");
                        Method create = clzf.getDeclaredMethod("createClassLoader",
                                String.class, String.class, String.class, ClassLoader.class,
                                int.class, boolean.class, String.class);
                        create.setAccessible(true);
                        // 与 scrcpy 一致：优先系统服务真实 classpath；HyperOS 上它可能不只是 services.jar。
                        String classpath = classpaths[ci];
                        ClassLoader cl = (ClassLoader) create.invoke(null,
                                classpath, null, null,
                                ClassLoader.getSystemClassLoader(), 0, true, null);
                        Class<?> loaded = cl.loadClass(name);
                        Method loadLibrary0 = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
                        loadLibrary0.setAccessible(true);
                        loadLibrary0.invoke(Runtime.getRuntime(), loaded, "android_servers");
                        displayControlClass = loaded;
                        displayControlError = "";
                        return loaded;
                    } catch (Throwable t) {
                        Throwable root = rootCause(t);
                        if (errors.length() < 280) {
                            if (errors.length() > 0) errors.append(", ");
                            errors.append(name).append(ci == 0 && classpaths.length > 1 ? "@env" : "@jar")
                                    .append(":").append(root.getClass().getSimpleName());
                            String m = shortMessage(root);
                            if (m != null && !m.isEmpty()) errors.append("(").append(m).append(")");
                        }
                    }
                }
                try {
                    displayControlClass = Class.forName(name);
                    displayControlError = "";
                    return displayControlClass;
                } catch (Throwable t) {
                    if (errors.length() < 280) {
                        errors.append(", ").append(name).append("@boot:").append(rootCause(t).getClass().getSimpleName());
                    }
                }
            }
            displayControlError = errors.toString();
            return null;
        }
    }

    private static void append(StringBuilder diag, String label, Throwable t) {
        if (diag.length() >= 2000) return;
        if (diag.length() > 0) diag.append("｜");
        diag.append(label);
        if (t != null) {
            diag.append(": ").append(t.getClass().getSimpleName());
            Throwable root = rootCause(t);
            if (root != t) diag.append("<-").append(root.getClass().getSimpleName());
            String msg = shortMessage(root);
            if (msg != null && !msg.isEmpty()) diag.append("(").append(msg).append(")");
        }
        if (diag.length() > 2000) diag.setLength(2000);
    }

    /** 异常信息截断：有些 ClassLoader 的 UnsatisfiedLinkError 会把整条 classpath 全打出来，必须压缩。 */
    private static String shortMessage(Throwable t) {
        String msg = t.getMessage();
        if (msg == null) return null;
        int nl = msg.indexOf('\n');
        if (nl >= 0) msg = msg.substring(0, nl);
        if (msg.length() > 120) msg = msg.substring(0, 120);
        return msg;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        for (int i = 0; i < 5 && cur.getCause() != null && cur.getCause() != cur; i++) {
            cur = cur.getCause();
        }
        return cur;
    }
}
