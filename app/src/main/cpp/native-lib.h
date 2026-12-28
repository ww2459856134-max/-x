#pragma once

#include <android/bitmap.h>
#include <jni.h>
#include <opencv2/opencv.hpp>
#include <string>
#include <vector>

inline std::string jstring_to_cpp_string(JNIEnv *env, jstring jstr) {
    if (!jstr) {
        return "";
    }
    const jclass stringClass = env->GetObjectClass(jstr);
    const jmethodID getBytes = env->GetMethodID(stringClass, "getBytes", "(Ljava/lang/String;)[B");
    const auto stringJbytes = (jbyteArray) env->CallObjectMethod(jstr, getBytes, env->NewStringUTF("UTF-8"));

    auto length = (size_t) env->GetArrayLength(stringJbytes);
    jbyte *pBytes = env->GetByteArrayElements(stringJbytes, nullptr);

    std::string ret = std::string(reinterpret_cast<char *>(pBytes), length);
    env->ReleaseByteArrayElements(stringJbytes, pBytes, JNI_ABORT);

    env->DeleteLocalRef(stringJbytes);
    env->DeleteLocalRef(stringClass);
    return ret;
}

inline jstring cpp_string_to_jstring(JNIEnv *env, std::string str) {
    auto *data = str.c_str();
    jclass strClass = env->FindClass("java/lang/String");
    jmethodID strClassInitMethodID = env->GetMethodID(strClass, "<init>", "([BLjava/lang/String;)V");

    jbyteArray bytes = env->NewByteArray(strlen(data));
    env->SetByteArrayRegion(bytes, 0, strlen(data), reinterpret_cast<const jbyte *>(data));

    jstring encoding = env->NewStringUTF("UTF-8");
    jstring res = (jstring) (env->NewObject(strClass, strClassInitMethodID, bytes, encoding));

    env->DeleteLocalRef(strClass);
    env->DeleteLocalRef(encoding);
    env->DeleteLocalRef(bytes);

    return res;
}

inline jfloatArray cpp_array_to_jfloatarray(JNIEnv *env, const float *buf, int64_t len) {
    if (len == 0) {
        return env->NewFloatArray(0);
    }
    jfloatArray result = env->NewFloatArray(len);
    env->SetFloatArrayRegion(result, 0, len, buf);
    return result;
}

inline jintArray cpp_array_to_jintarray(JNIEnv *env, const int *buf, int64_t len) {
    jintArray result = env->NewIntArray(len);
    env->SetIntArrayRegion(result, 0, len, buf);
    return result;
}

inline jbyteArray cpp_array_to_jbytearray(JNIEnv *env, const int8_t *buf, int64_t len) {
    jbyteArray result = env->NewByteArray(len);
    env->SetByteArrayRegion(result, 0, len, buf);
    return result;
}

inline jlongArray int64_vector_to_jlongarray(JNIEnv *env, const std::vector<int64_t> &vec) {
    jlongArray result = env->NewLongArray(vec.size());
    jlong *buf = new jlong[vec.size()];
    for (size_t i = 0; i < vec.size(); ++i) {
        buf[i] = (jlong) vec[i];
    }
    env->SetLongArrayRegion(result, 0, vec.size(), buf);
    delete[] buf;
    return result;
}

inline std::vector<int64_t> jlongarray_to_int64_vector(JNIEnv *env, jlongArray data) {
    int data_size = env->GetArrayLength(data);
    jlong *data_ptr = env->GetLongArrayElements(data, nullptr);
    std::vector<int64_t> data_vec(data_ptr, data_ptr + data_size);
    env->ReleaseLongArrayElements(data, data_ptr, 0);
    return data_vec;
}

inline std::vector<int> jintarray_to_int_vector(JNIEnv *env, jintArray data) {
    int data_size = env->GetArrayLength(data);
    jint *data_ptr = env->GetIntArrayElements(data, nullptr);
    std::vector<int> data_vec(data_ptr, data_ptr + data_size);
    env->ReleaseIntArrayElements(data, data_ptr, 0);
    return data_vec;
}

inline std::vector<float> jfloatarray_to_float_vector(JNIEnv *env, jfloatArray data) {
    int data_size = env->GetArrayLength(data);
    jfloat *data_ptr = env->GetFloatArrayElements(data, nullptr);
    std::vector<float> data_vec(data_ptr, data_ptr + data_size);
    env->ReleaseFloatArrayElements(data, data_ptr, 0);
    return data_vec;
}

