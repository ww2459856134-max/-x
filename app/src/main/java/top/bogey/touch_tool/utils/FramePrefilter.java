package top.bogey.touch_tool.utils;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

/**
 * 帧统计预筛：在 64x64 灰度网格上对模板做粗尺度（≤8x8）NCC 全局快扫，
 * 全屏任何位置都找不到「粗看有点像」的区域时，直接跳过整个全图扫描（10~200ms → ~0.6ms）。
 *
 * 适用边界（实测标定，Python 复刻验证）：目标在场时粗相关 ≥0.9，
 * 无关画面噪声上限 ~0.43（3249 窗口 2.5σ），否决线 0.5 有真实分离度。
 * 但小图标（<3 个网格宽，屏宽 1080 时即 <50px）在场信号只有 0.38，
 * 与噪声分不开——预筛对它们没有判别力，硬筛就是确定性漏杀。
 * 因此模板最小尺寸门槛是硬性的：min(宽,高) < 3 格（≈4.7% 屏宽）不参与预筛。
 *
 * 防确定性漏杀（与重试缓存的自愈不同，预筛否决是确定性结论，会逐轮重复）：
 * ① 模板过小 / 粗缩图对比度不足 / 粗缩图窗口太小 → 不参与（没有否决资格）；
 * ② 否决线按窗口大小自适应 max(0.5, 3.0/√n)，窗口越小线越高；
 * ③ 每 8 轮强制真扫一次自检（VERIFY_EVERY），即使误判也最多连错 7 轮，代价摊薄 ~12%。
 *
 * 与重试缓存共用同一张全帧灰度网格（点采样），网格本身 ~2~4ms 已是沉没成本，
 * 预筛自身约 0.6ms（积分图 + ~3249 窗口 x 粗缩图逐点乘加，模板粗统计缓存后零重复计算）。
 */
public class FramePrefilter {
    /// 与 RetryMatchCache.FULL_GRID 保持一致（共用同一张网格）
    public static final int GRID = 64;
    private static final int COARSE_MAX = 8;
    /// 模板最小格数门槛：min(宽,高) 必须占 ≥3 个网格，屏宽 1080 时即 ≥50px
    private static final float MIN_GRID_CELLS = 3f;
    /// 模板粗缩图（均值池化后）对比度门槛：太淡的目标在粗网格上无信号，不参与预筛
    private static final float COARSE_STD_MIN = 10f;
    /// 否决线基础值：粗尺度 NCC 全场最大值低于此值才判「目标不可能在场」
    private static final float VETO_FLOOR_BASE = 0.5f;
    /// 每 N 轮强制真扫一次自检，防预筛误判被逐轮重复锁死
    public static final int VERIFY_EVERY = 8;

    /** 模板粗尺度统计（按 learnKey 缓存，模板预生成后每轮零重复计算） */
    private static final java.util.concurrent.ConcurrentHashMap<String, CoarseTpl> COARSE_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CoarseTpl {
        final int tw, th;
        final float mean, std;
        final float[] px;
        final float floor;
        /// false=该模板不适合预筛（太小/对比度不足），缓存标记避免逐轮重算
        final boolean usable;

        CoarseTpl(int tw, int th, float mean, float std, float[] px, float floor, boolean usable) {
            this.tw = tw; this.th = th; this.mean = mean; this.std = std;
            this.px = px; this.floor = floor; this.usable = usable;
        }
    }

    /** 预筛结论 */
    public static class Result {
        /// true=跳过本轮全图扫描，直接判未中
        public final boolean veto;
        /// 粗尺度 NCC 全场最大值（诊断用），不适合预筛时为 -1
        public final float maxNcc;
        /// false=模板不适合预筛（太小/无对比度），本轮未否决
        public final boolean usable;

        Result(boolean veto, float maxNcc, boolean usable) {
            this.veto = veto; this.maxNcc = maxNcc; this.usable = usable;
        }
    }

    /**
     * 预筛判定。frameGrid 为与重试缓存共用的 64x64 全帧灰度网格（点采样）；
     * screenW 用于把「3 个网格宽」换算成像素门槛（网格随屏宽等比缩放）；
     * verifyRound=true 时只测不筛（强制自检轮，veto 恒为 false，maxNcc 照常输出供诊断调门槛）。
     */
    public static Result judge(String learnKey, Bitmap template, byte[] frameGrid, int screenW, boolean verifyRound) {
        if (learnKey == null || template == null || template.isRecycled() || screenW <= 0
                || frameGrid == null || frameGrid.length != GRID * GRID) {
            return new Result(false, -1, false);
        }
        float cellPx = screenW / (float) GRID;
        // 缓存键带上尺寸门槛换算结果：不同屏宽下同一模板的资格可能不同
        String cacheKey = learnKey + "@" + Math.round(MIN_GRID_CELLS * cellPx);
        CoarseTpl tpl = COARSE_CACHE.get(cacheKey);
        if (tpl == null) {
            tpl = buildCoarse(template, Math.round(MIN_GRID_CELLS * cellPx));
            COARSE_CACHE.put(cacheKey, tpl);
        }
        if (!tpl.usable) return new Result(false, -1, false);

        float maxNcc = coarseMatchMax(frameGrid, tpl);
        boolean veto = !verifyRound && maxNcc < tpl.floor;
        return new Result(veto, maxNcc, true);
    }

