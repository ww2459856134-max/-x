package top.bogey.touch_tool.utils;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

/**
 * 重试轮匹配缓存：画面没变就复用上一轮识别结论，等待重试场景识别段 ~0ms。
 *
 * 双指纹判定「画面没变」：
 * ① 全帧灰度网格（64x64 点采样，Canvas 降采样后逐格比对平均差）——防大变化漏判；
 * ② 热点 ROI 灰度网格（16x16，单独盯目标可能出现的区域）——防小面积变化
 *    （如进度条走到位、图标刚出现）被全帧指纹淹没。任一指纹有差异即判「变了」。
 *
 * 结论资格纪律（防假阴性锁定）：
 * - 只有完整执行完的轮次才配写缓存：被保险丝限流打断（「限流排队」）、线程被中断、
 *   0 分异常命中（引擎失败）的轮次一律不写；
 * - learnKey / 相似度 / 识别策略 / 帧尺寸任一变化即失效；
 * - 复用防呆：连续复用 ≤100 次、复用跨度 ≤10s，超限强制重新识别；
 * - 复用轮不写缓存、不学习、不更新热度，避免自引用污染；
 * - 动画场景每帧指纹都变 → 缓存永不生效 → 自动退化为原路径，零损失。
 *
 * 比对口径偏保守：平均差 >3/255 或差异格数超限即判「变了」——
 * 宁可多扫一次（损失 ~100ms）也不放过真变化（漏判目标）。
 */
public class RetryMatchCache {
    /// 全帧网格尺寸（公开供调用方共用同一张网格采样）。
    /// 64 而非 48：帧统计预筛要求模板 ≥3 个网格宽才可否决，加密网格让 50px 级
    /// 中等图标也能够到尺寸门槛（屏宽 1080 时 3 格 ≈ 50px）
    public static final int FULL_GRID = 64;
    private static final int ROI_GRID = 16;
    /// 全帧平均灰度差上限（0~255 刻度），超过即判画面变了
    private static final int MEAN_DIFF_LIMIT = 3;
    /// 单格灰度差达到该值记为「差异格」
    private static final int CELL_DIFF = 15;
    /// 差异格数上限（64x64=4096 格的约 0.5%），小目标刚出现也能触发
    private static final int CELL_COUNT_LIMIT = 20;
    private static final int MAX_REUSE = 100;
    private static final long MAX_REUSE_MS = 10_000;
    /// 复用自检间隔：连续复用每 N 次强制失效一轮（真扫校验缓存认知）。
    /// 主要为帧统计预筛服务——预筛否决轮写缓存后，画面不变时后续轮全走缓存，
    /// 若无此自检，预筛万一是确定性误判（目标在场被否决）会被缓存锁死到 10s 超时
    private static final int REUSE_VERIFY_EVERY = 8;

    /** 探测结果：hit=false 时 result 为 null（复用上轮未中） */
    public static class Outcome {
        public final boolean hit;
        public final MatchResult result;
        public final int reuseCount;

        Outcome(boolean hit, MatchResult result, int reuseCount) {
            this.hit = hit;
            this.result = result;
            this.reuseCount = reuseCount;
        }
    }

    // ---- 缓存状态（挂动作实例生命周期，动作结束随实例回收，不进全局）----
    private byte[] fullGrid;
    private byte[] roiGrid;
    private int frameW, frameH;
    private int roiLeft, roiTop, roiRight, roiBottom;
    private String cacheKey;
    private int cacheSim = -1, cacheStrategy = -1;
    private boolean miss = true;
    /// 该未中结论来自预筛否决（结论可靠性低于真扫，需复用自检）
    private boolean vetoConclusion;
    private int[] hitRect;
    private double hitValue;
    private boolean reusable;
    private int reuseCount;
    private long firstReuseMs;

    /**
     * 探测：双指纹与上轮一致且结论有资格时返回可复用结论；null 表示需正常识别。
     * frameGrid 为调用方采样好的全帧灰度网格（与帧统计预筛共用一次采样），null 则不复用。
     */
    public Outcome probe(Bitmap frame, byte[] frameGrid, String learnKey, int sim, int strategy, Rect hotRoi) {
        if (frame == null || frameGrid == null || !reusable) return null;
        if (reuseCount >= MAX_REUSE) { reusable = false; return null; }
        if (firstReuseMs > 0 && System.currentTimeMillis() - firstReuseMs > MAX_REUSE_MS) {
            reusable = false;
            return null;
        }
        // 复用自检：仅预筛否决的结论需要——每连续复用 N 次强制失效一轮走真扫，
        // 校验否决是否成立；正常识别的结论画面指纹已足够，不做无谓真扫
        if (vetoConclusion && reuseCount > 0 && reuseCount % REUSE_VERIFY_EVERY == 0) {
            reusable = false;
            return null;
        }
        if (frame.getWidth() != frameW || frame.getHeight() != frameH
                || sim != cacheSim || strategy != cacheStrategy
                || !equalsStr(learnKey, cacheKey)) return null;

        if (!similar(frameGrid, fullGrid)) return null;

        // ROI 双指纹：本轮热点区与上轮不一致（学习器热度变化）或区域内容变了都判失效
        if (hotRoi != null && !hotRoi.isEmpty()) {
            if (roiGrid == null || hotRoi.left != roiLeft || hotRoi.top != roiTop
                    || hotRoi.right != roiRight || hotRoi.bottom != roiBottom) return null;
            byte[] rg = sampleGrid(frame, hotRoi, ROI_GRID, ROI_GRID);
            if (rg == null || !similar(rg, roiGrid)) return null;
        } else if (roiGrid != null) {
            return null;
        }

        reuseCount++;
        if (firstReuseMs == 0) firstReuseMs = System.currentTimeMillis();
        if (miss) return new Outcome(false, null, reuseCount);
        return new Outcome(true, new MatchResult(hitValue, hitRect[0], hitRect[1],
                hitRect[2] - hitRect[0], hitRect[3] - hitRect[1]), reuseCount);
    }

