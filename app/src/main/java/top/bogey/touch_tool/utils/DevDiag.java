package top.bogey.touch_tool.utils;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;


/**
 * 调试期诊断探针（只在 debug 包生效）。
 *
 * 作用：
 * 1. 把关键日志写到 /sdcard/Download/DSH-Go/dev-diag.log，方便外部读取；
 * 2. 主线程卡住超过 2.5 秒时，把主线程堆栈和最近的标记写进同一个文件；
 * 3. 可以按需把某个 View 截成 PNG，用来确认自绘画布到底画出了什么。
 *
 * 正式包（BuildConfig.DEBUG == false）里所有方法都是空操作。
 */
public final class DevDiag {
    private static final String TAG = "DevDiag";
    private static final String OUT_DIR = "/sdcard/Download/DSH-Go";
    private static final String OUT_FILE = "dev-diag";
    private static final long BEAT_MS = 500;
    private static final long STALL_MS = 2500;

    private static final Object WRITE_LOCK = new Object();
    private static final SimpleDateFormat TIME = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static volatile boolean debuggable = false;
    private static volatile boolean started = false;
    private static volatile boolean stallReported = false;
    private static volatile long lastBeatMs = 0;
    private static volatile String lastMark = "start";
    private static int captureCount = 0;

    private static Handler mainHandler;
    private static File outFile;

    private DevDiag() {
    }

    /** 只有可调试包（debug 构建）才启用。 */
    public static boolean enabled() {
        return debuggable;
    }

    public static void init(Context context) {
        debuggable = (context.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (started) return;
        started = true;
        // 文件日志仅 debug 包；看门狗全构建启用（_59）：release 卡顿走 AppLog，正式用户也能报「刚才卡了 N 秒」
        if (debuggable) outFile = openOutputFile(context);
        mainHandler = new Handler(Looper.getMainLooper());
        if (debuggable) {
            log("app", "start pkg=" + context.getPackageName()
                    + " sdk=" + Build.VERSION.SDK_INT
                    + " device=" + Build.MANUFACTURER + " " + Build.MODEL);
        }
        lastBeatMs = SystemClock.uptimeMillis();
        startHeartbeat();
        startWatchdog();
    }

    /** 优先写共享目录（需要“所有文件访问”权限），失败则退回应用外部目录。 */
    private static File openOutputFile(Context context) {
        File file = prepareFile(new File(OUT_DIR));
        if (file == null) {
            File fallback = context.getExternalFilesDir(null);
            if (fallback != null) file = prepareFile(fallback);
        }
        if (file != null) {
            Log.i(TAG, "diag log -> " + file.getAbsolutePath());
        }
        return file;
    }

    private static File prepareFile(File dir) {
        try {
            if (!dir.exists()) dir.mkdirs();
            String stamp = new SimpleDateFormat("MMdd-HHmmss", Locale.US).format(new Date());
            File file = new File(dir, "dev-diag-" + stamp + ".log");
            if (file.exists() && !file.delete()) return null;
            try (FileWriter writer = new FileWriter(file, true)) {
                writer.write("# dev diag " + TIME.format(new Date()) + "\n");
            }
            return file;
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static void startHeartbeat() {
        Runnable beat = new Runnable() {
            @Override
            public void run() {
                lastBeatMs = SystemClock.uptimeMillis();
                stallReported = false;
                mainHandler.postDelayed(this, BEAT_MS);
            }
        };
        mainHandler.postDelayed(beat, BEAT_MS);
    }

    private static void startWatchdog() {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(BEAT_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    long delta = SystemClock.uptimeMillis() - lastBeatMs;
                    if (delta > STALL_MS && !stallReported
                            && top.bogey.touch_tool.bean.save.setting.SettingSaver.DIAG_ENABLED.get()) {
                        stallReported = true;
                        dumpStall(delta);
                    }
                }
            }
        }, "DevDiag-Watchdog");
        thread.setDaemon(true);
        thread.start();
    }

    private static void dumpStall(long delta) {
        StringBuilder sb = new StringBuilder();
        sb.append("MAIN_THREAD_STALL ").append(delta).append("ms, lastMark=").append(lastMark).append('\n');
        Thread main = Looper.getMainLooper().getThread();
        for (StackTraceElement element : main.getStackTrace()) {
            sb.append("    at ").append(element).append('\n');
        }
        log("stall", sb.toString());
        // release 包也有数：进 AppLog 缓冲（200 条），诊断卡「日志缓冲」与日志页可见
        top.bogey.touch_tool.utils.AppLog.add("诊断", "主线程卡顿",
                String.format(java.util.Locale.US, "%.1f 秒（最近标记：%s）", delta / 1000.0, lastMark));
    }

