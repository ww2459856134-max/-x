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
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import java.util.concurrent.Semaphore;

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

    /// 金字塔粗筛档位换算：设置 index 0=自动 / 1=禁用 / 2=K4 / 3=K8 → native 参数（0/-1/4/8）
    private static int pyramidK() {
        int idx = top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_PYRAMID_K.get();
        return idx == 1 ? -1 : (idx == 2 ? 4 : (idx == 3 ? 8 : 0));
    }

    /** 帧令牌：镜像共享批次帧返回换代计数（同令牌⇒同内容，可作 native 缩图缓存键），
     *  其余来源返回 0（不可缓存，防 heartBitmap 同实例擦写等场景脏缓存） */
    private static long frameToken(Bitmap frame) {
        return top.bogey.touch_tool.service.display.MainScreenMirror.frameTokenOf(frame);
    }

    public static native MatchResult nativeMatchTemplate(Bitmap bitmap, Bitmap template, int speed, boolean canny, boolean gray, boolean automask, int pyramidK, long frameToken, long cache);

    // 缩放选项第 4 项「特征点」：走 ORB 特征点匹配，对缩放/旋转/轻微形变鲁棒
    public static final int FEATURE_MATCH_SPEED = 3;

    public static native MatchResult nativeMatchFeature(Bitmap bitmap, Bitmap template, long cache);

    /** 2263：ImageReader RGBA_8888 原始像素 → 可复用 Bitmap 的原生整块拷贝，返回 0 成功。 */
    public static native int nativeCopyRgbaToBitmap(Bitmap dst, java.nio.ByteBuffer src,
                                                    int width, int height, int pixelStride, int rowStride);

    // 模板缓存（性能优化 #1）：native 侧预生成灰度/自动蒙版/ORB特征，按模板对象跨帧复用；
    // 模板 bitmap 由 Action 持有，此处强引用同一对象不额外占内存；超限全清重建
    // LRU 逐出（性能修复 #4）：满员时只移出最旧一个，替代原先"全清"造成的缓存雪崩；
    // 被逐出的 native 句柄进墓碑队列延迟 30s 释放（修复 #2）：
    // 匹配调用不持锁，立即释放可能命中正在使用该句柄的线程（use-after-free 闪退），
    // 30s 远大于单次匹配耗时，可安全错开。
    private static final LinkedHashMap<Bitmap, Long> tplCache = new LinkedHashMap<>(16, 0.75f, true);
    private static final ArrayList<long[]> tplTombstones = new ArrayList<>();

    private static void retireTemplate(long handle) {
        if (handle == 0) return;
        synchronized (tplCache) {
            tplTombstones.add(new long[]{handle, android.os.SystemClock.elapsedRealtime() + 30_000L});
        }
    }

    private static void reapTombstones() {
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (tplCache) {
            if (tplTombstones.isEmpty()) return;
            Iterator<long[]> it = tplTombstones.iterator();
            while (it.hasNext()) {
                long[] t = it.next();
                if (now >= t[1]) {
                    nativeReleaseTemplate(t[0]);
                    it.remove();
                }
            }
        }
    }

    // 内存诊断（工具页「内存诊断」卡用）：各识别缓存的实时占用快照
    public static int tplCacheSize() {
        synchronized (tplCache) {
            reapTombstones();
            return tplCache.size();
        }
    }

    /** 诊断（_52）：模板 native 占用聚合，返回 {条目字节, 缩图张数, 缩图字节, 墓碑待释放数}。 */
    public static long[] tplNativeStats() {
        long entry = 0, smallCount = 0, smallBytes = 0, tombstones;
        synchronized (tplCache) {
            reapTombstones();
            for (Long h : tplCache.values()) {
                if (h == null) continue;
                long[] s = nativeTemplateStats(h);
                if (s == null || s.length < 3) continue; // JNI 返回 null 时防护
                entry += s[0];
                smallCount += s[1];
                smallBytes += s[2];
            }
            tombstones = tplTombstones.size();
        }
        return new long[]{entry, smallCount, smallBytes, tombstones};
    }

    /** 诊断（_52）：native 帧缩图环形缓存，返回 {在用槽数, 占用字节}。 */
    public static long[] frameSmallStats() {
        return nativeFrameSmallStats();
    }

    private static native long[] nativeTemplateStats(long cache);

    private static native long[] nativeFrameSmallStats();

    /** 多尺度缩放缓存中的模板数与缩放 Bitmap 总数（"3 个模板 / 7 张缩图" 的数据源） */
    public static int[] scaledCacheStats() {
        synchronized (DisplayUtil.class) {
            int groups = 0, bitmaps = 0;
            for (Bitmap[] arr : scaledCache.values()) {
                groups++;
                for (Bitmap b : arr) {
                    if (b != null && !b.isRecycled()) bitmaps++;
                }
            }
            return new int[]{groups, bitmaps};
        }
    }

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
        // 类加载时序兜底：DisplayUtil 可能被后台线程先于 Service/BaseActivity 初始化，
        // 此时 libnative 尚未加载，native 调用会抛 UnsatisfiedLinkError——这里自行加载（重复加载是安全的空操作）
        try {
            System.loadLibrary("native");
        } catch (Throwable ignored) {
        }
        // 应用启动即后台预热 GPU 探测（OpenCL 首次初始化最贵，绝不该发生在首次匹配里）
        warmPool.execute(() -> {
            try {
                nativeSetGpuMode(top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_GPU_MODE.get());
                nativeWarmupGpu();
            } catch (Throwable ignored) {
            }
        });
    }

    // 异步预热模板：卡片执行入口调用，把预生成成本藏进延时/等待窗口；
    // 未命中缓存时后台生成，匹配线程若赶在前面会同步兜底
    public static void prepareTemplateAsync(Bitmap template) {
        if (template == null) return;
        // 预生成缓存关闭：不预热（匹配时同步重建，A/B 对比用）
        if (!top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_TPL_CACHE.get()) return;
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

    public static long prepareTemplate(Bitmap template) {
        // 预生成缓存关闭：返回 0（native 侧 entry=null，每次匹配现场重建派生物）
        if (!top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_TPL_CACHE.get()) return 0;
        // tplCache（access-order LinkedHashMap 非线程安全）必须全程用 tplCache 监视器保护；
        // 原先方法级 synchronized(DisplayUtil.class) 与 templateReady/tplNativeStats 的 tplCache 锁不一致，
        // 并发读写可致链表环/CME
        synchronized (tplCache) {
            Long h = tplCache.get(template);
            if (h == null || h == 0) {
                h = nativePrepareTemplate(template);
                while (tplCache.size() >= 64) {
                    Iterator<Map.Entry<Bitmap, Long>> it = tplCache.entrySet().iterator();
                    Map.Entry<Bitmap, Long> oldest = it.next();
                    it.remove();
                    retireTemplate(oldest.getValue() == null ? 0 : oldest.getValue());
                }
                // 预生成失败（句柄 0）不入缓存：避免诊断遍历与匹配反复拿无效句柄
                if (h != 0) tplCache.put(template, h);
                return h;
            }
            reapTombstones();
            return h;
        }
    }

    // 多尺度档的缩放模板也缓存（避免每帧 createScaledBitmap），按 scale 下标存；
    // LRU 逐出（性能修复 #4）：满员移出最旧一项，替代原先"全清"
    private static final LinkedHashMap<Bitmap, Bitmap[]> scaledCache = new LinkedHashMap<>(16, 0.75f, true);

    private static synchronized Bitmap scaledTemplate(Bitmap template, int index, int w, int h) {
        Bitmap[] arr = scaledCache.get(template);
        if (arr == null) {
            arr = new Bitmap[MULTI_SCALES.length];
            while (scaledCache.size() >= 64) {
                Iterator<Map.Entry<Bitmap, Bitmap[]>> it = scaledCache.entrySet().iterator();
                it.next();
                it.remove();
            }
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
    // 画面变化指纹变 → 自动失效重算，无陈旧风险。只缓存成功命中结果。
    private static final Object frameLock = new Object();
    // P0 升级（261222）：单目标路径从「全帧单槽指纹」升级为「每 key 的 ROI 级指纹」——
    // 每个 模板+参数+ROI 组合各自记录自己搜索区域的缩略图，ROI 内像素没变就直接复用
    // 上轮结论（含负缓存 null），屏幕其他区域的变动不再击穿缓存。
    // 多目标 matchAll 仍用全帧 lastThumb（其搜索域就是全帧，语义一致）。
    private static final HashMap<String, int[]> roiThumbs = new HashMap<>();
    private static int[] lastThumb = null;
    private static final HashMap<String, MatchResult> frameResults = new HashMap<>();
    // 同一帧内多尺度/多次调用复用同一份缩略图（截屏 bitmap 每帧新对象，按对象身份缓存）
    private static final HashMap<Bitmap, int[]> thumbCache = new HashMap<>();

    // 帧缩略图（性能修复 #3/#7）：1/16 下采样 + RGB 各通道量化到 16 级。
    // 原逐位精确哈希对截屏压缩噪点/微抖动过于敏感 → 指纹每帧都变 → 帧缓存永远失效；
    // 量化后比较吸收 ±7 级噪声，目标出现必然改变量化值 → 缓存既稳定又不会漏检。
    private static int[] frameThumb(Bitmap b) {
        if (b == null) return null;
        synchronized (thumbCache) {
            int[] t = thumbCache.get(b);
            if (t != null) return t;
        }
        try {
            int w = Math.max(1, b.getWidth() / 16);
            int h = Math.max(1, b.getHeight() / 16);
            Bitmap s = Bitmap.createScaledBitmap(b, w, h, false);
            int[] px = new int[w * h];
            s.getPixels(px, 0, w, 0, 0, w, h);
            s.recycle();
            for (int i = 0; i < px.length; i++) px[i] &= 0x00F0F0F0;
            synchronized (thumbCache) {
                if (thumbCache.size() >= 16) thumbCache.clear();
                thumbCache.put(b, px);
            }
            return px;
        } catch (Throwable t) {
            return null;
        }
    }

    // ROI 级指纹：只对本次搜索区域（area）采样缩略图，与 frameThumb 同样的 1/16 下采样 +
    // 16 级量化。area 为空的全图扫描退化为全帧指纹。失败返回 null（视为指纹不可用，跳过缓存）。
    private static int[] roiThumb(Bitmap b, Rect area) {
        if (b == null) return null;
        if (area == null || area.isEmpty()) return frameThumb(b);
        try {
            int w = Math.max(1, area.width() / 16);
            int h = Math.max(1, area.height() / 16);
            Bitmap s = Bitmap.createScaledBitmap(Bitmap.createBitmap(b, area.left, area.top, area.width(), area.height()), w, h, false);
            int[] px = new int[w * h];
            s.getPixels(px, 0, w, 0, 0, w, h);
            s.recycle();
            for (int i = 0; i < px.length; i++) px[i] &= 0x00F0F0F0;
            return px;
        } catch (Throwable t) {
            return null;
        }
    }

    // ===== 识别路径诊断（识图卡 debug 排查用）=====
    // 记录本线程最近一次匹配的引擎层路径（帧缓存复用/多尺度命中档位/特征点降级）。
    // 线程局部隔离：并行分支同时识图互不串线；调用方 reset/take 配对使用，
    // 未及时 take 的残留由下一次 reset 清空，不会跨轮污染。
    private static final ThreadLocal<StringBuilder> matchDetail = ThreadLocal.withInitial(StringBuilder::new);

    // 失败学习零重扫（261222）：捕获当轮匹配里「分数最高但低于阈值」的落选候选（全帧坐标）。
    // 识图卡失败时直接把这个区域交给学习器做负样本，后台不再为了定位干扰重扫一遍全图
    private static final ThreadLocal<MatchResult> bestRejected = new ThreadLocal<>();

    public static void resetMatchDetail() {
        matchDetail.get().setLength(0);
        bestRejected.remove();
    }

    private static void noteRejected(MatchResult r) {
        if (r == null || r.value <= 0) return;
        MatchResult cur = bestRejected.get();
        if (cur == null || r.value > cur.value) bestRejected.set(r);
    }

    /** 取走并清空当轮最高落选候选（全帧坐标），无则返回 null。与 resetMatchDetail 配对使用 */
    public static MatchResult takeBestRejected() {
        MatchResult r = bestRejected.get();
        bestRejected.remove();
        return r;
    }

    /** 取走并清空路径详情（形如「帧缓存复用→多尺度档3(1.10x)」，无标记返回空串） */
    public static String takeMatchDetail() {
        StringBuilder sb = matchDetail.get();
        String detail = sb.toString();
        sb.setLength(0);
        return detail;
    }

    private static void markMatchDetail(String tag) {
        StringBuilder sb = matchDetail.get();
        if (sb.length() > 0) sb.append("→");
        sb.append(tag);
    }

    // ===== 并发保险丝（261222）=====
    // 全图模板扫描与 ORB 特征点兜底是 CPU 大户：并行识图 ≥3 个分支同时跌进来会互相抢核，
    // 实测单路 100ms 级被拖到 2s（261221 23:52 日志：3 分支并发 ORB 未中 1984~2370ms）。
    // 限流最多 2 路并发执行重活，其余分支排队——排队等的是毫秒级，远好于互相拖死。
    // 热度 ROI 快扫（毫秒级）与帧缓存命中不占票，不受影响。
    // 档位信号量组（Semaphore 不可调容量）：按设置取用，0=限2 / 2=限3 / 3=限4
    private static final Semaphore[] heavyMatchGates = {new Semaphore(2), new Semaphore(3), new Semaphore(4)};

    private static Semaphore heavyMatchGate() {
        int idx = top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_FUSE_GATE.get();
        if (idx == 1) return null; // 关闭限流：A/B 对比保险丝贡献（会复现并发踩踏）
        return heavyMatchGates[idx == 2 ? 1 : (idx == 3 ? 2 : 0)];
    }

    /**
     * 重活进闸：heavy=false 直接通过；有票立即走；无票先标记「限流排队」再阻塞等票。
     * 阻塞可被中断——赛马/快速失败停分支时，排队的分支立刻放弃本轮匹配返回 null（语义=未命中）。
     * 档位为「关闭」时不占票直接过（IMAGE_FUSE_GATE）。
     */
    /// 当前线程持有的闸票：acquire 记下、release 放回同一把（Semaphore 不可重入，
    /// 档位中途切换时必须放回原闸而不是按当前设置取闸）
    private static final ThreadLocal<Semaphore> heldGate = new ThreadLocal<>();

    private static boolean acquireHeavyGate(boolean heavy) {
        heldGate.remove();
        if (!heavy) return true;
        Semaphore gate = heavyMatchGate();
        if (gate == null) return true;
        if (gate.tryAcquire()) {
            heldGate.set(gate);
            return true;
        }
        markMatchDetail("限流排队");
        try {
            gate.acquire();
            heldGate.set(gate);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// 放回本线程持有的闸票（无票场景如限流关闭/热度快扫直接跳过）
    private static void releaseHeavyGate() {
        Semaphore g = heldGate.get();
        if (g != null) {
            g.release();
            heldGate.remove();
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

    /** GPU 模式：0 自动（基准探测）/ 1 强制开（有 OpenCL 就用，跳过基准）/ 2 强制关。设置页改档即调 */
    public static void setGpuMode(int mode) {
        try {
            nativeSetGpuMode(mode);
        } catch (Throwable ignored) {
        }
    }

    private static native void nativeSetGpuMode(int mode);

    private static String frameKey(Bitmap template, int speed, boolean canny, boolean gray, boolean automask, Rect area) {
        // area 参与键（正确性修复 #1）：同帧同模板可能用不同 ROI 多次调用
        // （热度区→上次命中区→全图三级查找），原键不含 area 会互相串缓存返回错位结果
        return System.identityHashCode(template) + "_" + speed + (canny ? "c" : "") + (gray ? "g" : "") + (automask ? "m" : "")
                + "_" + area.left + "," + area.top + "," + area.right + "," + area.bottom;
    }

    // 未命中负缓存（性能修复 #3）：画面未变时记录该模板+ROI 的"未命中"状态（value 存 null），
    // 轮询找图场景的大头提速——画面不变时未命中模板直接跳过整套多尺度+特征匹配
    private static void cacheFrameMiss(boolean frameFresh, String key, boolean miss) {
        if (!miss) return;
        synchronized (frameLock) {
            if (frameFresh && key != null) frameResults.put(key, null);
        }
    }

    // 多目标帧缓存（性能修复 #4）：matchAllTemplate 原先每帧全量重跑，
    // 现接入与单目标相同的帧复用/负缓存机制（缓存值存未偏移的局部坐标快照，null 表示未命中）
    private static final HashMap<String, List<MatchResult>> frameAllResults = new HashMap<>();

    // 自动蒙版（图片识别1）：native 侧按模板梯度生成蒙版，精匹配阶段剔除低对比/易变区域
    /** 2266：当前线程 native 像素读取重定向到主屏镜像原始 Image 的 RAII 作用域。 */
    private static final class RawBitmapScope implements AutoCloseable {
        private top.bogey.touch_tool.service.display.MainScreenMirror.RawLease lease;
        RawBitmapScope(Bitmap bitmap) {
            try {
                lease = top.bogey.touch_tool.service.display.MainScreenMirror.leaseRawForBitmap(bitmap);
                if (lease != null && !nativeSetRawOverride(bitmap, lease.buffer,
                        lease.width, lease.height, lease.pixelStride, lease.rowStride)) {
                    lease.close();
                    lease = null;
                }
            } catch (Throwable ignored) {
                if (lease != null) {
                    try { lease.close(); } catch (Throwable ignored2) { }
                    lease = null;
                }
            }
            if (lease != null) ShotPerf.rawLeaseUsed(lease.width, lease.height);
            else ShotPerf.rawMissed();
        }
        boolean active() { return lease != null; }
        @Override
        public void close() {
            if (lease == null) return;
            try { nativeClearRawOverride(); } finally {
                lease.close();
                lease = null;
            }
        }
    }
    private static native boolean nativeSetRawOverride(Bitmap proxyBitmap, java.nio.ByteBuffer buffer,
            int width, int height, int pixelStride, int rowStride);
    private static native void nativeClearRawOverride();

    // 自动蒙版（图片识别1）：native 侧按模板梯度生成蒙版，精匹配阶段剔除低对比/易变区域
    public static MatchResult matchTemplateResult(Bitmap bitmap, Bitmap template, Rect area, int similarity, int speed, boolean canny, boolean gray, boolean automask) {
        if (bitmap == null) return null;
        if (template == null) return null;
        // 如果图片尺寸小于模板尺寸，则不匹配
        if (bitmap.getWidth() < template.getWidth() || bitmap.getHeight() < template.getHeight()) return null;

        if (area == null) area = new Rect();

        // 帧复用（P0：ROI 级指纹）：该 key 的搜索区域像素没变 → 直接复用上次结论（含负缓存）
        int[] thumb = roiThumb(bitmap, area);
        String key = (thumb != null) ? frameKey(template, speed, canny, gray, automask, area) : null;
        boolean roiFresh = false;
        synchronized (frameLock) {
            if (thumb != null) {
                int[] prev = roiThumbs.get(key);
                if (prev != null && Arrays.equals(prev, thumb)) {
                    roiFresh = true;
                    if (frameResults.containsKey(key)) {
                        MatchResult cached = frameResults.get(key);
                        if (cached == null) return null; // 上次该 ROI 下未命中 → 本帧直接跳过
                        // 识别路径诊断：本次命中没做像素计算，是帧缓存回放
                        markMatchDetail("帧缓存复用");
                        MatchResult r = new MatchResult(cached.value, cached.area.left, cached.area.top, cached.area.width(), cached.area.height());
                        r.area.offset(area.left, area.top);
                        return r;
                    }
                } else {
                    // 容量驱逐：指纹表与结果表成对清理，防止 key 无限增长
                    if (roiThumbs.size() >= 64) {
                        roiThumbs.clear();
                        frameResults.clear();
                    }
                    roiThumbs.put(key, thumb);
                }
            }
        }

        Bitmap tmp = null;
        if (!area.isEmpty()) {
            bitmap = safeClipBitmap(bitmap, area.left, area.top, area.width(), area.height());
            tmp = bitmap;
            if (bitmap == null) return null;
        }

        // 特征点匹配（ORB）：不参与降采样加速与 Canny，引擎内自带尺度和旋转鲁棒性。
        // ORB 全帧提取特征点是识别链最重的 CPU 活（100ms~2s 级），无条件进保险丝闸
        if (speed == FEATURE_MATCH_SPEED) {
            if (!acquireHeavyGate(true)) { // 排队中被中断（分支已停）：按未命中处理
                if (tmp != null) tmp.recycle();
                return null;
            }
            MatchResult matchResult;
            long t0 = android.os.SystemClock.elapsedRealtime();
            try (RawBitmapScope rawScope = new RawBitmapScope(bitmap)) {
                matchResult = nativeMatchFeature(bitmap, template, prepareTemplate(template));
            } finally {
                ShotPerf.ok("识图·特征匹配", android.os.SystemClock.elapsedRealtime() - t0);
                releaseHeavyGate();
            }
            if (tmp != null) tmp.recycle();
            if (matchResult == null || matchResult.value * 100 < similarity) {
                if (matchResult != null) {
                    matchResult.area.offset(area.left, area.top);
                    noteRejected(matchResult);
                }
                cacheFrameMiss(roiFresh, key, matchResult == null);
                return null;
            }
            // 帧复用：缓存本次命中（存未偏移的局部坐标）
            synchronized (frameLock) {
                if (roiFresh && key != null) {
                    frameResults.put(key, new MatchResult(matchResult.value, matchResult.area.left, matchResult.area.top, matchResult.area.width(), matchResult.area.height()));
                }
            }
            matchResult.area.offset(area.left, area.top);
            return matchResult;
        }

        // 模板匹配：全图扫描（area 为空）才是重活（多分支并发互抢核的踩踏点之一），
        // ROI 局部扫描（热度区/上次命中区）毫秒级，不进闸
        boolean fullScan = area.isEmpty();
        if (!acquireHeavyGate(fullScan)) { // 排队中被中断（分支已停）：按未命中处理
            if (tmp != null) tmp.recycle();
            return null;
        }
        MatchResult matchResult;
        long t0 = android.os.SystemClock.elapsedRealtime();
        try (RawBitmapScope rawScope = new RawBitmapScope(bitmap)) {
            matchResult = nativeMatchTemplate(bitmap, template, (int) Math.pow(2, speed), canny, gray, automask, pyramidK(), frameToken(bitmap), prepareTemplate(template));
        } finally {
            ShotPerf.ok(fullScan ? "识图·模板全扫" : "识图·模板ROI", android.os.SystemClock.elapsedRealtime() - t0);
            if (fullScan) releaseHeavyGate();
        }
        if (tmp != null) tmp.recycle();
        if (matchResult == null || matchResult.value * 100 < similarity) {
            if (matchResult != null) {
                matchResult.area.offset(area.left, area.top); // 局部坐标转回全帧坐标再记录落选候选
                noteRejected(matchResult);
            }
            cacheFrameMiss(roiFresh, key, matchResult == null);
            return null;
        }
        // 帧复用：缓存本次命中（存未偏移的局部坐标）
        synchronized (frameLock) {
            if (roiFresh && key != null) {
                frameResults.put(key, new MatchResult(matchResult.value, matchResult.area.left, matchResult.area.top, matchResult.area.width(), matchResult.area.height()));
            }
        }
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
        resetMatchDetail(); // 识别路径诊断：多尺度是引擎链顶层，进链先清残留
        // 多尺度档开关（261221 默认关）：实测命中全在档1(1.0x)，缩放梯子只拖慢未命中路径
        int tierCount = top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_MULTI_SCALE.get() ? MULTI_SCALES.length : 1;
        for (int i = 0; i < tierCount; i++) {
            float scale = MULTI_SCALES[i];
            Bitmap t = template;
            if (Math.abs(scale - 1f) > 0.01f) {
                int w = Math.round(template.getWidth() * scale);
                int h = Math.round(template.getHeight() * scale);
                if (w < 8 || h < 8 || w >= bitmap.getWidth() || h >= bitmap.getHeight()) continue;
                // 缩放模板走缓存（性能优化 #1）：同一模板每帧复用，不再重复 createScaledBitmap
                t = scaledTemplate(template, i, w, h);
                if (t == null || t == template) continue;
            }
            // speed=2（K=4 金字塔粗筛+精匹配），灰度单通道
            MatchResult r = matchTemplateResult(bitmap, t, area, similarity, 2, canny, true, automask);
            if (r != null) {
                // 识别路径诊断：命中发生在第几档缩放
                markMatchDetail("多尺度档" + (i + 1) + "(" + scale + "x)");
                return r;
            }
        }
        return null;
    }

    // 自动策略链（Airtest CVStrategy 方案）：灰度多尺度模板 → ORB 特征点，命中即停
    public static MatchResult matchAutoStrategy(Bitmap bitmap, Bitmap template, Rect area, int similarity, boolean canny, boolean automask) {
        if (bitmap == null || template == null) return null;
        MatchResult r = matchTemplateMultiScale(bitmap, template, area, similarity, canny, automask);
        if (r != null) return r;
        // 降级到特征点匹配（对旋转/缩放/轻微形变鲁棒）；开关关闭则到此为止（A/B 统计兜底救回率）
        if (top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_ORB_FALLBACK.get()) {
            MatchResult fr = matchTemplateResult(bitmap, template, area, similarity, FEATURE_MATCH_SPEED, false, false, false);
            if (fr != null) markMatchDetail("特征点"); // 识别路径诊断：多尺度未中、特征点兜底命中
            return fr;
        }
        return null;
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

        // 帧复用（性能修复 #4）：画面没变且上次该模板+ROI 有结果集 → 直接复用；
        // 未命中（null）同样缓存，画面不变的多目标轮询场景接近零耗时
        int[] thumb = frameThumb(bitmap);
        String allKey = null;
        boolean frameFresh = false;
        if (thumb != null) {
            allKey = System.identityHashCode(template) + "_A" + speed + (canny ? "c" : "") + "_" + similarity
                    + "_" + area.left + "," + area.top + "," + area.right + "," + area.bottom;
            synchronized (frameLock) {
                if (Arrays.equals(thumb, lastThumb)) {
                    frameFresh = true;
                    if (frameAllResults.containsKey(allKey)) {
                        List<MatchResult> cached = frameAllResults.get(allKey);
                        if (cached == null) return null; // 上次该 ROI 下未命中 → 本帧直接跳过
                        List<MatchResult> copy = new ArrayList<>();
                        for (MatchResult m : cached) {
                            MatchResult r = new MatchResult(m.value, m.area.left, m.area.top, m.area.width(), m.area.height());
                            r.area.offset(area.left, area.top);
                            copy.add(r);
                        }
                        return copy;
                    }
                } else {
                    lastThumb = thumb;
                    frameAllResults.clear();
                    // frameResults 不再随全帧清空：单目标路径已升级为每 key ROI 级指纹，
                    // 自带失效判定，其他区域变动不该击穿它
                }
            }
        }

        Bitmap tmp = null;
        if (!area.isEmpty()) {
            bitmap = safeClipBitmap(bitmap, area.left, area.top, area.width(), area.height());
            tmp = bitmap;
            if (bitmap == null) return null;
        }

        // 多候选扫描同样是全图重活（多目标找图/失败学习旧路径），全图时进保险丝闸
        List<MatchResult> matchResults;
        boolean fullScanAll = area.isEmpty();
        if (!acquireHeavyGate(fullScanAll)) { // 排队中被中断：按未命中处理
            if (tmp != null) tmp.recycle();
            return null;
        }
        try {
            try (RawBitmapScope rawScope = new RawBitmapScope(bitmap)) {
                matchResults = nativeMatchAllTemplate(bitmap, template, similarity, (int) Math.pow(2, speed), canny);
            }
        } finally {
            if (fullScanAll) releaseHeavyGate();
        }
        if (tmp != null) tmp.recycle();

        if (matchResults == null || matchResults.isEmpty()) {
            synchronized (frameLock) {
                if (frameFresh && allKey != null) frameAllResults.put(allKey, null);
            }
            return null;
        }
        matchResults.sort(Comparator.comparingDouble(result -> result.value));
        // 帧缓存快照（存未偏移的局部坐标，排序后顺序保持）：命中缓存时按相同顺序回放
        synchronized (frameLock) {
            if (frameFresh && allKey != null) {
                List<MatchResult> snapshot = new ArrayList<>();
                for (MatchResult m : matchResults) {
                    snapshot.add(new MatchResult(m.value, m.area.left, m.area.top, m.area.width(), m.area.height()));
                }
                frameAllResults.put(allKey, snapshot);
            }
        }
        List<MatchResult> resultList = new ArrayList<>();
        for (int i = matchResults.size() - 1; i >= 0; i--) {
            MatchResult result = matchResults.get(i);
            result.area.offset(area.left, area.top);
            resultList.add(result);
        }
        return resultList;
    }

    public static native List<MatchResult> nativeMatchColor(Bitmap bitmap, int[] color, int similarity);
    public static native List<MatchResult> nativeMatchColorRaw(java.nio.ByteBuffer buffer,
            int width, int height, int pixelStride, int rowStride,
            int left, int top, int right, int bottom, int[] color, int similarity);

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

        long t0 = android.os.SystemClock.elapsedRealtime();
        List<MatchResult> matchResults;
        try (RawBitmapScope rawScope = new RawBitmapScope(bitmap)) {
            matchResults = nativeMatchColor(bitmap, rgb, similarity);
        }
        ShotPerf.ok("识图·找色", android.os.SystemClock.elapsedRealtime() - t0);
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

    /**
     * 2265：直接对 ImageReader 的 RGBA 原始帧找色（零 Bitmap 拷贝）。
     * buffer 必须是对应 Image 存活期间取得的 DirectByteBuffer；pixelStride 目前要求 4。
     * area 为空表示整帧；返回值坐标已偏移回整张图。
     */
    public static List<Rect> matchColorRaw(java.nio.ByteBuffer buffer, int width, int height,
                                           int pixelStride, int rowStride,
                                           int color, Rect area, int similarity) {
        if (buffer == null || width <= 0 || height <= 0 || pixelStride != 4 || rowStride <= 0) return null;
        int l = 0, t = 0, r = width, b = height;
        if (area != null && !area.isEmpty()) {
            l = Math.max(0, Math.min(width, area.left));
            t = Math.max(0, Math.min(height, area.top));
            r = Math.max(0, Math.min(width, area.right));
            b = Math.max(0, Math.min(height, area.bottom));
            if (r <= l || b <= t) return null;
        }
        int[] rgb = {Color.red(color), Color.green(color), Color.blue(color)};
        long t0 = android.os.SystemClock.elapsedRealtime();
        List<MatchResult> matchResults = nativeMatchColorRaw(
                buffer, width, height, pixelStride, rowStride, l, t, r, b, rgb, similarity);
        ShotPerf.ok("识图·找色·原始帧", android.os.SystemClock.elapsedRealtime() - t0);
        // 原始帧通道约定：null=通道不可用（调用方回退 Bitmap）；空列表=通道可用但未找到颜色。
        if (matchResults == null) return null;
        if (matchResults.isEmpty()) return new ArrayList<>();
        matchResults.sort(Comparator.comparingDouble(result -> result.value));
        List<Rect> rectList = new ArrayList<>();
        for (int i = matchResults.size() - 1; i >= 0; i--) {
            MatchResult result = matchResults.get(i);
            result.area.offset(l, t);
            rectList.add(result.area);
        }
        return rectList;
    }
}
