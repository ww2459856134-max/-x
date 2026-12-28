#ifndef NATIVE_LIB
#define NATIVE_LIB

#include <jni.h>
#include <string>
#include <algorithm>
#include <cstring>

#include "native-lib.h"
#include "logging.h"
#include "opencv2/core/ocl.hpp"

#include <atomic>
#include <mutex>
#include <map>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)

#include <arm_neon.h>

#define USE_NEON 1
#else
#define USE_NEON 0
#endif

using namespace std;
using namespace cv;

thread_local RawBitmapOverride g_rawBitmapOverride;


// ---- 同帧缩图缓存（金字塔粗筛提速）：镜像共享批次帧下多个分支拿到同一帧，
// 各自做 1/K 整屏 INTER_AREA 缩放是重复劳动；以 Java 侧帧令牌（frameToken，同令牌⇒同内容）
// 为键缓存缩图，同批分支只算一次。容量 8 环形替换（键含 K 后自动档同帧可能同时存在
// 1/8 与 1/4 两种缩图，4 槽不够）。令牌 0（非共享帧来源：副本池副本/heartBitmap 复用
// 擦写实例）绝不缓存，防脏缓存。
// 键含灰度标志与金字塔档位 K：灰度/彩色两引擎缩图通道数不同、不同 K 缩放倍率不同，
// 任何一项不同都不能混用（否则粗筛在错配尺度上跑出垃圾候选 → 静默漏判）。
static std::mutex g_frameSmallMutex;
struct FrameSmallCacheEntry {
    long token = 0;
    int w = 0, h = 0;
    bool gray = false;
    int k = 0;
    Mat small;
};
static FrameSmallCacheEntry g_frameSmallCache[8];
static int g_frameSmallCursor = 0;

static Mat *lookupFrameSmall(long token, int w, int h, bool gray, int k) {
    lock_guard<mutex> lk(g_frameSmallMutex);
    for (auto &e : g_frameSmallCache) {
        if (e.token == token && e.w == w && e.h == h && e.gray == gray && e.k == k && !e.small.empty()) return &e.small;
    }
    return nullptr;
}

static void storeFrameSmall(long token, int w, int h, bool gray, int k, const Mat &small) {
    if (small.empty()) return;
    lock_guard<mutex> lk(g_frameSmallMutex);
    FrameSmallCacheEntry &e = g_frameSmallCache[g_frameSmallCursor];
    g_frameSmallCursor = (g_frameSmallCursor + 1) % 8;
    e.token = token; e.w = w; e.h = h; e.gray = gray; e.k = k;
    e.small = small; // Mat 引用计数浅拷贝，缩图只读匹配无竞争
}

static jobject createMatchResult(JNIEnv *env, jdouble value, jint x, jint y, jint width, jint height) {
    auto resultClass = (jclass) env->FindClass("top/bogey/touch_tool/utils/MatchResult");
    jmethodID mid = env->GetMethodID(resultClass, "<init>", "(DIIII)V");
    jobject result = env->NewObject(resultClass, mid, value, x, y, width, height);
    return result;
}

static void downsampleIfNeeded(Mat &src, Mat &tmp, int scale) {
    if (scale > 1) {
        double factor = 1.0 / scale;
        resize(src, src, Size(), factor, factor, INTER_AREA);
        resize(tmp, tmp, Size(), factor, factor, INTER_AREA);
    }
}

// 灰度引擎（图片识别1）：已是单通道则跳过，避免对灰度图重复 cvtColor 报错
static void toGrayIfNeeded(Mat &m) {
    if (m.channels() == 3) cvtColor(m, m, COLOR_BGR2GRAY);
}

// 自动 Canny（算法优化 #1）：固定 50/150 对暗色截图边缘提取退化。
// 经典做法：按灰度中位数取双阈值（median ± 0.33σ），亮图/暗图都自适应；
// 输入须为 CV_8UC1 且连续。
static void autoCanny(Mat &gray, Mat &out) {
    CV_Assert(gray.type() == CV_8UC1);
    Mat sample = gray.isContinuous() ? gray : gray.clone();
    int total = sample.rows * sample.cols;
    if (total < 256) { Canny(sample, out, 50, 150); return; }
    std::vector<uchar> buf;
    buf.reserve(total);
    for (int y = 0; y < sample.rows; ++y) {
        const uchar *row = sample.ptr<uchar>(y);
        buf.insert(buf.end(), row, row + sample.cols);
    }
    std::nth_element(buf.begin(), buf.begin() + total / 2, buf.end());
    double med = buf[total / 2];
    int lo = cvRound(std::max(0.0, (1 - 0.33) * med));
    int hi = cvRound(std::min(255.0, (1 + 0.33) * med));
    if (hi <= lo) hi = lo + 1;
    Canny(gray, out, lo, hi);
}

// 自动蒙版（工业梯度蒙版方案）：Sobel 梯度强度保留高对比特征区域，
// 剔除低对比/易变区域（动画、滚动数字、半透明背景）。
// 覆盖率异常（<8% 特征过少 / >92% 蒙版无效）时返回空 Mat，回退无蒙版匹配。
static Mat buildAutoMask(const Mat &tmp) {
    Mat gray;
    if (tmp.channels() == 3) cvtColor(tmp, gray, COLOR_BGR2GRAY);
    else gray = tmp.clone();
    if (gray.cols < 8 || gray.rows < 8) return Mat();
    Mat sx, sy, mag;
    Sobel(gray, sx, CV_32F, 1, 0, 3);
    Sobel(gray, sy, CV_32F, 0, 1, 3);
    magnitude(sx, sy, mag);
    // Otsu 自适应阈值（算法优化 #3）：固定阈值 30 对暗色/低对比模板会整幅失效，
    // Otsu 按模板自身梯度分布自动分离"特征区/平坦区"，明暗模板都稳定
    Mat mag8;
    normalize(mag, mag8, 0, 255, NORM_MINMAX);
    mag8.convertTo(mag8, CV_8U);
    Mat mask;
    threshold(mag8, mask, 0, 255, THRESH_BINARY | THRESH_OTSU);
    morphologyEx(mask, mask, MORPH_CLOSE, getStructuringElement(MORPH_RECT, Size(3, 3)));
    int nz = countNonZero(mask);
    double ratio = (double) nz / (double) (mask.rows * mask.cols);
    if (ratio < 0.08 || ratio > 0.92) return Mat();
    return mask;
}

// 模板缓存条目（性能优化 #1）：模板跨帧不变，其派生物（灰度版/自动蒙版/ORB特征）
// 只需生成一次，供每次匹配直接复用。屏幕图每帧变化不缓存。
struct TplEntry {
    Mat bgr;                  // 原色模板（非灰度精匹配 / canny 分支用）
    Mat gray;                 // 灰度模板（灰度引擎精匹配 / ORB 输入）
    Mat mask;                 // 自动蒙版（可能为空 = 放弃蒙版）
    vector<KeyPoint> kps;     // ORB 模板特征点
    Mat desc;                 // ORB 模板描述子
    // 金字塔粗筛的模板缩图缓存（性能优化 #3 续）：键 = K*2+gray（K 与通道都必须区分），
    // 同模板多分支/多候选轮只 resize 一次。entry 可能被多分支并发读，插入走互斥
    std::map<int, Mat> smallByK;
    std::mutex smallMutex;
};