    /**
     * 模板粗缩图（≤8x8 保纵横比，双线性均值池化）+ 均值/标准差。
     * minPixel 为「3 个网格宽」的像素值，模板小于它直接标记不可用。
     */
    private static CoarseTpl buildCoarse(Bitmap template, int minPixel) {
        int w = template.getWidth(), h = template.getHeight();
        if (w < minPixel || h < minPixel) {
            return new CoarseTpl(0, 0, 0, 0, null, 0, false);
        }
        int tw, th;
        if (w >= h) {
            tw = COARSE_MAX;
            th = Math.max(3, Math.round((float) h * COARSE_MAX / w));
        } else {
            th = COARSE_MAX;
            tw = Math.max(3, Math.round((float) w * COARSE_MAX / h));
        }
        if (tw > w || th > h) { // 缩放比例不足 2 倍时粗化无意义，不启用
            return new CoarseTpl(0, 0, 0, 0, null, 0, false);
        }
        int n = tw * th;
        float floor = Math.max(VETO_FLOOR_BASE, 3f / (float) Math.sqrt(n));
        try {
            Bitmap dst = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(dst);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(template, new Rect(0, 0, w, h), new Rect(0, 0, tw, th), paint);
            int[] px = new int[n];
            dst.getPixels(px, 0, tw, 0, 0, tw, th);
            dst.recycle();

            float[] gray = new float[n];
            double sum = 0;
            for (int i = 0; i < n; i++) {
                int c = px[i];
                float g = ((((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 151 + (c & 0xFF) * 28) >> 8);
                gray[i] = g;
                sum += g;
            }
            float mean = (float) (sum / n);
            double sq = 0;
            for (float g : gray) sq += (g - mean) * (g - mean);
            float std = (float) Math.sqrt(sq / n);
            if (std < COARSE_STD_MIN) return new CoarseTpl(tw, th, mean, std, null, floor, false);
            return new CoarseTpl(tw, th, mean, std, gray, floor, true);
        } catch (Throwable t) {
            return new CoarseTpl(0, 0, 0, 0, null, 0, false);
        }
    }

    /**
     * 粗尺度 NCC 全场最大值：64x64 网格上滑 tw x th 窗口，
     * 窗口均值/方差用积分图 O(1) 取，协方差逐点乘加，总量约 0.6ms。
     */
    private static float coarseMatchMax(byte[] grid, CoarseTpl tpl) {
        int gw = GRID;
        int tw = tpl.tw, th = tpl.th;
        int mw = gw - tw + 1, mh = gw - th + 1;
        if (mw <= 0 || mh <= 0) return 1f;

        // 积分图：窗口灰度和 与 平方和
        long[] sum = new long[(gw + 1) * (gw + 1)];
        long[] sumSq = new long[(gw + 1) * (gw + 1)];
        for (int y = 0; y < gw; y++) {
            for (int x = 0; x < gw; x++) {
                int v = grid[y * gw + x] & 0xFF;
                int idx = (y + 1) * (gw + 1) + (x + 1);
                sum[idx] = sum[idx - 1] + sum[(y) * (gw + 1) + (x + 1)] - sum[(y) * (gw + 1) + x] + v;
                sumSq[idx] = sumSq[idx - 1] + sumSq[(y) * (gw + 1) + (x + 1)] - sumSq[(y) * (gw + 1) + x] + (long) v * v;
            }
        }

        int n = tw * th;
        float tMean = tpl.mean, tStd = tpl.std;
        float max = -1f;
        for (int wy = 0; wy < mh; wy++) {
            for (int wx = 0; wx < mw; wx++) {
                // 窗口统计（积分图四角）
                int a = wy * (gw + 1) + wx, b = wy * (gw + 1) + wx + tw;
                int c = (wy + th) * (gw + 1) + wx, d = (wy + th) * (gw + 1) + wx + tw;
                long s = sum[d] - sum[b] - sum[c] + sum[a];
                long s2 = sumSq[d] - sumSq[b] - sumSq[c] + sumSq[a];
                float fMean = s / (float) n;
                float var = s2 / (float) n - fMean * fMean;
                if (var <= 1f) continue; // 窗口纯色，NCC 无定义，跳过
                float fStd = (float) Math.sqrt(var);

                // 协方差：逐点乘加
                float cov = 0;
                for (int y = 0; y < th; y++) {
                    int gi = (wy + y) * gw + wx;
                    int ti = y * tw;
                    for (int x = 0; x < tw; x++) {
                        cov += (grid[gi + x] & 0xFF) * tpl.px[ti + x];
                    }
                }
                float ncc = (cov / n - fMean * tMean) / (fStd * tStd);
                if (ncc > max) max = ncc;
            }
        }
        return max;
    }
}
