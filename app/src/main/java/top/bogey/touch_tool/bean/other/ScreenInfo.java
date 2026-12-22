package top.bogey.touch_tool.bean.other;

import com.google.gson.annotations.SerializedName;

import android.graphics.Bitmap;

import java.util.List;

import top.bogey.touch_tool.service.MainAccessibilityService;

public class ScreenInfo {
    @SerializedName("screenShot")
    private Bitmap screenShot;
    @SerializedName("rootNodes")
    private final List<NodeInfo> rootNodes;

    public ScreenInfo(MainAccessibilityService service) {
        // 编辑器选图专用：走 ForEdit 路径（目标副屏无画面时回退主屏）。
        // 之前用 tryGetScreenShot（任务执行的严格策略：副屏无画面返回 null 不回退），
        // 主副屏识别来回切换后若目标屏残留/无帧，选图弹窗会直接空白或拿到错屏画面
        // 无障碍服务未连接时（外部控件树模式不依赖服务）截图置空，rootNodes 仍可取
        // （AppUtil.getWindows 已判空降级），避免构造期 NPE
        screenShot = service != null ? service.tryGetScreenShotForEdit() : null;
        rootNodes = NodeInfo.getWindows();
    }

    public Bitmap getScreenShot() {
        return screenShot;
    }

    public void setScreenShot(Bitmap screenShot) {
        this.screenShot = screenShot;
    }

    public List<NodeInfo> getRootNodes() {
        return rootNodes;
    }
}
