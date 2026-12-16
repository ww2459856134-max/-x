package top.bogey.touch_tool.utils;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.ListView;

import androidx.annotation.ColorInt;
import androidx.appcompat.widget.ListPopupWindow;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

public class DisplayUtil {
    private static int statusHeight = -1;

    @ColorInt
    public static int getAttrColor(Context context, int id) {
        int[] attrs = {id};
        try (TypedArray typedArray = context.obtainStyledAttributes(attrs)) {
            int resourceId = typedArray.getResourceId(0, 0);
            return context.getColor(resourceId);
        } catch (Exception e) {
            return 0;
        }
    }

    @ColorInt
    public static int blendColor(int color1, int color2, float ratio) {
        ratio = Math.clamp(ratio, 0f, 1f);
        final float inverseRatio = 1f - ratio;
        int a = (int) (Color.alpha(color1) * inverseRatio + Color.alpha(color2) * ratio);
        int r = (int) (Color.red(color1) * inverseRatio + Color.red(color2) * ratio);
        int g = (int) (Color.green(color1) * inverseRatio + Color.green(color2) * ratio);
        int b = (int) (Color.blue(color1) * inverseRatio + Color.blue(color2) * ratio);
        return Color.argb(a, r, g, b);
    }

    @ColorInt
    public static int getTextColor(@ColorInt int backgroundColor) {
        return Color.luminance(backgroundColor) > 0.5 ? Color.BLACK : Color.WHITE;
    }

    public static float dp2px(Context context, float dp) {
        return dp * context.getResources().getDisplayMetrics().density;
    }

    public static float sp2px(Context context, float sp) {
        return sp * context.getResources().getDisplayMetrics().scaledDensity;
    }

    public static boolean isPortrait(Context context) {
        int orientation = context.getResources().getConfiguration().orientation;
        return orientation != Configuration.ORIENTATION_LANDSCAPE;
    }

    public static boolean isInFreeFormMode(Activity activity) {
        if (activity.isInMultiWindowMode()) return true;
        Size screenSize = getScreenSize(activity);

        View decorView = activity.getWindow().getDecorView();
        Rect rect = new Rect();
        decorView.getDrawingRect(rect);
        return screenSize.getWidth() != rect.width() || screenSize.getHeight() != rect.height();
    }

    public static Rect getScreenArea(Context context) {
        Size size = getScreenSize(context);
        return new Rect(0, 0, size.getWidth(), size.getHeight());
    }

    public static Size getScreenSize(Context context) {
        Point point = new Point();
        // 获取屏幕宽高
        ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealSize(point);
        return new Size(point.x, point.y);
    }

    public static int getScreenWidth(Context context) {
        Size size = getScreenSize(context);
        return Math.min(size.getWidth(), size.getHeight());
    }

    @SuppressLint({"DiscouragedApi", "InternalInsetResource"})
    public static int getStatusBarHeight(Context context) {
        int statusBarHeight = 0;
        int resourceId = context.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (resourceId > 0) statusBarHeight = context.getResources().getDimensionPixelSize(resourceId);
        return statusBarHeight;
    }

    public static int getStatusBarHeight(View view, WindowManager.LayoutParams params) {
        if (statusHeight >= 0) return statusHeight;
        if (view == null) return 0;
        if (params == null) return getStatusBarHeight(view.getContext());

        int[] location = new int[2];
        view.getLocationOnScreen(location);

        // 绝对坐标与相对坐标一致，代表状态栏高度为0
        statusHeight = location[0] + location[1] - params.x - params.y;
        return statusHeight;
    }

    public static void resetStatusBarHeight() {
        statusHeight = -1;
    }

    // 不用getLocationOnScreen，因为这种方法没有考虑缩放
    public static PointF getLocationRelativeToView(View view, View relativeView) {
        PointF pointF = new PointF(view.getX(), view.getY());
        ViewParent viewParent = view.getParent();
        while (viewParent != null && viewParent != relativeView) {
            View parentView = (View) viewParent;
            pointF.offset(parentView.getX(), parentView.getY());
            viewParent = viewParent.getParent();
        }
        return pointF;
    }

