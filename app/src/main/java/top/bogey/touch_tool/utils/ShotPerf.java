package top.bogey.touch_tool.utils;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 性能诊断（_54）：按通道记录耗时样本与失败次数，环形保留最近 50 个，
 * 输出 P50/P95/最大值，供工具页诊断卡展示。取图各通道与识图 native 匹配共用。
 */
public class ShotPerf {
    private static final int CAP = 50;

    private static class Ring {
        final ArrayDeque<Long> samples = new ArrayDeque<>();
        long fail = 0;
        int streak = 0;
        long lastFailAt = 0;
    }

    private static final LinkedHashMap<String, Ring> rings = new LinkedHashMap<>();
    // 2266 Phase0：原始帧直读命中/回退计数与节省的整帧拷贝字节数。
    private static final java.util.concurrent.atomic.AtomicLong rawHits = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong rawMisses = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong rawSavedBytes = new java.util.concurrent.atomic.AtomicLong();

    /** 诊断采集总开关（_61）：关闭即停止采样，已有样本保留供诊断卡回看。 */
    private static boolean enabled() {
        return top.bogey.touch_tool.bean.save.setting.SettingSaver.DIAG_ENABLED.get();
    }

    public static void ok(String channel, long ms) {
        if (!enabled()) return;
        synchronized (rings) {
            Ring r = rings.computeIfAbsent(channel, k -> new Ring());
            r.samples.addLast(ms);
            while (r.samples.size() > CAP) r.samples.pollFirst();
            r.streak = 0;
        }
    }

    public static void fail(String channel) {
        if (!enabled()) return;
        synchronized (rings) {
            Ring r = rings.computeIfAbsent(channel, k -> new Ring());
            r.fail++;
            r.streak++;
            r.lastFailAt = SystemClock.elapsedRealtime();
        }
    }

    /** Phase3 熔断：某通道连续失败达到阈值后，冷却期内跳过高优先级尝试；成功后自动恢复。 */
    public static boolean circuitOpen(String channel, int streakThreshold, long cooldownMs) {
        synchronized (rings) {
            Ring r = rings.get(channel);
            if (r == null || r.streak < streakThreshold) return false;
            return SystemClock.elapsedRealtime() - r.lastFailAt < cooldownMs;
        }
    }

    public static int failStreak(String channel) {
        synchronized (rings) {
            Ring r = rings.get(channel);
            return r == null ? 0 : r.streak;
        }
    }

    /** 2266 Phase0：一次原生识图成功把像素读取重定向到原始帧。 */
    public static void rawLeaseUsed(int width, int height) {
        rawHits.incrementAndGet();
    }

    /** 2266 Phase0：直接原始帧识图；avoidedMaterialize=true 时确有一次 Image→Bitmap 材料化被省掉。 */
    public static void rawDirectUsed(int width, int height, boolean avoidedMaterialize) {
        rawHits.incrementAndGet();
        if (avoidedMaterialize) rawSavedBytes.addAndGet((long) width * height * 4);
    }

    /** 2266 Phase0：一次识图仍是 Bitmap/裁剪副本路径（未直读镜像原始 Image）。 */
    public static void rawMissed() {
        rawMisses.incrementAndGet();
    }

    private static String rawStatsLine() {
        long hits = rawHits.get(), misses = rawMisses.get(), saved = rawSavedBytes.get();
        return "原始帧直读：命中 " + hits + " 次，Bitmap/裁剪回退 " + misses + " 次，已省整帧拷贝 "
                + (saved / 1048576L) + " MB";
    }

    /** 每通道一行："n=样本数，p50=xms，p95=yms，max=zms，失败=f" */
    public static String snapshot() {
        synchronized (rings) {
            if (rings.isEmpty()) return "（暂无样本）\n" + rawStatsLine();
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, Ring> e : rings.entrySet()) {
                if (!first) sb.append('\n');
                first = false;
                long[] sorted = new long[e.getValue().samples.size()];
                int i = 0;
                for (Long v : e.getValue().samples) sorted[i++] = v;
                java.util.Arrays.sort(sorted);
                int n = sorted.length;
                sb.append(e.getKey()).append("：n=").append(n)
                        .append("，p50=").append(n > 0 ? sorted[n / 2] : 0)
                        .append("ms，p95=").append(n > 0 ? sorted[Math.min(n - 1, (int) Math.ceil(n * 0.95) - 1)] : 0)
                        .append("ms，max=").append(n > 0 ? sorted[n - 1] : 0)
                        .append("ms");
                if (e.getValue().fail > 0) sb.append("，失败 ").append(e.getValue().fail);
                if (e.getValue().streak > 0) sb.append("，连败 ").append(e.getValue().streak);
            }
            return sb.toString() + "\n" + rawStatsLine();
        }
    }

    // —— 进程 CPU%（_54）：/proc/self/stat 的 utime+stime 差分，两次调用间隔即采样窗 ——

    private static long lastCpuTicks = -1;
    private static long lastCpuAt = 0;

    /** 返回自上次调用以来的进程 CPU 百分比（0~100+，多线程满载可超 100 取整截断）；首次调用返回 -1。 */
    public static int cpuPercent() {
        long ticks;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/stat"))) {
            String line = r.readLine();
            if (line == null) return -1;
            // 字段 14/15 = utime/stime（1 索引），数组 13/14；聚合了本进程全部线程
            String[] f = line.split(" ");
            ticks = Long.parseLong(f[13]) + Long.parseLong(f[14]);
        } catch (Throwable t) {
            return -1;
        }
        long now = SystemClock.elapsedRealtime();
        long dt = now - lastCpuAt;
        long dTicks = ticks - lastCpuTicks;
        boolean first = lastCpuTicks < 0;
        lastCpuTicks = ticks;
        lastCpuAt = now;
        if (first || dt <= 0 || dTicks < 0) return -1;
        // Android USER_HZ 恒为 100：pct = (dTicks/100s) / (dt/1000s) * 100
        long pct = dTicks * 1000L / (100L * dt);
        return (int) Math.min(pct, 999);
    }
}
