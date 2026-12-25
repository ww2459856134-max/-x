package top.bogey.touch_tool.bean.action.image;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

import top.bogey.touch_tool.ui.custom.float_view.MarkTargetFloatView;
import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBase;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.PinValueArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_execute.PinExecute;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.pin.special_pin.NotLinkAblePin;
import top.bogey.touch_tool.bean.pin.special_pin.ShowAblePin;
import top.bogey.touch_tool.bean.task.Task;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.ui.custom.float_view.TouchPathFloatView;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.HidClient;
import top.bogey.touch_tool.utils.MatchResult;
import top.bogey.touch_tool.utils.RecognitionLearner;

/**
 * 图片点击1：灰度 + 多尺度识别 + 点击后复核（业界标准方案）。
 * 与原「点击图片」的区别：
 * 1. 灰度单通道匹配提速约 3 倍，多尺度链覆盖 DPI/分辨率/界面缩放差异；
 * 2. 内置金字塔粗筛两阶段匹配，坐标像素级精度；
 * 3. 可选「点击后复核」：点击后再截图识别，目标仍在视为未生效自动重试（最多 2 次）；
 * 4. 复用热度 ROI / 动态 ROI / 学习器 / HID 通道 / 点击方式全家桶。
 */
public class TouchImage1Action extends ExecuteAction {
    private final transient Pin templatePin = new Pin(new PinImage(), R.string.touch_image_action_template);
    private final transient Pin typePin = new NotLinkAblePin(new PinSingleSelect(R.array.touch_image_click_type), R.string.touch_image_action_type);
    private final transient Pin durationPin = new DurationShowablePin(new PinInteger(800), R.string.touch_image_action_duration, false, false, true);
    private final transient Pin repeatPin = new RepeatShowablePin(new PinInteger(3), R.string.touch_image_action_repeat, false, false, true);
    private final transient Pin intervalPin = new IntervalShowablePin(new PinInteger(100), R.string.touch_image_action_click_interval, false, false, true);
    private final transient Pin similarityPin = new Pin(new PinInteger(85), R.string.touch_image_action_similarity);
    private final transient Pin areaPin = new Pin(new PinArea(), R.string.touch_image_action_area);
    private final transient Pin strategyPin = new Pin(new PinSingleSelect(R.array.match_image_strategy, 0), R.string.image_action_strategy);
    private final transient Pin maskPin = new Pin(new PinBoolean(false), R.string.image_action_auto_mask);
    private final transient Pin randomPin = new Pin(new PinBoolean(), R.string.touch_image_action_offset, false, false, true);
    private final transient Pin offsetXPin = new Pin(new PinInteger(0), R.string.touch_image_action_offset_x, false, false, true);
    private final transient Pin offsetYPin = new Pin(new PinInteger(0), R.string.touch_image_action_offset_y, false, false, true);
    private final transient Pin timeoutPin = new NotLinkAblePin(new PinInteger(5000), R.string.wait_if_action_timeout, false, false, true);
    private final transient Pin retryIntervalPin = new NotLinkAblePin(new PinInteger(200), R.string.find_execute_action_interval, false, false, true);
    // 点击后复核：点击→延时→再识别，目标仍在则自动补点（最多 2 次）
    private final transient Pin verifyPin = new Pin(new PinBoolean(false), R.string.touch_image1_verify, false, false, true);
    private final transient Pin elsePin = new Pin(new PinExecute(), R.string.if_action_else, true);
    private final transient Pin channelPin = new NotLinkAblePin(new PinSingleSelect(R.array.touch_image_channel), R.string.touch_image_channel);

    private final transient Rect lastMatchArea = new Rect();

    public TouchImage1Action() {
        super(ActionType.TOUCH_IMAGE1);
        addPins(storageOrderPins());
    }

    public TouchImage1Action(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(storageOrderPins());
    }

    private Pin[] storageOrderPins() {
        return new Pin[]{
                templatePin, typePin, durationPin, repeatPin, intervalPin,
                similarityPin, areaPin, strategyPin, maskPin,
                randomPin, offsetXPin, offsetYPin,
                timeoutPin, retryIntervalPin, verifyPin, elsePin, channelPin
        };
    }