// 2266：当前线程临时把某个代理 Bitmap 的像素读取重定向到主屏镜像的原始 RGBA Image。
// 只有 jobject 完全相等（同一快照实例）才生效，模板 Bitmap 等其它对象仍走原 AndroidBitmap 路径。
struct RawBitmapOverride {
    void *pixels = nullptr;
    int width = 0;
    int height = 0;
    int pixelStride = 0;
    int rowStride = 0;
    jobject bitmapRef = nullptr;
};
extern thread_local RawBitmapOverride g_rawBitmapOverride;

inline bool rawOverrideMatches(JNIEnv *env, jobject bitmap) {
    return g_rawBitmapOverride.pixels != nullptr && g_rawBitmapOverride.bitmapRef != nullptr
           && env->IsSameObject(bitmap, g_rawBitmapOverride.bitmapRef);
}

inline cv::Mat rawOverrideRgba() {
    return cv::Mat(g_rawBitmapOverride.height, g_rawBitmapOverride.width, CV_8UC4,
                   g_rawBitmapOverride.pixels, (size_t) g_rawBitmapOverride.rowStride);
}

inline cv::Mat bitmap_to_cv_mat(JNIEnv *env, jobject bitmap) {
    if (rawOverrideMatches(env, bitmap)) {
        cv::Mat rgba = rawOverrideRgba();
        cv::Mat out;
        cv::cvtColor(rgba, out, cv::COLOR_RGBA2BGR);
        return out;
    }
    AndroidBitmapInfo info;
    int result = AndroidBitmap_getInfo(env, bitmap, &info);
    if (result != ANDROID_BITMAP_RESULT_SUCCESS) {
        return cv::Mat{};
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return cv::Mat{};
    }
    unsigned char *srcData = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, (void **) &srcData) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return cv::Mat{};
    }
    // 零拷贝包装像素指针，锁定窗口内直接转换（省掉原全帧 12.8MB memcpy 与一次 12.8MB 分配）
    cv::Mat rgba(info.height, info.width, CV_8UC4, srcData);
    cv::Mat bgr;
    cv::cvtColor(rgba, bgr, cv::COLOR_RGBA2BGR);
    AndroidBitmap_unlockPixels(env, bitmap);
    return bgr;
}

inline cv::Mat bitmap_to_cv_mat(JNIEnv *env, jobject bitmap, int code) {
    if (rawOverrideMatches(env, bitmap)) {
        cv::Mat rgba = rawOverrideRgba();
        cv::Mat out;
        cv::cvtColor(rgba, out, code);
        return out;
    }
    AndroidBitmapInfo info;
    int result = AndroidBitmap_getInfo(env, bitmap, &info);
    if (result != ANDROID_BITMAP_RESULT_SUCCESS) {
        return cv::Mat{};
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return cv::Mat{};
    }
    unsigned char *srcData = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, (void **) &srcData) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return cv::Mat{};
    }
    // 零拷贝包装像素指针，锁定窗口内直接转换（同上，省全帧 memcpy）
    cv::Mat rgba(info.height, info.width, CV_8UC4, srcData);
    cv::Mat out;
    cv::cvtColor(rgba, out, code);
    AndroidBitmap_unlockPixels(env, bitmap);
    return out;
}

// 缩放优先转换：锁定像素零拷贝包装 → 先在 RGBA 上降采样（转换量缩小 1/factor² 倍）
// → 再做颜色空间转换。加速档匹配的粗筛路径专用。
inline cv::Mat bitmap_to_cv_mat_resized(JNIEnv *env, jobject bitmap, double factor, int code) {
    if (rawOverrideMatches(env, bitmap)) {
        cv::Mat rgba = rawOverrideRgba();
        cv::Mat small;
        if (factor < 1.0) cv::resize(rgba, small, cv::Size(), factor, factor, cv::INTER_AREA);
        else small = rgba;
        cv::Mat out;
        cv::cvtColor(small, out, code);
        return out;
    }
    AndroidBitmapInfo info;
    int result = AndroidBitmap_getInfo(env, bitmap, &info);
    if (result != ANDROID_BITMAP_RESULT_SUCCESS) {
        return cv::Mat{};
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return cv::Mat{};
    }
    unsigned char *srcData = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, (void **) &srcData) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return cv::Mat{};
    }
    cv::Mat rgba(info.height, info.width, CV_8UC4, srcData);
    cv::Mat small;
    if (factor < 1.0) {
        cv::resize(rgba, small, cv::Size(), factor, factor, cv::INTER_AREA);
    } else {
        small = rgba; // 不缩放时直接包装，转换时自然只分配目标 Mat
    }
    cv::Mat out;
    cv::cvtColor(small, out, code);
    AndroidBitmap_unlockPixels(env, bitmap);
    return out;
}