    public static void setViewWidth(View view, int width) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params == null) params = new ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        else params.width = width;
        view.setLayoutParams(params);
    }

    public static void setViewHeight(View view, int height) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params == null) params = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, height);
        else params.height = height;
        view.setLayoutParams(params);
    }

    public static void setViewMargin(View view, int left, int top, int right, int bottom) {
        ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
        if (params == null) return;
        params.setMargins(left, top, right, bottom);
        view.setLayoutParams(params);
    }

    public static void setListPopupWindowAutoHeight(ListPopupWindow popup) {
        if (popup == null) return;

        ListView listView = popup.getListView();
        View anchorView = popup.getAnchorView();
        if (listView == null || anchorView == null) return;

        Context context = listView.getContext();
        int padding = 0;
        Drawable background = popup.getBackground();
        if (background != null) {
            Rect rect = new Rect();
            background.getPadding(rect);
            padding = rect.top + rect.bottom;
        }
        int height = listView.getHeight() + listView.getPaddingTop() + listView.getPaddingBottom() + padding;

        int[] location = new int[2];
        anchorView.getLocationOnScreen(location);
        Size screenSize = DisplayUtil.getScreenSize(context);
        int maxHeight = screenSize.getHeight() - location[1] - anchorView.getHeight();
        int minHeight = (int) DisplayUtil.dp2px(context, 32);
        height = Math.clamp(height, minHeight, maxHeight);
        popup.setHeight(height);
        popup.show();
    }

    public static Rect getPointsArea(List<Point> points) {
        Rect rect = new Rect();
        boolean init = false;
        for (Point point : points) {
            if (init) {
                rect.left = Math.min(rect.left, point.x);
                rect.top = Math.min(rect.top, point.y);
                rect.right = Math.max(rect.right, point.x);
                rect.bottom = Math.max(rect.bottom, point.y);
            } else {
                rect.set(point.x, point.y, point.x, point.y);
                init = true;
            }
        }
        return rect;
    }

    public static RectF getPointFsArea(List<PointF> points) {
        RectF rect = new RectF();
        boolean init = false;
        for (PointF point : points) {
            if (init) {
                rect.left = Math.min(rect.left, point.x);
                rect.top = Math.min(rect.top, point.y);
                rect.right = Math.max(rect.right, point.x);
                rect.bottom = Math.max(rect.bottom, point.y);
            } else {
                rect.set(point.x, point.y, point.x, point.y);
                init = true;
            }
        }
        return rect;
    }

    public static Bitmap createScaledBitmap(Bitmap bitmap, int width, int height) {
        final int srcWidth = bitmap.getWidth();
        final int srcHeight = bitmap.getHeight();
        if (srcWidth == width && srcHeight == height) return bitmap;

        final float scaleX = width / (float) srcWidth;
        final float scaleY = height / (float) srcHeight;
        final float scale = Math.min(scaleX, scaleY);
        final Matrix matrix = new Matrix();
        matrix.setScale(scale, scale);
        return Bitmap.createBitmap(bitmap, 0, 0, srcWidth, srcHeight, matrix, true);
    }

    public static Bitmap safeScaleBitmap(Bitmap bitmap, int maxWidth, int maxHeight) {
        if (bitmap == null || bitmap.isRecycled()) return null;
        final int srcWidth = bitmap.getWidth();
        final int srcHeight = bitmap.getHeight();
        if (srcWidth <= maxWidth && srcHeight <= maxHeight) return bitmap;
        return createScaledBitmap(bitmap, maxWidth, maxHeight);
    }

    public static Bitmap safeClipBitmap(Bitmap bitmap, int x, int y, int width, int height) {
        Rect area = safeClipBitmapArea(bitmap, x, y, width, height);
        if (area == null) return null;
        return Bitmap.createBitmap(bitmap, area.left, area.top, area.width(), area.height());
    }

    public static Rect safeClipBitmapArea(Bitmap bitmap, int x, int y, int width, int height) {
        if (bitmap == null || bitmap.isRecycled()) return null;
        if (x < 0) {
            width += x;
            x = 0;
        }
        if (y < 0) {
            height += y;
            y = 0;
        }
        int bitmapWidth = bitmap.getWidth();
        int bitmapHeight = bitmap.getHeight();
        if (x > bitmapWidth) return null;
        if (y > bitmapHeight) return null;
        if (x + width > bitmapWidth) width = bitmapWidth - x;
        if (y + height > bitmapHeight) height = bitmapHeight - y;
        // 裁剪后宽高可能为零或负数，此时没有可截取的区域
        if (width <= 0 || height <= 0) return null;
        return new Rect(x, y, x + width, y + height);
    }


    public static Bitmap createTextBitmap(Context context, String text, int textColor, int textSizeSp, int maxWidth, int lineSpacing, int padding) {
        // 1. 初始化Paint
        Paint paint = new Paint();
        paint.setColor(textColor);
        paint.setTextSize(sp2px(context, textSizeSp));
        paint.setAntiAlias(true);

        // 2. 分割文本为多行并记录每行实际宽度
        String[] paragraphs = text.split("\n", -1); // -1保留空行

        List<String> lines = new ArrayList<>();
        List<Float> lineWidths = new ArrayList<>();
        for (String paragraph : paragraphs) {
            if (paragraph.isEmpty()) {
                lines.add(" ");
                lineWidths.add(0f);
                continue;
            }

            int start = 0;
            while (start < paragraph.length()) {
                // 测量能显示多少个字符
                int count = paint.breakText(paragraph, start, paragraph.length(), true, maxWidth - 2 * padding, null);
                String line = paragraph.substring(start, start + count);
                lines.add(line);

                // 记录每行实际宽度
                float lineWidth = paint.measureText(line);
                lineWidths.add(lineWidth);

                start += count;
            }
        }

        // 3. 计算实际需要的宽度（取最长行宽度）
        float maxLineWidth = 0;
        for (float width : lineWidths) {
            if (width > maxLineWidth) {
                maxLineWidth = width;
            }
        }
        int totalWidth = (int) (maxLineWidth + 2 * padding);

        // 4. 测量总高度
        Paint.FontMetrics fm = paint.getFontMetrics();
        float lineHeight = fm.descent - fm.ascent;
        int totalHeight = (int) (lines.size() * lineHeight + (lines.size() - 1) * lineSpacing + 2 * padding);

        // 5. 创建Bitmap（使用实际需要的宽度而非最大宽度）
        Bitmap bitmap = Bitmap.createBitmap(totalWidth, totalHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        // 6. 逐行绘制文本
        float y = padding - fm.ascent; // 初始y位置
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            canvas.drawText(line, padding, y, paint);
            y += lineHeight + lineSpacing;
        }

        return bitmap;
    }

    public static int measureArrayAdapterContentWidth(Context context, ArrayAdapter<?> adapter) {
        int maxWidth = 0;
        View itemView = null;
        int itemType = 0;

        final int widthMeasureSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        final int heightMeasureSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);

        for (int i = 0; i < adapter.getCount(); i++) {
            int positionType = adapter.getItemViewType(i);
            if (positionType != itemType) {
                itemType = positionType;
                itemView = null;
            }
            itemView = adapter.getView(i, itemView, new FrameLayout(context));
            itemView.measure(widthMeasureSpec, heightMeasureSpec);
            maxWidth = Math.max(maxWidth, itemView.getMeasuredWidth());
        }

        return maxWidth;
    }

    public static native MatchResult nativeMatchTemplate(Bitmap bitmap, Bitmap template, int speed, boolean canny, boolean gray, boolean automask, long cache, long hub);

    // 多尺度批量并行匹配：全部缩放档一次提交 native 并行，返回全局最优原始分数
    public static native MatchResult nativeMatchMultiScale(Bitmap bitmap, Bitmap template, float[] scales, boolean automask, long cache, long hub);

    // 缩放选项第 4 项「特征点」：走 ORB 特征点匹配，对缩放/旋转/轻微形变鲁棒
    public static final int FEATURE_MATCH_SPEED = 3;

    public static native MatchResult nativeMatchFeature(Bitmap bitmap, Bitmap template, long cache, long hub);

    // 模板缓存（性能优化 #1）：native 侧预生成灰度/自动蒙版/ORB特征，按模板对象跨帧复用；
    // 模板 bitmap 由 Action 持有，此处强引用同一对象不额外占内存；超限全清重建
    private static final HashMap<Bitmap, Long> tplCache = new HashMap<>();

    // 模板/GPU 预热线程（首次识图优化）：预生成成本（灰度+蒙版+ORB特征几十 ms、
    // GPU 探测可能上百 ms）全部移出匹配路径，在卡片延时/等待循环期间后台完成
    private static final java.util.concurrent.ExecutorService warmPool =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "match-warmup");
                t.setPriority(Thread.MIN_PRIORITY);
                t.setDaemon(true);
                return t;
            });

    static {
        // 应用启动即后台预热 GPU 探测（OpenCL 首次初始化最贵，绝不该发生在首次匹配里）
        warmPool.execute(DisplayUtil::nativeWarmupGpu);
    }

    // 异步预热模板：卡片执行入口调用，把预生成成本藏进延时/等待窗口；
    // 未命中缓存时后台生成，匹配线程若赶在前面会同步兜底
    public static void prepareTemplateAsync(Bitmap template) {
        if (template == null) return;
        synchronized (tplCache) {
            if (tplCache.containsKey(template)) return;
        }
        warmPool.execute(() -> {
            try {
                prepareTemplate(template);
            } catch (Throwable ignored) {
            }
        });
    }

    public static synchronized long prepareTemplate(Bitmap template) {
        Long h = tplCache.get(template);
        if (h == null || h == 0) {
            h = nativePrepareTemplate(template);
            if (tplCache.size() >= 64) {
                for (Long v : tplCache.values()) {
                    if (v != null && v != 0) nativeReleaseTemplate(v);
                }
                tplCache.clear();
            }
            tplCache.put(template, h);
        }
        return h;
    }

    // 多尺度档的缩放模板也缓存（避免每帧 createScaledBitmap），按 scale 下标存
    private static final HashMap<Bitmap, Bitmap[]> scaledCache = new HashMap<>();

    private static synchronized Bitmap scaledTemplate(Bitmap template, int index, int w, int h) {
        Bitmap[] arr = scaledCache.get(template);
        if (arr == null) {
            arr = new Bitmap[MULTI_SCALES.length];
            if (scaledCache.size() >= 64) scaledCache.clear();
            scaledCache.put(template, arr);
        }
        Bitmap b = arr[index];
        if (b == null || b.isRecycled() || b.getWidth() != w || b.getHeight() != h) {
            b = Bitmap.createScaledBitmap(template, w, h, true);
            arr[index] = b;
        }
        return b;
    }

    public static native long nativePrepareTemplate(Bitmap template);

    public static native void nativeReleaseTemplate(long cache);

    public static native void nativeWarmupGpu();

    // ===== 帧共享中枢（一期重构）：同一帧的转换产物全任务共享 =====
    private static Bitmap hubBitmap;    // 当前中枢持有的帧（对象身份判断）
    private static long hubHandle;

    /** 获取（或创建）帧中枢：并行卡同帧时只有第一张付转换成本 */
    private static synchronized long acquireFrameHub(Bitmap frame) {
        if (frame == null) return 0;
        if (hubHandle != 0 && hubBitmap == frame) return hubHandle;
        releaseFrameHub();
        hubHandle = nativeFramePrepare(frame);
        hubBitmap = frame;
        return hubHandle;
    }

    private static synchronized void releaseFrameHub() {
        if (hubHandle != 0) nativeFrameRelease(hubHandle);
        hubHandle = 0;
        hubBitmap = null;
    }

    public static native long nativeFramePrepare(Bitmap frame);

    public static native void nativeFrameRelease(long hub);

    /** LineMod 灰区验证：返回目标位置的梯度结构分（0~1） */
    public static native double nativeLineModVerify(long hub, long cache, int cx, int cy);

    // 多尺度链最高原始分（供失败早退决策；近似值，多线程下略有竞争但只影响是否省一次特征兜底）
    private static volatile float lastMultiScaleScore = 0f;

    // 动态 ROI：把上次命中区域围绕中心放大 factor 倍（2.0 = 长宽各翻倍）并夹回图片边界，
    // 用于「先在附近找、找不到再全图」的加速搜索
    public static Rect expandRoi(Rect area, float factor, int maxWidth, int maxHeight) {
        if (area == null || area.isEmpty()) return new Rect(area);
        int cx = area.centerX();
        int cy = area.centerY();
        int halfW = Math.round(area.width() * factor / 2);
        int halfH = Math.round(area.height() * factor / 2);
        Rect roi = new Rect(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
        if (!roi.intersect(0, 0, maxWidth, maxHeight)) roi.set(area);
        return roi;
    }

    public static Rect matchTemplate(Bitmap bitmap, Bitmap template, Rect area, int similarity) {
        return matchTemplate(bitmap, template, area, similarity, 0, false);
    }

    public static Rect matchTemplate(Bitmap bitmap, Bitmap template, Rect area, int similarity, int speed, boolean canny) {
        MatchResult matchResult = matchTemplateResult(bitmap, template, area, similarity, speed, canny);
        if (matchResult == null) return null;
        return matchResult.area;
    }

    public static MatchResult matchTemplateResult(Bitmap bitmap, Bitmap template, Rect area, int similarity) {
        return matchTemplateResult(bitmap, template, area, similarity, 0, false);
    }

    // 并发说明（图片动作性能建议 #1）：原先三个匹配入口都加类级 synchronized，
// 并行任务的找图在此串行排队。native 层已确认无共享静态状态（native-lib.cpp 的
// static 均为函数、Mat 全部局部变量、matchRegionValue 自带 clone），OpenCV
// matchTemplate/matchColor 可重入，故移除类级锁，允许并行分支并发匹配。
    public static MatchResult matchTemplateResult(Bitmap bitmap, Bitmap template, Rect area, int similarity, int speed, boolean canny) {
        return matchTemplateResult(bitmap, template, area, similarity, speed, canny, false);
    }

    // 灰度引擎（图片识别1）：单通道匹配提速约 3 倍，相似度标度与彩色版基本一致
    public static MatchResult matchTemplateResult(Bitmap bitmap, Bitmap template, Rect area, int similarity, int speed, boolean canny, boolean gray) {
        return matchTemplateResult(bitmap, template, area, similarity, speed, canny, gray, false);
    }

    // 帧复用（毫秒级识图方案 #1）：等待循环中屏幕静止时（相邻帧指纹相同）直接复用上次
    // 匹配结果，一次像素匹配都不做。指纹取 1/16 缩略图哈希（约 1~3ms），远低于一次完整匹配；
    // 画面变化指纹变 → 自动失效重算，无陈旧风险。
    // 未命中结论同样缓存（方案 #1）：画面没变时"不存在"的结论也不变——等待场景
    // （等弹窗/加载）每轮从全链兜底几百 ms 降到 ~1ms；帧一变缓存失效立刻真实匹配
    private static final Object frameLock = new Object();
    private static long lastFp = 0;
    // value 为 null 表示"未命中"缓存
    private static final HashMap<String, MatchResult> frameResults = new HashMap<>();

    // 指纹按帧共享（三期提速）：并行 N 卡同一帧时指纹只算一次（原先每卡一次，
    // 10 卡 = 10 次 createScaledBitmap+哈希）。同一 bitmap 对象内容不变（中枢同假设）。
    private static Bitmap fpCacheBitmap = null;
    private static long fpCacheValue = 0;

    private static long frameFingerprint(Bitmap b) {
        try {
            if (b == fpCacheBitmap && fpCacheValue != 0) return fpCacheValue;
            int w = Math.max(1, b.getWidth() / 16);
            int h = Math.max(1, b.getHeight() / 16);
            Bitmap s = Bitmap.createScaledBitmap(b, w, h, false);
            int[] px = new int[w * h];
            s.getPixels(px, 0, w, 0, 0, w, h);
            s.recycle();
            // 跳过顶部 ~1/16 区域（状态栏）：时钟/电量/网速每秒都在变，纳入指纹
            // 会让帧复用永远失效。识图目标几乎不会出现在状态栏，跳过是安全取舍；
            // 帧真正变化（目标出现/消失）时主体区域指纹依然会变，不影响正确性
            int skipRows = Math.max(1, h / 16);
            long hash = 1125899906842597L;
            for (int y = skipRows; y < h; y++) {
                int base = y * w;
                for (int x = 0; x < w; x++) {
                    hash = hash * 31 + (px[base + x] & 0xFFFFFF);
                }
            }
            fpCacheBitmap = b;
            fpCacheValue = hash;
            return hash;
        } catch (Throwable t) {
            return 0;
        }
    }

    // 帧复用诊断计数：命中=指纹相同且复用了缓存结果；落空=指纹相同但该模板无缓存
    public static volatile long frameReuseHits = 0;
    public static volatile long frameReuseMisses = 0;

    // 识图诊断：模板预生成缓存是否就绪
    public static boolean templateReady(Bitmap template) {
        if (template == null) return false;
        synchronized (tplCache) {
            Long h = tplCache.get(template);
            return h != null && h != 0;
        }
    }

    // 识图诊断：GPU 探测状态（-1 未探测 / 0 未启用 / 1 已启用），不触发探测
    public static int gpuState() {
        return nativeGpuState();
    }

    public static native int nativeGpuState();

    private static String frameKey(Bitmap template, int similarity, int speed, boolean canny, boolean gray, boolean automask) {
        return System.identityHashCode(template) + "_" + similarity + "_" + speed + (canny ? "c" : "") + (gray ? "g" : "") + (automask ? "m" : "");
    }

    // 自动蒙版（图片识别1）：native 侧按模板梯度生成蒙版，精匹配阶段剔除低对比/易变区域
    public static MatchResult matchTemplateResult(Bitmap bitmap, Bitmap template, Rect area, int similarity, int speed, boolean canny, boolean gray, boolean automask) {
        if (bitmap == null) return null;
        if (template == null) return null;
        // 如果图片尺寸小于模板尺寸，则不匹配
        if (bitmap.getWidth() < template.getWidth() || bitmap.getHeight() < template.getHeight()) return null;

        if (area == null) area = new Rect();

        // 帧复用：画面没变且该模板匹配过（无论命中与否）→ 直接复用结论
        long fp = 0;
        String key = null;
        synchronized (frameLock) {
            fp = frameFingerprint(bitmap);
            if (fp != 0) {
                key = frameKey(template, similarity, speed, canny, gray, automask);
                if (fp == lastFp) {
                    if (frameResults.containsKey(key)) {
                        MatchResult cached = frameResults.get(key);
                        if (cached == null) return null; // 未命中缓存：画面没变，结论不变
                        MatchResult r = new MatchResult(cached.value, cached.area.left, cached.area.top, cached.area.width(), cached.area.height());
                        r.area.offset(area.left, area.top);
                        frameReuseHits++;
                        return r;
                    }
                    frameReuseMisses++;
                } else {
                    lastFp = fp;
                    frameResults.clear();
                }
            }
        }

        // 帧共享中枢（一期）：全帧匹配（无区域裁剪）时共享一次转换；区域匹配的裁剪图小，自行转换
        long hub = area.isEmpty() ? acquireFrameHub(bitmap) : 0;

        Bitmap tmp = null;
        if (!area.isEmpty()) {
            bitmap = safeClipBitmap(bitmap, area.left, area.top, area.width(), area.height());
            tmp = bitmap;
            if (bitmap == null) return null;
        }

        // 特征点匹配（ORB）：不参与降采样加速与 Canny，引擎内自带尺度和旋转鲁棒性
        if (speed == FEATURE_MATCH_SPEED) {
            MatchResult matchResult = nativeMatchFeature(bitmap, template, prepareTemplate(template), hub);
            if (tmp != null) tmp.recycle();
            boolean ok = matchResult != null && matchResult.value * 100 >= similarity;
            // 帧复用：缓存结论（命中存未偏移局部坐标；未命中存 null）
            synchronized (frameLock) {
                if (fp != 0 && fp == lastFp && key != null) {
                    frameResults.put(key, ok ? new MatchResult(matchResult.value, matchResult.area.left, matchResult.area.top, matchResult.area.width(), matchResult.area.height()) : null);
                }
            }
            if (!ok) return null;
            matchResult.area.offset(area.left, area.top);
            return matchResult;
        }

        MatchResult matchResult = nativeMatchTemplate(bitmap, template, (int) Math.pow(2, speed), canny, gray, automask, prepareTemplate(template), hub);
        if (tmp != null) tmp.recycle();
        boolean ok = matchResult != null && matchResult.value * 100 >= similarity;
        // 帧复用：缓存结论（命中存未偏移局部坐标；未命中存 null）
        synchronized (frameLock) {
            if (fp != 0 && fp == lastFp && key != null) {
                frameResults.put(key, ok ? new MatchResult(matchResult.value, matchResult.area.left, matchResult.area.top, matchResult.area.width(), matchResult.area.height()) : null);
            }
        }
        if (!ok) return null;
        matchResult.area.offset(area.left, area.top);
        return matchResult;
    }

    // 多尺度链（业界标准，图片识别1引擎）：1.0 原尺寸优先（命中即返回），
    // 未命中依次尝试缩放模板——覆盖 DPI/分辨率/界面缩放差异
    public static final float[] MULTI_SCALES = {1.0f, 0.9f, 1.1f, 0.8f, 1.25f};

    public static MatchResult matchTemplateMultiScale(Bitmap bitmap, Bitmap template, Rect area, int similarity, boolean canny) {
        return matchTemplateMultiScale(bitmap, template, area, similarity, canny, false);
    }

    public static MatchResult matchTemplateMultiScale(Bitmap bitmap, Bitmap template, Rect area, int similarity, boolean canny, boolean automask) {
        if (bitmap == null || template == null) return null;
        if (bitmap.getWidth() < template.getWidth() || bitmap.getHeight() < template.getHeight()) return null;
        if (area == null) area = new Rect();

        // Canny 路径保持逐档（批量引擎为灰度设计）
        if (canny) {
            float best = 0f;
            for (int i = 0; i < MULTI_SCALES.length; i++) {
                float scale = MULTI_SCALES[i];
                Bitmap t = template;
                if (Math.abs(scale - 1f) > 0.01f) {
                    int w = Math.round(template.getWidth() * scale);
                    int h = Math.round(template.getHeight() * scale);
                    if (w < 8 || h < 8 || w >= bitmap.getWidth() || h >= bitmap.getHeight()) continue;
                    t = scaledTemplate(template, i, w, h);
                    if (t == null || t == template) continue;
                }
                MatchResult r = matchTemplateResult(bitmap, t, area, 0, 2, true, true, automask);
                if (r != null && r.value * 100 >= similarity) return r;
                if (r != null && r.value > best) best = (float) r.value;
            }
            lastMultiScaleScore = best;
            return null;
        }

        // 帧复用（多尺度整链一个缓存条目）：画面没变直接复用结论
        long fp = 0;
        String key = null;
        synchronized (frameLock) {
            fp = frameFingerprint(bitmap);
            if (fp != 0) {
                key = "ms_" + frameKey(template, similarity, 2, false, true, automask);
                if (fp == lastFp) {
                    if (frameResults.containsKey(key)) {
                        MatchResult cached = frameResults.get(key);
                        if (cached == null) return null;
                        MatchResult r = new MatchResult(cached.value, cached.area.left, cached.area.top, cached.area.width(), cached.area.height());
                        r.area.offset(area.left, area.top);
                        frameReuseHits++;
                        return r;
                    }
                    frameReuseMisses++;
                } else {
                    lastFp = fp;
                    frameResults.clear();
                }
            }
        }

        // 帧中枢：全帧匹配共享一次转换
        long hub = area.isEmpty() ? acquireFrameHub(bitmap) : 0;
        Bitmap tmp = null;
        if (!area.isEmpty()) {
            bitmap = safeClipBitmap(bitmap, area.left, area.top, area.width(), area.height());
            tmp = bitmap;
            if (bitmap == null) return null;
        }

        // 三期提速：全部缩放档一次提交 native 并行匹配，取全局最优原始分数
        MatchResult r = nativeMatchMultiScale(bitmap, template, MULTI_SCALES, automask, prepareTemplate(template), hub);
        if (tmp != null) tmp.recycle();
        lastMultiScaleScore = r != null ? (float) r.value : 0f;
        boolean ok = r != null && r.value * 100 >= similarity;
        synchronized (frameLock) {
            if (fp != 0 && fp == lastFp && key != null) {
                frameResults.put(key, ok ? new MatchResult(r.value, r.area.left, r.area.top, r.area.width(), r.area.height()) : null);
            }
        }
        if (!ok) return null;
        r.area.offset(area.left, area.top);
        return r;
    }

    // 自动策略链（一期+二期重构）：灰度多尺度模板 → LineMod 灰区否决 → ORB/BRISK 特征点
    public static MatchResult matchAutoStrategy(Bitmap bitmap, Bitmap template, Rect area, int similarity, boolean canny, boolean automask) {
        if (bitmap == null || template == null) return null;
        MatchResult r = matchTemplateMultiScale(bitmap, template, area, similarity, canny, automask);
        if (r != null) {
            // LineMod 灰区否决（二期）：NCC 分数不够高时，用梯度方向结构复核该位置——
            // 结构不符（动态背景/相似干扰物导致的假阳性）直接判未命中；高置信命中跳过复核
            if (r.value < 0.92) {
                long hub = acquireFrameHub(bitmap);
                if (hub != 0) {
                    double lm = nativeLineModVerify(hub, prepareTemplate(template), r.area.centerX(), r.area.centerY());
                    if (lm >= 0 && lm < 0.42) r = null;
                }
            }
            if (r != null) return r;
        }
        // 失败早退（一期）：多尺度全档最高分过低，说明屏幕上没有相似结构，特征点兜底也无意义
        if (lastMultiScaleScore < 0.5f) return null;
        // 降级到特征点匹配（对旋转/缩放/轻微形变鲁棒）
        return matchTemplateResult(bitmap, template, area, similarity, FEATURE_MATCH_SPEED, false, false, false);
    }

    public static native List<MatchResult> nativeMatchAllTemplate(Bitmap bitmap, Bitmap template, int similarity, int speed, boolean canny);

    public static List<MatchResult> matchAllTemplate(Bitmap bitmap, Bitmap template, Rect area, int similarity, int speed, boolean canny) {
        if (bitmap == null) return null;
        if (template == null) return null;
        // 如果图片尺寸小于模板尺寸，则不匹配
        if (bitmap.getWidth() < template.getWidth() || bitmap.getHeight() < template.getHeight()) return null;

        if (area == null) area = new Rect();

        // 多目标暂不支持特征点引擎，按原图精确匹配处理
        if (speed == FEATURE_MATCH_SPEED) speed = 0;

        Bitmap tmp = null;
        if (!area.isEmpty()) {
            bitmap = safeClipBitmap(bitmap, area.left, area.top, area.width(), area.height());
            tmp = bitmap;
            if (bitmap == null) return null;
        }

        List<MatchResult> matchResults = nativeMatchAllTemplate(bitmap, template, similarity, (int) Math.pow(2, speed), canny);
        if (tmp != null) tmp.recycle();

        if (matchResults == null || matchResults.isEmpty()) return null;
        matchResults.sort(Comparator.comparingDouble(result -> result.value));
        List<MatchResult> resultList = new ArrayList<>();
        for (int i = matchResults.size() - 1; i >= 0; i--) {
            MatchResult result = matchResults.get(i);
            result.area.offset(area.left, area.top);
            resultList.add(result);
        }
        return resultList;
    }

    public static native List<MatchResult> nativeMatchColor(Bitmap bitmap, int[] color, int similarity);

    public static List<Rect> matchColor(Bitmap bitmap, int color, Rect area, int similarity) {
        if (bitmap == null) return null;
        if (area == null) area = new Rect();

        Bitmap tmp = null;
        if (!area.isEmpty()) {
            bitmap = safeClipBitmap(bitmap, area.left, area.top, area.width(), area.height());
            tmp = bitmap;
            if (bitmap == null) return null;
        }

        int[] rgb = {Color.red(color), Color.green(color), Color.blue(color)};

        List<MatchResult> matchResults = nativeMatchColor(bitmap, rgb, similarity);
        if (tmp != null) tmp.recycle();

        if (matchResults == null || matchResults.isEmpty()) return null;
        matchResults.sort(Comparator.comparingDouble(result -> result.value));
        List<Rect> rectList = new ArrayList<>();
        for (int i = matchResults.size() - 1; i >= 0; i--) {
            MatchResult result = matchResults.get(i);
            result.area.offset(area.left, area.top);
            rectList.add(result.area);
        }
        return rectList;
    }
}
