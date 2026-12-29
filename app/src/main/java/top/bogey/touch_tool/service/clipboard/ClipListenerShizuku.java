package top.bogey.touch_tool.service.clipboard;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import rikka.shizuku.Shizuku;
import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.super_user.shizuku.IClipCallback;
import top.bogey.touch_tool.service.super_user.shizuku.IShizukuService;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuService;
import top.bogey.touch_tool.service.super_user.shizuku.ShizukuSuperUser;
import top.bogey.touch_tool.utils.AppLog;
import top.bogey.touch_tool.utils.AppUtil;

/**
 * 剪贴板反射监听（监听模式 =「Shizuku 反射」时启用）：
 * 在 Shizuku UserService 进程（shell uid）内注册系统剪贴板监听器，
 * 剪贴板变化由系统直接跨进程回调——不依赖无障碍信号猜测（点击/Toast/窗口变化），
 * 回调时序为系统级精确。回调到达后交给 ClipboardWatchManager 走已验证可用的
 * 直读/焦点抢取读取链（反射只解决「什么时候变了」，内容读取仍需焦点）。
 *
 * 标准监听（App 进程自己的 OnPrimaryClipChangedListener + 无障碍信号）始终保留，
 * 作为反射不可用时的兜底，两者信号汇入同一条读取链，由去重兜底。
 */
public final class ClipListenerShizuku {
    private static final ClipListenerShizuku INSTANCE = new ClipListenerShizuku();

    public static ClipListenerShizuku getInstance() {
        return INSTANCE;
    }

    private ClipListenerShizuku() {
    }

    private volatile IShizukuService service = null;
    private boolean binding = false;
    private Shizuku.UserServiceArgs args = null;

    /**
     * Shizuku 库 bind/unbind 的主线程收敛器（2230）：
     * ShizukuServiceConnection 内部的 listeners HashMap 不加锁，库在主线程遍历它——
     * 我们从任意线程 bind/unbind 都可能与之并发，触发 ConcurrentModificationException 崩溃。
     * 所有库级 bind/unbind 统一 post 到主线程执行。
     */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean isMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }

    /** 反射监听是否已连接并注册 */
    public boolean isConnected() {
        return service != null;
    }

    /**
     * 确保反射监听已绑定注册（幂等）。条件：监听模式=反射、有启用的剪贴板触发任务、
     * Shizuku 服务运行中。不满足则静默跳过（标准监听兜底）。
     */
    public synchronized void ensureBound(Context context) {
        if (!isMainThread()) {
            final Context ctx = context;
            mainHandler.post(() -> ensureBound(ctx));
            return;
        }
        if (service != null || binding) return;
        if (SettingSaver.CLIP_LISTEN_MODE.get() != 1) return;
        try {
            if (!Shizuku.pingBinder()) return;
            if (context == null) context = MainApplication.getInstance();
            if (args == null) {
                args = new Shizuku.UserServiceArgs(new ComponentName(context.getPackageName(), ShizukuService.class.getName()))
                        .processNameSuffix("UserService")
                        .debuggable(!AppUtil.isRelease(context))
                        .version(ShizukuSuperUser.USER_SERVICE_VERSION);
            }
            binding = true;
            Shizuku.bindUserService(args, CONNECTION);
        } catch (Throwable t) {
            binding = false;
            AppLog.add("Clip", "后台监听", "反射监听绑定失败: " + t.getMessage());
        }
    }

    /** 解除反射监听（监听关闭或切换模式时调用） */
    public synchronized void unbind() {
        if (!isMainThread()) {
            mainHandler.post(this::unbind);
            return;
        }
        if (service != null) {
            try {
                service.unregisterClipListener();
            } catch (Throwable ignored) {
            }
        }
        service = null;
        if (args != null) {
            try {
                Shizuku.unbindUserService(args, CONNECTION, true);
            } catch (Throwable ignored) {
            }
        }
        binding = false;
    }

    private final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            IShizukuService svc = IShizukuService.Stub.asInterface(binder);
            if (svc == null) return;
            service = svc;
            try {
                svc.registerClipListener(new IClipCallback.Stub() {
                    @Override
                    public void onClipChanged(String packageName) {
                        Context app = MainApplication.getInstance();
                        if (app == null) return;
                        // packageName：shell 侧 dumpsys/getPrimaryClipSource 直查的写入来源（可 null）
                        new Handler(Looper.getMainLooper()).post(
                                () -> ClipboardWatchManager.getInstance().onShizukuClipChanged(app, packageName));
                    }
                });
                AppLog.add("Clip", "后台监听", "反射监听已注册（Shizuku shell uid）");
            } catch (Throwable t) {
                service = null;
                AppLog.add("Clip", "后台监听", "反射监听注册失败: " + t.getMessage());
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            AppLog.add("Clip", "后台监听", "反射监听断连，标准监听兜底");
        }

        @Override
        public void onBindingDied(ComponentName name) {
            service = null;
            binding = false;
        }
    };
}