    // 面板显示顺序：按调参路径排
    @Override
    public List<Pin> getDisplayPins() {
        List<Pin> rest = new ArrayList<>(super.getPins());
        List<Pin> ordered = new ArrayList<>(rest.size());
        Pin[] display = new Pin[]{
                getPreDelayPin(), templatePin, similarityPin, areaPin, strategyPin, maskPin, verifyPin,
                timeoutPin, retryIntervalPin,
                randomPin, offsetXPin, offsetYPin,
                typePin, durationPin, repeatPin, intervalPin,
                inPin, outPin, channelPin, elsePin
        };
        for (Pin pin : display) {
            if (rest.remove(pin)) ordered.add(pin);
        }
        ordered.addAll(rest);
        return ordered;
    }

    // 识别策略：0=智能链；1=仅模板（灰度多尺度）；2=仅特征点
    private MatchResult matchFrame(Bitmap bitmap, Bitmap template, Rect area, int sim, int strategy, boolean automask) {
        if (strategy == 2) {
            return DisplayUtil.matchTemplateResult(bitmap, template, area, sim, DisplayUtil.FEATURE_MATCH_SPEED, false, false, false);
        }
        if (strategy == 1) {
            return DisplayUtil.matchTemplateMultiScale(bitmap, template, area, sim, false, automask);
        }
        return DisplayUtil.matchAutoStrategy(bitmap, template, area, sim, false, automask);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        MainAccessibilityService service = MainApplication.getInstance().getService();

        PinImage template = getPinValue(runnable, templatePin);
        // 首次识图优化：模板预生成排进后台（灰度/蒙版/ORB 特征），
        // 正好利用等待循环首拍前的截屏窗口，首匹配不再承担预生成成本
        if (template != null) DisplayUtil.prepareTemplateAsync(template.getImage());
        PinNumber<?> similarity = getPinValue(runnable, similarityPin);
        PinArea area = getPinValue(runnable, areaPin);
        PinBoolean random = getPinValue(runnable, randomPin);
        int offsetX = 0;
        if (getPinValue(runnable, offsetXPin) instanceof PinInteger pinInteger) offsetX = pinInteger.getValue();
        int offsetY = 0;
        if (getPinValue(runnable, offsetYPin) instanceof PinInteger pinInteger) offsetY = pinInteger.getValue();
        long timeout = 0;
        if (getPinValue(runnable, timeoutPin) instanceof PinInteger pinInteger) timeout = Math.max(0, pinInteger.getValue());
        long retryInterval = 200;
        if (getPinValue(runnable, retryIntervalPin) instanceof PinInteger pinInteger) retryInterval = Math.max(50, pinInteger.getValue());
        boolean verify = false;
        if (getPinValue(runnable, verifyPin) instanceof PinBoolean pinBoolean) verify = pinBoolean.getValue();
        int strategy = 0;
        if (getPinValue(runnable, strategyPin) instanceof PinSingleSelect select) strategy = select.getIndex();
        boolean automask = false;
        if (getPinValue(runnable, maskPin) instanceof PinBoolean pinBoolean) automask = pinBoolean.getValue();

        long startTime = System.currentTimeMillis();
        Bitmap bitmap;
        MatchResult match = null;
        RecognitionLearner learner = RecognitionLearner.getInstance();
        String learnKey = (template != null && template.getImage() != null) ? learner.key(template.getImage()) : null;
        while (true) {
            bitmap = service.tryGetScreenShot();
            if (bitmap != null && template != null && template.getImage() != null) {
                Rect userArea = area.getValue();
                // 热度 ROI：历史命中集中的区域先扫（特征点策略不支持 ROI 快扫）
                if (strategy != 2 && match == null && learnKey != null) {
                    Rect hotRoi = learner.hotRoi(learnKey, bitmap.getWidth(), bitmap.getHeight());
                    if (hotRoi != null) {
                        if (userArea != null && !userArea.isEmpty()) hotRoi.intersect(userArea);
                        if (!hotRoi.isEmpty()) {
                            match = DisplayUtil.matchTemplateResult(bitmap, template.getImage(), hotRoi, similarity.intValue(), 2, false, true, automask);
                        }
                    }
                }
                // 动态 ROI：上次命中附近
                if (strategy != 2 && match == null && !lastMatchArea.isEmpty()) {
                    Rect roi = DisplayUtil.expandRoi(lastMatchArea, 2f, bitmap.getWidth(), bitmap.getHeight());
                    if (userArea != null && !userArea.isEmpty()) roi.intersect(userArea);
                    match = DisplayUtil.matchTemplateResult(bitmap, template.getImage(), roi, similarity.intValue(), 2, false, true, automask);
                }
                // 全图（按识别策略：智能链/仅模板多尺度/仅特征点）
                if (match == null) {
                    match = matchFrame(bitmap, template.getImage(), userArea, similarity.intValue(), strategy, automask);
                }
            }
            if (match != null && !match.area.isEmpty()) {
                lastMatchArea.set(match.area);
                // 图片目标标记（_65r）
                MarkTargetFloatView.showTargetArea(match.area);
                if (learnKey != null && bitmap != null) {
                    learner.recordHit(learnKey, match, bitmap.getWidth(), bitmap.getHeight());
                    learner.recordScore(learnKey, match.value * 100);
                }
                break;
            }
            match = null;
            if (runnable.isCurrentInterrupt()) return;
            if (System.currentTimeMillis() - startTime >= timeout) break;
            runnable.sleep(retryInterval);
        }
        if (match == null || match.area.isEmpty()) {
            markUnachieved();
            executeNext(runnable, elsePin);
            return;
        }
        Rect rect = match.area;
        int x;
        int y;
        if (random.getValue()) {
            x = rect.left + (int) (Math.random() * rect.width()) + offsetX;
            y = rect.top + (int) (Math.random() * rect.height()) + offsetY;
        } else {
            x = rect.centerX() + offsetX;
            y = rect.centerY() + offsetY;
        }

        PinSingleSelect type = getPinValue(runnable, typePin);
        PinSingleSelect channel = getPinValue(runnable, channelPin);
        boolean hid = channel != null && channel.getIndex() == 1;
        if (hid) hid = runHidGesture(runnable, x, y, type.getIndex());
        if (hid) {
            TouchPathFloatView.showGesture(x, y);
            executeNext(runnable, outPin);
            return;
        }
        int clickType = type.getIndex();
        switch (clickType) {
            case 1 -> {
                int duration = 800;
                if (getPinValue(runnable, durationPin) instanceof PinInteger pinInteger) duration = Math.max(100, pinInteger.getValue());
                service.runGesture(x, y, duration, null);
            }
            case 2 -> {
                service.runGesture(x, y, 50, null);
                runnable.sleep(getClickInterval(runnable));
                service.runGesture(x, y, 50, null);
            }
            case 3 -> {
                int repeat = 3;
                if (getPinValue(runnable, repeatPin) instanceof PinInteger pinInteger) repeat = Math.max(1, pinInteger.getValue());
                int interval = getClickInterval(runnable);
                for (int i = 0; i < repeat; i++) {
                    service.runGesture(x, y, 50, null);
                    if (i < repeat - 1) runnable.sleep(interval);
                }
            }
            default -> service.runGesture(x, y, 50, null);
        }
        TouchPathFloatView.showGesture(x, y);

        // 点击后复核：再截图识别，目标仍在视为未生效，自动补点（最多 2 次）
        if (verify && template != null && template.getImage() != null) {
            for (int attempt = 0; attempt < 2; attempt++) {
                runnable.sleep(300);
                Bitmap after = service.tryGetScreenShot();
                if (after == null) break;
                MatchResult re = matchFrame(after, template.getImage(), null, similarity.intValue(), strategy, automask);
                if (re == null || re.value * 100 < similarity.intValue()) break; // 目标已变化 → 点击已生效
                runnable.addLog(new top.bogey.touch_tool.bean.other.log.LogInfo(
                        new top.bogey.touch_tool.bean.other.log.NormalLog(
                                "[图片点击1] 点击后目标仍在（相似度 " + (int) (re.value * 100) + "%），补点第 " + (attempt + 1) + " 次")), 0);
                service.runGesture(x, y, 50, null);
                TouchPathFloatView.showGesture(x, y);
            }
        }

        executeNext(runnable, outPin);
    }

