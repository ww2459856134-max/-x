#ifndef NATIVE_LIB
#define NATIVE_LIB

#include <jni.h>
#include <string>
#include <algorithm>

#include "native-lib.h"
#include "logging.h"
#include "opencv2/core/ocl.hpp"

#include <atomic>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)

#include <arm_neon.h>

#define USE_NEON 1
#else
#define USE_NEON 0
#endif

using namespace std;
using namespace cv;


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
    Mat mask;
    threshold(mag, mask, 30.0, 255.0, THRESH_BINARY);
    mask.convertTo(mask, CV_8U);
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
    vector<Point> lmPts;      // LineMod 梯度特征点（鲁棒复核引擎，二期）
    vector<uchar> lmDirs;     // 对应梯度方向（0~7 量化）
};

// 帧共享中枢（一期重构核心）：同一帧的派生数据全任务共享。
// 并行 N 卡匹配同一帧时，bitmap→Mat→灰度转换只做一次（原先 N 次）。
struct FrameHub {
    Mat bgr;                          // 全屏 BGR（prepare 时生成）
    Mat gray;                         // 全屏灰度（懒生成）
    Mat rsp[8];                       // LineMod 扩散方向响应图（懒生成，0/255）
    bool grayReady = false;
    bool rspReady = false;
    std::mutex mtx;
};

static Mat &hubGray(FrameHub *fh) {
    std::lock_guard<std::mutex> lk(fh->mtx);
    if (!fh->grayReady) {
        cvtColor(fh->bgr, fh->gray, COLOR_BGR2GRAY);
        fh->grayReady = true;
    }
    return fh->gray;
}

// LineMod（二期）：梯度方向响应图。8 方向量化 → 各方向 dilate 扩散（容错 ±3px）。
// 匹配时查表累加方向余弦差，抗光照突变/动态背景/半遮挡。
static void buildLineModResponse(const Mat &gray, Mat *rsp) {
    Mat blurred;
    GaussianBlur(gray, blurred, Size(5, 5), 0);
    Mat sx, sy, mag;
    Sobel(blurred, sx, CV_32F, 1, 0, 3);
    Sobel(blurred, sy, CV_32F, 0, 1, 3);
    magnitude(sx, sy, mag);
    Mat quant(gray.size(), CV_8U, Scalar(8)); // 8 = 无方向
    for (int y = 0; y < gray.rows; y++) {
        const float *px = sx.ptr<float>(y);
        const float *py = sy.ptr<float>(y);
        const float *pm = mag.ptr<float>(y);
        uchar *pq = quant.ptr<uchar>(y);
        for (int x = 0; x < gray.cols; x++) {
            if (pm[x] < 60) continue; // 弱梯度丢弃
            // 无符号方向量化 8 类（atan2 全范围 → mod 8）
            float ang = fastAtan2(py[x], px[x]); // 0~360
            int dir = ((int) (ang / 45.0f + 0.5f)) % 8;
            pq[x] = (uchar) dir;
        }
    }
    // 各方向扩散（dilate 3 次 ≈ ±3px 容错）
    Mat kern = getStructuringElement(MORPH_RECT, Size(3, 3));
    for (int d = 0; d < 8; d++) {
        Mat m = (quant == d);
        dilate(m, m, kern, Point(-1, -1), 3);
        m.convertTo(rsp[d], CV_8U, 1.0 / 255.0); // 0/1
    }
}

// 方向差 → 余弦量化分（0~4），预计算查表
static uchar g_cosDiff[8][8];
static bool g_cosDiffInit = false;

static inline uchar cosDiffScore(int a, int b) {
    if (!g_cosDiffInit) {
        for (int i = 0; i < 8; i++)
            for (int j = 0; j < 8; j++) {
                int diff = abs(i - j);
                if (diff > 4) diff = 8 - diff;
                static const uchar tbl[5] = {4, 3, 2, 1, 0};
                g_cosDiff[i][j] = tbl[diff];
            }
        g_cosDiffInit = true;
    }
    return g_cosDiff[a][b];
}