    /**
     * 提交：一轮完整执行结束后写入本轮结论（hit=false 即上轮未中）。
     * 调用方须保证本轮真的跑完了：被中断、被保险丝限流打断的轮次不要提交；
     * 0 分「命中」（引擎失败返回的全屏占位）在内部拦截，同样不写。
     * frameGrid 为调用方采样好的全帧灰度网格，null 则不写缓存。
     */
    public void commit(Bitmap frame, byte[] frameGrid, String learnKey, int sim, int strategy, Rect hotRoi,
                       boolean hit, MatchResult result) {
        commit(frame, frameGrid, learnKey, sim, strategy, hotRoi, hit, result, false);
    }

    /** fromVeto=true 表示未中结论来自预筛否决（启用复用自检） */
    public void commit(Bitmap frame, byte[] frameGrid, String learnKey, int sim, int strategy, Rect hotRoi,
                       boolean hit, MatchResult result, boolean fromVeto) {
        reusable = false;
        if (frame == null || frameGrid == null) return;
        if (hit && (result == null || result.value <= 0 || result.area == null || result.area.isEmpty())) return;

        byte[] rg = null;
        int rl = 0, rt = 0, rr = 0, rb = 0;
        if (hotRoi != null && !hotRoi.isEmpty()) {
            rg = sampleGrid(frame, hotRoi, ROI_GRID, ROI_GRID);
            if (rg != null) {
                rl = hotRoi.left; rt = hotRoi.top; rr = hotRoi.right; rb = hotRoi.bottom;
            }
        }

        fullGrid = frameGrid;
        roiGrid = rg;
        roiLeft = rl; roiTop = rt; roiRight = rr; roiBottom = rb;
        frameW = frame.getWidth();
        frameH = frame.getHeight();
        cacheKey = learnKey;
        cacheSim = sim;
        cacheStrategy = strategy;
        miss = !hit;
        vetoConclusion = !hit && fromVeto;
        hitRect = hit ? new int[]{result.area.left, result.area.top, result.area.right, result.area.bottom} : null;
        hitValue = hit ? result.value : 0;
        reuseCount = 0;
        firstReuseMs = 0;
        reusable = true;
    }

    /**
     * 灰度网格采样：Canvas 把源区域降采样到 gw x gh，逐像素转灰度。
     * 用最近邻采样（不做双线性平滑）：保留原始像素极值——小目标（图标）在
     * 降采样网格上仍保有真实亮度，帧统计预筛的粗尺度 NCC 才有信号；
     * 对指纹 MAD 而言点采样只会更敏感（画面变化更不容易漏判），方向安全。
     * 失败返回 null（按「变了」处理）。
     */
    public static byte[] sampleGrid(Bitmap frame, Rect roi, int gw, int gh) {
        int sx = 0, sy = 0, sw = frame.getWidth(), sh = frame.getHeight();
        if (roi != null) {
            sx = Math.max(0, roi.left);
            sy = Math.max(0, roi.top);
            sw = Math.min(frame.getWidth(), roi.right) - sx;
            sh = Math.min(frame.getHeight(), roi.bottom) - sy;
        }
        if (sw <= 0 || sh <= 0) return null;
        try {
            Bitmap dst = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(dst);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            canvas.drawBitmap(frame, new Rect(sx, sy, sx + sw, sy + sh), new Rect(0, 0, gw, gh), paint);
            int[] px = new int[gw * gh];
            dst.getPixels(px, 0, gw, 0, 0, gw, gh);
            dst.recycle();
            byte[] out = new byte[gw * gh];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                out[i] = (byte) ((((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 151 + (c & 0xFF) * 28) >> 8);
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 逐格比对：平均差超限或差异格数超限都判「变了」（口径偏保守，宁误判变也不漏判变） */
    private static boolean similar(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        long sum = 0;
        int hot = 0;
        for (int i = 0; i < a.length; i++) {
            int d = Math.abs((a[i] & 0xFF) - (b[i] & 0xFF));
            sum += d;
            if (d >= CELL_DIFF) hot++;
        }
        if (sum / a.length > MEAN_DIFF_LIMIT) return false;
        return hot <= CELL_COUNT_LIMIT;
    }

    private static boolean equalsStr(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