    private int getClickInterval(TaskRunnable runnable) {
        int interval = 100;
        if (getPinValue(runnable, intervalPin) instanceof PinInteger pinInteger) interval = Math.max(50, pinInteger.getValue());
        return interval;
    }

    private boolean runHidGesture(TaskRunnable runnable, int x, int y, int type) {
        String host = HidClient.getConfigHost();
        int port = HidClient.getConfigPort();
        if (!HidClient.isConfigured()) {
            runnable.addLog(new top.bogey.touch_tool.bean.other.log.LogInfo(
                    new top.bogey.touch_tool.bean.other.log.NormalLog("[HID] " + HidClient.configHint() + "，回退无障碍")), 0);
            return false;
        }
        if (!HidClient.isOnlineStrict()) {
            runnable.addLog(new top.bogey.touch_tool.bean.other.log.LogInfo(
                    new top.bogey.touch_tool.bean.other.log.NormalLog("[HID] 设备不可达，回退无障碍")), 0);
            return false;
        }

        long duration = 50;
        int repeat = 1;
        int interval = 100;
        if (type == 1) {
            if (getPinValue(runnable, durationPin) instanceof PinInteger pinInteger) duration = Math.max(100, pinInteger.getValue());
        } else if (type == 2) {
            repeat = 2;
        } else if (type == 3) {
            if (getPinValue(runnable, repeatPin) instanceof PinInteger pinInteger) repeat = Math.max(1, pinInteger.getValue());
            interval = getClickInterval(runnable);
        }

        Point point = new Point(x, y);
        boolean allOk = true;
        for (int i = 0; i < repeat; i++) {
            StringBuilder hexLog = new StringBuilder();
            boolean ok = HidClient.sendGesture(host, port, java.util.Arrays.asList(point, point), duration, hexLog);
            if (!ok) {
                runnable.addLog(new top.bogey.touch_tool.bean.other.log.LogInfo(
                        new top.bogey.touch_tool.bean.other.log.NormalLog("[HID] 发送失败，回退无障碍: " + hexLog)), 0);
                allOk = false;
                break;
            }
            runnable.sleep((int) (duration + 30));
            if (i < repeat - 1) runnable.sleep(interval);
        }
        return allOk;
    }