    /** 标记当前进行到哪一步，卡死时能从 lastMark 看出卡在哪。 */
    public static void mark(String mark) {
        if (!enabled()) return;
        lastMark = mark;
    }

    public static void log(String category, String message) {
        if (!enabled()) return;
        if (message == null) message = "null";
        Log.i(TAG, category + " | " + message);
        if (outFile == null) return;
        String line = TIME.format(new Date()) + " [" + category + "] " + message;
        synchronized (WRITE_LOCK) {
            try {
                // 大小轮转：超过 2MB 滚动到 .old（覆盖上一代），防止长期挂机日志文件无限膨胀
                if (outFile.length() > 2 * 1024 * 1024) {
                    File old = new File(outFile.getParentFile(), outFile.getName() + ".old");
                    if (old.exists()) //noinspection ResultOfMethodCallIgnored
                        old.delete();
                    //noinspection ResultOfMethodCallIgnored
                    outFile.renameTo(old);
                }
            } catch (Throwable ignored) {
            }
            try (FileWriter writer = new FileWriter(outFile, true)) {
                writer.write(line);
                if (!line.endsWith("\n")) writer.write("\n");
            } catch (Throwable ignored) {
            }
        }
    }

    /** 把 View 画到 PNG，用来确认自绘结果。最多保存 6 张。 */
    public static void capture(final View view, final String name) {
        if (!enabled() || view == null || mainHandler == null) return;
        if (captureCount >= 6) return;
        captureCount++;
        view.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (view.getWidth() <= 0 || view.getHeight() <= 0) {
                        log("shot", name + " skipped, size=" + view.getWidth() + "x" + view.getHeight());
                        return;
                    }
                    Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bitmap);
                    view.draw(canvas);
                    File dir = new File(OUT_DIR, "shots");
                    if (!dir.exists()) dir.mkdirs();
                    File file = new File(dir, name + ".png");
                    try (FileOutputStream stream = new FileOutputStream(file)) {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
                    }
                    bitmap.recycle();
                    log("shot", name + " -> " + file.getAbsolutePath());
                } catch (Throwable throwable) {
                    log("shot", name + " failed: " + Log.getStackTraceString(throwable));
                }
            }
        }, 1500);
    }

    // —— 内存诊断通用统计（两个构建都可用） ——

    /** 按线程名聚合并按数量降序输出 Top N：「名字 ×N」。 */
    public static String threadGroups(int topN) {
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            String name = t.getName();
            int dot = name.indexOf(' ');
            if (dot > 0) name = name.substring(0, dot); // 去掉池线程的序号后缀
            counts.merge(name, 1, Integer::sum);
        }
        java.util.List<java.util.Map.Entry<String, Integer>> list = new java.util.ArrayList<>(counts.entrySet());
        list.sort((a, b) -> b.getValue() - a.getValue());
        StringBuilder sb = new StringBuilder();
        int total = 0;
        for (int i = 0; i < list.size() && i < topN; i++) {
            java.util.Map.Entry<String, Integer> e = list.get(i);
            total += e.getValue();
            sb.append(i > 0 ? "  " : "");
            sb.append(e.getKey()).append(" ×").append(e.getValue());
        }
        int others = 0;
        for (int i = topN; i < list.size(); i++) others += list.get(i).getValue();
        if (others > 0) sb.append("  其他 ×").append(others);
        int sum = 0;
        for (java.util.Map.Entry<String, Integer> e : list) sum += e.getValue();
        sb.append("（合计 ").append(sum).append("）");
        return sb.toString();
    }

    /** 应用磁盘占用：files（含模型子目录单列）/ cache / 外部存储，单位 MB。目录遍历较重，调用方应缓存结果。 */
    public static String diskUsage(Context context) {
        File files = context.getFilesDir();
        if (files == null) return "（存储不可用）";
        java.text.DecimalFormat df = new java.text.DecimalFormat("0.0");
        File model = new File(files, "model");
        File cache = context.getCacheDir();
        File ext = context.getExternalCacheDir();
        long filesB = dirSize(files), modelB = dirSize(model), cacheB = dirSize(cache), extB = dirSize(ext);
        return "files： " + df.format((filesB - modelB) / 1048576.0) + " MB（模型 " + df.format(modelB / 1048576.0)
                + " MB）\n"
                + "cache： " + df.format(cacheB / 1048576.0) + " MB"
                + (extB > 0 ? "\n外部缓存： " + df.format(extB / 1048576.0) + " MB" : "");
    }

    private static long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        long size = 0;
        for (File f : children) {
            if (f.isDirectory()) size += dirSize(f);
            else size += f.length();
        }
        return size;
    }
}
