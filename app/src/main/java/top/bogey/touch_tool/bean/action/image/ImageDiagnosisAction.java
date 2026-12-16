package top.bogey.touch_tool.bean.action.image;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.widget.Toast;

import com.google.gson.JsonObject;

import top.bogey.touch_tool.MainApplication;
import top.bogey.touch_tool.R;
import top.bogey.touch_tool.bean.action.ActionType;
import top.bogey.touch_tool.bean.action.parent.ExecuteAction;
import top.bogey.touch_tool.bean.pin.Pin;
import top.bogey.touch_tool.bean.pin.pin_objects.PinBoolean;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinInteger;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_number.PinNumber;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_scale_able.PinImage;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinString;
import top.bogey.touch_tool.bean.pin.pin_objects.pin_string.PinSingleSelect;
import top.bogey.touch_tool.service.MainAccessibilityService;
import top.bogey.touch_tool.service.TaskRunnable;
import top.bogey.touch_tool.utils.AppLog;
import top.bogey.touch_tool.utils.AppUtil;
import top.bogey.touch_tool.utils.DisplayUtil;
import top.bogey.touch_tool.utils.MatchResult;

/**
 * 识图诊断：截屏→识图全链路体检卡。
 * 一次执行输出：截屏耗时与来源、无障碍1巡逻状态、GPU 探测状态、帧复用计数、
 * 模板缓存就绪情况、两次匹配实测耗时与分数（第二次走帧复用可验证缓存生效）。
 * 全部写入应用内日志（设置页查看），报告全文同时从「报告」针脚输出。
 */
public class ImageDiagnosisAction extends ExecuteAction {
    private final transient Pin templatePin = new Pin(new PinImage(), R.string.find_image_action_template);
    private final transient Pin similarityPin = new Pin(new PinInteger(80), R.string.find_image_action_similarity);
    private final transient Pin strategyPin = new Pin(new PinSingleSelect(R.array.match_image_strategy, 0), R.string.image_action_strategy);
    private final transient Pin maskPin = new Pin(new PinBoolean(false), R.string.image_action_auto_mask);
    private final transient Pin reportPin = new Pin(new PinString(), R.string.image_diagnosis_report, true);

    public ImageDiagnosisAction() {
        super(ActionType.IMAGE_DIAGNOSIS);
        addPins(templatePin, similarityPin, strategyPin, maskPin, reportPin);
    }

    public ImageDiagnosisAction(JsonObject jsonObject) {
        super(jsonObject);
        reAddPins(templatePin, similarityPin, strategyPin, maskPin, reportPin);
    }