// 取模板 1/K 缩图：TplEntry 存在时缓存进条目（键 = K*2+gray，K 与通道都必须区分），
// 否则现场生成一次性缩图不缓存（thread_local 各线程独立，避免并发覆盖）。
// 惰性生成：第一个用到的分支付 resize，后续直取；条目内引用不失效（map 只增不删）
static const Mat &getTemplateSmall(TplEntry *entry, const Mat &tmp, int K, bool gray) {
    static thread_local Mat oneShot;
    if (entry == nullptr) {
        resize(tmp, oneShot, Size(), 1.0 / K, 1.0 / K, INTER_AREA);
        return oneShot;
    }
    int key = K * 2 + (gray ? 1 : 0);
    {
        lock_guard<mutex> lk(entry->smallMutex);
        auto it = entry->smallByK.find(key);
        if (it != entry->smallByK.end() && !it->second.empty()) return it->second;
    }
    Mat small;
    resize(tmp, small, Size(), 1.0 / K, 1.0 / K, INTER_AREA);
    lock_guard<mutex> lk(entry->smallMutex);
    return entry->smallByK.emplace(key, small).first->second;
}

static float calculateIoU(const Rect &a, const Rect &b) {
    int inner_x1 = max(a.x, b.x);
    int inner_y1 = max(a.y, b.y);
    int inner_x2 = min(a.x + a.width, b.x + b.width);
    int inner_y2 = min(a.y + a.height, b.y + b.height);

    int inner_w = max(0, inner_x2 - inner_x1);
    int inner_h = max(0, inner_y2 - inner_y1);

    int inner_area = inner_w * inner_h;
    int all_area = a.area() + b.area() - inner_area;
    return inner_area * 1.0f / all_area;
}

static float calculateBoxScore(const vector<Point> &contour, const Mat &probMap, const Mat &binary) {
    float min_x = contour[0].x, max_x = contour[0].x;
    float min_y = contour[0].y, max_y = contour[0].y;
    for (const auto &pt: contour) {
        min_x = min(min_x, static_cast<float>(pt.x));
        max_x = max(max_x, static_cast<float>(pt.x));
        min_y = min(min_y, static_cast<float>(pt.y));
        max_y = max(max_y, static_cast<float>(pt.y));
    }

    int x_start = max(0, static_cast<int>(min_x));
    int x_end = min(probMap.cols - 1, static_cast<int>(max_x));
    int y_start = max(0, static_cast<int>(min_y));
    int y_end = min(probMap.rows - 1, static_cast<int>(max_y));

    float box_score = 0.0f;
    int count = 0;
    for (int py = y_start; py <= y_end; ++py) {
        const float *prob_ptr = probMap.ptr<float>(py);
        const uchar *bin_ptr = binary.ptr<uchar>(py);
        for (int px = x_start; px <= x_end; ++px) {
            if (bin_ptr[px] > 0) {
                box_score += prob_ptr[px];
                ++count;
            }
        }
    }

    return (count > 0) ? (box_score / count) : 0.0f;
}

#ifdef USE_NEON

static void ArgmaxNeon8(const float *__restrict__ data, int size, int &max_idx, float &max_val) {
    if (size < 16) {
        max_idx = 0;
        max_val = data[0];
        for (int i = 1; i < size; ++i) {
            if (data[i] > max_val) {
                max_val = data[i];
                max_idx = i;
            }
        }
        return;
    }

    float32x4_t v_max = vld1q_f32(data);
    int32x4_t v_idx = {0, 1, 2, 3};
    int32x4_t v_max_idx = v_idx;
    const int32x4_t v_four = vdupq_n_s32(4);

    int i = 4;
    for (; i + 4 <= size; i += 4) {
        float32x4_t v_curr = vld1q_f32(data + i);
        v_idx = vaddq_s32(v_idx, v_four);

        uint32x4_t cmp = vcgtq_f32(v_curr, v_max);
        v_max = vbslq_f32(cmp, v_curr, v_max);
        v_max_idx = vbslq_s32(cmp, v_idx, v_max_idx);
    }

    float max_vals[4];
    int32_t max_idxs[4];
    vst1q_f32(max_vals, v_max);
    vst1q_s32(max_idxs, v_max_idx);

    max_val = max_vals[0];
    max_idx = max_idxs[0];
    for (int j = 1; j < 4; ++j) {
        if (max_vals[j] > max_val) {
            max_val = max_vals[j];
            max_idx = max_idxs[j];
        }
    }

    for (; i < size; ++i) {
        if (data[i] > max_val) {
            max_val = data[i];
            max_idx = i;
        }
    }
}

#endif

struct OcrRecInput {
    vector<float> input;
    int index;
    float x;
    float y;
    int left;
    int top;
    int right;
    int bottom;
};

// 对指定区域做一次精确匹配（可带 Canny 预处理），返回原图坐标系下的最佳命中
struct BestMatch {
    double score;
    int x, y, w, h;
};

// GPU 加速（毫秒级识图方案 #3）：运行时基准探测 OpenCL 是否真正更快，快才启用；
// 只用于大图匹配（粗筛/全图），小邻域、并行候选、蒙版匹配保持 CPU，避免冲突
static bool probeGpu() {
    try {
        if (!cv::ocl::haveOpenCL()) return false;
        cv::ocl::setUseOpenCL(true);
        Mat a(256, 256, CV_8UC1), b(40, 40, CV_8UC1);
        randu(a, Scalar::all(0), Scalar::all(255));
        randu(b, Scalar::all(0), Scalar::all(255));
        double t0 = (double) getTickCount();
        UMat ua, ub, ur;
        a.copyTo(ua);
        b.copyTo(ub);
        matchTemplate(ua, ub, ur, TM_CCOEFF_NORMED);
        double gpuTime = ((double) getTickCount() - t0) / getTickFrequency();
        double t1 = (double) getTickCount();
        Mat mr;
        matchTemplate(a, b, mr, TM_CCOEFF_NORMED);
        double cpuTime = ((double) getTickCount() - t1) / getTickFrequency();
        return gpuTime > 0 && gpuTime < cpuTime * 0.8;
    } catch (...) {
        cv::ocl::setUseOpenCL(false);
        return false;
    }
}

// GPU 探测状态缓存：-1 未探测，0 = CPU，1 = GPU（探测可能上百 ms，支持预热）
static std::atomic<int> g_gpuState{-1};
// GPU 模式（设置页可调）：0=自动（基准探测快才用）/ 1=强制开（有 OpenCL 就用，跳过基准）/ 2=强制关
static std::atomic<int> g_gpuMode{0};
// GPU 运行时失败计数（修复 #6）：全帧 UMat 拷贝开销大，若 GPU 匹配连续失败
// 说明该设备 GPU 路径不可靠，本进程内永久禁用，避免反复"拷贝+异常回退"白耗时
static std::atomic<int> g_gpuFailCount{0};

