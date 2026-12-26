package top.bogey.touch_tool.service.super_user;

import top.bogey.touch_tool.utils.callback.BooleanResultCallback;

public interface ISuperUser {
    void init(BooleanResultCallback callback);

    void exit();

    boolean isValid();

    CmdResult runCommand(String cmd);

    /**
     * shell uid 直接读剪贴板（不抢焦点、不弹窗）：仅提权通道支持，
     * 默认返回 null 表示当前通道不可用，调用方自行回退焦点窗口读取
     */
    default String getClipboardTextDirect() {
        return null;
    }
}