    @Override
    public void execute(TaskRunnable runnable, Pin pin) {
        StringBuilder sb = new StringBuilder();
        MainAccessibilityService service = MainApplication.getInstance().getService();

        // 1. 截屏链路：耗时、来源、回退原因、帧尺寸
        long t0 = SystemClock.elapsedRealtime();
        Bitmap frame = service != null ? service.tryGetScreenShot() : null;
        long shotMs = SystemClock.elapsedRealtime() - t0;
        sb.append("【截屏】").append(shotMs).append("ms");
        if (frame != null) sb.append("，帧 ").append(frame.getWidth()).append("×").append(frame.getHeight());
        sb.append("，来源 ").append(MainAccessibilityService.lastShotSource.isEmpty() ? "未知" : MainAccessibilityService.lastShotSource);
        if (!MainAccessibilityService.lastShotFallback.isEmpty()) sb.append("，回退 ").append(MainAccessibilityService.lastShotFallback);
        if (frame == null) {
            sb.append("\n截屏失败，链路到此为止；请检查截屏模式与录屏授权");
            finish(runnable, sb);
            return;
        }

        // 2. 无障碍1 巡逻状态（预截通道健康度）
        sb.append("\n【无障碍1】间隔 ").append(MainAccessibilityService.patrolInterval).append("ms");
        if (MainAccessibilityService.patrolEco) sb.append("，eco 省电");
        if (MainAccessibilityService.patrolFailStreak > 0) sb.append("，失败连拍 ").append(MainAccessibilityService.patrolFailStreak);
        long since = MainAccessibilityService.lastPatrolAt;
        if (since > 0) sb.append("，最近预截 ").append(SystemClock.elapsedRealtime() - since).append("ms 前");

        // 3. 引擎状态：GPU / 帧复用 / 模板缓存
        int gpu = DisplayUtil.gpuState();
        sb.append("\n【引擎】GPU ").append(gpu == 1 ? "已启用" : gpu == 0 ? "未启用（CPU 基准更快）" : "未探测");
        sb.append("，帧复用 命中").append(DisplayUtil.frameReuseHits).append("/落空").append(DisplayUtil.frameReuseMisses);

        PinImage template = getPinValue(runnable, templatePin);
        Bitmap tpl = template != null ? template.getImage() : null;
        if (tpl == null) {
            sb.append("\n【匹配】未绑定模板，仅诊断截屏链路");
            finish(runnable, sb);
            return;
        }
        boolean ready = DisplayUtil.templateReady(tpl);
        sb.append("，模板缓存 ").append(ready ? "已就绪" : "未就绪（本次将现场生成）");

        // 4. 匹配实测：第一次（正常路径，未就绪时会顺带完成预生成）、
        //    第二次（帧未变会命中帧复用，耗时应骤降到 ~1ms）
        int sim = 0;
        if (getPinValue(runnable, similarityPin) instanceof PinNumber<?> n) sim = n.intValue();
        int strategy = 0;
        if (getPinValue(runnable, strategyPin) instanceof PinSingleSelect select) strategy = select.getIndex();
        boolean automask = false;
        if (getPinValue(runnable, maskPin) instanceof PinBoolean b) automask = b.getValue();

        long m0 = SystemClock.elapsedRealtime();
        MatchResult r1 = matchFrame(frame, tpl, sim, strategy, automask);
        long firstMs = SystemClock.elapsedRealtime() - m0;
        sb.append("\n【匹配①】").append(firstMs).append("ms");
        appendMatch(sb, r1, sim);

        long m1 = SystemClock.elapsedRealtime();
        MatchResult r2 = matchFrame(frame, tpl, sim, strategy, automask);
        long secondMs = SystemClock.elapsedRealtime() - m1;
        sb.append("\n【匹配②】").append(secondMs).append("ms");
        appendMatch(sb, r2, sim);
        if (secondMs < firstMs / 2) sb.append("（帧复用生效）");
        if (!ready && firstMs > 0) sb.append("\n首次含模板预生成，属正常一次性成本");

        finish(runnable, sb);
    }

    private MatchResult matchFrame(Bitmap frame, Bitmap tpl, int sim, int strategy, boolean automask) {
        if (strategy == 2) {
            return DisplayUtil.matchTemplateResult(frame, tpl, null, sim, DisplayUtil.FEATURE_MATCH_SPEED, false, false, false);
        }
        if (strategy == 1) {
            return DisplayUtil.matchTemplateMultiScale(frame, tpl, null, sim, false, automask);
        }
        return DisplayUtil.matchAutoStrategy(frame, tpl, null, sim, false, automask);
    }

    private void appendMatch(StringBuilder sb, MatchResult r, int sim) {
        if (r == null) {
            sb.append("，未命中（分数未达 ").append(sim).append("%）");
            return;
        }
        sb.append("，分数 ").append(String.format(java.util.Locale.US, "%.1f%%", r.value * 100))
          .append("，位置 (").append(r.area.centerX()).append(",").append(r.area.centerY()).append(")");
    }

    private void finish(TaskRunnable runnable, StringBuilder sb) {
        String report = sb.toString();
        AppLog.add("识图诊断", "报告", report);
        reportPin.getValue(PinString.class).setValue(report);
        AppUtil.runOnUiThread(() -> Toast.makeText(MainApplication.getInstance(),
                report.length() > 120 ? report.substring(0, 120) + "…" : report, Toast.LENGTH_LONG).show());
        executeNext(runnable, outPin);
    }
}
