package top.bogey.touch_tool.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Base64;
import android.util.Log;

import com.google.gson.Gson;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.bogey.touch_tool.MainApplication;

/**
 * 识别学习器：「越用越准」的本地数据层。
 * <p>
 * 三条机制全部基于本地统计，不改存档结构、不动 native 算法，旧任务完全兼容：
 * <ul>
 * <li>Q3 自适应阈值：积累每张模板的历史命中分数分布，给出阈值建议（只提示不自动改）</li>
 * <li>Q6 命中热度学习：按模板累计命中位置热力图（16×8 粗网格），搜索时优先扫高频网格</li>
 * <li>Q1 负样本抑制：识别失败时自动把最接近命中的候选记为「疑似干扰」，后续匹配对
 * 与干扰相似的候选做软降权（只在与真目标竞争时让位，绝不否决，保证不引入误失）</li>
 * </ul>
 */
public class RecognitionLearner {
    private static final String PREF_NAME = "recognition_learner";
    private static final int GRID_W = 16;
    private static final int GRID_H = 8;
    private static final int MAX_SCORES = 60;
    private static final int MAX_NEGATIVES = 5;
    // ①多位置记忆：目标可能在 2~3 个位置间切换，只记一个矩形会让切换场景连续快扫落空
    private static final int MAX_HIT_RECTS = 3;
    // ④负样本过期：界面改版后旧干扰图失去意义还占降权判定，超期自动淘汰
    private static final long NEGATIVE_TTL_MS = 14L * 24 * 60 * 60 * 1000;
    // ②冲突自检：负样本与模板自身缩略的灰度 NCC 超过此值视为「真目标低分截图」，拒绝入库
    private static final double NEGATIVE_TEMPLATE_CONFLICT = 0.90;
    // 负样本软降权幅度：足够翻转「干扰分略高于真目标」的局面，又不会把唯一候选否决掉
    private static final double NEGATIVE_PENALTY = 0.15;
    // 两张图缩小到这个尺寸做灰度相关比较，足够区分按钮级干扰，开销毫秒级
    private static final int COMPARE_SIZE = 24;

    private static volatile RecognitionLearner instance;

    public static RecognitionLearner getInstance() {
        if (instance == null) synchronized (RecognitionLearner.class) {
            if (instance == null) instance = new RecognitionLearner();
        }
        return instance;
    }

