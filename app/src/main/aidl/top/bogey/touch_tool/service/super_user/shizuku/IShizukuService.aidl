// IShizukuService.aidl
package top.bogey.touch_tool.service.super_user.shizuku;

import top.bogey.touch_tool.service.super_user.CmdResult;
import android.view.Surface;
import top.bogey.touch_tool.service.super_user.shizuku.IClipCallback;

interface IShizukuService {
    void destory() = 16777114;
    CmdResult runCommand(String cmd) = 1;
    int createVirtualDisplay(int width, int height, int dpi, int flags, in Surface surface) = 2;
    int createVirtualDisplay2(int width, int height, int dpi, int flags, in Surface surface, float requestedRefreshRate) = 16;
    void releaseVirtualDisplay(int displayId) = 3;
    boolean injectTap(int displayId, float x, float y) = 4;
    boolean injectSwipe(int displayId, float x1, float y1, float x2, float y2, int durationMs) = 5;
    boolean injectKey(int displayId, int keyCode) = 6;
    boolean injectDown(int displayId, float x, float y) = 7;
    boolean injectMove(int displayId, float x, float y) = 8;
    boolean injectUp(int displayId, float x, float y) = 9;
    boolean injectMotion(int displayId, int action, float x, float y) = 10;
    void releaseAllVirtualDisplays() = 11;
    String diagnoseInjection() = 12;
    String getLastVirtualDisplayError() = 13;
    boolean injectMoves(int displayId, in float[] xs, in float[] ys) = 14;
    String setVirtualDisplaySurface(int displayId, in Surface surface) = 15;
    // 主屏镜像（DisplayManager.createVirtualDisplay AUTO_MIRROR，shell uid 通道）
    int createMainMirror(int width, int height, in Surface surface) = 17;
    void releaseMainMirror() = 18;
    // 在 shell uid 服务进程内拉起命令，stdout 经管道以 ParcelFileDescriptor 跨 binder 返回
    android.os.ParcelFileDescriptor startProcessStream(in String[] cmd) = 21;
    void stopProcessStream() = 22;
    // 主屏镜像建屏失败的分步诊断（SurfaceControl 各步结果）
    String getMainMirrorDiag() = 23;
    // 按键名隔离的子进程流：screenrecord（帧流）与 screencap（截屏）互不顶杀
    android.os.ParcelFileDescriptor startProcessStream2(in String[] cmd, String key) = 24;
    void stopProcessStream2(String key) = 25;
    // 页面控件树（uiautomator dump，_64）：返回 XML 文本，displayId<=0 用主屏；失败返回 null
    String dumpWindowHierarchy(int displayId) = 26;
    // 最近一次 dump 失败的原始诊断（shell 输出/异常串），成功时不重置
    String getDumpDiag() = 27;
    // shell uid 读剪贴板：绕开 MIUI「智能允许」对三方应用后台读取剪贴板的拦截（剪贴板触发器用）
    String getClipboardText() = 28;
    // 剪贴板反射监听：shell uid 进程内注册系统剪贴板监听器，变动经 IClipCallback 回调 App
    void registerClipListener(in IClipCallback callback) = 29;
    void unregisterClipListener() = 30;

    /** HyperOS 可见性保活（2251）：重新把镜像屏标记为可见（MIUI 门控解锁）。返回结果诊断。 */
    String assertMainMirrorVisible() = 31;
    // 隐藏 captureDisplay 直采（shell uid，on-demand）：返回一帧 raw RGBA 管道；失败回 null
    android.os.ParcelFileDescriptor captureDisplayRaw(int width, int height) = 32;
    // 最近一次直采走过哪些路径/为什么失败的诊断串
    String getDirectCaptureDiag() = 33;
}