// LineMod 打分：在模板特征位置查响应图累加余弦分，归一化到 0~1
static double lineModScore(FrameHub *fh, const TplEntry *e, int cx, int cy) {
    int ox = cx - e->gray.cols / 2;
    int oy = cy - e->gray.rows / 2;
    if (ox < 0 || oy < 0 || ox + e->gray.cols > fh->bgr.cols || oy + e->gray.rows > fh->bgr.rows) return -1;
    Mat &g = hubGray(fh);
    // 响应图懒生成（首次调用时全屏 Sobel+dilate，约几十 ms，同帧共享）
    {
        std::lock_guard<std::mutex> lk(fh->mtx);
        if (!fh->rspReady) {
            buildLineModResponse(g, fh->rsp);
            fh->rspReady = true;
        }
    }
    long sum = 0;
    int n = (int) e->lmPts.size();
    if (n == 0) return -1;
    for (int i = 0; i < n; i++) {
        int x = ox + e->lmPts[i].x;
        int y = oy + e->lmPts[i].y;
        // 特征方向在自己的扩散响应图里命中 → 满分 4，否则 0（扩散区 ±3px 容错）
        if (fh->rsp[e->lmDirs[i]].at<uchar>(y, x) > 0) sum += 4;
    }
    return (double) sum / (4.0 * n);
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

static bool gpuEnabled() {
    int s = g_gpuState.load(std::memory_order_relaxed);
    if (s < 0) {
        s = probeGpu() ? 1 : 0;
        g_gpuState.store(s, std::memory_order_relaxed);
    }
    return s == 1;
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeWarmupGpu(JNIEnv *env, jclass clazz) {
    gpuEnabled();
}

extern "C" JNIEXPORT jint JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeGpuState(JNIEnv *env, jclass clazz) {
    // 只读状态不触发探测：-1 未探测 / 0 未启用 / 1 已启用
    return g_gpuState.load(std::memory_order_relaxed);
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
            // GPU 失败回退 CPU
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
        Canny(a, a, 50, 150);
        Canny(b, b, 50, 150);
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
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchTemplate(JNIEnv *env, jclass clazz, jobject bitmap, jobject temp, jint speed, jboolean canny, jboolean gray, jboolean automask, jlong cache, jlong hub) {
    int scale = speed;
    // 模板缓存（性能优化 #1）：模板派生物（灰度/蒙版/ORB）跨帧复用
    TplEntry *entry = cache ? reinterpret_cast<TplEntry *>(cache) : nullptr;
    // 帧共享中枢（一期）：同帧并行匹配共享一次转换
    FrameHub *fh = hub ? reinterpret_cast<FrameHub *>(hub) : nullptr;

    // 两阶段匹配（加速档专用）：降采样粗定位 + 原图邻域精匹配，
    // 保留加速档的速度，同时把命中坐标恢复到像素级精度。
    // 转换顺序优化：直接从 RGBA 全帧降采样再转 BGR，粗筛转换量缩小 scale² 倍；
    // 灰度引擎（图片识别1）：降采样直出灰度，粗筛/精匹配全链单通道（约 3 倍提速）
    if (scale > 1) {
        double factor = 1.0 / scale;
        // 粗筛源图：优先取帧中枢（灰度已就绪，只做纯 resize），回退走 bitmap 转换
        Mat srcBase;
        if (fh && (gray || canny)) srcBase = hubGray(fh);
        else if (fh) srcBase = fh->bgr;
        Mat srcSmall, tmpSmall;
        if (!srcBase.empty()) {
            resize(srcBase, srcSmall, Size(), factor, factor, INTER_AREA);
            tmpSmall = bitmap_to_cv_mat_resized(env, temp, factor, gray ? COLOR_RGBA2GRAY : COLOR_RGBA2BGR);
        } else {
            srcSmall = bitmap_to_cv_mat_resized(env, bitmap, factor, gray ? COLOR_RGBA2GRAY : COLOR_RGBA2BGR);
            tmpSmall = bitmap_to_cv_mat_resized(env, temp, factor, gray ? COLOR_RGBA2GRAY : COLOR_RGBA2BGR);
        }
        if (srcSmall.empty() || tmpSmall.empty()
                || tmpSmall.cols > srcSmall.cols || tmpSmall.rows > srcSmall.rows) {
            return createMatchResult(env, 0, 0, 0, 0, 0);
        }

        if (canny) {
            toGrayIfNeeded(srcSmall);
            toGrayIfNeeded(tmpSmall);
            Canny(srcSmall, srcSmall, 50, 150);
            Canny(tmpSmall, tmpSmall, 50, 150);
        }

        Mat coarse;
        matchTemplateCore(srcSmall, tmpSmall, Mat(), coarse);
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

        // 精匹配阶段全帧：优先取帧中枢（零转换），否则零拷贝包装转换
        Mat src;
        if (fh) {
            src = (gray || canny) ? hubGray(fh) : fh->bgr;
        } else {
            src = bitmap_to_cv_mat(env, bitmap);
            if (gray) toGrayIfNeeded(src);
        }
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

    // 原图模式全帧：优先取帧中枢（零转换）
    Mat src;
    if (fh) {
        src = (gray || canny) ? hubGray(fh) : fh->bgr;
    } else {
        src = bitmap_to_cv_mat(env, bitmap);
        if (gray) toGrayIfNeeded(src);
    }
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

    // 金字塔粗筛（原图模式提速）：先在 1/K 缩小图上粗筛候选点，再回原图逐一精匹配；
    // 无候选或小图场景直接回退全图精确匹配，保证结果与直接全图匹配一致
    int K = 8;
    if (tmp.cols / K < 12 || tmp.rows / K < 12) K = 4;
    if (tmp.cols / K < 12 || tmp.rows / K < 12) K = 0;
    if (src.cols * src.rows < 400 * 400) K = 0;

    if (K > 0) {
        Mat srcSmall, tmpSmall;
        resize(src, srcSmall, Size(), 1.0 / K, 1.0 / K, INTER_AREA);
        resize(tmp, tmpSmall, Size(), 1.0 / K, 1.0 / K, INTER_AREA);

        Mat coarse;
        matchTemplateCore(srcSmall, tmpSmall, Mat(), coarse);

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

// 多尺度批量并行匹配（三期提速）：全部缩放档一次性提交 native，
// cv::parallel_for_ 并行跑各档「1/4 灰度粗筛 → 原图邻域精匹配」，取全局最优。
// 相比 Java 逐档串行 JNI：命中场景并行 5 档 ≈ 1 档耗时；未命中场景
// 5 档串行 250ms 级 → 并行 ≈ 单档 50ms 级。粗筛源图/全帧灰度全部走帧中枢共享。
// 返回全局最优的原始分数（不设相似度门槛，由 Java 层判定）
extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchMultiScale(JNIEnv *env, jclass clazz, jobject bitmap, jobject temp, jfloatArray scalesArr, jboolean automask, jlong cache, jlong hub) {
    TplEntry *entry = cache ? reinterpret_cast<TplEntry *>(cache) : nullptr;
    FrameHub *fh = hub ? reinterpret_cast<FrameHub *>(hub) : nullptr;

    int n = env->GetArrayLength(scalesArr);
    if (n <= 0) return createMatchResult(env, 0, 0, 0, 0, 0);
    jfloat *scales = env->GetFloatArrayElements(scalesArr, nullptr);

    // 模板灰度基底：缓存优先
    Mat baseGray;
    if (entry && !entry->gray.empty()) {
        baseGray = entry->gray;
    } else {
        Mat t0 = bitmap_to_cv_mat(env, temp);
        if (!t0.empty()) cvtColor(t0, baseGray, COLOR_BGR2GRAY);
    }
    // 全帧灰度：帧中枢优先
    Mat src;
    if (fh) {
        src = hubGray(fh);
    } else {
        src = bitmap_to_cv_mat(env, bitmap);
        if (!src.empty()) toGrayIfNeeded(src);
    }
    if (src.empty() || baseGray.empty() || baseGray.cols > src.cols || baseGray.rows > src.rows) {
        env->ReleaseFloatArrayElements(scalesArr, scales, 0);
        return createMatchResult(env, 0, 0, 0, 0, 0);
    }

    const int K = 4; // 与 speed=2 加速档一致的粗筛降采样率
    Mat srcSmall;
    resize(src, srcSmall, Size(), 1.0 / K, 1.0 / K, INTER_AREA);

    // 串行预生成各档缩放模板/蒙版（resize 很便宜，避免并行写竞争）
    vector<Mat> tmpls(n), masks(n);
    vector<bool> valid(n, false);
    for (int i = 0; i < n; i++) {
        float s = scales[i];
        if (s <= 0.01f) continue;
        int w = (int) std::lround(baseGray.cols * s);
        int h = (int) std::lround(baseGray.rows * s);
        if (w < 8 || h < 8 || w > src.cols || h > src.rows) continue;
        if (std::fabs(s - 1.0f) < 0.01f) {
            tmpls[i] = baseGray;
            if (automask && entry && !entry->mask.empty()) masks[i] = entry->mask;
        } else {
            resize(baseGray, tmpls[i], Size(w, h), 0, 0, INTER_AREA);
            if (automask && entry && !entry->mask.empty())
                resize(entry->mask, masks[i], Size(w, h), 0, 0, INTER_NEAREST);
        }
        valid[i] = true;
    }

    vector<BestMatch> results(n);
    for (auto &r: results) r = BestMatch{-1.0, 0, 0, 0, 0};

    cv::parallel_for_(Range(0, n), [&](const Range &range) {
        for (int i = range.start; i < range.end; i++) {
            if (!valid[i]) continue;
            const Mat &t = tmpls[i];
            if (t.cols > srcSmall.cols || t.rows > srcSmall.rows) continue;
            Mat coarse;
            matchTemplateCore(srcSmall, t, Mat(), coarse);
            double cMin = 0, cMax = 0;
            Point cMinLoc, cMaxLoc;
            minMaxLoc(coarse, &cMin, &cMax, &cMinLoc, &cMaxLoc);
            coarse.release();
            // 高置信早停：粗筛分数 >= 0.95 直接采用，跳过精匹配
            if (cMax >= 0.95) {
                results[i] = BestMatch{cMax, cMaxLoc.x * K, cMaxLoc.y * K, t.cols, t.rows};
                continue;
            }
            int cx = cMaxLoc.x * K, cy = cMaxLoc.y * K;
            int margin = K * 2;
            int x0 = max(0, cx - margin), y0 = max(0, cy - margin);
            int x1 = min(src.cols, cx + t.cols + margin), y1 = min(src.rows, cy + t.rows + margin);
            if (x1 - x0 < t.cols || y1 - y0 < t.rows) continue;
            BestMatch r = matchRegionValue(src(Rect(x0, y0, x1 - x0, y1 - y0)), t, false, masks[i]);
            r.x += x0;
            r.y += y0;
            results[i] = r;
        }
    });
    env->ReleaseFloatArrayElements(scalesArr, scales, 0);

    int best = -1;
    for (int i = 0; i < n; i++) {
        if (results[i].score >= 0 && (best < 0 || results[i].score > results[best].score)) best = i;
    }
    if (best < 0) return createMatchResult(env, 0, 0, 0, 0, 0);
    return createMatchResult(env, results[best].score, results[best].x, results[best].y, results[best].w, results[best].h);
}

// 特征点匹配公共管线（方案 #3）：检测器无关的 KNN→RANSAC→投影→相关匹配流程。
// srcGray 可为降采样图（scaleOut=2 表示坐标需 ×2 还原到原图），
// 投影/打分全程在降采样图上进行，分数与原图量纲基本一致。
// 返回真实相似度分数（与像素匹配同量纲），失败返回 false
static bool featureMatchPipeline(const Mat &srcGray, const Mat &tmpGray,
                                 const vector<KeyPoint> &tmpKps, const Mat &tmpDesc,
                                 const Ptr<Feature2D> &srcDetector,
                                 double scaleOut,
                                 double &outScore, Rect &outBox) {
    vector<KeyPoint> srcKps;
    Mat srcDesc;
    srcDetector->detectAndCompute(srcGray, noArray(), srcKps, srcDesc);
    if (srcKps.size() < 8 || tmpKps.size() < 8 || tmpDesc.empty()) return false;

    BFMatcher matcher(NORM_HAMMING);
    vector<vector<DMatch>> knn;
    matcher.knnMatch(tmpDesc, srcDesc, knn, 2);
    vector<DMatch> good;
    for (const auto &m: knn) {
        if (m.size() == 2 && m[0].distance < 0.75f * m[1].distance) good.push_back(m[0]);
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

    // 模板按单应性投影到原图，与覆盖区域做一次相关匹配得到真实相似度
    Mat warped;
    warpPerspective(tmpGray, warped, H, Size(srcGray.cols, srcGray.rows));
    Mat result;
    matchTemplate(srcGray(box), warped(box), result, TM_CCOEFF_NORMED);
    double minValue = 0, maxValue = 0;
    Point minLoc, maxLoc;
    minMaxLoc(result, &minValue, &maxValue, &minLoc, &maxLoc);
    outScore = maxValue;
    outBox = Rect((int) (box.x * scaleOut), (int) (box.y * scaleOut),
                  (int) (box.width * scaleOut), (int) (box.height * scaleOut));
    outBox &= Rect(0, 0, srcGray.cols * (int) scaleOut, srcGray.rows * (int) scaleOut);
    return true;
}

// ORB 特征点匹配：对缩放、旋转、轻微形变鲁棒，用于会变形的目标；
// 相似度用「投影回原图后的相关匹配」计算，与像素匹配的分数量纲一致。
// 方案 #3 串联兜底：ORB（最快，但无尺度不变）分数不足时自动换 BRISK
// （有尺度不变性、精度高一档）再试一次，取两者更优结果。
extern "C" JNIEXPORT jobject JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeMatchFeature(JNIEnv *env, jclass clazz, jobject bitmap, jobject temp, jlong cache, jlong hub) {
    // 屏幕灰度：优先取帧中枢（一期）
    Mat src;
    if (hub) {
        src = hubGray(reinterpret_cast<FrameHub *>(hub));
    } else {
        src = bitmap_to_cv_mat(env, bitmap);
        if (src.empty()) return createMatchResult(env, 0, 0, 0, 0, 0);
        cvtColor(src, src, COLOR_BGR2GRAY);
    }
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

    // 方案 #2：屏幕端特征提点降采样——全屏 3.2M 像素提 1000 点太贵，
    // 大屏时先 1/2 降采样提点/匹配（特征点数不变），坐标 ×2 还原
    Mat srcFeat;
    double scaleOut = 1.0;
    if (src.cols * src.rows > 1500000) {
        resize(src, srcFeat, Size(), 0.5, 0.5, INTER_AREA);
        scaleOut = 2.0;
    } else {
        srcFeat = src;
    }

    static vector<KeyPoint> emptyKps;
    static Mat emptyDesc;
    vector<KeyPoint> &tmpKps = (entry && !entry->kps.empty()) ? entry->kps : emptyKps;
    Mat &tmpDesc = (entry && !entry->desc.empty()) ? entry->desc : emptyDesc;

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
        if (featureMatchPipeline(srcFeat, tmp, tmpKps, tmpDesc, orb, scaleOut, s, box) && s > bestScore) {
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
        if (featureMatchPipeline(srcFeat, tmp, tk, td, brisk, scaleOut, s, box) && s > bestScore) {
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
    // LineMod 模板特征（二期）：强梯度像素取前 120 个，最小间距 3px 保证分布均匀
    {
        Mat sx, sy, mag;
        Sobel(e->gray, sx, CV_32F, 1, 0, 3);
        Sobel(e->gray, sy, CV_32F, 0, 1, 3);
        magnitude(sx, sy, mag);
        vector<pair<float, Point>> cand;
        for (int y = 2; y < e->gray.rows - 2; y += 2) {
            const float *pm = mag.ptr<float>(y);
            for (int x = 2; x < e->gray.cols - 2; x += 2) {
                if (pm[x] > 120) cand.push_back({pm[x], Point(x, y)});
            }
        }
        sort(cand.begin(), cand.end(), [](auto &a, auto &b) { return a.first > b.first; });
        for (auto &c : cand) {
            bool near = false;
            for (auto &p : e->lmPts) {
                if (abs(p.x - c.second.x) < 3 && abs(p.y - c.second.y) < 3) { near = true; break; }
            }
            if (!near) {
                float ang = fastAtan2(sy.at<float>(c.second.y, c.second.x), sx.at<float>(c.second.y, c.second.x));
                e->lmPts.push_back(c.second);
                e->lmDirs.push_back((uchar) (((int) (ang / 45.0f + 0.5f)) % 8));
            }
            if (e->lmPts.size() >= 120) break;
        }
    }
    return reinterpret_cast<jlong>(e);
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeReleaseTemplate(JNIEnv *env, jclass clazz, jlong cache) {
    if (cache) delete reinterpret_cast<TplEntry *>(cache);
}

// ===== 帧共享中枢（一期）/ LineMod 鲁棒复核（二期） JNI =====

extern "C" JNIEXPORT jlong JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeFramePrepare(JNIEnv *env, jclass clazz, jobject bitmap) {
    Mat bgr = bitmap_to_cv_mat(env, bitmap);
    if (bgr.empty()) return 0;
    auto *fh = new FrameHub();
    fh->bgr = bgr;
    return reinterpret_cast<jlong>(fh);
}

extern "C" JNIEXPORT void JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeFrameRelease(JNIEnv *env, jclass clazz, jlong hub) {
    if (hub) delete reinterpret_cast<FrameHub *>(hub);
}

// LineMod 验证：给定 NCC 命中位置，返回该处的梯度结构分（0~1，<0.42 判为误命中）
extern "C" JNIEXPORT jdouble JNICALL
Java_top_bogey_touch_1tool_utils_DisplayUtil_nativeLineModVerify(JNIEnv *env, jclass clazz, jlong hub, jlong cache, jint cx, jint cy) {
    if (!hub || !cache) return -1;
    FrameHub *fh = reinterpret_cast<FrameHub *>(hub);
    TplEntry *e = reinterpret_cast<TplEntry *>(cache);
    if (e->lmPts.empty()) return -1;
    return lineModScore(fh, e, cx, cy);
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
        Canny(src, src, 50, 150);
        Canny(tmp, tmp, 50, 150);
    }

    Mat result;
    matchTemplate(src, tmp, result, TM_CCOEFF_NORMED);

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

#endif