    public Pin getTemplatePin() {
        return templatePin;
    }

    private static class DurationShowablePin extends ShowAblePin {
        public DurationShowablePin(PinBase value, int titleId, boolean out, boolean dynamic, boolean hide) {
            super(value, titleId, out, dynamic, hide);
        }

        @Override
        public boolean showAble(Task context) {
            if (!(context.getAction(getOwnerId()) instanceof TouchImage1Action action)) return false;
            PinSingleSelect type = action.typePin.getValue();
            return type != null && type.getIndex() == 1;
        }
    }

    private static class RepeatShowablePin extends ShowAblePin {
        public RepeatShowablePin(PinBase value, int titleId, boolean out, boolean dynamic, boolean hide) {
            super(value, titleId, out, dynamic, hide);
        }

        @Override
        public boolean showAble(Task context) {
            if (!(context.getAction(getOwnerId()) instanceof TouchImage1Action action)) return false;
            PinSingleSelect type = action.typePin.getValue();
            return type != null && type.getIndex() == 3;
        }
    }

    private static class IntervalShowablePin extends ShowAblePin {
        public IntervalShowablePin(PinBase value, int titleId, boolean out, boolean dynamic, boolean hide) {
            super(value, titleId, out, dynamic, hide);
        }

        @Override
        public boolean showAble(Task context) {
            if (!(context.getAction(getOwnerId()) instanceof TouchImage1Action action)) return false;
            PinSingleSelect type = action.typePin.getValue();
            return type != null && (type.getIndex() == 2 || type.getIndex() == 3);
        }
    }
}