static bool gpuEnabled() {
    int m = g_gpuMode.load(std::memory_order_relaxed);
    if (m == 2) return false;
    if (g_gpuFailCount.load(std::memory_order_relaxed) >= 2) return false;
    int s = g_gpuState.load(std::memory_order_relaxed);
    if (s < 0) {
        if (m == 1) {
            // 强制开：跳过基准探测，有 OpenCL 就用（用户自担 GPU 慢的风险）
            s = cv::ocl::haveOpenCL() ? 1 : 0;
        } else {
            s = probeGpu() ? 1 : 0;
        }
        g_gpuState.store(s, std::memory_order_relaxed);
    }
    return s == 1;
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeWarmupGpu(JNIEnv *env, jclass clazz) {
    gpuEnabled();
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeSetGpuMode(JNIEnv *env, jclass clazz, jint mode) {
    g_gpuMode.store(mode, std::memory_order_relaxed);
}

extern "C" JNIEXPORT jint JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeGpuState(JNIEnv *env, jclass clazz) {
    // 只读状态不触发探测：-1 未探测 / 0 未启用 / 1 已启用
    return g_gpuState.load(std::memory_order_relaxed);
}

// 并行分块 matchTemplate（性能修复 #3/#5）：OpenCV 的 matchTemplate 全图匹配是单线程的，
// 全图粗筛/多目标匹配是识图耗时大头。按行切块并行匹配，每块上下各扩 (模板高-1) 行重叠，
// 保证块边界处的候选点不漏；各块结果写回对应区域，与全图单次匹配结果一致。
static void matchTemplateParallel(const Mat &a, const Mat &b, Mat &result) {
    int rw = a.rows - b.rows + 1;
    int cols = a.cols - b.cols + 1;
    int cores = getNumberOfCPUs();
    // 小图/模板占比大时并行不划算，退回单次匹配
    if (rw <= 0 || cols <= 0 || cores <= 1 || rw < 64 || a.total() < 250000) {
        matchTemplate(a, b, result, TM_CCOEFF_NORMED);
        return;
    }
    result.create(rw, cols, CV_32F);
    int nBlocks = min(cores * 2, max(2, rw / 48));
    int blockH = (rw + nBlocks - 1) / nBlocks;
    int overlap = b.rows - 1;
    cv::parallel_for_(Range(0, nBlocks), [&](const Range &r) {
        for (int i = r.start; i < r.end; i++) {
            int y0 = i * blockH;
            if (y0 >= rw) break;
            int y1 = min(rw, y0 + blockH);
            int a0 = max(0, y0 - overlap);
            int a1 = min(a.rows, y1 + overlap);
            Mat blk;
            matchTemplate(a(Rect(0, a0, a.cols, a1 - a0)), b, blk, TM_CCOEFF_NORMED);
            blk(Rect(0, y0 - a0, cols, y1 - y0)).copyTo(result(Rect(0, y0, cols, y1 - y0)));
        }
    });
}

static void matchTemplateCore(const Mat &a, const Mat &b, const Mat &mask, Mat &result) {
    // GPU 状态懒探测（可被 nativeWarmupGpu 提前预热，首匹配不再承担探测成本）
    if (gpuEnabled() && mask.empty() && a.total() > 300000) {
        try {
            UMat ua, ub, ur;
            a.copyTo(ua);
            b.copyTo(ub);
            matchTemplate(ua, ub, ur, TM_CCOEFF_NORMED);
            ur.copyTo(result);
            return;
        } catch (...) {
            // GPU 失败回退 CPU，并累计失败数：连续失败 2 次后本进程禁用 GPU 路径
            g_gpuFailCount.fetch_add(1, std::memory_order_relaxed);
        }
    }
    if (!mask.empty()) matchTemplate(a, b, result, TM_CCOEFF_NORMED, mask);
    else matchTemplate(a, b, result, TM_CCOEFF_NORMED);
}

static BestMatch matchRegionValue(const Mat &src, const Mat &tmp, bool canny, const Mat &mask = Mat()) {
    // 性能优化 #5：matchTemplate 只读输入，非 Canny 路径无需克隆——
    // 原先全图路径每次白做 12.8MB 屏幕图 memcpy；Canny 需要可写输出才克隆
    Mat a, b;
    if (canny) {
        a = src.clone();
        b = tmp.clone();
        toGrayIfNeeded(a);
        toGrayIfNeeded(b);
        autoCanny(a, a);
        autoCanny(b, b);
    } else {
        a = src;
        b = tmp;
    }
    Mat result;
    // 蒙版匹配：尺寸与通道匹配时启用（OpenCV 4.11 支持 TM_CCOEFF_NORMED + mask）
    bool useMask = !mask.empty() && mask.rows == b.rows && mask.cols == b.cols;
    if (useMask) {
        Mat m = mask;
        if (b.channels() == 3 && m.channels() == 1) cvtColor(m, m, COLOR_GRAY2BGR);
        matchTemplate(a, b, result, TM_CCOEFF_NORMED, m);
    } else {
        matchTemplateCore(a, b, mask, result);
    }
    double minValue = 0, maxValue = 0;
    Point minLoc, maxLoc;
    minMaxLoc(result, &minValue, &maxValue, &minLoc, &maxLoc);
    return {maxValue, maxLoc.x, maxLoc.y, b.cols, b.rows};
}

extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchTemplate(JNIEnv *env, jclass clazz, jobject bitmap, jobject temp, jint speed, jboolean canny, jboolean gray, jboolean automask, jint pyramidK, jlong frameToken, jlong cache) {
    int scale = speed;
    // 模板缓存（性能优化 #1）：模板派生物（灰度/蒙版/ORB）跨帧复用
    TplEntry *entry = cache ? reinterpret_cast<TplEntry *>(cache) : nullptr;

    // 两阶段匹配（加速档专用）：降采样粗定位 + 原图邻域精匹配，
    // 保留加速档的速度，同时把命中坐标恢复到像素级精度。
    // 转换顺序优化：直接从 RGBA 全帧降采样再转 BGR，粗筛转换量缩小 scale² 倍；
    // 灰度引擎（图片识别1）：降采样直出灰度，粗筛/精匹配全链单通道（约 3 倍提速）
    if (scale > 1) {
        double factor = 1.0 / scale;
        Mat srcSmall = bitmap_to_cv_mat_resized(env, bitmap, factor, gray ? COLOR_RGBA2GRAY : COLOR_RGBA2BGR);
        Mat tmpSmall = bitmap_to_cv_mat_resized(env, temp, factor, gray ? COLOR_RGBA2GRAY : COLOR_RGBA2BGR);
        if (srcSmall.empty() || tmpSmall.empty()
                || tmpSmall.cols > srcSmall.cols || tmpSmall.rows > srcSmall.rows) {
            return createMatchResult(env, 0, 0, 0, 0, 0);
        }

        if (canny) {
            toGrayIfNeeded(srcSmall);
            toGrayIfNeeded(tmpSmall);
            autoCanny(srcSmall, srcSmall);
            autoCanny(tmpSmall, tmpSmall);
        }

        Mat coarse;
        matchTemplateParallel(srcSmall, tmpSmall, coarse);
        double cMin = 0, cMax = 0;
        Point cMinLoc, cMaxLoc;
        minMaxLoc(coarse, &cMin, &cMax, &cMinLoc, &cMaxLoc);

        // 高置信早停（性能优化 #2）：粗筛分数 >= 0.95 时精匹配几乎不可能推翻结论，
        // 直接采用粗筛结果（坐标误差 ≤ scale 像素，高置信下可接受）
        if (cMax >= 0.95) {
            int tw0 = tmpSmall.cols * scale, th0 = tmpSmall.rows * scale;
            return createMatchResult(env, cMax, cMaxLoc.x * scale, cMaxLoc.y * scale, tw0, th0);
        }
        coarse.release();
        srcSmall.release();
        tmpSmall.release();

        // 精匹配阶段才取全帧（零拷贝包装转换，无全帧 memcpy）；模板从缓存取
        Mat src = bitmap_to_cv_mat(env, bitmap);
        Mat tmp;
        if (entry && !entry->gray.empty()) {
            tmp = gray ? entry->gray : entry->bgr;
        } else {
            tmp = bitmap_to_cv_mat(env, temp);
            if (gray) toGrayIfNeeded(tmp);
        }
        if (src.empty() || tmp.empty()) {
            return createMatchResult(env, 0, 0, 0, 0, 0);
        }
        if (gray) toGrayIfNeeded(src);
        // 自动蒙版：只在精匹配阶段启用（工业避坑指南：粗筛无蒙版提速，精匹配带蒙版防干扰）
        Mat fineMask = automask ? (entry ? entry->mask : buildAutoMask(tmp)) : Mat();

        int cx = cMaxLoc.x * scale;
        int cy = cMaxLoc.y * scale;
        int tw = tmp.cols;
        int th = tmp.rows;
        // 粗匹配有 ±scale 像素的不确定性，外扩两倍冗余后夹回图片边界
        int margin = scale * 2;
        int x0 = max(0, cx - margin);
        int y0 = max(0, cy - margin);
        int x1 = min(src.cols, cx + tw + margin);
        int y1 = min(src.rows, cy + th + margin);

        if (x1 - x0 >= tw && y1 - y0 >= th) {
            BestMatch r = matchRegionValue(src(Rect(x0, y0, x1 - x0, y1 - y0)), tmp, canny, fineMask);
            // 精匹配结果即为最终结果（相似度取原图尺度，更真实）
            return createMatchResult(env, r.score, r.x + x0, r.y + y0, tw, th);
        }

        // 邻域异常（理论上不会走到）退回粗匹配结果
        return createMatchResult(env, cMax, cx, cy, tw, th);
    }

    Mat src = bitmap_to_cv_mat(env, bitmap);
    Mat tmp;
    if (entry && !entry->gray.empty()) {
        tmp = gray ? entry->gray : entry->bgr;
    } else {
        tmp = bitmap_to_cv_mat(env, temp);
        if (gray) toGrayIfNeeded(tmp);
    }
    if (src.empty() || tmp.empty() || tmp.cols > src.cols || tmp.rows > src.rows) {
        return createMatchResult(env, 0, 0, 0, 0, 0);
    }
    if (gray) toGrayIfNeeded(src);

    // 金字塔粗筛（原图模式提速）：先在 1/K 缩小图上粗筛候选点，再回原图逐一精匹配；
    // 无候选或小图场景直接回退全图精确匹配，保证结果与直接全图匹配一致。
    // 档位由设置传入：0=自动（8 优先、模板缩后不足 12px 退 4、再退直扫），-1=禁用（全图直扫），
    // 4/8=强制档（仍保留缩后不足 12px 的护栏，防小模板在缩图上失真到认不出）
    int K;
    if (pyramidK == 0) {
        K = 8;
        if (tmp.cols / K < 12 || tmp.rows / K < 12) K = 4;
        if (tmp.cols / K < 12 || tmp.rows / K < 12) K = 0;
    } else if (pyramidK < 0) {
        K = 0;
    } else {
        K = pyramidK;
        if (tmp.cols / K < 12 || tmp.rows / K < 12) K = 0;
    }
    if (src.cols * src.rows < 400 * 400) K = 0;

    if (K > 0) {
        Mat srcSmall;
        // 同帧缩图缓存：共享批次帧（frameToken>0）下同批分支共用一份 1/K 缩图，
        // 只有第一个到的分支付 resize 成本，其余直取缓存（键含 K：不同分支档位不同不混用）
        Mat *cachedSmall = (frameToken != 0) ? lookupFrameSmall(frameToken, src.cols, src.rows, gray, K) : nullptr;
        if (cachedSmall != nullptr) {
            srcSmall = *cachedSmall;
        } else {
            resize(src, srcSmall, Size(), 1.0 / K, 1.0 / K, INTER_AREA);
            if (frameToken != 0) storeFrameSmall(frameToken, src.cols, src.rows, gray, K, srcSmall);
        }
        // 模板缩图缓存（进 TplEntry，按 K+通道区分）：同模板多分支只 resize 一次
        const Mat &tmpSmall = getTemplateSmall(entry, tmp, K, gray);

        Mat coarse;
        matchTemplateParallel(srcSmall, tmpSmall, coarse);

        struct Candidate { Point loc; float score; };
        vector<Candidate> all;
        for (int i = 0; i < coarse.rows; ++i) {
            auto *rowPtr = coarse.ptr<float>(i);
            for (int j = 0; j < coarse.cols; ++j) {
                if (rowPtr[j] >= 0.4f) all.push_back({Point(j, i), rowPtr[j]});
            }
        }

        // 按分数降序做 NMS（抑制半径取小模板的一半），最多留 8 个候选
        sort(all.begin(), all.end(), [](const Candidate &a, const Candidate &b) { return a.score > b.score; });
        int radius = max(2, min(tmpSmall.cols, tmpSmall.rows) / 2);
        vector<Candidate> kept;
        for (const auto &c : all) {
            bool suppressed = false;
            for (const auto &k : kept) {
                if (abs(k.loc.x - c.loc.x) < radius && abs(k.loc.y - c.loc.y) < radius) { suppressed = true; break; }
            }
            if (!suppressed) kept.push_back(c);
            if (kept.size() >= 8) break;
        }

        if (!kept.empty()) {
            // 候选精匹配阶段启用自动蒙版（防干扰，与加速档精匹配同策略）
            Mat fineMask = automask ? (entry ? entry->mask : buildAutoMask(tmp)) : Mat();
            // 性能优化 #3：候选精匹配多线程并行（通常 1~8 个候选，多核近似线性加速）
            vector<BestMatch> results(kept.size(), BestMatch{-1.0, 0, 0, tmp.cols, tmp.rows});
            cv::parallel_for_(Range(0, (int) kept.size()), [&](const Range &r) {
                for (int i = r.start; i < r.end; i++) {
                    int cx = kept[i].loc.x * K;
                    int cy = kept[i].loc.y * K;
                    int margin = K;
                    int x0 = max(0, cx - margin);
                    int y0 = max(0, cy - margin);
                    int x1 = min(src.cols, cx + tmp.cols + margin);
                    int y1 = min(src.rows, cy + tmp.rows + margin);
                    if (x1 - x0 < tmp.cols || y1 - y0 < tmp.rows) continue;
                    BestMatch m = matchRegionValue(src(Rect(x0, y0, x1 - x0, y1 - y0)), tmp, canny, fineMask);
                    m.x += x0;
                    m.y += y0;
                    results[i] = m;
                }
            });
            BestMatch best{-1.0, 0, 0, tmp.cols, tmp.rows};
            for (const auto &m : results) {
                if (m.score > best.score) best = m;
            }
            if (best.score >= 0) {
                return createMatchResult(env, best.score, best.x, best.y, best.w, best.h);
            }
        }
        // 粗筛无候选：回退全图精确匹配
    }

    BestMatch best = matchRegionValue(src, tmp, canny, automask ? (entry ? entry->mask : buildAutoMask(tmp)) : Mat());
    return createMatchResult(env, best.score, best.x, best.y, best.w, best.h);
}

// 特征点匹配公共管线（方案 #3）：检测器无关的 KNN→RANSAC→投影→相关匹配流程。
// normType/ratio 可参数化（算法优化 #2）：SIFT 用 NORM_L2 + 更严 ratio 0.7，
// 默认值保持 NORM_HAMMING/0.75（ORB/BRISK 行为不变）。返回真实相似度分数，失败返回 false
static bool featureMatchPipeline(const Mat &srcGray, const Mat &tmpGray,
                                 const vector<KeyPoint> &tmpKps, const Mat &tmpDesc,
                                 const Ptr<Feature2D> &srcDetector,
                                 double &outScore, Rect &outBox,
                                 int normType = NORM_HAMMING, float ratio = 0.75f) {
    vector<KeyPoint> srcKps;
    Mat srcDesc;
    srcDetector->detectAndCompute(srcGray, noArray(), srcKps, srcDesc);
    if (srcKps.size() < 8 || tmpKps.size() < 8 || tmpDesc.empty()) return false;

    BFMatcher matcher(normType);
    vector<vector<DMatch>> knn;
    matcher.knnMatch(tmpDesc, srcDesc, knn, 2);
    vector<DMatch> good;
    for (const auto &m: knn) {
        if (m.size() == 2 && m[0].distance < ratio * m[1].distance) good.push_back(m[0]);
    }
    if (good.size() < 6) return false;

    vector<Point2f> ptsTmp, ptsSrc;
    for (const auto &m: good) {
        ptsTmp.push_back(tmpKps[m.queryIdx].pt);
        ptsSrc.push_back(srcKps[m.trainIdx].pt);
    }
    Mat H = findHomography(ptsTmp, ptsSrc, RANSAC, 5.0);
    if (H.empty()) return false;

    // 模板四角映射回原图，得到目标包围盒
    vector<Point2f> corners = {
            Point2f(0, 0), Point2f((float) tmpGray.cols, 0),
            Point2f((float) tmpGray.cols, (float) tmpGray.rows), Point2f(0, (float) tmpGray.rows)
    };
    vector<Point2f> mapped;
    perspectiveTransform(corners, mapped, H);
    Rect box = boundingRect(mapped);
    box &= Rect(0, 0, srcGray.cols, srcGray.rows);
    if (box.width < 8 || box.height < 8) return false;

    // 模板按单应性投影到原图，与覆盖区域做一次相关匹配得到真实相似度。
    // 修复（审查#2）：原实现按全屏尺寸 warp 再只取 box 区域（1080p 全帧 warp 约 5~15ms）；
    // 现改为把平移量直接并进单应性矩阵（H' = T(-box) · H），输出 box 大小，数学结果等价，
    // warp 计算量从全屏降到 box 尺寸，特征档匹配明显提速
    Mat T = Mat::eye(3, 3, CV_64F);
    T.at<double>(0, 2) = -box.x;
    T.at<double>(1, 2) = -box.y;
    Mat H2 = T * H;
    Mat warped;
    warpPerspective(tmpGray, warped, H2, box.size());
    Mat result;
    matchTemplate(srcGray(box), warped, result, TM_CCOEFF_NORMED);
    double minValue = 0, maxValue = 0;
    Point minLoc, maxLoc;
    minMaxLoc(result, &minValue, &maxValue, &minLoc, &maxLoc);
    outScore = maxValue;
    outBox = box;
    return true;
}

// ORB 特征点匹配：对缩放、旋转、轻微形变鲁棒，用于会变形的目标；
// 相似度用「投影回原图后的相关匹配」计算，与像素匹配的分数量纲一致。
// 方案 #3 串联兜底：ORB（最快，但无尺度不变）分数不足时自动换 BRISK
// （有尺度不变性、精度高一档）再试一次，取两者更优结果。
extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchFeature(JNIEnv *env, jclass clazz, jobject bitmap, jobject temp, jlong cache) {
    Mat src = bitmap_to_cv_mat(env, bitmap);
    // 模板端（特征点+描述子）从缓存取（性能优化 #1）：省掉每帧重复的 detectAndCompute
    TplEntry *entry = cache ? reinterpret_cast<TplEntry *>(cache) : nullptr;
    Mat tmp;
    if (entry && !entry->gray.empty()) {
        tmp = entry->gray;
    } else {
        tmp = bitmap_to_cv_mat(env, temp);
        if (tmp.empty()) return createMatchResult(env, 0, 0, 0, 0, 0);
        cvtColor(tmp, tmp, COLOR_BGR2GRAY);
    }
    if (src.empty() || tmp.cols > src.cols || tmp.rows > src.rows || tmp.cols < 24 || tmp.rows < 24) {
        return createMatchResult(env, 0, 0, 0, 0, 0);
    }

    cvtColor(src, src, COLOR_BGR2GRAY);

    // 修复（审查#1）：缓存派生物用函数局部变量——原 static 变量会把第一个无缓存模板的
    // 特征永久泄漏给后续所有无缓存模板（跨模板串数据），且无锁并行下有数据竞争
    vector<KeyPoint> localKps;
    Mat localDesc;
    vector<KeyPoint> &tmpKps = (entry && !entry->kps.empty()) ? entry->kps : localKps;
    Mat &tmpDesc = (entry && !entry->desc.empty()) ? entry->desc : localDesc;

    double bestScore = -1.0;
    Rect bestBox;

    // 第一趟：ORB（模板端描述子走缓存，屏幕端每帧重提）
    {
        Ptr<ORB> orb = ORB::create(1000, 1.2f, 8, 31, 0, 2, ORB::HARRIS_SCORE, 31, 20);
        if (tmpKps.empty() || tmpDesc.empty()) {
            orb->detectAndCompute(tmp, noArray(),
                                  const_cast<vector<KeyPoint> &>(tmpKps), tmpDesc);
        }
        double s; Rect box;
        if (featureMatchPipeline(src, tmp, tmpKps, tmpDesc, orb, s, box) && s > bestScore) {
            bestScore = s;
            bestBox = box;
        }
    }

    // 第二趟兜底：ORB 分数不足（<0.6）时换 BRISK（带尺度不变性）再试
    if (bestScore < 0.6 && tmp.cols >= 24 && tmp.rows >= 24) {
        Ptr<BRISK> brisk = BRISK::create();
        vector<KeyPoint> tk; Mat td;
        brisk->detectAndCompute(tmp, noArray(), tk, td);
        double s; Rect box;
        if (featureMatchPipeline(src, tmp, tk, td, brisk, s, box) && s > bestScore) {
            bestScore = s;
            bestBox = box;
        }
    }

    // 第三趟兜底（算法优化 #2）：ORB/BRISK 都不足时换 SIFT——尺度/旋转/光照不变性最强，
    // 实测强缩放+旋转场景 ORB 0 匹配而 SIFT 仍有 11 个 RANSAC 内点。
    // 慢于 ORB，但只在两趟失败后触发，常规路径零开销
    if (bestScore < 0.6 && tmp.cols >= 24 && tmp.rows >= 24) {
        Ptr<SIFT> sift = SIFT::create(1000);
        vector<KeyPoint> tk; Mat td;
        sift->detectAndCompute(tmp, noArray(), tk, td);
        double s; Rect box;
        if (featureMatchPipeline(src, tmp, tk, td, sift, s, box, NORM_L2, 0.7f) && s > bestScore) {
            bestScore = s;
            bestBox = box;
        }
    }

    if (bestScore < 0) return createMatchResult(env, 0, 0, 0, 0, 0);
    return createMatchResult(env, bestScore, bestBox.x, bestBox.y, bestBox.width, bestBox.height);
}

// 模板预生成（性能优化 #1）：一次生成灰度版/自动蒙版/ORB特征，之后每次匹配直接复用
extern "C" JNIEXPORT jlong JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativePrepareTemplate(JNIEnv *env, jclass clazz, jobject temp) {
    Mat t = bitmap_to_cv_mat(env, temp);
    if (t.empty()) return 0;
    auto *e = new TplEntry();
    cvtColor(t, e->gray, COLOR_BGR2GRAY);
    e->bgr = t.clone();
    e->mask = buildAutoMask(t);
    if (e->gray.cols >= 24 && e->gray.rows >= 24) {
        Ptr<ORB> orb = ORB::create(1000, 1.2f, 8, 31, 0, 2, ORB::HARRIS_SCORE, 31, 20);
        orb->detectAndCompute(e->gray, noArray(), e->kps, e->desc);
    }
    return reinterpret_cast<jlong>(e);
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeReleaseTemplate(JNIEnv *env, jclass clazz, jlong cache) {
    if (cache) delete reinterpret_cast<TplEntry *>(cache);
}


// —— 内存诊断（_52）：识别缓存 Native 占用估算 ——

static inline jlong matBytes(const Mat &m) {
    return m.empty() ? 0 : (jlong) m.total() * m.elemSize();
}

/** 模板条目 Native 占用：返回 {条目字节(不含缩图), smallByK 缩图张数, 缩图字节}。
 *  条目含 bgr/gray/mask/desc + ORB 特征点（KeyPoint 24B/个 估算）。 */
extern "C" JNIEXPORT jlongArray JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeTemplateStats(JNIEnv *env, jclass clazz, jlong cache) {
    jlong out[3] = {0, 0, 0};
    if (cache) {
        auto *e = reinterpret_cast<TplEntry *>(cache);
        jlong bytes = matBytes(e->bgr) + matBytes(e->gray) + matBytes(e->mask) + matBytes(e->desc);
        bytes += (jlong) e->kps.size() * (jlong) sizeof(cv::KeyPoint);
        out[0] = bytes;
        {
            lock_guard<mutex> lk(e->smallMutex);
            out[1] = (jlong) e->smallByK.size();
            for (auto &kv : e->smallByK) out[2] += matBytes(kv.second);
        }
    }
    jlongArray arr = env->NewLongArray(3);
    env->SetLongArrayRegion(arr, 0, 3, out);
    return arr;
}

/** 帧缩图环形缓存（g_frameSmallCache，8 槽）：返回 {在用槽数, 占用字节}。 */
extern "C" JNIEXPORT jlongArray JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeFrameSmallStats(JNIEnv *env, jclass clazz) {
    jlong out[2] = {0, 0};
    lock_guard<mutex> lk(g_frameSmallMutex);
    for (auto &e : g_frameSmallCache) {
        if (!e.small.empty()) {
            out[0]++;
            out[1] += matBytes(e.small);
        }
    }
    jlongArray arr = env->NewLongArray(2);
    env->SetLongArrayRegion(arr, 0, 2, out);
    return arr;
}

extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchAllTemplate(JNIEnv *env, jclass clazz, jobject bitmap, jobject temp, jint similarity, jint speed, jboolean canny) {
    int scale = speed;

    Mat src = bitmap_to_cv_mat(env, bitmap);
    Mat tmp = bitmap_to_cv_mat(env, temp);

    jclass listCls = env->FindClass("java/util/ArrayList");
    jmethodID listInit = env->GetMethodID(listCls, "<init>", "()V");
    jobject listObj = env->NewObject(listCls, listInit);

    if (src.empty() || tmp.empty() || tmp.cols > src.cols || tmp.rows > src.rows) {
        return listObj;
    }

    downsampleIfNeeded(src, tmp, scale);

    if (canny) {
        cvtColor(src, src, COLOR_BGR2GRAY);
        cvtColor(tmp, tmp, COLOR_BGR2GRAY);
        autoCanny(src, src);
        autoCanny(tmp, tmp);
    }

    Mat result;
    matchTemplateParallel(src, tmp, result);

    jmethodID listAdd = env->GetMethodID(listCls, "add", "(Ljava/lang/Object;)Z");

    double threshold = clamp(100, 1, similarity) / 100.0;


    struct Candidate {
        Rect rect;
        float score;
    };

    vector<Candidate> candidates;
    for (int i = 0; i < result.rows; ++i) {
        auto *rowPtr = result.ptr<float>(i);
        for (int j = 0; j < result.cols; ++j) {
            if (rowPtr[j] >= threshold) {
                candidates.push_back({Rect(j, i, tmp.cols, tmp.rows), rowPtr[j]});
            }
        }
    }

    sort(candidates.begin(), candidates.end(), [](const Candidate &a, const Candidate &b) {
        return a.score > b.score;
    });

    vector<bool> suppressed(candidates.size(), false);
    const float iouThreshold = 0.5;
    const int maxCandidates = 100;
    int count = 0;

    for (int i = 0; i < candidates.size(); ++i) {
        if (suppressed[i]) continue;
        if (count >= maxCandidates) break;

        const auto &best = candidates[i];
        jobject item = createMatchResult(env, best.score, best.rect.x * scale, best.rect.y * scale, best.rect.width * scale, best.rect.height * scale);
        env->CallBooleanMethod(listObj, listAdd, item);
        env->DeleteLocalRef(item);

        count++;

        for (int j = i + 1; j < candidates.size(); ++j) {
            if (suppressed[j]) continue;

            const auto &curr = candidates[j];
            float iou = calculateIoU(best.rect, curr.rect);
            if (iou > iouThreshold) {
                suppressed[j] = true;
            }
        }
    }

    src.release();
    tmp.release();
    result.release();
    return listObj;
}

extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchColor(JNIEnv *env, jclass clazz, jobject bitmap, jintArray rgb, jint similarity) {
    Mat src = bitmap_to_cv_mat(env, bitmap);

    jclass listCls = env->FindClass("java/util/ArrayList");
    jmethodID listInit = env->GetMethodID(listCls, "<init>", "()V");
    jobject listObj = env->NewObject(listCls, listInit);

    if (src.empty()) return listObj;

    cvtColor(src, src, COLOR_BGR2HSV);
    GaussianBlur(src, src, Size(5, 5), 0);

    jint *rgbColor = env->GetIntArrayElements(rgb, JNI_FALSE);
    Mat bgr = Mat(1, 1, CV_8UC3, Vec3b(rgbColor[2], rgbColor[1], rgbColor[0]));
    Mat hsv;
    cvtColor(bgr, hsv, COLOR_BGR2HSV);
    Vec3b hsvColor = hsv.at<Vec3b>(0, 0);

    int similar = clamp(100, 1, similarity);
    double diff = 1 - (similar / 100.0);

    double tolH = 180 * diff;
    double tolSV = 255 * diff;

    double lowH = hsvColor[0] - tolH;
    double highH = hsvColor[0] + tolH;
    double lowS = max(0.0, hsvColor[1] - tolSV);
    double highS = min(255.0, hsvColor[1] + tolSV);
    double lowV = max(0.0, hsvColor[2] - tolSV);
    double highV = min(255.0, hsvColor[2] + tolSV);

    Mat mask;
    if (lowH >= 0 && highH <= 180) {
        inRange(src, Scalar(lowH, lowS, lowV), Scalar(highH, highS, highV), mask);
    } else {
        mask = Mat::zeros(src.size(), CV_8UC1);

        // 非环绕部分
        double nLowH = max(0.0, lowH);
        double nHighH = min(180.0, highH);
        if (nLowH < nHighH) {
            Mat temp;
            inRange(src, Scalar(nLowH, lowS, lowV), Scalar(nHighH, highS, highV), temp);
            mask |= temp;
        }

        // 环绕部分
        if (lowH < 0) {
            Mat temp;
            inRange(src, Scalar(180 + lowH, lowS, lowV), Scalar(180, highS, highV), temp);
            mask |= temp;
        }
        if (highH > 180) {
            Mat temp;
            inRange(src, Scalar(0, lowS, lowV), Scalar(highH - 180, highS, highV), temp);
            mask |= temp;
        }
    }

    Mat kernel = getStructuringElement(MORPH_RECT, Size(3, 3));
    morphologyEx(mask, mask, MORPH_OPEN, kernel);

    vector<vector<Point> > contours;
    findContours(mask, contours, RETR_EXTERNAL, CHAIN_APPROX_SIMPLE);

    jmethodID listAdd = env->GetMethodID(listCls, "add", "(Ljava/lang/Object;)Z");

    for (auto &contour: contours) {
        double area = contourArea(contour);
        if (area > 100) {
            Rect r = boundingRect(contour);
            jobject item = createMatchResult(env, area, r.x, r.y, r.width, r.height);
            env->CallBooleanMethod(listObj, listAdd, item);
            env->DeleteLocalRef(item);
        }
    }

    src.release();
    env->ReleaseIntArrayElements(rgb, rgbColor, 0);
    return listObj;
}

// 2265：主屏镜像原始 RGBA Image 直接找色（零 Image→Bitmap 拷贝）。
// 返回坐标相对 ROI；Java 侧负责偏移回整屏坐标。无结果返回空 ArrayList。
extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchColorRaw(
        JNIEnv *env, jclass clazz, jobject buffer, jint width, jint height,
        jint pixelStride, jint rowStride, jint left, jint top, jint right, jint bottom,
        jintArray rgb, jint similarity) {
    jclass listCls = env->FindClass("java/util/ArrayList");
    jmethodID listInit = env->GetMethodID(listCls, "<init>", "()V");
    jobject listObj = env->NewObject(listCls, listInit);
    if (buffer == nullptr || width <= 0 || height <= 0 || pixelStride != 4 || rowStride <= 0) return listObj;
    void *base = env->GetDirectBufferAddress(buffer);
    if (base == nullptr) return listObj;
    jlong capacity = env->GetDirectBufferCapacity(buffer);
    jlong need = (jlong) (height - 1) * rowStride + (jlong) (width - 1) * pixelStride + 4;
    if (capacity >= 0 && capacity < need) return listObj;
    left = max(0, min(left, width));
    top = max(0, min(top, height));
    right = max(left, min(right, width));
    bottom = max(top, min(bottom, height));
    if (right <= left || bottom <= top) return listObj;

    cv::Mat full(height, width, CV_8UC4, base, (size_t) rowStride);
    cv::Mat rgba = full(cv::Rect(left, top, right - left, bottom - top));
    Mat src;
    cvtColor(rgba, src, COLOR_RGBA2BGR);
    cvtColor(src, src, COLOR_BGR2HSV);
    GaussianBlur(src, src, Size(5, 5), 0);

    jint *rgbColor = env->GetIntArrayElements(rgb, JNI_FALSE);
    Mat bgr = Mat(1, 1, CV_8UC3, Vec3b(rgbColor[2], rgbColor[1], rgbColor[0]));
    Mat hsv;
    cvtColor(bgr, hsv, COLOR_BGR2HSV);
    Vec3b hsvColor = hsv.at<Vec3b>(0, 0);

    int similar = clamp(100, 1, similarity);
    double diff = 1 - (similar / 100.0);
    double tolH = 180 * diff;
    double tolSV = 255 * diff;
    double lowH = hsvColor[0] - tolH;
    double highH = hsvColor[0] + tolH;
    double lowS = max(0.0, hsvColor[1] - tolSV);
    double highS = min(255.0, hsvColor[1] + tolSV);
    double lowV = max(0.0, hsvColor[2] - tolSV);
    double highV = min(255.0, hsvColor[2] + tolSV);

    Mat mask;
    if (lowH >= 0 && highH <= 180) {
        inRange(src, Scalar(lowH, lowS, lowV), Scalar(highH, highS, highV), mask);
    } else {
        mask = Mat::zeros(src.size(), CV_8UC1);
        double nLowH = max(0.0, lowH);
        double nHighH = min(180.0, highH);
        if (nLowH < nHighH) {
            Mat temp;
            inRange(src, Scalar(nLowH, lowS, lowV), Scalar(nHighH, highS, highV), temp);
            mask |= temp;
        }
        if (lowH < 0) {
            Mat temp;
            inRange(src, Scalar(180 + lowH, lowS, lowV), Scalar(180, highS, highV), temp);
            mask |= temp;
        }
        if (highH > 180) {
            Mat temp;
            inRange(src, Scalar(0, lowS, lowV), Scalar(highH - 180, highS, highV), temp);
            mask |= temp;
        }
    }

    Mat kernel = getStructuringElement(MORPH_RECT, Size(3, 3));
    morphologyEx(mask, mask, MORPH_OPEN, kernel);
    vector<vector<Point> > contours;
    findContours(mask, contours, RETR_EXTERNAL, CHAIN_APPROX_SIMPLE);
    jmethodID listAdd = env->GetMethodID(listCls, "add", "(Ljava/lang/Object;)Z");
    for (auto &contour: contours) {
        double area = contourArea(contour);
        if (area > 100) {
            Rect r = boundingRect(contour);
            jobject item = createMatchResult(env, area, r.x, r.y, r.width, r.height);
            env->CallBooleanMethod(listObj, listAdd, item);
            env->DeleteLocalRef(item);
        }
    }
    src.release();
    env->ReleaseIntArrayElements(rgb, rgbColor, 0);
    return listObj;
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_top_bogey_touch_1tool_bean_save_model_OcrModel_detPostProcess(JNIEnv *env, jclass clazz, jobject bitmap, jfloatArray prob_map, jint width, jint height, jintArray widths, jfloatArray letter_box_info) {

    Mat src = bitmap_to_cv_mat(env, bitmap, COLOR_RGBA2RGB);

    vector<int> padWidths = jintarray_to_int_vector(env, widths);
    vector<float> letterBoxInfo = jfloatarray_to_float_vector(env, letter_box_info);

    jfloat *probMapPtr = env->GetFloatArrayElements(prob_map, JNI_FALSE);
    Mat probMap(height, width, CV_32FC1, probMapPtr);

    // 检测结果归一化
    double minVal, maxVal;
    minMaxLoc(probMap, &minVal, &maxVal);
    if (minVal < -0.5 || maxVal > 1.5) {
        exp(-probMap, probMap);
        probMap = 1.0 / (1.0 + probMap);
    }

    // 二值化
    Mat binary;
    threshold(probMap, binary, 0.1, 255, THRESH_BINARY);
    binary.convertTo(binary, CV_8U);

    // 获取外接矩形
    vector<vector<Point>> contours;
    findContours(binary, contours, RETR_EXTERNAL, CHAIN_APPROX_SIMPLE);

    vector<OcrRecInput> inputs;
    // 筛选
    for (auto &contour: contours) {
        if (contour.size() < 4 || contourArea(contour) < 4) continue;

        RotatedRect box = minAreaRect(contour);
        if (box.size.width < 1 || box.size.height < 1) continue;

        float score = calculateBoxScore(contour, probMap, binary);
        if (score < 0.3) continue;

        // unclip
        float area = box.size.width * box.size.height;
        float perimeter = 2 * (box.size.width + box.size.height);
        if (perimeter > 1e-6f) {
            float distance = area * 1.5f / perimeter;
            box.size.width += distance * 2.f;
            box.size.height += distance * 2.f;
        }

        box.center.x = (box.center.x - letterBoxInfo[1]) / letterBoxInfo[0];
        box.center.y = (box.center.y - letterBoxInfo[2]) / letterBoxInfo[0];
        box.size.width = box.size.width / letterBoxInfo[0];
        box.size.height = box.size.height / letterBoxInfo[0];
        if (box.size.width * box.size.height < 50) continue;
        LOGD("detPostProcess", "box: %.2f %.2f %.2f %.2f", box.center.x, box.center.y, box.size.width, box.size.height);

        Rect boundRect = box.boundingRect();
        int left = boundRect.x;
        int top = boundRect.y;
        int right = boundRect.x + boundRect.width;
        int bottom = boundRect.y + boundRect.height;
        LOGD("detPostProcess", "box: %d, %d, %d, %d", left, top, right, bottom);

        Point2f pts[4];
        box.points(pts);
        Point2f tl, tr, br, bl;

        sort(pts, pts + 4, [](const Point2f &a, const Point2f &b) {
            return a.y < b.y;
        });
        if (pts[0].x < pts[1].x) {
            tl = pts[0];
            tr = pts[1];
        } else {
            tl = pts[1];
            tr = pts[0];
        }

        if (pts[2].x < pts[3].x) {
            bl = pts[2];
            br = pts[3];
        } else {
            bl = pts[3];
            br = pts[2];
        }
        pts[0] = tl;
        pts[1] = tr;
        pts[2] = br;
        pts[3] = bl;

        float w = (norm(tr - tl) + norm(br - bl)) * 0.5f;
        float h = (norm(bl - tl) + norm(br - tr)) * 0.5f;

        int maxWidth = padWidths[padWidths.size() - 1];

        int cropHeight = 48;
        int cropWidth = clamp(static_cast<int>(w * cropHeight / h), 1, maxWidth);
        LOGD("detPostProcess", "cropWidth: %d, cropHeight: %d", cropWidth, cropHeight);

        Point2f dst[4] = {
                Point2f(0, 0),
                Point2f(cropWidth - 1, 0),
                Point2f(cropWidth - 1, cropHeight - 1),
                Point2f(0, cropHeight - 1)
        };
        Mat M = getPerspectiveTransform(pts, dst);

        Mat crop;
        warpPerspective(src, crop, M, Size(cropWidth, cropHeight), INTER_LINEAR, BORDER_REPLICATE);

        int index = padWidths.size() - 1;
        for (int i = 0; i < padWidths.size(); ++i) {
            if (cropWidth <= padWidths[i]) {
                index = i;
                break;
            }
        }
        int realWidth = padWidths[index];
        if (realWidth < cropWidth) continue;

        Mat pad(cropHeight, realWidth, CV_32FC3, Scalar(0, 0, 0));
        crop.convertTo(pad(Rect(0, 0, crop.cols, crop.rows)), CV_32FC3, 1.0 / 255);

        vector<float> input(realWidth * cropHeight * 3);
        memcpy(input.data(), pad.data, input.size() * sizeof(float));
        inputs.push_back({std::move(input), index, box.center.x, box.center.y, left, top, right, bottom});
    }

    jclass inputCls = env->FindClass("top/bogey/touch_tool/bean/save/model/OcrRecInput");
    jmethodID ctor = env->GetMethodID(inputCls, "<init>", "([FIFFIIII)V");

    jobjectArray result = env->NewObjectArray(inputs.size(), inputCls, nullptr);

    for (int i = 0; i < inputs.size(); ++i) {
        OcrRecInput &input = inputs[i];

        jfloatArray inputData = cpp_array_to_jfloatarray(env, input.input.data(), input.input.size());
        jobject item = env->NewObject(inputCls, ctor, inputData, input.index, input.x, input.y, input.left, input.top, input.right, input.bottom);
        env->SetObjectArrayElement(result, i, item);

        env->DeleteLocalRef(item);
        env->DeleteLocalRef(inputData);
    }

    env->ReleaseFloatArrayElements(prob_map, probMapPtr, JNI_ABORT);
    return result;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_bean_save_model_OcrModel_recPostProcess(JNIEnv *env, jclass clazz, jfloatArray output, jint num_classes, jint time_step) {
    vector<float> logits = jfloatarray_to_float_vector(env, output);
    float *logits_ptr = logits.data();

    vector<int> indices;

    float total_confidence = 0.0f;
    int char_count = 0;
    int prev_index = 0;

    for (int t = 0; t < time_step; ++t) {
        const float *step_logits = logits_ptr + t * num_classes;

        if (t + 1 < time_step) {
            __builtin_prefetch(logits_ptr + (t + 1) * num_classes, 0, 0);
        }

        int max_index = 0;
        float max_value = 0.0f;

#if USE_NEON
        ArgmaxNeon8(step_logits, num_classes, max_index, max_value);
#else
        max_value = step_logits[0];
        for (int c = 1; c < num_classes; ++c) {
            if (step_logits[c] > max_value) {
                max_value = step_logits[c];
                max_index = c;
            }
        }
#endif

        if (max_index == 0 || max_index == prev_index) {
            prev_index = max_index;
            continue;
        }
        prev_index = max_index;

        const int dict_idx = max_index - 1;
        if (dict_idx >= 0 && dict_idx < num_classes) {
            indices.push_back(dict_idx);
            total_confidence += max_value;
            ++char_count;
        }
    }

    float confidence = (char_count > 0) ? (total_confidence / char_count) : 0.0f;

    jclass outputCls = env->FindClass("top/bogey/touch_tool/bean/save/model/OcrRecOutput");
    jmethodID ctor = env->GetMethodID(outputCls, "<init>", "([IF)V");
    jintArray indicesArray = cpp_array_to_jintarray(env, indices.data(), indices.size());
    jobject result = env->NewObject(outputCls, ctor, indicesArray, confidence);
    env->DeleteLocalRef(indicesArray);
    return result;
}

// 2263：ImageReader RGBA_8888 原始像素 → 可复用 ARGB_8888 Bitmap 的原生整块拷贝。
// 不再在 Java 层分配 rowBuf/packed 大数组并逐行搬运；可处理 pixelStride/rowStride 任意对齐。
extern "C" JNIEXPORT jint JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeCopyRgbaToBitmap(
        JNIEnv *env, jclass clazz, jobject dstBitmap, jobject srcBuffer,
        jint width, jint height, jint pixelStride, jint rowStride) {
    if (!dstBitmap || !srcBuffer || width <= 0 || height <= 0 || pixelStride <= 0 || rowStride <= 0) return -1;
    void *src = env->GetDirectBufferAddress(srcBuffer);
    if (!src) return -2;
    jlong capacity = env->GetDirectBufferCapacity(srcBuffer);
    jlong need = (jlong) (height - 1) * rowStride + (jlong) (width - 1) * pixelStride + 4;
    if (capacity >= 0 && capacity < need) return -3;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, dstBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return -4;
    if (info.width < width || info.height < height || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -5;
    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, dstBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return -6;
    const uint8_t *s = static_cast<const uint8_t *>(src);
    uint8_t *d = static_cast<uint8_t *>(pixels);
    if (pixelStride == 4) {
        size_t copyBytes = (size_t) width * 4;
        for (int y = 0; y < height; ++y) {
            memcpy(d + (size_t) y * info.stride, s + (size_t) y * rowStride, copyBytes);
        }
    } else {
        for (int y = 0; y < height; ++y) {
            const uint8_t *sr = s + (size_t) y * rowStride;
            uint8_t *dr = d + (size_t) y * info.stride;
            for (int x = 0; x < width; ++x) {
                memcpy(dr + (size_t) x * 4, sr + (size_t) x * pixelStride, 4);
            }
        }
    }
    AndroidBitmap_unlockPixels(env, dstBitmap);
    return 0;
}

// 2266：临时把 proxyBitmap 的 native 像素读取重定向到原始 RGBA Image（不占 Bitmap 像素）。
extern "C" JNIEXPORT jboolean JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeSetRawOverride(
        JNIEnv *env, jclass clazz, jobject proxyBitmap, jobject buffer,
        jint width, jint height, jint pixelStride, jint rowStride) {
    if (g_rawBitmapOverride.bitmapRef != nullptr) {
        env->DeleteGlobalRef(g_rawBitmapOverride.bitmapRef);
        g_rawBitmapOverride.bitmapRef = nullptr;
    }
    g_rawBitmapOverride.pixels = nullptr;
    if (proxyBitmap == nullptr || buffer == nullptr || width <= 0 || height <= 0 || pixelStride != 4 || rowStride <= 0) {
        return JNI_FALSE;
    }
    void *ptr = env->GetDirectBufferAddress(buffer);
    if (ptr == nullptr) return JNI_FALSE;
    jlong capacity = env->GetDirectBufferCapacity(buffer);
    jlong need = (jlong) (height - 1) * rowStride + (jlong) (width - 1) * pixelStride + 4;
    if (capacity >= 0 && capacity < need) return JNI_FALSE;
    jobject ref = env->NewGlobalRef(proxyBitmap);
    if (ref == nullptr) return JNI_FALSE;
    g_rawBitmapOverride.bitmapRef = ref;
    g_rawBitmapOverride.pixels = ptr;
    g_rawBitmapOverride.width = width;
    g_rawBitmapOverride.height = height;
    g_rawBitmapOverride.pixelStride = pixelStride;
    g_rawBitmapOverride.rowStride = rowStride;
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeClearRawOverride(JNIEnv *env, jclass clazz) {
    if (g_rawBitmapOverride.bitmapRef != nullptr) {
        env->DeleteGlobalRef(g_rawBitmapOverride.bitmapRef);
        g_rawBitmapOverride.bitmapRef = nullptr;
    }
    g_rawBitmapOverride.pixels = nullptr;
    g_rawBitmapOverride.width = 0;
    g_rawBitmapOverride.height = 0;
    g_rawBitmapOverride.pixelStride = 0;
    g_rawBitmapOverride.rowStride = 0;
}

#endif
