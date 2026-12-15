package top.bogey.touch_tool.bean.action.image;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.FindExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinValueArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinPoint;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.MatchResult;
import top.bogey.touch_tool.utils.RecognitionLearner;

/**
 * 图片识别1：灰度 + 多尺度引擎（业界标准方案）。
 * 与原「识别图片」的区别：
 * 1. 灰度单通道匹配（提速约 3 倍，对色彩主题变化更鲁棒）；
 * 2. 多尺度链 1.0→0.9→1.1→0.8→1.25（原尺寸优先命中即返回），覆盖 DPI/分辨率/界面缩放差异；
 * 3. 内置 K=4 金字塔粗筛 + 原图精匹配（加速档两阶段），坐标仍是像素级精度；
 * 4. 复用热度 ROI / 动态 ROI / 学习器记录，等待重试时同样越用越快。
 */
public class FindImage1Action extends FindExecuteAction {
    private final transient Pin sourcePin = new Pin(new PinImage(), R.string.pin_image_full, false, false, true);
    private final transient Pin templatePin = new Pin(new PinImage(), R.string.find_image_action_template);
    private final transient Pin delayPin = new Pin(new PinValueArea(0, 0), R.string.find_image_action_delay);
    private final transient Pin similarityPin = new Pin(new PinInteger(80), R.string.find_image_action_similarity);
    private final transient Pin areaPin = new Pin(new PinArea(), R.string.pin_area, true);
    private final transient Pin resultSimilarityPin = new Pin(new PinInteger(), R.string.find_image_action_result_similarity, true);
    private final transient Pin pointPin = new Pin(new PinPoint(), R.string.find_image_action_point, true);

    // 动态 ROI 记忆：仅存活于内存（transient），记住上次命中位置加速等待重试
    private final transient Rect lastMatchArea = new Rect();

    public FindImage1Action() {
        super(ActionType.FIND_IMAGE1);
        intervalPin.getValue(PinInteger.class).setValue(200);
        addPins(sourcePin, templatePin, delayPin, similarityPin, areaPin, resultSimilarityPin, pointPin);
    }

    public FindImage1Action(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(sourcePin, templatePin, delayPin, similarityPin, areaPin, resultSimilarityPin, pointPin);
    }

    @Override
    public boolean find(TaskRunnable runnable) {
        // 每次识别前随机延时（最小到最大之间），等待界面稳定
        PinValueArea delay = getPinValue(runnable, delayPin);
        runnable.sleep(delay.getRandomValue());

        Bitmap bitmap;
        if (sourcePin.isLinked()) {
            PinImage source = getPinValue(runnable, sourcePin);
            bitmap = source.getImage();
        } else {
            MainAccessibilityService service = MainApplication.getInstance().getService();
            bitmap = service.tryGetScreenShot();
        }
        if (bitmap == null) return false;
        PinImage template = getPinValue(runnable, templatePin);
        if (template == null || template.getImage() == null) return false;
        PinNumber<?> similarity = getPinValue(runnable, similarityPin);

        RecognitionLearner learner = RecognitionLearner.getInstance();
        String learnKey = learner.key(template.getImage());
        int sim = similarity.intValue();

        // 热度 ROI：历史命中集中的区域先扫（灰度单尺度，快）
        if (learnKey != null) {
            Rect hotRoi = learner.hotRoi(learnKey, bitmap.getWidth(), bitmap.getHeight());
            if (hotRoi != null && !hotRoi.isEmpty()) {
                MatchResult quick = DisplayUtil.matchTemplateResult(bitmap, template.getImage(), hotRoi, sim, 2, false, true);
                if (quick != null) {
                    applyResult(quick, learnKey, learner, bitmap);
                    return true;
                }
            }
        }

        // 动态 ROI：上次命中附近
        if (!lastMatchArea.isEmpty()) {
            Rect roi = DisplayUtil.expandRoi(lastMatchArea, 2f, bitmap.getWidth(), bitmap.getHeight());
            MatchResult quick = DisplayUtil.matchTemplateResult(bitmap, template.getImage(), roi, sim, 2, false, true);
            if (quick != null) {
                applyResult(quick, learnKey, learner, bitmap);
                return true;
            }
        }

        // 全图多尺度（灰度引擎，1.0 原尺寸优先命中即返回）
        MatchResult matchResult = DisplayUtil.matchTemplateMultiScale(bitmap, template.getImage(), null, sim, false);
        if (matchResult == null) return false;
        applyResult(matchResult, learnKey, learner, bitmap);
        return true;
    }

    private void applyResult(MatchResult matchResult, String learnKey, RecognitionLearner learner, Bitmap frame) {
        lastMatchArea.set(matchResult.area);
        if (learnKey != null && frame != null) {
            learner.recordHit(learnKey, matchResult, frame.getWidth(), frame.getHeight());
            learner.recordScore(learnKey, matchResult.value * 100);
        }
        areaPin.getValue(PinArea.class).setValue(matchResult.area);
        resultSimilarityPin.getValue(PinInteger.class).setValue((int) (matchResult.value * 100));
        pointPin.getValue(PinPoint.class).setValue(new Point(matchResult.area.centerX(), matchResult.area.centerY()));
    }
}
