package top.bogey.touch_tool.service.super_user.shizuku;

// 剪贴板变化反向回调：Shizuku 服务进程（shell uid）注册系统剪贴板监听器后，
// 变动事件经此接口跨进程回调到 App 进程，由监听管理器走焦点读取链
interface IClipCallback {
    void onClipChanged(String packageName) = 1;
}
