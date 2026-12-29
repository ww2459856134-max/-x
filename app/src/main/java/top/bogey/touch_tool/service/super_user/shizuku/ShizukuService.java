package top.bogey.touch_tool.service.super_user.shizuku;

import android.content.Context;
import android.content.ClipboardManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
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
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
    /** HyperOS 可见性保活用的镜像屏 token（2251）。 */
    private IBinder miVisibleToken;
    /** 回退通道：DisplayManager 虚拟屏（部分 ROM 允许 shell 建镜像屏）。 */
    private android.hardware.display.VirtualDisplay mainMirrorFallbackVD;
    /** Shizuku 用户服务的 Context（shell uid），DisplayManager 镜像通道用它建屏。 */
    private Context serviceContext;
    /** shell 身份的剪贴板上下文：ClipboardService 校验「调用包名属于调用 uid」，
     *  shell uid 服务必须用 com.android.shell 包名调用才可能被放行（应用包名与 uid 2000 不匹配会被拒） */
    private Context shellClipContext;
    private boolean shellAppOpSet = false;

    private Context getShellClipContext() {
        if (shellClipContext != null) return shellClipContext;
        try {
            Context base = serviceContext != null ? serviceContext : top.bogey.touch_tool.MainApplication.getInstance();
            shellClipContext = base.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);
            bootLog("shell 剪贴板上下文创建成功（com.android.shell）");
        } catch (Throwable t) {
            bootLog("shell 剪贴板上下文创建失败: " + t);
        }
        return shellClipContext;
    }

    /** 给 com.android.shell 开 READ_CLIPBOARD AppOps（shell 身份执行，幂等） */
    private void ensureShellAppOp() {
        if (shellAppOpSet) return;
        shellAppOpSet = true;
        try {
            new Thread(() -> {
                try {
                    // shell 身份读写剪贴板权限（读来源/读内容都要）
                    setAppOpAllow("com.android.shell", "READ_CLIPBOARD");
                    setAppOpAllow("com.android.shell", "WRITE_CLIPBOARD");
                    // App 自身包名权限自修复（借鉴 ClipShare）：部分 ROM 默认「使用时允许」，
                    // App 进程内后台写剪贴板（写剪贴板节点、图片写回）会被拦，shell 权限直接根治
                    String ownPkg = serviceContext != null ? serviceContext.getPackageName() : null;
                    if (ownPkg != null && !ownPkg.equals("com.android.shell")) {
                        setAppOpAllow(ownPkg, "READ_CLIPBOARD");
                        setAppOpAllow(ownPkg, "WRITE_CLIPBOARD");
                    }
                } catch (Throwable t) {
                    bootLog("appops 设置失败: " + t);
                }
            }, "clip-appop").start();
        } catch (Throwable ignored) {
        }
    }

    /** cmd appops set <pkg> <op> allow，一行 shell 命令设置 AppOps 权限 */
    private void setAppOpAllow(String pkg, String op) {
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[]{"cmd", "appops", "set", pkg, op, "allow"});
            int code = p.waitFor();
            bootLog(pkg + " " + op + " appops=" + (code == 0 ? "allow" : "失败 code=" + code));
        } catch (Throwable t) {
            bootLog(pkg + " " + op + " appops 设置异常: " + t);
        }
    }

    public ShizukuService() {
        bootLog("服务进程启动 uid=" + android.os.Process.myUid() + " version=" + top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser.USER_SERVICE_VERSION);
        try {
            commandShellSession = new CommandShellSession("sh");
            bootLog("shell 会话建立成功");
        } catch (Exception e) {
            AppLog.e(e);
            bootLog("shell 会话建立失败: " + e);
        }
        String cleanup = cleanupStaleUserService();
        bootLog("残留进程清剿: " + (cleanup == null ? "（无输出）" : cleanup.replace("\n", " | ")));
        bootLog("服务进程构造完成");
    }

    /**
     * 清剿残留的 UserService 僵尸进程（_64m）：
     * 反复装卸 debug/release/共存包会留下多个 :UserService 进程（shell uid），
     * 而同一 uid 同一时间只允许一个 UiAutomation/辅助服务注册——残留进程占着注册位，
     * 新服务的 dump 必失败，还会触发 uiautomator 回退进而连带杀死本服务进程。
     * 同 uid 的 shell 进程可以互相 kill，杀掉除自己以外的所有本应用 UserService 进程。
     */
    private String cleanupStaleUserService() {
        if (commandShellSession == null) return null;
        String selfName = readSelfCmdline();
        // 杀掉所有 :UserService 且名字不是自己的进程，然后回报剩余数量
        String script = "ps -A -o PID,NAME 2>/dev/null | grep ':UserService' | grep -v -F '" + selfName + "' "
                + "| awk '{print $1}' | xargs -r kill -9 2>/dev/null; "
                + "echo 剩余: $(ps -A -o NAME 2>/dev/null | grep -c ':UserService')";
        try {
            CmdResult r = commandShellSession.runCommand(script);
            return r == null ? null : r.getOutput();
        } catch (Throwable t) {
            return "清剿异常: " + t.getMessage();
        }
    }

    /** 读本进程的 /proc/self/cmdline（进程名），供清剿时排除自己。 */
    private static String readSelfCmdline() {
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline")) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n).trim().replace("\0", "") : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /** 启动期日志：不受限流，保证死因可回溯（写 /data/local/tmp/vd-shell.log）。 */
    private static void bootLog(String message) {
        try {
            java.io.File dir = new java.io.File("/data/local/tmp");
            if (!dir.exists()) dir.mkdirs();
            try (java.io.FileWriter writer = new java.io.FileWriter(new java.io.File(dir, "vd-shell.log"), true)) {
                writer.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date())
                        + " [boot] " + message + "\n");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "(null)";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…(共" + t.length() + "字符)";
    }

    @Keep
    public ShizukuService(Context context) {
        this();
        this.serviceContext = context;
    }

    /** IClipboard 直连对象（隐藏 API 反射，shell uid + com.android.shell 身份） */
    private volatile Object iClipboard;
    /** 反射注册的 IOnPrimaryClipChangedListener 代理（保持强引用防回收） */
    private volatile Object iClipboardListenerProxy;
    private volatile boolean reflectionListenerOk = false;

    private Object getIClipboard() {
        if (iClipboard != null) return iClipboard;
        try {
            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "clipboard");
            if (binder == null) {
                bootLog("IClipboard: clipboard 服务不存在");
                return null;
            }
            iClipboard = Class.forName("android.content.IClipboard$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            bootLog("IClipboard 直连成功");
        } catch (Throwable t) {
            bootLog("IClipboard 获取失败: " + t);
        }
        return iClipboard;
    }

    /**
     * IClipboard 直连读剪贴板：getPrimaryClip 各版本签名不同（1/3/4 参），逐一探测。
     * 文本 → 直接返回；图片 MIME → 落盘到应用缓存后返回 image://路径。
     */
    private String readViaIClipboard() {
        try {
            Object svc = getIClipboard();
            if (svc == null) return null;
            Context ctx = getShellClipContext() != null ? getShellClipContext() : serviceContext;
            Throwable lastErr = null;
            for (java.lang.reflect.Method m : svc.getClass().getMethods()) {
                if (!"getPrimaryClip".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                try {
                    Object clip;
                    if (ps.length == 3 && ps[0] == String.class) clip = m.invoke(svc, "com.android.shell", null, 0);
                    else if (ps.length == 4 && ps[0] == String.class) clip = m.invoke(svc, "com.android.shell", null, 0, 0);
                    else if (ps.length == 1 && ps[0] == String.class) clip = m.invoke(svc, "com.android.shell");
                    else continue;
                    if (clip instanceof android.content.ClipData) {
                        android.content.ClipData cd = (android.content.ClipData) clip;
                        if (cd.getItemCount() > 0) {
                            CharSequence text = cd.getItemAt(0).coerceToText(ctx);
                            if (text != null && text.length() > 0) {
                                bootLog("IClipboard 直读成功 长度=" + text.length());
                                return text.toString();
                            }
                        }
                        // 文本取不到：检查是否图片剪贴板（shell 通道可把图片落盘交付）
                        String img = trySaveClipImage(cd, ctx);
                        if (img != null) return img;
                        bootLog("IClipboard 直读：clip 为空或非文本");
                        return null;
                    }
                } catch (Throwable t2) {
                    lastErr = t2;
                }
            }
            bootLog("IClipboard 直读失败" + (lastErr != null ? ": " + lastErr : "（未匹配到 getPrimaryClip 签名）"));
        } catch (Throwable t) {
            bootLog("IClipboard 直读异常: " + t);
        }
        return null;
    }

    /**
     * 图片剪贴板交付（借鉴 ClipShare 的内容类型支持）：检测 ClipData 是否含 image MIME，
     * 是则把图片字节落盘到应用外缓存（shell 与 App 均可访问），返回 image://绝对路径。
     * 读取失败返回 null（App 端保留「非文本」提示，行为不倒退）。
     */
    private String trySaveClipImage(android.content.ClipData cd, Context ctx) {
        try {
            if (cd.getDescription() == null || cd.getDescription().getMimeTypeCount() <= 0) return null;
            String mime = cd.getDescription().getMimeType(0);
            if (mime == null || !mime.startsWith("image/")) return null;
            android.content.ClipData.Item item = cd.getItemAt(0);
            Uri uri = item.getUri();
            if (uri == null) {
                bootLog("图片剪贴板: URI 为空（mime=" + mime + "）");
                return null;
            }
            // 应用外缓存目录：shell uid 可写，App 进程可读（返回 image:// 绝对路径供任务引用）
            File dir = ctx.getExternalCacheDir();
            if (dir == null) dir = ctx.getCacheDir();
            if (dir == null) {
                bootLog("图片剪贴板: 无可用缓存目录");
                return null;
            }
            if (!dir.exists()) dir.mkdirs();
            String ext = mime.contains("png") ? "png" : mime.contains("webp") ? "webp" : mime.contains("gif") ? "gif" : "jpg";
            File out = new File(dir, "clipboard_img_" + System.currentTimeMillis() + "." + ext);
            java.io.InputStream in;
            try {
                in = ctx.getContentResolver().openInputStream(uri);
            } catch (Throwable t) {
                bootLog("图片剪贴板: URI 读取被拒 " + t.getClass().getSimpleName() + " uri=" + uri);
                return null;
            }
            if (in == null) {
                bootLog("图片剪贴板: openInputStream 返回空");
                return null;
            }
            try (java.io.InputStream is = in; java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
            }
            long size = out.length();
            if (size <= 0) {
                out.delete();
                bootLog("图片剪贴板: 落盘失败（空文件）");
                return null;
            }
            // 魔数校验（借鉴 ClipShare 的 ImageTypeDetector）：按文件头判断真实格式，
            // 识别不出（损坏数据/非图片）直接拒交付；格式与 MIME 扩展名不符时纠正扩展名
            String realExt = top.bogey.touch_tool.utils.ImageTypeDetector.detect(out);
            if (realExt == null) {
                out.delete();
                bootLog("图片剪贴板: 魔数校验失败，拒交付（mime=" + mime + " size=" + size + "B）");
                return null;
            }
            if (!out.getName().endsWith("." + realExt)) {
                File fixed = new File(out.getParentFile(),
                        out.getName().substring(0, out.getName().lastIndexOf('.') + 1) + realExt);
                if (out.renameTo(fixed)) {
                    out = fixed;
                    bootLog("图片剪贴板: 扩展名纠正为 ." + realExt);
                }
            }
            bootLog("图片剪贴板: 已落盘 " + out.getName() + " " + size + "B 格式=" + realExt);
            return "image://" + out.getAbsolutePath();
        } catch (Throwable t) {
            bootLog("图片剪贴板: 异常 " + t);
            return null;
        }
    }

    /**
     * dumpsys 直查最近剪贴板写入来源包名（借鉴 ClipboardListener 的来源识别）：
     * 第一优先反射 getPrimaryClipSource（4/5 参签名逐一探测，com.android.shell 身份）；
     * 失败回退解析 dumpsys clipboard 输出。取不到返回 null（App 端走前台应用兜底，不倒退）。
     */
    private String resolveClipSourcePkg() {
        // 第一路：反射 getPrimaryClipSource（带耗时统计，判断该路是否够快、要不要调优）
        long t0 = android.os.SystemClock.elapsedRealtime();
        try {
            Object svc = getIClipboard();
            if (svc != null) {
                for (java.lang.reflect.Method m : svc.getClass().getMethods()) {
                    if (!"getPrimaryClipSource".equals(m.getName())) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    try {
                        Object r;
                        if (ps.length == 4 && ps[0] == String.class) r = m.invoke(svc, "com.android.shell", null, 0, 0);
                        else if (ps.length == 5 && ps[0] == String.class) r = m.invoke(svc, "com.android.shell", null, 0, 0, null);
                        else if (ps.length == 2 && ps[0] == String.class) r = m.invoke(svc, "com.android.shell", null);
                        else if (ps.length == 1 && ps[0] == String.class) r = m.invoke(svc, "com.android.shell");
                        else continue;
                        if (r instanceof String && ((String) r).length() > 0) {
                            bootLog("剪贴板来源（反射直查）: " + r + " 耗时=" + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
                            return (String) r;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 第二路：dumpsys clipboard 输出解析（宽松匹配 callingPackage/sourcePackage 行），同样带耗时
        try {
            long t1 = android.os.SystemClock.elapsedRealtime();
            CmdResult result = runCommand("dumpsys clipboard 2>/dev/null");
            if (result != null && result.getOutput() != null && result.getOutput().length() > 0) {
                for (String line : result.getOutput().split("\n")) {
                    java.util.regex.Matcher mc = java.util.regex.Pattern
                            .compile("(?:callingPackage|sourcePackage)\\s*[:=]\\s*([a-zA-Z0-9._]+)").matcher(line);
                    if (mc.find()) {
                        String pkg = mc.group(1);
                        if (!"com.android.shell".equals(pkg)) {
                            bootLog("剪贴板来源（dumpsys 解析）: " + pkg + " 耗时=" + (android.os.SystemClock.elapsedRealtime() - t1) + "ms");
                            return pkg;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** IClipboard 直连注册剪贴板变化监听（IOnPrimaryClipChangedListener 动态代理） */
    private boolean registerReflectionListener() {
        try {
            Object svc = getIClipboard();
            if (svc == null) return false;
            Class<?> lstCls = Class.forName("android.content.IOnPrimaryClipChangedListener");
            java.lang.reflect.InvocationHandler handler = (proxy, method, args) -> {
                if ("onPrimaryClipChanged".equals(method.getName())) {
                    new Thread(() -> {
                        IClipCallback cb = clipCallback;
                        if (cb == null) return;
                        try {
                            // dumpsys 直查最近写入来源包名（免无障碍），取不到传 null 走 App 端前台兜底
                            cb.onClipChanged(resolveClipSourcePkg());
                        } catch (Throwable ignored) {
                        }
                    }, "clip-callback").start();
                }
                return null;
            };
            iClipboardListenerProxy = java.lang.reflect.Proxy.newProxyInstance(
                    lstCls.getClassLoader(), new Class[]{lstCls}, handler);
            for (java.lang.reflect.Method m : svc.getClass().getMethods()) {
                if (!"addPrimaryClipChangedListener".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && ps[0] == lstCls && ps[1] == String.class) {
                    m.invoke(svc, iClipboardListenerProxy, "com.android.shell", 0);
                    bootLog("反射监听已注册（IClipboard 直连，com.android.shell 身份）");
                    return true;
                }
                if (ps.length == 2 && ps[0] == lstCls && ps[1] == String.class) {
                    m.invoke(svc, iClipboardListenerProxy, "com.android.shell");
                    bootLog("反射监听已注册（IClipboard 直连，com.android.shell 身份，旧签名）");
                    return true;
                }
            }
            bootLog("IClipboard 未匹配到 addPrimaryClipChangedListener 签名");
        } catch (Throwable t) {
            bootLog("反射监听注册失败: " + t);
        }
        return false;
    }

    private boolean unregisterReflectionListener() {
        try {
            Object svc = getIClipboard();
            if (svc == null || iClipboardListenerProxy == null) return false;
            Class<?> lstCls = Class.forName("android.content.IOnPrimaryClipChangedListener");
            for (java.lang.reflect.Method m : svc.getClass().getMethods()) {
                if (!"removePrimaryClipChangedListener".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && ps[0] == lstCls && ps[1] == String.class) {
                    m.invoke(svc, iClipboardListenerProxy, "com.android.shell", 0);
                    iClipboardListenerProxy = null;
                    return true;
                }
                if (ps.length == 2 && ps[0] == lstCls && ps[1] == String.class) {
                    m.invoke(svc, iClipboardListenerProxy, "com.android.shell");
                    iClipboardListenerProxy = null;
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * shell uid 读剪贴板：三方应用的「读取剪贴板」在 MIUI/澎湃OS 被「智能允许」机制
     * 静默拦截（后台任意内容一律拒绝），shell uid 不在拦截范围内，可直读。
     * 返回 null 表示无数据/非文本/异常，由调用方记诊断日志。
     */
    @Override
    public String getClipboardText() {
        ensureShellAppOp();
        // 最优先：IClipboard 隐藏 API 直连（显式传 com.android.shell 包名，与 shell uid 一致）
        try {
            String text = readViaIClipboard();
            if (text != null) return text;
        } catch (Throwable ignored) {
        }
        // 次选：com.android.shell 包名身份读取（uid/包名一致，绕开一致性校验拒绝）
        try {
            Context shellCtx = getShellClipContext();
            if (shellCtx != null) {
                String text = readClipText(shellCtx, "com.android.shell");
                if (text != null) return text;
                bootLog("getClipboardText: shell 包名身份读取未取到，回退应用包名身份");
            }
        } catch (Throwable t) {
            bootLog("getClipboardText shell 身份异常: " + t);
        }
        // 回退：应用包名身份（HyperOS 上通常被 uid/包名一致性校验拒绝，保留兜底）
        try {
            Context ctx = serviceContext != null ? serviceContext : top.bogey.touch_tool.MainApplication.getInstance();
            return readClipText(ctx, ctx.getPackageName());
        } catch (Throwable t) {
            bootLog("getClipboardText 异常: " + t);
            return null;
        }
    }

    /** 用指定上下文读剪贴板文本，逐级输出失败原因 */
    private String readClipText(Context ctx, String who) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            bootLog("getClipboardText[" + who + "]: ClipboardManager 为空");
            return null;
        }
        if (!cm.hasPrimaryClip()) {
            bootLog("getClipboardText[" + who + "]: hasPrimaryClip=false");
            return null;
        }
        android.content.ClipData clip = cm.getPrimaryClip();
        if (clip == null) {
            bootLog("getClipboardText[" + who + "]: getPrimaryClip=null（系统拒绝读取）");
            return null;
        }
        if (clip.getItemCount() <= 0) {
            bootLog("getClipboardText[" + who + "]: clip 无条目");
            return null;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(ctx);
        if (text == null || text.length() == 0) {
            bootLog("getClipboardText[" + who + "]: 内容非文本或为空");
            return null;
        }
        bootLog("getClipboardText[" + who + "]: 读取成功 长度=" + text.length());
        return text.toString();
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

    // ===== 隐藏 captureDisplay 直采（261228）：shell uid on-demand 当前合成帧，不维护镜像 =====
    private volatile String directCaptureDiag = "";
    private final java.util.concurrent.atomic.AtomicInteger directCapSeq = new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public String getDirectCaptureDiag() {
        return directCaptureDiag == null ? "" : directCaptureDiag;
    }

    /**
     * 直接调用系统隐藏 display capture（按 Android 版本多路径反射），拿到当前帧后写进管道返回给 App。
     * 协议（小端）：magic=0x54544350, version=1, width, height, rowBytes, format(1=ARGB_8888 像素字节)，随后 raw 像素。
     * 返回的是管道读端；写端由后台线程泵出，避免大帧在 AIDL binder 线程里阻塞。
     */
    @Override
    public ParcelFileDescriptor captureDisplayRaw(int width, int height) {
        directCaptureDiag = "";
        long t0 = SystemClock.elapsedRealtime();
        Bitmap bitmap = null;
        try {
            ensureHiddenApiExemptions();
            // DisplayControl 必须复用主屏镜像链路已经加载好的那个 Class；进程内 android_servers.so
            // 只能被一个 ClassLoader open，重复新建 ClassLoader 会 UnsatisfiedLinkError。
            Class<?> existingDisplayControl = null;
            try {
                existingDisplayControl = loadDisplayControl();
            } catch (Throwable ignored) {
            }
            HiddenDisplayCaptureEngine.Result result = HiddenDisplayCaptureEngine.capture(width, height, existingDisplayControl);
            if (result == null || result.bitmap == null) {
                directCaptureDiag = "直采失败（未取得可用路径）｜"
                        + "w=" + width + " h=" + height
                        + (result == null ? "" : "｜" + result.diag)
                        + "｜" + (SystemClock.elapsedRealtime() - t0) + "ms";
                return null;
            }
            bitmap = result.bitmap;
            if (bitmap.isRecycled()) {
                directCaptureDiag = "直采失败：Bitmap 已回收";
                return null;
            }
            int w = bitmap.getWidth(), h = bitmap.getHeight();
            int rowBytes = bitmap.getRowBytes();
            if (w <= 0 || h <= 0 || w > 8192 || h > 8192 || rowBytes != w * 4) {
                directCaptureDiag = "直采失败：尺寸/行跨度不支持 " + w + "x" + h + " rowBytes=" + rowBytes;
                return null;
            }
            long sizeL = (long) rowBytes * h;
            if (sizeL <= 0 || sizeL > 96L * 1024 * 1024) {
                directCaptureDiag = "直采失败：帧字节数越界 " + sizeL;
                return null;
            }
            int size = (int) sizeL;
            byte[] pixels = new byte[size];
            bitmap.copyPixelsToBuffer(ByteBuffer.wrap(pixels));

            ByteBuffer header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x54544350); // "PTCT" 直采 raw 协议标识
            header.putInt(1);          // version
            header.putInt(w);
            header.putInt(h);
            header.putInt(rowBytes);
            header.putInt(1);          // 1 = ARGB_8888 像素字节

            final byte[] headerBytes = header.array();
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final int seq = directCapSeq.incrementAndGet();
            Thread writer;
            try {
                writer = new Thread(() -> {
                    try (ParcelFileDescriptor.AutoCloseOutputStream out =
                                 new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                        out.write(headerBytes);
                        int off = 0;
                        while (off < pixels.length) {
                            int n = Math.min(64 * 1024, pixels.length - off);
                            out.write(pixels, off, n);
                            off += n;
                        }
                        out.flush();
                    } catch (Throwable ignored) {
                        try { pipe[1].close(); } catch (Throwable ignored2) { }
                    }
                }, "direct-cap-pipe-" + seq);
                writer.setDaemon(true);
                writer.start();
            } catch (Throwable t) {
                try { pipe[0].close(); } catch (Throwable ignored) { }
                try { pipe[1].close(); } catch (Throwable ignored) { }
                directCaptureDiag = "直采失败：泵线程启动异常 " + t;
                return null;
            }
            directCaptureDiag = result.path + "✅ " + w + "x" + h + " raw=" + size
                    + "｜capture=" + (SystemClock.elapsedRealtime() - t0) + "ms"
                    + (result.diag == null || result.diag.isEmpty() ? "" : "｜" + result.diag);
            return pipe[0];
        } catch (Throwable t) {
            directCaptureDiag = "直采异常: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage());
            Log.w(TAG, "captureDisplayRaw 失败", t);
            return null;
        } finally {
            if (bitmap != null) {
                try { bitmap.recycle(); } catch (Throwable ignored) { }
            }
        }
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
            // MIUI 门控检测（2255）：Transaction 有 setMiVisibleStateForDisplay 说明该 ROM
            // 对虚拟屏做可见性门控（用户 HyperOS 实锤：隐藏 DM 路径下 Display 的 token
            // 方法/字段都被删，标记不了可见性）。此时优先走 DisplayControl 自建 token 路径——
            // token 是我们 createDisplay 出来的，天然可标记 setMiVisibleStateForDisplay。
            boolean miuiGated = false;
            try {
                Class<?> miTxnClass = null;
                for (Class<?> c : sc.getDeclaredClasses()) {
                    if (c.getSimpleName().equals("Transaction")) miTxnClass = c;
                }
                if (miTxnClass != null) {
                    for (java.lang.reflect.Method m : miTxnClass.getDeclaredMethods()) {
                        if (m.getName().equals("setMiVisibleStateForDisplay")) { miuiGated = true; break; }
                    }
                }
            } catch (Throwable ignored) {
            }
            mirrorDiag += "｜MIUI门控检测: " + (miuiGated ? "是→优先DisplayControl自建token路径" : "否");
            // scrcpy 首选路径（wrappers/DisplayManager.java 同款）：隐藏重载
            // DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface)
            // ——DisplayManagerService 在服务端直接镜像指定 displayId，无需手动建屏挂 Surface，
            // 链路最短且不依赖 SurfaceControl/DisplayControl 的建屏 API（Android 15 常被删）。
            // 隐藏重载带 displayIdToMirror 语义，与公开 API 的 AUTO_MIRROR（需 CAPTURE 权限语义）不同
            // （2256：门控 ROM 优先直建，此路径下沉为直建失败后的兜底，见下）
            if (!miuiGated) {
                android.hardware.display.VirtualDisplay vd = tryHiddenDmMirror(width, height, surface, "隐藏DM镜像");
                if (vd != null) {
                    mainMirrorToken = null;
                    mainMirrorFallbackVD = vd;
                    int id = vd.getDisplay() != null ? vd.getDisplay().getDisplayId() : -1;
                    mirrorDiag += "｜隐藏DM镜像: 成功 displayId=" + id;
                    mirrorDiag += "｜采用路径: 隐藏DM直镜像(displayId=" + id + ")";
                    miVisibleToken = tokenOfDisplay(vd);
                    mirrorDiag += "｜MIUI可见性: " + tryMiVisibleState(miVisibleToken, true);
                    Log.i(TAG, "主屏镜像已建立（隐藏 DisplayManager 直镜像）displayId=" + id);
                    return Math.max(1, id);
                }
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
                    mirrorDiag += "｜采用路径: SurfaceControl直建(displayControl=" + displayControlCreateMethod + ")";
                    miVisibleToken = (IBinder) token;
                    mirrorDiag += "｜MIUI可见性: " + tryMiVisibleState(miVisibleToken, true);
                    Log.i(TAG, "主屏镜像已建立（SurfaceControl 直建）" + width + "x" + height);
                    return 1;
                }
                // 事务设置失败：销毁刚建的 display，防止泄漏
                try {
                    org.lsposed.hiddenapibypass.HiddenApiBypass.invoke(sc, null, "destroyDisplay", token);
                } catch (Throwable ignored) {
                }
            }
            // 2256 兜底：MIUI 门控 ROM 直建链全挂时（createDisplay/DisplayControl 被删或拒、
            // 公开 DM 回退也被 MIUI 拦），回退隐藏DM直镜像。2255 曾彻底跳过此路径，
            // 导致门控 ROM 上主屏镜像返回 -1 彻底不生效。兜底后行为最多退回 2254
            // （建屏成功、帧龄健康、冻结靠 assertMainMirrorVisible 保活），绝不更差。
            if (miuiGated) {
                android.hardware.display.VirtualDisplay vd = tryHiddenDmMirror(width, height, surface, "隐藏DM兜底");
                if (vd != null) {
                    mainMirrorToken = null;
                    mainMirrorFallbackVD = vd;
                    int id = vd.getDisplay() != null ? vd.getDisplay().getDisplayId() : -1;
                    mirrorDiag += "｜隐藏DM兜底: 成功 displayId=" + id;
                    mirrorDiag += "｜采用路径: 隐藏DM兜底(displayId=" + id + ")";
                    miVisibleToken = tokenOfDisplay(vd);
                    mirrorDiag += "｜MIUI可见性: " + tryMiVisibleState(miVisibleToken, true);
                    Log.i(TAG, "主屏镜像已建立（隐藏 DM 兜底）displayId=" + id);
                    return Math.max(1, id);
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
                    mirrorDiag += "｜采用路径: DM回退(displayId=" + id + ")";
                    miVisibleToken = tokenOfDisplay(mainMirrorFallbackVD);
                    mirrorDiag += "｜MIUI可见性: " + tryMiVisibleState(miVisibleToken, true);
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

    /** 隐藏 DisplayManager 直镜像（scrcpy wrappers/DisplayManager.java 同款 5 参隐藏重载：
     *  createVirtualDisplay(name, w, h, displayIdToMirror, surface)，DMS 服务端直接镜像主屏）。
     *  2256 提取为独立方法：非门控 ROM 首选 + 门控 ROM 直建失败时兜底（2255 曾彻底跳过，
     *  导致门控 ROM 直建链全挂时返回 -1——主屏镜像不生效）。成功返回 VirtualDisplay，失败返回 null。 */
    private android.hardware.display.VirtualDisplay tryHiddenDmMirror(int width, int height, Surface surface, String diagTag) {
        try {
            Context ctx = serviceContext;
            if (ctx == null) {
                mirrorDiag += "｜" + diagTag + ": 无 serviceContext";
                return null;
            }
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
            if (hidden == null) {
                mirrorDiag += "｜" + diagTag + ": 无 5 参隐藏重载";
                return null;
            }
            Object vd = hidden.invoke(dm, "TouchToolMainMirror", Math.max(1, width),
                    Math.max(1, height), android.view.Display.DEFAULT_DISPLAY, surface);
            if (vd instanceof android.hardware.display.VirtualDisplay) return (android.hardware.display.VirtualDisplay) vd;
            mirrorDiag += "｜" + diagTag + ": 返回非 VirtualDisplay";
            return null;
        } catch (Throwable t) {
            mirrorDiag += "｜" + diagTag + ": " + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ":" + t.getMessage());
            return null;
        }
    }

    /**
     * 把应用 Surface 挂到 display token：优先 Transaction（Android 10+ 标准路径），
     * 失败再走静态 openTransaction/setDisplaySurface/closeTransaction（旧版路径）。
     */
    @Override
    public String assertMainMirrorVisible() {
        IBinder token = miVisibleToken;
        if (token == null && mainMirrorFallbackVD != null) {
            token = tokenOfDisplay(mainMirrorFallbackVD);
            miVisibleToken = token;
        }
        String r = tryMiVisibleState(token, true);
        Log.i(TAG, "assertMainMirrorVisible: " + r);
        return r;
    }

    /** HyperOS 可见性保活（2252）：MIUI/HyperOS 对虚拟屏做可见性门控，未标记 visible 的
     *  镜像屏只合成一帧就停（用户设备实锤）。
     *  走 Transaction.setMiVisibleStateForDisplay 封装（Java 层，签名不匹配只会抛可捕获异常），
     *  不直接调 native——native 直调签名错会 SIGSEGV 崩掉 shell 服务进程（用户日志 18:01:43 断连的候选机制）。 */
    private String tryMiVisibleState(IBinder token, boolean on) {
        if (token == null) return "无token";
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            Class<?> txnClass = null;
            for (Class<?> c : sc.getDeclaredClasses()) {
                if (c.getSimpleName().equals("Transaction")) txnClass = c;
            }
            if (txnClass == null) return "失败: 无Transaction类";
            Object txn = org.lsposed.hiddenapibypass.HiddenApiBypass.newInstance(txnClass);
            String used = null;
            try {
                invokeHidden(txnClass, txn, "setMiVisibleStateForDisplay",
                        new Class<?>[]{IBinder.class, int.class}, token, on ? 1 : 0);
                used = "int=" + (on ? 1 : 0);
            } catch (Throwable t1) {
                invokeHidden(txnClass, txn, "setMiVisibleStateForDisplay",
                        new Class<?>[]{IBinder.class, boolean.class}, token, on);
                used = "boolean=" + on;
            }
            invokeHidden(txnClass, txn, "apply", new Class<?>[]{});
            return "OK(" + used + ")";
        } catch (Throwable t) {
            String msg = t.getMessage();
            return "失败: " + t.getClass().getSimpleName() + (msg == null ? "" : ":" + msg);
        }
    }

    /** 从 VirtualDisplay 反射取显示 token（隐藏 API，多级途径）。 */
    private IBinder tokenOfDisplay(android.hardware.display.VirtualDisplay vd) {
        try {
            if (vd == null || vd.getDisplay() == null) return null;
            android.view.Display d = vd.getDisplay();
            // 途径1：0 参、返回 IBinder 的隐藏方法（getDisplayToken / getToken 等）
            for (java.lang.reflect.Executable e : org.lsposed.hiddenapibypass.HiddenApiBypass
                    .getDeclaredMethods(android.view.Display.class)) {
                if (!(e instanceof java.lang.reflect.Method)) continue;
                java.lang.reflect.Method m = (java.lang.reflect.Method) e;
                if (m.getParameterTypes().length == 0 && m.getReturnType() == IBinder.class
                        && (m.getName().contains("oken") || m.getName().contains("oken".replace("oken", "isplay")))) {
                    m.setAccessible(true);
                    Object r = m.invoke(d);
                    if (r instanceof IBinder) {
                        mirrorDiag += "｜token来源: 方法" + m.getName();
                        return (IBinder) r;
                    }
                }
            }
            // 途径2：Display 实例字段里的 IBinder（mToken 等，部分 ROM 方法被删但字段还在）
            for (java.lang.reflect.Field f : org.lsposed.hiddenapibypass.HiddenApiBypass
                    .getInstanceFields(android.view.Display.class)) {
                if (f.getType() == IBinder.class) {
                    f.setAccessible(true);
                    Object r = f.get(d);
                    if (r instanceof IBinder) {
                        mirrorDiag += "｜token来源: 字段" + f.getName();
                        return (IBinder) r;
                    }
                }
            }
            mirrorDiag += "｜token获取: Display 无方法无字段可用";
        } catch (Throwable t) {
            mirrorDiag += "｜token获取: " + t.getClass().getSimpleName();
        }
        return null;
    }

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
        miVisibleToken = null;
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

    /** 按键名隔离的子进程槽：screenrecord（帧流）与 screencap（截屏）各自独立，互不顶杀。 */
    private final java.util.Map<String, java.lang.Process> procProcesses = new HashMap<>();
    private final java.util.Map<String, Thread> procPumps = new HashMap<>();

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
            Log.i(TAG, "startProcessStream2[" + key + "]: " + String.join(" ", cmd));
            return pipe[0];
        } catch (Throwable t) {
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

    /**
     * 页面控件树（_64）：uiautomator dump 到 /data/local/tmp 再回读。
     * 注意：uiautomator 不向 stdout 输出 XML（只回一句提示），必须落盘再读；
     * 动画播放时会报 idle state 失败（文件不生成），等 800ms 重试一次；
     * Android 12+ 支持隐藏参数 --display（副屏），失败自动退回主屏。
     */
    /** 最近一次 dump 失败的原始诊断（shell 输出），成功后清空。 */
    private String dumpDiag = "";

    @Override
    public String getDumpDiag() {
        return dumpDiag;
    }

    /**
     * 页面控件树（_64f）：经独立 shell 会话执行，不在用户服务进程内 spawn。
     * 真机实锤：在服务进程内直接 spawn uiautomator 会连带杀死服务进程自身（App 侧 binder DeadObject 且无法重绑）。
     * 优先 cmd accessibility dump-window-hierarchy（binder 通道，不 spawn 自动化进程），
     * 失败回退 uiautomator dump（仍在 shell 会话里跑）。XML 用 base64 回读，绕开 UTF-16/转义问题。
     */
    @Override
    public String dumpWindowHierarchy(int displayId) {
        // 局部快照（_64v）：dump 执行中途 commandShellSession 可能被并发置空（force unbind
        // 触发销毁），裸读字段会 NPE。捕获局部引用后全程用它——即使字段被清、流被关，
        // runCommand 也只会返回安全失败值，不会再抛 NPE
        top.bogey.touch_tool.service.super_user.shell.CommandShellSession session = commandShellSession;
        if (session == null) {
            dumpDiag = "shell 会话未建立";
            return null;
        }
        String path = "/data/local/tmp/ttx_dump.xml";
        dumpDiag = "";
        try {
            String dispArg = displayId > 0 ? " --display " + displayId : "";
            // 方案①：cmd accessibility（binder 通道，服务进程安全）
            session.runCommand("rm -f " + path + " /sdcard/window_dump.xml");
            CmdResult r1 = session.runCommand("cmd accessibility dump-window-hierarchy" + dispArg + " " + path + " 2>&1");
            bootLog("dump① cmd accessibility(退出码" + r1.getResult() + "): " + truncate(r1.getOutput(), 400));
            // 方案②：uiautomator（实测会忽略传入路径固定写 /sdcard/window_dump.xml）。
            // _64q：uiautomator 退出时会连带杀死服务进程——把「dump+读取」合并进同一条
            // sh 命令链，抢在进程被杀之前把数据送回 stdout
            CmdResult r2 = null;
            int rounds = 0;
            while (rounds < 3 && !fileReady(session, path)) {
                rounds++;
                bootLog("dump① 文件未生成 → uiautomator 合并链第 " + rounds + " 轮");
                // base64 用 tr -d '\n' 兼容（-w 0 部分设备不支持）。
                // uiautomator 放进独立会话（setsid）：实测服务进程被强停时按进程组 SIGKILL，
                // sh/uiautomator 继承同组会被连坐杀死（uia.log 显示 Killed）——独立会话免疫连坐
                String run = "uiautomator dump --compressed" + dispArg + " > /data/local/tmp/uia.log 2>&1";
                String guarded = "if command -v setsid >/dev/null 2>&1; then setsid sh -c \"" + run + "\"; else " + run + "; fi";
                String readChain = "i=0; while [ $i -lt 16 ]; do [ -s /sdcard/window_dump.xml ] && break; sleep 0.5; i=$((i+1)); done; "
                        + "if [ -s /sdcard/window_dump.xml ]; then gzip -c /sdcard/window_dump.xml | base64 | tr -d '\\n'; else echo TTX_NODUMP; fi";
                String chain = guarded + "; " + readChain + "; echo; echo ---UIA---; cat /data/local/tmp/uia.log";
                r2 = session.runCommand(chain);
                bootLog("dump② 第" + rounds + "轮输出长度: " + truncate(String.valueOf(r2.getOutput() == null ? 0 : r2.getOutput().length()), 50)
                        + " | UIA: " + (r2.getOutput() != null && r2.getOutput().contains("---UIA---")
                        ? truncate(r2.getOutput().substring(r2.getOutput().indexOf("---UIA---")).replace("\n", " "), 80) : "(无标记)"));
                if (r2.getOutput() != null && !r2.getOutput().contains("TTX_NODUMP")) break;
                try {
                    Thread.sleep(1200L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
            // _64y：合并链已经把 gzip+base64 数据送回 stdout 时直接使用——实测存在
            // 「链内读到数据、链后 locateFile 二次探测却失败」的设备（数据到手却被丢弃），
            // 先解码已到手的输出，成功即返回，不再依赖后续文件定位
            if (r2 != null && r2.getOutput() != null && r2.getOutput().contains("---UIA---")) {
                String b64Head = r2.getOutput().substring(0, r2.getOutput().indexOf("---UIA---"));
                if (b64Head.length() > 100 && !b64Head.contains("TTX_NODUMP")) {
                    String xml = decodeGzipB64(r2.getOutput());
                    if (xml != null) {
                        dumpDiag = "";
                        return xml;
                    }
                }
            }
            // 本次会话内原子定位：候选路径按优先级探测，避免跨命令状态漂移
            String found = locateFile(session, path);
            bootLog("dump 定位产物: " + found);
            if (found == null) {
                // 诊断：二次探测失败的现场——直接 ls 两个候选路径 + /sdcard 可见性 + 会话探活
                CmdResult diag1 = session.runCommand("ls -la " + path + " /sdcard/window_dump.xml 2>&1; echo ---; ls /sdcard 2>&1 | head -5; echo ---; id; echo ---; echo PROBE_OK");
                bootLog("dump 定位失败诊断: " + truncate(diag1.getOutput(), 300) + " | 探活: " + diag1.getResult());
                dumpDiag = "dump 后未找到产物文件。\n[诊断] 二次探测输出:\n" + (diag1.getOutput() == null ? "(空)" : diag1.getOutput().trim())
                        + "\n[诊断] 会话探活: " + diag1.getResult()
                        + "\ncmd accessibility 输出: " + (r1.getOutput() == null ? "" : r1.getOutput().trim())
                        + (r2 != null ? "\nuiautomator 输出: " + truncate(r2.getOutput(), 200) : "");
                return null;
            }
            // 原子读取：文件存在性与读取在同一条命令内完成，杜绝状态漂移
            CmdResult b64 = session.runCommand("if [ -s " + found + " ]; then gzip -c " + found + " | base64; else echo TTX_NOFILE; fi");
            session.runCommand("rm -f " + found);
            if (b64.getOutput() == null || b64.getOutput().isEmpty() || b64.getOutput().contains("TTX_NOFILE")) {
                dumpDiag = "读取瞬间文件已消失: " + found + "\n" + (b64.getOutput() == null ? "" : b64.getOutput().trim());
                return null;
            }
            // 逐字符过滤（只用 isLetterOrDigit/+/=），稳妥避开转义陷阱；MIME 解码器本身也忽略换行
            String xml = decodeGzipB64(b64.getOutput());
            if (xml == null) return null;
            dumpDiag = "";
            return xml;
        } catch (Throwable t) {
            Log.w(TAG, "dumpWindowHierarchy: " + t);
            dumpDiag = "异常: " + t;
            return null;
        }
    }

    /** gzip|base64 输出解码（_64q）：先按 ---UIA--- 标记切掉诊断尾巴，再逐字符白名单过滤、解 base64、解压。 */
    private String decodeGzipB64(String raw) {
        if (raw == null || raw.isEmpty()) {
            dumpDiag = "base64 输入为空";
            return null;
        }
        String b64Part = raw;
        if (b64Part.contains("---UIA---")) {
            b64Part = b64Part.substring(0, b64Part.indexOf("---UIA---"));
        }
        if (b64Part.contains("TTX_NODUMP")) {
            dumpDiag = "uiautomator 报告 dump 完成，但产物文件读取时不存在";
            return null;
        }
        StringBuilder b64sb = new StringBuilder(b64Part.length());
        for (char c : b64Part.toCharArray()) {
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=') {
                b64sb.append(c);
            }
        }
        String b64s = b64sb.toString();
        int drop = 0;
        if (b64s.length() % 4 != 0) {
            drop = b64s.length() % 4;
            b64s = b64s.substring(0, b64s.length() - drop);
        }
        byte[] gz;
        try {
            gz = java.util.Base64.getMimeDecoder().decode(b64s);
        } catch (IllegalArgumentException e) {
            dumpDiag = "base64 解码失败（长度 " + b64s.length() + "）: " + e;
            return null;
        }
        byte[] buf;
        try (java.util.zip.GZIPInputStream gzis = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
            buf = readStream(gzis);
        } catch (Throwable e) {
            dumpDiag = "gzip 解压失败（gz " + gz.length + "B）: " + e;
            return null;
        }
        if (buf.length >= 2 && buf[0] == (byte) 0xFF && buf[1] == (byte) 0xFE) {
            return new String(buf, java.nio.charset.StandardCharsets.UTF_16LE);
        }
        return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** dump 产物探测：优先指定路径，其次 uiautomator 的默认落点 /sdcard/window_dump.xml。 */
    private String locateFile(top.bogey.touch_tool.service.super_user.shell.CommandShellSession session, String path) {
        CmdResult ls = session.runCommand(
                "for f in " + path + " /sdcard/window_dump.xml; do [ -s \"$f\" ] && echo \"$f\"; done");
        if (ls.getOutput() == null) return null;
        for (String line : ls.getOutput().split("\n")) {
            line = line.trim();
            if (line.startsWith("/")) return line;
        }
        return null;
    }

    private boolean fileReady(top.bogey.touch_tool.service.super_user.shell.CommandShellSession session, String path) {
        CmdResult c = session.runCommand("[ -s " + path + " ] && echo Y");
        return c.getResult() && c.getOutput() != null && c.getOutput().contains("Y");
    }

        private static byte[] readStream(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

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

    // ---------------------------- 剪贴板反射监听（shell uid 注册系统监听器） ----------------------------

    /** App 进程注册的反向回调 */
    private volatile IClipCallback clipCallback = null;
    /** shell 进程内注册的系统剪贴板监听器（注册一次，换回调对象时复用） */
    private ClipboardManager.OnPrimaryClipChangedListener clipListener = null;

    /**
     * 注册剪贴板变化监听：在 Shizuku 服务进程（shell uid）内用标准 API 注册
     * OnPrimaryClipChangedListener，系统剪贴板一变即经 IClipCallback 跨进程回调
     * App。shell 身份注册的监听不受三方应用焦点检查限制，回调时序为系统级精确。
     */
    @Override
    public void registerClipListener(IClipCallback callback) {
        if (callback == null || serviceContext == null) return;
        clipCallback = callback;
        ensureShellAppOp();
        reflectionListenerOk = registerReflectionListener();
        if (reflectionListenerOk) return;
        bootLog("IClipboard 直连注册未成功，回退 ClipboardManager 注册");
        try {
            // 优先用 com.android.shell 包名身份注册（与 shell uid 一致，可能被系统放行）
            Context regCtx = getShellClipContext();
            if (regCtx == null) regCtx = serviceContext;
            ClipboardManager cm = (ClipboardManager) regCtx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            if (clipListener == null) {
                clipListener = () -> new Thread(() -> {
                    IClipCallback cb = clipCallback;
                    if (cb == null) return;
                    try {
                        cb.onClipChanged(null);
                    } catch (Throwable ignored) {
                    }
                }, "clip-callback").start();
                cm.addPrimaryClipChangedListener(clipListener);
                bootLog("剪贴板反射监听已注册 uid=" + android.os.Process.myUid());
            }
        } catch (Throwable t) {
            bootLog("注册剪贴板监听失败: " + t);
        }
    }

    @Override
    public void unregisterClipListener() {
        clipCallback = null;
        if (reflectionListenerOk) {
            unregisterReflectionListener();
            reflectionListenerOk = false;
            return;
        }
        try {
            if (clipListener != null && serviceContext != null) {
                ClipboardManager cm = (ClipboardManager) serviceContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.removePrimaryClipChangedListener(clipListener);
            }
        } catch (Throwable ignored) {
        }
        clipListener = null;
    }
}