    private final Gson gson = new Gson();
    private final SharedPreferences prefs;
    // 模板指纹缓存：指纹计算要采样像素，同一 Bitmap 实例只算一次
    // LRU（优化⑤）：超限逐出最旧而不是全清，避免偶发批量逐出后指纹全量重算的冷启动抖动
    private final Map<Bitmap, String> keyCache = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(16, 0.75f, true));
    // 内存缓存：避免每次匹配都反序列化（负样本 Bitmap 解码较贵）
    private final Map<String, TplData> dataCache = new ConcurrentHashMap<>();
    // dataCache 的访问顺序队列（LRU 优化⑤）：dataCache 保持 ConcurrentHashMap 保证并发读，
    // 淘汰顺序由这把队列在 dataLock 内维护
    private final java.util.ArrayDeque<String> lruOrder = new java.util.ArrayDeque<>();

    // 失败学习专用单线程（优化①）：失败学习要再跑一次全图扫描 + NCC 去重 + PNG 编码，
    // 在识别线程上同步做会让失败分支多等几十到几百 ms。异步学不阻塞识别，
    // 队列满（极端连续失败风暴）丢弃最旧任务——学习是尽力而为，不排队等
    private final java.util.concurrent.ThreadPoolExecutor learnerService = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(8),
            r -> {
                Thread t = new Thread(r, "learner-async");
                t.setDaemon(true);
                return t;
            },
            new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    // TplData 内部的 scores/negatives 是普通 ArrayList，map 本身线程安全不代表内容安全：
    // 并行识图分支同时命中同一模板时，一个线程在 gson.toJson 遍历 scores，
    // 另一个线程在 add/remove —— 直接 ConcurrentModificationException 砸断整个分支。
    // 所有对 TplData 内部结构的读写一律过这把锁；只读 int[] grid 的 hotRoi 除外（int 写原子）。
    private final Object dataLock = new Object();

    // 保存节流：并行分支一次跑完可能对同一模板连续 save 十几次，
    // 每次都全量 Gson 序列化（含负样本 PNG base64）。改为脏标记 + 500ms 合并落盘，
    // 内存缓存始终最新，进程存活期间不丢数据，落盘时机与原 apply() 同为异步。
    private final java.util.Set<String> pendingSaves = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final android.os.Handler saveHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable saveTask = this::flushPendingSaves;

    private void flushPendingSaves() {
        synchronized (dataLock) {
            for (String key : pendingSaves) {
                TplData data = dataCache.get(key);
                if (data != null) prefs.edit().putString("tpl_" + key, gson.toJson(data)).apply();
            }
            pendingSaves.clear();
        }
    }

    private RecognitionLearner() {
        Context context = MainApplication.getInstance();
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    /** 学习器总开关（A/B 对比验证用）：关掉后所有学习/快扫/建议旁路，识图走裸路径。
     *  动态 ROI（lastMatchArea）不在学习器内，进程内存里仍有，但跨进程记忆归零 */
    private static boolean enabled() {
        return top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_LEARNER_ENABLE.get();
    }

    // ---------------- 模板指纹 ----------------

    /**
     * 模板指纹：尺寸 + 采样像素校验和。同一张模板任何设备上算出的 key 一致，
     * 学习数据跟随模板而不是跟随卡片，模板换图即视为新目标。
     */
    public String key(Bitmap template) {
        if (template == null || template.isRecycled()) return null;
        String cached = keyCache.get(template);
        if (cached != null) return cached;

        int w = template.getWidth(), h = template.getHeight();
        long hash = w * 31L + h;
        int step = Math.max(1, (w * h) / 256);
        int i = 0;
        for (int y = 0; y < h; y += 3) {
            for (int x = (i++ % 3); x < w; x += 3) {
                hash = hash * 1000003 + template.getPixel(x, y);
                if ((hash >>> 40) > 0) hash &= 0xFFFFFFFFFFL;
            }
        }
        String key = Long.toHexString(hash);
        synchronized (keyCache) {
            if (keyCache.size() >= 64) {
                java.util.Iterator<Bitmap> it = keyCache.keySet().iterator();
                if (it.hasNext()) it.next(); // LRU：只逐出最旧一个，不清空
                it.remove();
            }
            keyCache.put(template, key);
        }
        return key;
    }

    // ---------------- Q3：分数统计与阈值建议 ----------------

    /** 每次命中后记录分数（0-100），供阈值体质报告使用 */
    public void recordScore(String key, double score) {
        if (key == null || !enabled()) return;
        synchronized (dataLock) {
            TplData data = getData(key);
            data.scores.add((int) Math.round(score));
            while (data.scores.size() > MAX_SCORES) data.scores.remove(0);
            save(key, data);
        }
    }

    /** 阈值建议：分数样本足够（≥20）时，对比当前阈值与历史分布。
     * 返回建议值，无需调整返回 -1。
     */
    public int suggestThreshold(String key, int current) {
        if (!enabled()) return -1;
        List<Integer> sorted;
        synchronized (dataLock) {
            TplData data = getData(key); // 懒加载：进程重启后 prefs 数据立即可用
            if (data == null || data.scores.size() < 20) return -1;
            sorted = new ArrayList<>(data.scores); // 锁内快照，防止遍历时被并发修改
        }
        Collections.sort(sorted);
        int n = sorted.size();
        int p10 = sorted.get(Math.max(0, (int) Math.floor(n * 0.1)) - (n > 10 ? 1 : 0));
        int p50 = sorted.get(n / 2);
        // 阈值比低分位还高：历史上会有正常命中被拒，建议下调
        if (current - p10 >= 3) return Math.max(60, p10);
        // 阈值远低于中位分数：太松，干扰容易钻进来，建议上调
        if (p50 - current >= 10) return Math.min(95, p50 - 5);
        return -1;
    }

    // ---------------- Q6：命中热度学习 ----------------

    /** 每次命中后更新热度图（坐标按屏幕归一化，旋转/换机后仍大致有效） */
    public void recordHit(String key, MatchResult result, int screenW, int screenH) {
        if (key == null || result == null || screenW <= 0 || screenH <= 0 || !enabled()) return;
        synchronized (dataLock) {
            TplData data = getData(key);
            int gx = Math.min(GRID_W - 1, Math.max(0, result.area.centerX() * GRID_W / screenW));
            int gy = Math.min(GRID_H - 1, Math.max(0, result.area.centerY() * GRID_H / screenH));
            data.grid[gy * GRID_W + gx]++;
            // ①多位置记忆：新命中先找近邻槽位（中心距 ≤12% 屏幕宽/高）更新矩形并计数，
            // 找不到才开新槽；超过 MAX_HIT_RECTS 淘汰计数最小的槽——
            // 目标在 2~3 个位置间切换时每个位置都有精准快扫区，切换场景零冷启动损失
            Rect a = result.area;
            int nl = Math.max(0, Math.min(10000, a.left * 10000 / screenW));
            int nt = Math.max(0, Math.min(10000, a.top * 10000 / screenH));
            int nr = Math.max(0, Math.min(10000, a.right * 10000 / screenW));
            int nb = Math.max(0, Math.min(10000, a.bottom * 10000 / screenH));
            int cx = (nl + nr) / 2, cy = (nt + nb) / 2;
            int[] found = null;
            for (int[] r : data.rects) {
                if (r.length < 5 || r[2] <= r[0] || r[3] <= r[1]) continue;
                if (Math.abs(cx - (r[0] + r[2]) / 2) <= 1200 && Math.abs(cy - (r[1] + r[3]) / 2) <= 1200) {
                    found = r;
                    break;
                }
            }
            if (found != null) {
                found[0] = nl;
                found[1] = nt;
                found[2] = nr;
                found[3] = nb;
                found[4]++;
            } else {
                data.rects.add(new int[]{nl, nt, nr, nb, 1});
                if (data.rects.size() > MAX_HIT_RECTS) {
                    int minIdx = 0;
                    for (int i = 1; i < data.rects.size(); i++) {
                        int[] r = data.rects.get(i);
                        int[] m = data.rects.get(minIdx);
                        if (r.length >= 5 && (m.length < 5 || r[4] < m[4])) minIdx = i;
                    }
                    data.rects.remove(minIdx);
                }
            }
            // 热度自然衰减：长期不来的区域权重慢慢降低，界面改版后能自动迁移
            if (data.grid[gy * GRID_W + gx] > 500) decay(data);
            save(key, data);
        }
    }

    /**
     * 热度 ROI：历史命中集中在某些网格（最热格子 ≥3 次且总样本 ≥5）时，
     * 返回这些高频网格合并后的像素区域，搜索时优先扫这里。
     */
    public Rect hotRoi(String key, int screenW, int screenH) {
        if (key == null || screenW <= 0 || screenH <= 0 || !enabled()) return null;
        // 热度快扫子开关：只关「ROI 先扫」这段，负样本学习/阈值建议保留（A/B 分清贡献结构）
        if (!top.bogey.touch_tool.bean.save.setting.SettingSaver.IMAGE_LEARNER_HOTROI.get()) return null;
        // 必须走 getData（懒加载）：进程重启后学习数据在 prefs 里，直接读 dataCache
        // 会拿不到，导致重启后第一轮全部跳过热度快扫、退化成全图扫描
        TplData data = getData(key);
        if (data == null) return null;

        // data.rects 会被并行识图的 recordHit 在 dataLock 内增删，
        // 这里必须先取快照再遍历，否则并发遍历抛 ConcurrentModificationException
        java.util.List<int[]> rectsSnapshot;
        synchronized (dataLock) {
            rectsSnapshot = new java.util.ArrayList<>(data.rects);
        }

        // ①多位置记忆精准快扫区：每个槽位矩形外扩 50%（至少 2% 屏幕边长），
        // 多槽位合并成包围盒——但包围盒超过 30% 屏幕面积说明记忆位置分散，
        // 合并区已接近全图失去快扫意义，此时只取命中次数最高的槽位。
        // 进程重启后第一轮就有精准快扫区（随 TplData 持久化）
        if (!rectsSnapshot.isEmpty()) {
            Rect merged = null, bestRect = null;
            int bestCount = -1;
            for (int[] r : rectsSnapshot) {
                if (r.length < 5 || r[2] <= r[0] || r[3] <= r[1]) continue;
                Rect e = expandNormRect(r[0], r[1], r[2], r[3], screenW, screenH);
                if (e == null) continue;
                if (merged == null) merged = new Rect(e);
                else merged.union(e);
                if (r[4] > bestCount) {
                    bestCount = r[4];
                    bestRect = e;
                }
            }
            if (merged != null && bestRect != null) {
                if ((long) merged.width() * merged.height() <= 30L * screenW * screenH / 100) return merged;
                return bestRect;
            }
        }

        int total = 0, max = 0, maxX = -1, maxY = -1;
        for (int y = 0; y < GRID_H; y++) {
            for (int x = 0; x < GRID_W; x++) {
                int c = data.grid[y * GRID_W + x];
                total += c;
                if (c > max) {
                    max = c;
                    maxX = x;
                    maxY = y;
                }
            }
        }
        // 过线条件放宽（优化③）：原 total≥5/max≥3 要连续命中好几轮才产出 ROI，
        // 冷启动期（界面刚打开/学习器重启后）迟迟过不了线，分支白白跌全图扫描。
        // total≥3/max≥2 让第二轮命中就能享受快扫；万一 ROI 焦点漂移，
        // 快扫未中后仍会走动态 ROI/全图兜底，不会漏识别
        if (total < 3 || max < 2 || maxX < 0) return null;

        int x0 = GRID_W, y0 = GRID_H, x1 = -1, y1 = -1;
        for (int y = 0; y < GRID_H; y++) {
            for (int x = 0; x < GRID_W; x++) {
                if (data.grid[y * GRID_W + x] >= max / 2) {
                    x0 = Math.min(x0, x);
                    y0 = Math.min(y0, y);
                    x1 = Math.max(x1, x);
                    y1 = Math.max(y1, y);
                }
            }
        }
        // 外扩一格余量，再转回像素坐标
        x0 = Math.max(0, x0 - 1) * screenW / GRID_W;
        y0 = Math.max(0, y0 - 1) * screenH / GRID_H;
        x1 = Math.min(GRID_W, x1 + 2) * screenW / GRID_W;
        y1 = Math.min(GRID_H, y1 + 2) * screenH / GRID_H;
        if (x1 <= x0 || y1 <= y0) return null;
        return new Rect(x0, y0, x1, y1);
    }

    private void decay(TplData data) {
        for (int i = 0; i < data.grid.length; i++) data.grid[i] /= 2;
    }

    /** 归一化矩形（×10000）转像素坐标并外扩 50%（至少 2% 屏幕边），无效返回 null */
    private Rect expandNormRect(int x0, int y0, int x1, int y1, int screenW, int screenH) {
        int w = x1 - x0, h = y1 - y0;
        if (w <= 0 || h <= 0) return null;
        int mx = Math.max(screenW / 50, w / 2);
        int my = Math.max(screenH / 50, h / 2);
        int px0 = Math.max(0, x0 * screenW / 10000 - mx);
        int py0 = Math.max(0, y0 * screenH / 10000 - my);
        int px1 = Math.min(screenW, x1 * screenW / 10000 + mx);
        int py1 = Math.min(screenH, y1 * screenH / 10000 + my);
        if (px1 <= px0 || py1 <= py0) return null;
        return new Rect(px0, py0, px1, py1);
    }

    // ---------------- Q1：负样本抑制 ----------------

    /**
     * 识别超时失败后的自动学习（优化①：异步执行）。
     * 实际学习在 learner-async 单线程上做：全图重扫 + NCC 去重 + PNG 编码都不便宜，
     * 识别线程上同步做会拖慢失败分支。frame 引用安全：识图帧是共享位图，按纪律不 recycle。
     */
    public void recordFailure(String key, Bitmap frame, Bitmap template, Rect area, int similarity, int speed, boolean canny) {
        if (key == null || frame == null || frame.isRecycled() || template == null || !enabled()) return;
        try {
            learnerService.execute(() -> doRecordFailure(key, frame, template, area, similarity, speed, canny));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void doRecordFailure(String key, Bitmap frame, Bitmap template, Rect area, int similarity, int speed, boolean canny) {
        if (frame.isRecycled()) return;
        int low = Math.max(1, similarity - 15);
        if (speed == DisplayUtil.FEATURE_MATCH_SPEED) speed = 0;
        List<MatchResult> candidates = DisplayUtil.matchAllTemplate(frame, template, area, low, speed, canny);
        if (candidates == null || candidates.isEmpty()) return;
        MatchResult best = candidates.get(candidates.size() - 1);

        Bitmap crop = DisplayUtil.safeClipBitmap(frame, best.area.left, best.area.top, best.area.width(), best.area.height());
        if (crop == null || crop.getWidth() < 8 || crop.getHeight() < 8) return;
        Bitmap small = DisplayUtil.createScaledBitmap(crop, COMPARE_SIZE, COMPARE_SIZE);
        // createScaledBitmap 对同尺寸返回原图本身，回收会连带废掉 small（同尺寸 24×24 模板必崩）
        if (small != crop) crop.recycle();
        if (small == null) return;
        submitNegative(key, small, template);
    }

    /**
     * 失败学习零重扫版（增强①）：识图卡失败轮已通过 DisplayUtil.takeBestRejected()
     * 拿到本轮「分数最高但低于阈值」的落选候选，直接裁剪该区域做负样本——
     * 后台不再为定位干扰重扫一遍全图（原路径的白吃 CPU 是并行识图抢核来源之一）。
     * frame 引用安全：识图帧是共享位图，按纪律不 recycle。
     */
    public void recordFailureCandidate(String key, Bitmap frame, Bitmap template, Rect nearMiss) {
        if (key == null || frame == null || frame.isRecycled() || nearMiss == null || nearMiss.isEmpty() || !enabled()) return;
        try {
            learnerService.execute(() -> doRecordFailureCandidate(key, frame, template, nearMiss));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void doRecordFailureCandidate(String key, Bitmap frame, Bitmap template, Rect nearMiss) {
        if (frame.isRecycled()) return;
        Bitmap crop = DisplayUtil.safeClipBitmap(frame, nearMiss.left, nearMiss.top, nearMiss.width(), nearMiss.height());
        if (crop == null || crop.getWidth() < 8 || crop.getHeight() < 8) return;
        Bitmap small = DisplayUtil.createScaledBitmap(crop, COMPARE_SIZE, COMPARE_SIZE);
        // 同上：同尺寸返回原图，无条件 recycle 会连带废掉 small
        if (small != crop) crop.recycle();
        if (small == null) return;
        submitNegative(key, small, template);
    }

    /**
     * 负样本提交（共享尾段）：②冲突自检 → 锁外 NCC 去重 + ④过期清理 → 锁内写入落盘。
     * 重复干扰静默丢弃；与模板自身太像的候选拒绝入库（防误学真目标）。
     */
    private void submitNegative(String key, Bitmap small, Bitmap template) {
        // ②冲突自检：失败学习记的「最接近命中的落选者」存在把真目标低分截图
        // （半透明动画帧/截屏时机不对）误记为负样本的可能——入库会软降权真目标，
        // 极端时"这张卡再也识别不出来"。与模板缩略 NCC ≥ 0.90 即拒绝。
        // 误拒的代价只是少学一条干扰（廉价），误收的代价是识别点错位置（昂贵）
        if (template != null && !template.isRecycled()) {
            Bitmap tpl = DisplayUtil.createScaledBitmap(template, COMPARE_SIZE, COMPARE_SIZE);
            if (tpl != null) {
                double conflict = grayNcc(small, tpl);
                if (tpl != template) tpl.recycle();
                if (conflict >= NEGATIVE_TEMPLATE_CONFLICT) {
                    small.recycle();
                    Log.i("RecognitionLearner", "negative sample rejected (too similar to template): " + key);
                    return;
                }
            }
        }

        // 去重比较移出 dataLock（优化①）：原来持锁期间 decode 负样本 + 逐个 NCC，
        // 会阻塞其他并行分支的 recordHit/recordScore。解码缓存后比较在外、提交在内
        List<Bitmap> existing = getDecodedNegatives(key);
        if (existing != null) {
            for (Bitmap old : existing) {
                if (grayNcc(small, old) >= 0.92) {
                    small.recycle();
                    return;
                }
            }
        }

        synchronized (dataLock) {
            TplData data = getData(key);
            // 双重检查：拿到锁的间隙里可能已有另一条失败学习写入了相同干扰
            if (data.decodedNegatives != null) {
                for (Bitmap old : data.decodedNegatives) {
                    if (grayNcc(small, old) >= 0.92) {
                        small.recycle();
                        return;
                    }
                }
            }

            data.negatives.add(encode(small));
            data.negativeTs.add(System.currentTimeMillis());
            small.recycle();
            // ④负样本过期：入库时顺带清理，超 14 天自动淘汰；
            // ts==0 的旧版本数据年代不明，不参与过期，避免误删历史积累
            long now = System.currentTimeMillis();
            for (int i = data.negatives.size() - 1; i >= 0 && i < data.negativeTs.size(); i--) {
                long ts = data.negativeTs.get(i);
                if (ts > 0 && now - ts > NEGATIVE_TTL_MS) {
                    data.negatives.remove(i);
                    data.negativeTs.remove(i);
                    data.decodedNegatives = null;
                }
            }
            while (data.negatives.size() > MAX_NEGATIVES) {
                data.negatives.remove(0);
                if (!data.negativeTs.isEmpty()) data.negativeTs.remove(0);
            }
            data.decodedNegatives = null; // 负样本集合变了：解码缓存失效，下次访问重建
            save(key, data);
            Log.i("RecognitionLearner", "negative sample learned: " + key + " (" + data.negatives.size() + ")");
        }
    }

    /** 负样本解码缓存（优化②）：24×24 PNG 每 matchWithLearning 都 decode 5 张纯属重复劳动，
     *  解码结果缓存在 TplData（≤5 张 × 2KB 内存），集合变化时整体失效重建。
     *  ④过期清理顺带在此执行：即使长期没有新失败，旧干扰图到期也会停止参与降权。 */
    private List<Bitmap> getDecodedNegatives(String key) {
        synchronized (dataLock) {
            TplData data = getData(key);
            if (data == null || data.negatives.isEmpty()) return null;
            // ④过期清理：有过期项时先剔除（索引与 negativeTs 同步维护）
            long now = System.currentTimeMillis();
            boolean expired = false;
            for (int i = 0; i < data.negatives.size() && i < data.negativeTs.size(); i++) {
                long ts = data.negativeTs.get(i);
                if (ts > 0 && now - ts > NEGATIVE_TTL_MS) {
                    expired = true;
                    break;
                }
            }
            if (expired) {
                for (int i = data.negatives.size() - 1; i >= 0 && i < data.negativeTs.size(); i--) {
                    long ts = data.negativeTs.get(i);
                    if (ts > 0 && now - ts > NEGATIVE_TTL_MS) {
                        data.negatives.remove(i);
                        data.negativeTs.remove(i);
                    }
                }
                data.decodedNegatives = null;
                save(key, data);
            }
            if (data.negatives.isEmpty()) return null;
            if (data.decodedNegatives == null) {
                List<Bitmap> decoded = new ArrayList<>();
                for (String encoded : data.negatives) {
                    Bitmap bitmap = decode(encoded);
                    if (bitmap != null) decoded.add(bitmap);
                }
                data.decodedNegatives = decoded;
            }
            return data.decodedNegatives;
        }
    }

    // ---------------- 带学习的匹配入口 ----------------

    /**
     * 全图搜索 + 负样本降权选优。特征点引擎不支持多候选，直接走单结果匹配。
     * 返回的 MatchResult.value 保持原始分数，仅供阈值判定与 Q3 统计使用。
     */
    public MatchResult matchWithLearning(String key, Bitmap frame, Bitmap template, Rect area, int similarity, int speed, boolean canny) {
        if (frame == null || template == null) return null;
        if (speed == DisplayUtil.FEATURE_MATCH_SPEED || !enabled()) {
            // 开关关闭：无负样本裸匹配路径（与无学习数据的模板完全一致）
            return DisplayUtil.matchTemplateResult(frame, template, area, similarity, speed, canny);
        }

        // 快路径（第四轮 P0）：无负样本的模板（绝大多数）不需要候选池——
        // 原实现一律先以"相似度-15"跑全图 matchAllTemplate 多候选扫描（含 NMS+排序），
        // 然后把低于阈值的候选全部丢掉只取最高分，与单结果匹配答案相同却贵数倍。
        // 有负样本时才需要放宽阈值拿候选池做降权选优。
        // 懒加载：进程重启后 prefs 里的负样本立即可用，抑制不失效
        TplData precheck = key == null ? null : getData(key);
        if (precheck == null || precheck.negatives.isEmpty()) {
            return DisplayUtil.matchTemplateResult(frame, template, area, similarity, speed, canny);
        }

        // 阈值放宽 15 分拿候选池，交由负样本降权选出真目标
        int low = Math.max(1, similarity - 15);
        List<MatchResult> candidates = DisplayUtil.matchAllTemplate(frame, template, area, low, speed, canny);
        if (candidates == null || candidates.isEmpty()) return null;

        TplData data = precheck;
        if (data != null && !data.negatives.isEmpty()) {
            // 解码缓存（优化②）：直接拿 TplData 缓存的解码位图，不再每次匹配 decode 5 张 PNG。
            // 返回的是与 TplData 共享的缓存对象——调用后不许 recycle，缓存生命周期内一直复用
            List<Bitmap> negatives = getDecodedNegatives(key);
            if (negatives == null || negatives.isEmpty()) {
                return DisplayUtil.matchTemplateResult(frame, template, area, similarity, speed, canny);
            }
            MatchResult best = null;
            double bestScore = -1;
            for (MatchResult candidate : candidates) {
                if (candidate.value * 100 < similarity) continue;
                double score = candidate.value;
                for (Bitmap negative : negatives) {
                    if (similarToCandidate(frame, candidate.area, negative)) {
                        score -= NEGATIVE_PENALTY;
                        break;
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            // 所有候选都被降权但仍要选一个（不否决），退回最高原始分
            if (best == null) best = candidates.get(candidates.size() - 1);
            return best;
        }

        // 没有负样本：返回高于阈值的最高分候选
        for (int i = candidates.size() - 1; i >= 0; i--) {
            if (candidates.get(i).value * 100 >= similarity) return candidates.get(i);
        }
        return null;
    }

    /** 候选区域裁剪后与负样本做灰度 NCC 比较 */
    private boolean similarToCandidate(Bitmap frame, Rect area, Bitmap negative) {
        Bitmap crop = DisplayUtil.safeClipBitmap(frame, area.left, area.top, area.width(), area.height());
        if (crop == null) return false;
        Bitmap small = DisplayUtil.createScaledBitmap(crop, COMPARE_SIZE, COMPARE_SIZE);
        if (small != crop) crop.recycle();
        if (small == null) return false;
        Bitmap scaledNeg = negative.getWidth() == COMPARE_SIZE ? negative
                : DisplayUtil.createScaledBitmap(negative, COMPARE_SIZE, COMPARE_SIZE);
        double ncc = grayNcc(small, scaledNeg);
        if (scaledNeg != negative) scaledNeg.recycle();
        small.recycle();
        return ncc >= 0.90;
    }

    /** 灰度归一化互相关：-1~1，越接近 1 越相似 */
    private double grayNcc(Bitmap a, Bitmap b) {
        int w = Math.min(a.getWidth(), COMPARE_SIZE), h = Math.min(a.getHeight(), COMPARE_SIZE);
        if (w <= 0 || h <= 0) return 0;
        double[] ga = grayData(a, w, h);
        double[] gb = grayData(b, w, h);
        double ma = 0, mb = 0;
        for (int i = 0; i < ga.length; i++) {
            ma += ga[i];
            mb += gb[i];
        }
        ma /= ga.length;
        mb /= ga.length;
        double num = 0, da = 0, db = 0;
        for (int i = 0; i < ga.length; i++) {
            num += (ga[i] - ma) * (gb[i] - mb);
            da += (ga[i] - ma) * (ga[i] - ma);
            db += (gb[i] - mb) * (gb[i] - mb);
        }
        if (da <= 0 || db <= 0) return 0;
        return num / Math.sqrt(da * db);
    }

    private double[] grayData(Bitmap bitmap, int w, int h) {
        double[] gray = new double[w * h];
        int bw = bitmap.getWidth(), bh = bitmap.getHeight();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int pixel = bitmap.getPixel(x * bw / w, y * bh / h);
                gray[y * w + x] = 0.299 * ((pixel >> 16) & 0xFF) + 0.587 * ((pixel >> 8) & 0xFF) + 0.114 * (pixel & 0xFF);
            }
        }
        return gray;
    }

    // ---------------- 持久化 ----------------

    private String encode(Bitmap bitmap) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP);
    }

    private Bitmap decode(String encoded) {
        try {
            byte[] bytes = Base64.decode(encoded, Base64.NO_WRAP);
            return android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception e) {
            return null;
        }
    }

    private TplData getData(String key) {
        TplData data = dataCache.get(key);
        if (data != null) {
            trackLru(key);
            return data;
        }
        String json = prefs.getString("tpl_" + key, null);
        data = json != null ? gson.fromJson(json, TplData.class) : new TplData();
        if (data == null) data = new TplData();
        if (data.grid == null || data.grid.length != GRID_W * GRID_H) data.grid = new int[GRID_W * GRID_H];
        if (data.scores == null) data.scores = new ArrayList<>();
        if (data.negatives == null) data.negatives = new ArrayList<>();
        // ④时间戳补齐：旧版本负样本没有时间戳，补 0（年代不明不参与过期）
        if (data.negativeTs == null) data.negativeTs = new ArrayList<>();
        while (data.negativeTs.size() < data.negatives.size()) data.negativeTs.add(0L);
        while (data.negativeTs.size() > data.negatives.size()) data.negativeTs.remove(data.negativeTs.size() - 1);
        // ①位置槽位补齐 + 旧版 lastRect 只读迁移
        if (data.rects == null) data.rects = new ArrayList<>();
        if (data.rects.isEmpty() && data.lastRect != null && data.lastRect.length == 4
                && data.lastRect[2] > data.lastRect[0] && data.lastRect[3] > data.lastRect[1]) {
            data.rects.add(new int[]{data.lastRect[0], data.lastRect[1], data.lastRect[2], data.lastRect[3], 1});
        }
        if (data.lastRect == null || data.lastRect.length != 4) data.lastRect = new int[4];
        if (dataCache.size() > 128) evictLru();
        dataCache.put(key, data);
        trackLru(key);
        return data;
    }

    /** LRU 淘汰（优化⑤）：原实现超 128 全清——并行识图 10 分支 × 多模板一次就能触发，
     *  清完紧接着全部冷启动重读 prefs。改逐出最旧访问的条目；
     *  被逐出条目若有未落盘的脏数据，先同步写盘再逐出，避免缓存里的修改丢失 */
    private void evictLru() {
        synchronized (dataLock) {
            while (dataCache.size() > 128) {
                String eldest = lruOrder.pollFirst();
                if (eldest == null) break;
                TplData removed = dataCache.remove(eldest);
                if (removed != null && pendingSaves.remove(eldest)) {
                    prefs.edit().putString("tpl_" + eldest, gson.toJson(removed)).apply();
                }
            }
        }
    }

    /** dataCache 访问顺序维护：每次getData 记录一次，淘汰时取队头（最久未访问） */
    private void trackLru(String key) {
        synchronized (dataLock) {
            lruOrder.remove(key);
            lruOrder.addLast(key);
        }
    }

    private void save(String key, TplData data) {
        // 节流落盘：只做脏标记，500ms 内的连续命中合并成一次 Gson 序列化 + 写盘
        pendingSaves.add(key);
        saveHandler.removeCallbacks(saveTask);
        saveHandler.postDelayed(saveTask, 500);
    }

    /** 单张模板的学习数据 */
    private static class TplData {
        int[] grid = new int[GRID_W * GRID_H];
        List<Integer> scores = new ArrayList<>();
        List<String> negatives = new ArrayList<>();
        // ④负样本时间戳（与 negatives 一一对应）：超 NEGATIVE_TTL_MS 自动淘汰。
        // 0 表示旧版本数据年代不明，不参与过期，避免误删历史积累
        List<Long> negativeTs = new ArrayList<>();
        // ①多位置记忆：最近命中的矩形槽位（最多 MAX_HIT_RECTS 个），每槽
        // [x0,y0,x1,y1,命中次数]，坐标屏幕归一化 ×10000，随 TplData 走 Gson 落盘
        List<int[]> rects = new ArrayList<>();
        // 旧版单矩形（只读迁移用）：升级后首访问并入 rects，此后不再写入
        int[] lastRect = new int[4];
        // 负样本解码缓存（优化②，transient 不参与 Gson 序列化）：
        // 集合变化时置 null，下次访问重建；缓存位图与调用方共享，不许 recycle
        transient List<Bitmap> decodedNegatives;
    }
}
