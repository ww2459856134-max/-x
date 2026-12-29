package top.bogey.touch_tool.bean.action.system;

import android.graphics.Bitmap;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinObject;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.utils.AppUtil;

public class WriteToClipboardAction extends ExecuteAction {
    private final transient Pin textPin = new Pin(new PinString(), R.string.pin_string);

    public WriteToClipboardAction() {
        super(ActionType.WRITE_TO_CLIPBOARD);
        addPin(textPin);
    }

    public WriteToClipboardAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPin(textPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        PinObject object = getPinValue(runnable, textPin);
        MainApplication instance = MainApplication.getInstance();
        if (object instanceof PinImage pinImage) {
            Bitmap bitmap = pinImage.getImage();
            if (bitmap != null) {
                // AppUtil 图片写回剪贴板（JPEG→FileProvider URI）；shell 读回的 image:// 路径
                // 与写入路径不同、哈希必不同，必须抑制下一次回调防回环
                AppUtil.copyToClipboard(instance, bitmap, false);
                MainAccessibilityService service = MainApplication.getInstance().getService();
                if (service != null) service.markClipboardSelfWrite();
            }
        } else if (!object.toString().isEmpty()) {
            AppUtil.copyToClipboard(instance, object.toString(), false);
        }
        // 记录本次写入，避免剪贴板触发器把任务自己的写入当新内容自触发
        MainAccessibilityService service = MainApplication.getInstance().getService();
        if (service != null) {
            String written = (object instanceof PinImage) ? null : object.toString();
            if (written != null && !written.isEmpty()) service.markClipboardWrite(written);
        }
        executeNext(runnable, outPin);
    }
}
