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
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.PinValueArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinArea;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinPoint;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.bean.save.setting.SettingSaver;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.FramePrefilter;
import top.bogey.touch_tool.utils.MatchResult;
import top.bogey.touch_tool.utils.RecognitionLearner;
import top.bogey.touch_tool.utils.RetryMatchCache;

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
    private final transient Pin strategyPin = new Pin(new PinSingleSelect(R.array.match_image_strategy, 0), R.string.image_action_strategy);
    private final transient Pin maskPin = new Pin(new PinBoolean(false), R.string.image_action_auto_mask);
    private final transient Pin areaPin = new Pin(new PinArea(), R.string.pin_area, true);
    private final transient Pin resultSimilarityPin = new Pin(new PinInteger(), R.string.find_image_action_result_similarity, true);
    private final transient Pin pointPin = new Pin(new PinPoint(), R.string.find_image_action_point, true);

    // 动态 ROI 记忆：仅存活于内存（transient），记住上次命中位置加速等待重试
    private final transient Rect lastMatchArea = new Rect();

    // 重试轮匹配缓存（transient，挂动作实例生命周期）：画面没变复用上轮结论，识别段 ~0ms
    private final transient RetryMatchCache retryCache = new RetryMatchCache();

    // 帧统计预筛轮计数：每 VERIFY_EVERY 轮强制真扫一次自检，防预筛误判被逐轮重复锁死
    private transient int prefilterRounds = 0;

    // ===== 识别路径诊断（两层开关：debug 全量 / 正常模式只报慢识别与未达）=====
    // 正常模式下快路径（热度 ROI 几 ms 命中）静默，长尾（全图多尺度/特征点）自动现形
    private static final long SLOW_DIAG_MS = 100;
    private final transient java.util.ArrayList<StringBuilder> diagRoundTexts = new java.util.ArrayList<>();

    public FindImage1Action() {
        super(ActionType.FIND_IMAGE1);
        intervalPin.getValue(PinInteger.class).setValue(200);
        addPins(sourcePin, templatePin, delayPin, similarityPin, strategyPin, maskPin, areaPin, resultSimilarityPin, pointPin);
    }

    public FindImage1Action(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(sourcePin, templatePin, delayPin, similarityPin, strategyPin, maskPin, areaPin, resultSimilarityPin, pointPin);
    }

    // 识别策略：0=智能链（灰度多尺度模板→ORB 特征点，命中即停）；1=仅模板；2=仅特征点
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
    public boolean find(TaskRunnable runnable) {
        // 首次识图优化：先把模板预生成排进后台（灰度/蒙版/ORB 特征），
        // 正好利用下面的延时窗口，首匹配不再承担预生成成本
        PinImage earlyTemplate = getPinValue(runnable, templatePin);
        if (earlyTemplate != null) DisplayUtil.prepareTemplateAsync(earlyTemplate.getImage());

        // 每次识别前随机延时（最小到最大之间），等待界面稳定
        PinValueArea delay = getPinValue(runnable, delayPin);
        runnable.sleep(delay.getRandomValue());

        Bitmap bitmap;
        long shotCost = 0;
        String shotSource = null;
        if (sourcePin.isLinked()) {
            PinImage source = getPinValue(runnable, sourcePin);
            bitmap = source.getImage();
        } else {
            // 截图获取计时（诊断）：并行分支耗时的大头嫌疑，来源+耗时进诊断行
            long shotStart = System.nanoTime();
            bitmap = MainApplication.getInstance().getService().tryGetScreenShot();
            shotCost = Math.max(1, (System.nanoTime() - shotStart) / 1_000_000);
            shotSource = MainAccessibilityService.lastShotSource;
        }
        if (bitmap == null) {
            StringBuilder roundPath = new StringBuilder();
            appendDiagAttempt(roundPath, "截图失败(" + (shotSource != null ? shotSource : "未知来源") + ")");
            diagRoundTexts.add(roundPath);
            return false;
        }
        PinImage template = getPinValue(runnable, templatePin);
        if (template == null || template.getImage() == null) return false;
        PinNumber<?> similarity = getPinValue(runnable, similarityPin);

        RecognitionLearner learner = RecognitionLearner.getInstance();
        String learnKey = learner.key(template.getImage());
        int sim = similarity.intValue();
        int strategy = 0;
        if (getPinValue(runnable, strategyPin) instanceof PinSingleSelect select) strategy = select.getIndex();
        boolean automask = false;
        if (getPinValue(runnable, maskPin) instanceof PinBoolean pinBoolean) automask = pinBoolean.getValue();

        // 识别路径诊断：本轮重置残留，各层耗时逐段记录
        DisplayUtil.resetMatchDetail();
        StringBuilder roundPath = new StringBuilder();
        // 首段记录截图获取情况：并行分支耗时大头在截图排队，来源+耗时任一眼看出
        if (shotSource != null) appendDiagAttempt(roundPath, "截图(" + shotSource + "," + shotCost + "ms)");

        // 热度 ROI：提前算一次，缓存探测与热度快扫共用（特征点策略不支持 ROI 快扫）
        Rect hotRoi = (strategy != 2 && learnKey != null)
                ? learner.hotRoi(learnKey, bitmap.getWidth(), bitmap.getHeight()) : null;

        // 全帧灰度网格（点采样）：重试缓存指纹与帧统计预筛共用一次采样，两个开关都关时不花这笔钱
        byte[] frameGrid = null;
        if (SettingSaver.IMAGE_RETRY_CACHE.get() || SettingSaver.IMAGE_FRAME_PREFILTER.get()) {
            frameGrid = RetryMatchCache.sampleGrid(bitmap, null, RetryMatchCache.FULL_GRID, RetryMatchCache.FULL_GRID);
        }

        // 重试轮匹配缓存：全帧 + 热点 ROI 双灰度指纹与上轮一致时，直接复用上轮结论（识别段 ~0ms）
        if (SettingSaver.IMAGE_RETRY_CACHE.get()) {
            RetryMatchCache.Outcome reused = retryCache.probe(bitmap, frameGrid, learnKey, sim, strategy, hotRoi);
            if (reused != null) {
                if (reused.hit) {
                    appendDiagAttempt(roundPath, "缓存复用命中(复用" + reused.reuseCount + "次," + (int) (reused.result.value * 100) + "分)");
                    lastMatchArea.set(reused.result.area);
                    areaPin.getValue(PinArea.class).setValue(reused.result.area);
                    resultSimilarityPin.getValue(PinInteger.class).setValue((int) (reused.result.value * 100));
                    pointPin.getValue(PinPoint.class).setValue(new Point(reused.result.area.centerX(), reused.result.area.centerY()));
                    diagRoundTexts.add(roundPath);
                    return true;
                }
                appendDiagAttempt(roundPath, "缓存复用未中(复用" + reused.reuseCount + "次)");
                diagRoundTexts.add(roundPath);
                return false;
            }
        }

        // 帧统计预筛：64x64 网格上粗尺度 NCC 全局快扫（~0.6ms），全屏找不到「粗看有点像」
        // 的区域时直接判未中，跳过热度/动态 ROI 与全图扫描（省 10~200ms）。
        // 模板 <3 网格宽(≈50px)不参与（小图标信号与噪声分不开）；每 8 轮强制真扫自检；
        // 仅模板类策略（0/1）参与，特征点策略不适用
        if (strategy != 2 && SettingSaver.IMAGE_FRAME_PREFILTER.get() && frameGrid != null) {
            prefilterRounds++;
            long pt = System.nanoTime();
            FramePrefilter.Result pf = FramePrefilter.judge(learnKey, template.getImage(), frameGrid,
                    bitmap.getWidth(), prefilterRounds % FramePrefilter.VERIFY_EVERY == 0);
            long pcost = Math.max(1, (System.nanoTime() - pt) / 1_000_000);
            if (pf.veto) {
                appendDiagAttempt(roundPath, "帧统计预筛未中(" + pcost + "ms,粗相关" + String.format(java.util.Locale.US, "%.2f", pf.maxNcc) + ")");
                diagRoundTexts.add(roundPath);
                // 否决结论写缓存（261222 修正：原先不写导致后续每轮重复采样+预筛）。
                // 误杀防护交给缓存复用自检：否决结论每复用 8 次强制真扫一轮
                commitRetryCache(bitmap, frameGrid, learnKey, sim, strategy, hotRoi, false, null, false, true);
                return false;
            }
        }

        // 热度 ROI：历史命中集中的区域先扫（灰度单尺度，快；特征点策略不支持 ROI 快扫）
        if (strategy != 2 && hotRoi != null && !hotRoi.isEmpty()) {
            long t = System.nanoTime();
            MatchResult quick = DisplayUtil.matchTemplateResult(bitmap, template.getImage(), hotRoi, sim, 2, false, true, automask);
            long cost = Math.max(1, (System.nanoTime() - t) / 1_000_000);
            if (quick != null) {
                appendDiagAttempt(roundPath, "热度ROI命中(" + cost + "ms," + (int) (quick.value * 100) + "分)");
                applyResult(quick, learnKey, learner, bitmap);
                commitRetryCache(bitmap, frameGrid, learnKey, sim, strategy, hotRoi, true, quick);
                diagRoundTexts.add(roundPath);
                return true;
            }
            appendDiagAttempt(roundPath, "热度ROI未中(" + cost + "ms)");
        }

        // 动态 ROI：上次命中附近
        if (strategy != 2 && !lastMatchArea.isEmpty()) {
            Rect roi = DisplayUtil.expandRoi(lastMatchArea, 2f, bitmap.getWidth(), bitmap.getHeight());
            long t = System.nanoTime();
            MatchResult quick = DisplayUtil.matchTemplateResult(bitmap, template.getImage(), roi, sim, 2, false, true, automask);
            long cost = Math.max(1, (System.nanoTime() - t) / 1_000_000);
            if (quick != null) {
                appendDiagAttempt(roundPath, "动态ROI命中(" + cost + "ms," + (int) (quick.value * 100) + "分)");
                applyResult(quick, learnKey, learner, bitmap);
                commitRetryCache(bitmap, frameGrid, learnKey, sim, strategy, hotRoi, true, quick);
                diagRoundTexts.add(roundPath);
                return true;
            }
            appendDiagAttempt(roundPath, "动态ROI未中(" + cost + "ms)");
        }

        // 全图（按识别策略：智能链/仅模板多尺度/仅特征点）
        long t = System.nanoTime();
        MatchResult matchResult = matchFrame(bitmap, template.getImage(), null, sim, strategy, automask);
        long cost = Math.max(1, (System.nanoTime() - t) / 1_000_000);
        String strategyLabel = strategy == 0 ? "全图智能链" : (strategy == 1 ? "全图模板" : "全图特征点");
        String engineDetail = DisplayUtil.takeMatchDetail();
        if (engineDetail.isEmpty()) engineDetail = null;
        if (matchResult != null) {
            appendDiagAttempt(roundPath, strategyLabel + (engineDetail != null ? "[" + engineDetail + "]" : "")
                    + "命中(" + cost + "ms," + (int) (matchResult.value * 100) + "分)");
            applyResult(matchResult, learnKey, learner, bitmap);
            commitRetryCache(bitmap, frameGrid, learnKey, sim, strategy, hotRoi, true, matchResult);
            diagRoundTexts.add(roundPath);
            return true;
        }
        appendDiagAttempt(roundPath, strategyLabel + "未中(" + cost + "ms)");
        diagRoundTexts.add(roundPath);
        // 失败学习（增强①零重扫）：本轮匹配的「最高落选候选」DisplayUtil 已捕获在案，
        // 直接交后台裁剪入库，不再重扫全图定位干扰；拿不到候选才走旧路径兜底。
        // 之前这张主力识图卡只记命中不记失败，负样本抑制对它一直没生效
        if (learnKey != null) {
            MatchResult rejected = DisplayUtil.takeBestRejected();
            if (rejected != null && rejected.area != null && !rejected.area.isEmpty()) {
                learner.recordFailureCandidate(learnKey, bitmap, template.getImage(), rejected.area);
            } else {
                learner.recordFailure(learnKey, bitmap, template.getImage(), null, sim, 2, false);
            }
        }
        // 未中提交有资格门：被保险丝限流打断或线程被中断的轮次 = 没跑完，不写缓存，
        // 否则「假未中」会被锁死，后续每轮都复用导致永远等不到目标
        boolean polluted = (engineDetail != null && engineDetail.contains("限流排队")) || runnable.isCurrentInterrupt();
        commitRetryCache(bitmap, frameGrid, learnKey, sim, strategy, hotRoi, false, null, polluted, false);
        return false;
    }

    /** 提交重试轮缓存（总开关在内）；polluted=true 表示本轮未完整执行，拒绝写入 */
    private void commitRetryCache(Bitmap frame, byte[] frameGrid, String learnKey, int sim, int strategy, Rect hotRoi,
                                  boolean hit, MatchResult result) {
        commitRetryCache(frame, frameGrid, learnKey, sim, strategy, hotRoi, hit, result, false, false);
    }

    private void commitRetryCache(Bitmap frame, byte[] frameGrid, String learnKey, int sim, int strategy, Rect hotRoi,
                                  boolean hit, MatchResult result, boolean polluted, boolean fromVeto) {
        if (!SettingSaver.IMAGE_RETRY_CACHE.get() || polluted) return;
        retryCache.commit(frame, frameGrid, learnKey, sim, strategy, hotRoi, hit, result, fromVeto);
    }

    /** 诊断路径拼接：段与段之间补箭头 */
    private static void appendDiagAttempt(StringBuilder path, String text) {
        if (path.length() > 0) path.append("→");
        path.append(text);
    }

    @Override
    protected void onFindFinished(TaskRunnable runnable, boolean found, long elapsed) {
        int rounds = diagRoundTexts.size();
        if (rounds == 0) return;
        boolean debug = runnable.isDebug();
        // 两层开关：debug 全量；正常模式只报慢识别（>100ms）和未达，快命中静默
        if (!debug && found && elapsed <= SLOW_DIAG_MS) {
            diagRoundTexts.clear();
            return;
        }
        if (!debug && !found && elapsed <= SLOW_DIAG_MS) {
            diagRoundTexts.clear();
            return;
        }

        StringBuilder sb = new StringBuilder("识别诊断：");
        if (rounds > 1) sb.append("共").append(rounds).append("轮(").append(elapsed).append("ms)：");
        // 轮次过多时保留前 2 轮 + 后 2 轮，中间折叠，避免一条诊断行刷满屏
        java.util.List<String> parts = new java.util.ArrayList<>();
        for (int i = 0; i < rounds; i++) {
            if (rounds > 6 && i >= 2 && i < rounds - 2) {
                if (i == 2) parts.add("…(省略" + (rounds - 4) + "轮)…");
                continue;
            }
            StringBuilder part = new StringBuilder();
            if (rounds > 1) part.append("轮").append(i + 1).append("：");
            part.append(diagRoundTexts.get(i));
            parts.add(part.toString());
        }
        sb.append(String.join("；", parts));
        if (!found) sb.append(" →最终未达");
        runnable.addLog(sb.toString());
        diagRoundTexts.clear();
    }

    private void applyResult(MatchResult matchResult, String learnKey, RecognitionLearner learner, Bitmap frame) {
        lastMatchArea.set(matchResult.area);
        // 相似度 0 的"命中"是异常结果（常见于匹配引擎失败时返回的全屏占位区域），
        // 只写结果针脚让分支走未达逻辑，不进学习器——否则 0 分污染阈值统计、全屏格子污染热度图
        if (learnKey != null && frame != null && matchResult.value > 0) {
            learner.recordHit(learnKey, matchResult, frame.getWidth(), frame.getHeight());
            learner.recordScore(learnKey, matchResult.value * 100);
        }
        areaPin.getValue(PinArea.class).setValue(matchResult.area);
        resultSimilarityPin.getValue(PinInteger.class).setValue((int) (matchResult.value * 100));
        pointPin.getValue(PinPoint.class).setValue(new Point(matchResult.area.centerX(), matchResult.area.centerY()));
    }
}
