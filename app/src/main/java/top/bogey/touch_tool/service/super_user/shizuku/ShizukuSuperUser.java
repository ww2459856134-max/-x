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

    private IShizukuService shizukuService = null;
    private Shizuku.UserServiceArgs ARGS;

    private BooleanResultCallback callback;

    private final ServiceConnection USER_SERVICE_CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            shizukuService = IShizukuService.Stub.asInterface(service);
            if (callback != null) callback.onResult(true);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shizukuService = null;
        }
    };

    /**
     * Shizuku UserService 显式版本号：服务端代码变更时必须 +1（Shizuku 按 version 决定
     * 是否复用旧服务进程；用 APK versionCode 会导致装新包后旧服务一直被复用，改动不生效）。
     * v2：SurfaceControl 直建主屏镜像 + getMainMirrorDiag 分步诊断。
     */
    public static final int USER_SERVICE_VERSION = 6;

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
                Shizuku.unbindUserService(ARGS, USER_SERVICE_CONNECTION, true);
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
        if (shizukuService == null) return -1;
        try {
            return shizukuService.createVirtualDisplay2(width, height, dpi, flags, surface, requestedRefreshRate);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return -1;
        }
    }

    public boolean injectTap(int displayId, float x, float y) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectTap(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectSwipe(int displayId, float x1, float y1, float x2, float y2, int durationMs) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectSwipe(displayId, x1, y1, x2, y2, durationMs);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectMotion(int displayId, int action, float x, float y) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectMotion(displayId, action, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectDown(int displayId, float x, float y) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectDown(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectMove(int displayId, float x, float y) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectMove(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectUp(int displayId, float x, float y) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectUp(displayId, x, y);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    public boolean injectKey(int displayId, int keyCode) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectKey(displayId, keyCode);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return false;
        }
    }

    /** 结束用户服务进程：它创建的虚拟屏会随进程一起被系统回收，用于清理历史残留。 */
    public void restartUserService() {
        if (shizukuService == null) return;
        try {
            shizukuService.destory();
        } catch (Throwable ignored) {
        }
        shizukuService = null;
    }

    public boolean injectMoves(int displayId, float[] xs, float[] ys) {
        if (shizukuService == null) return false;
        try {
            return shizukuService.injectMoves(displayId, xs, ys);
        } catch (Throwable throwable) {
            return false;
        }
    }

    public String getLastVirtualDisplayError() {
        if (shizukuService == null) return "";
        try {
            return shizukuService.getLastVirtualDisplayError();
        } catch (Throwable throwable) {
            return "";
        }
    }

    public String diagnoseInjection() {
        if (shizukuService == null) return "服务未连接";
        try {
            return shizukuService.diagnoseInjection();
        } catch (Throwable throwable) {
            return "诊断异常：" + throwable;
        }
    }

    public void releaseAllVirtualDisplays() {
        if (shizukuService == null) return;
        try {
            shizukuService.releaseAllVirtualDisplays();
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
        }
    }

    public void releaseVirtualDisplay(int displayId) {
        if (shizukuService == null) return;
        try {
            shizukuService.releaseVirtualDisplay(displayId);
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
        }
    }

    /** 热替换虚拟屏输出 Surface（直渲预览用），返回空串表示成功。 */
    public String setVirtualDisplaySurface(int displayId, android.view.Surface surface) {
        if (shizukuService == null) return "Shizuku 未连接";
        try {
            return shizukuService.setVirtualDisplaySurface(displayId, surface);
        } catch (Throwable throwable) {
            return String.valueOf(throwable);
        }
    }

    @Override
    public CmdResult runCommand(String cmd) {
        if (shizukuService != null) {
            try {
                return shizukuService.runCommand(cmd);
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

    /** 主屏镜像：DisplayManager.createVirtualDisplay（shell uid，无弹窗、无频控）。 */
    public String createMainMirror(int width, int height, android.view.Surface surface) {
        if (shizukuService == null) return "Shizuku 服务未连接";
        try {
            int id = shizukuService.createMainMirror(width, height, surface);
            if (id >= 0) return null;
            try {
                String diag = shizukuService.getMainMirrorDiag();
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

    public void releaseMainMirror() {
        if (shizukuService == null) return;
        try {
            shizukuService.releaseMainMirror();
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
        }
    }

    /**
     * 隐藏 API 直取主屏（shell uid READ_FRAME_BUFFER）：SurfaceFlinger 合成端直接出图，
     * 免 fork 免管道，预期比 screencap 命令快。失败返回 null（调用方回退 screencap）。
     */
    public android.graphics.Bitmap captureScreenHidden() {
        if (shizukuService == null) return null;
        try {
            return shizukuService.captureScreenHidden();
        } catch (Throwable throwable) {
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            lastCaptureDiag = "binder 调用异常：" + throwable;
            return null;
        }
    }

    public String lastProcError = "";

    /** 在 shell uid 服务进程内拉起命令，返回 stdout 管道（key 隔离：screenrecord/screencap 互不顶杀）。 */
    public android.os.ParcelFileDescriptor startProcessStream(String[] cmd, String key) {
        lastProcError = "";
        if (shizukuService == null) {
            lastProcError = "Shizuku 服务未连接";
            return null;
        }
        try {
            android.os.ParcelFileDescriptor pfd = shizukuService.startProcessStream2(cmd, key);
            if (pfd == null) lastProcError = "服务端拉起失败";
            return pfd;
        } catch (Throwable throwable) {
            lastProcError = "binder: " + throwable;
            top.bogey.touch_tool.utils.AppLog.e(throwable);
            return null;
        }
    }

    public void stopProcessStream(String key) {
        if (shizukuService == null) return;
        try {
            shizukuService.stopProcessStream2(key);
        } catch (Throwable ignored) {
        }
    }

    /** 最近一次隐藏 API 截取失败的诊断串（服务端逐签名记录）。 */
    public String getCaptureDiag() {
        String remote = "";
        if (shizukuService != null) {
            try {
                remote = shizukuService.getCaptureDiag();
            } catch (Throwable ignored) {
            }
        }
        if (remote != null && !remote.isEmpty()) {
            lastCaptureDiag = remote;
        }
        return lastCaptureDiag;
    }

    private String lastCaptureDiag = "";

    private void bindShizukuService() {
        if (shizukuService == null) {
            if (Shizuku.getVersion() < 12) {
                Shizuku.bindUserService(ARGS, USER_SERVICE_CONNECTION);
            } else {
                int version = Shizuku.peekUserService(ARGS, USER_SERVICE_CONNECTION);
                if (version != USER_SERVICE_VERSION) {
                    // 版本不符（旧服务进程还在跑旧代码）：解绑并强制重启服务，保证新服务端代码生效
                    try {
                        Shizuku.unbindUserService(ARGS, USER_SERVICE_CONNECTION, true);
                    } catch (Exception ignored) {
                    }
                    Shizuku.bindUserService(ARGS, USER_SERVICE_CONNECTION);
                }
            }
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
