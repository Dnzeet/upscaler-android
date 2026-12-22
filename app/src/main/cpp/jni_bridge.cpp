#include <android/bitmap.h>
#include <jni.h>
#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include "realesrgan_engine.h"

namespace {
std::mutex gEngineMutex;
std::unique_ptr<RealEsrganEngine> gEngine;
std::atomic<bool> gCancelFlag{false};
std::string gLastError;

std::string jstringToString(JNIEnv* env, jstring jstr) {
    if (!jstr) return {};
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    std::string result(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(jstr, chars);
    return result;
}
} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeIsVulkanAvailable(JNIEnv*, jobject) {
    return RealEsrganEngine::isVulkanAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeGetGpuName(JNIEnv* env, jobject) {
    return env->NewStringUTF(RealEsrganEngine::getGpuName().c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeIsUsingVulkan(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return (gEngine && gEngine->isUsingVulkan()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeGetVulkanFallbackReason(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return env->NewStringUTF(gEngine ? gEngine->getVulkanFallbackReason().c_str() : "");
}

JNIEXPORT jstring JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeRunSingleTileDiagnostic(
    JNIEnv* env,
    jobject,
    jstring paramPath,
    jstring binPath,
    jint tileSize,
    jboolean useFp16
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    const std::string res = RealEsrganEngine::runSingleTileDiagnostic(
        jstringToString(env, paramPath),
        jstringToString(env, binPath),
        tileSize,
        useFp16 == JNI_TRUE
    );
    return env->NewStringUTF(res.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeGetLastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return env->NewStringUTF(gLastError.c_str());
}

JNIEXPORT void JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeCancel(JNIEnv*, jobject) {
    gCancelFlag.store(true, std::memory_order_relaxed);
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeLoadModel(
    JNIEnv* env,
    jobject,
    jstring paramPath,
    jstring binPath,
    jint modelScale,
    jboolean useVulkan
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gEngine) {
        gEngine = std::make_unique<RealEsrganEngine>();
    }
    std::string err;
    const bool ok = gEngine->loadModel(
        jstringToString(env, paramPath),
        jstringToString(env, binPath),
        modelScale,
        useVulkan == JNI_TRUE,
        err
    );
    gLastError = err;
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeUnloadModel(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (gEngine) {
        gEngine->unload();
    }
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeUpscaleBitmap(
    JNIEnv* env,
    jobject,
    jobject srcBitmap,
    jobject dstBitmap,
    jint tileSize,
    jint tilePad,
    jobject progressCallback
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    gCancelFlag.store(false, std::memory_order_relaxed);

    if (!gEngine || !gEngine->isLoaded()) {
        gLastError = "Model not loaded";
        return JNI_FALSE;
    }

    AndroidBitmapInfo srcInfo{};
    AndroidBitmapInfo dstInfo{};
    if (AndroidBitmap_getInfo(env, srcBitmap, &srcInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        AndroidBitmap_getInfo(env, dstBitmap, &dstInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
        gLastError = "Failed to get bitmap info";
        return JNI_FALSE;
    }

    if (srcInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        dstInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        gLastError = "Bitmaps must be ARGB_8888";
        return JNI_FALSE;
    }

    const int scale = gEngine->getModelScale();
    if (static_cast<int>(dstInfo.width) < static_cast<int>(srcInfo.width) * scale ||
        static_cast<int>(dstInfo.height) < static_cast<int>(srcInfo.height) * scale) {
        gLastError = "Destination bitmap is smaller than expected scaled dimensions";
        return JNI_FALSE;
    }

    void* srcPixels = nullptr;
    void* dstPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &srcPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        gLastError = "Failed to lock source bitmap";
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, dstBitmap, &dstPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, srcBitmap);
        gLastError = "Failed to lock destination bitmap";
        return JNI_FALSE;
    }

    jmethodID onProgressMethod = nullptr;
    if (progressCallback != nullptr) {
        jclass cls = env->GetObjectClass(progressCallback);
        onProgressMethod = env->GetMethodID(cls, "onProgress", "(II)V");
        env->DeleteLocalRef(cls);
    }

    std::string err;
    const bool ok = gEngine->upscaleRgba(
        static_cast<const uint8_t*>(srcPixels),
        static_cast<int>(srcInfo.width),
        static_cast<int>(srcInfo.height),
        static_cast<int>(srcInfo.stride),
        static_cast<uint8_t*>(dstPixels),
        static_cast<int>(dstInfo.stride),
        tileSize,
        tilePad,
        gCancelFlag,
        [&](int done, int total) {
            if (progressCallback && onProgressMethod) {
                env->CallVoidMethod(progressCallback, onProgressMethod, done, total);
            }
        },
        err
    );

    AndroidBitmap_unlockPixels(env, dstBitmap);
    AndroidBitmap_unlockPixels(env, srcBitmap);

    gLastError = err;
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeYuv420ToBitmap(
    JNIEnv* env,
    jobject,
    jobject yBuffer,
    jint yRowStride,
    jobject uBuffer,
    jobject vBuffer,
    jint uvRowStride,
    jint uvPixelStride,
    jint width,
    jint height,
    jobject dstBitmap
) {
    auto* yPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuffer));
    auto* uPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuffer));
    auto* vPtr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuffer));
    if (!yPtr || !uPtr || !vPtr) return JNI_FALSE;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, dstBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int>(info.width) != width ||
        static_cast<int>(info.height) != height) {
        return JNI_FALSE;
    }

    void* dstPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, dstBitmap, &dstPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }

    auto clampByte = [](int v) -> uint8_t {
        return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
    };

    auto* dst = static_cast<uint8_t*>(dstPixels);
    for (int j = 0; j < height; ++j) {
        const uint8_t* yRow = yPtr + j * yRowStride;
        const int uvRowIdx = j >> 1;
        const uint8_t* uRow = uPtr + uvRowIdx * uvRowStride;
        const uint8_t* vRow = vPtr + uvRowIdx * uvRowStride;
        uint8_t* outRow = dst + j * info.stride;

        for (int i = 0; i < width; ++i) {
            const int yVal = (yRow[i] & 0xFF) - 16;
            const int uvIdx = (i >> 1) * uvPixelStride;
            const int uVal = (uRow[uvIdx] & 0xFF) - 128;
            const int vVal = (vRow[uvIdx] & 0xFF) - 128;

            const int y1192 = 1192 * (yVal < 0 ? 0 : yVal);
            const int r = (y1192 + 1634 * vVal) >> 10;
            const int g = (y1192 - 833 * vVal - 400 * uVal) >> 10;
            const int b = (y1192 + 2066 * uVal) >> 10;

            outRow[i * 4 + 0] = clampByte(r);
            outRow[i * 4 + 1] = clampByte(g);
            outRow[i * 4 + 2] = clampByte(b);
            outRow[i * 4 + 3] = 255;
        }
    }

    AndroidBitmap_unlockPixels(env, dstBitmap);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_upscaler_app_engine_NativeUpscaler_nativeBitmapToYuv420(
    JNIEnv* env,
    jobject,
    jobject srcBitmap,
    jobject yBuffer,
    jint yRowStride,
    jobject uBuffer,
    jint uRowStride,
    jint uPixelStride,
    jobject vBuffer,
    jint vRowStride,
    jint vPixelStride,
    jint width,
    jint height
) {
    auto* yPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuffer));
    auto* uPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuffer));
    auto* vPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuffer));
    if (!yPtr || !uPtr || !vPtr) return JNI_FALSE;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, srcBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int>(info.width) != width ||
        static_cast<int>(info.height) != height) {
        return JNI_FALSE;
    }

    void* srcPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, srcBitmap, &srcPixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }

    auto clampByte = [](int v) -> uint8_t {
        return static_cast<uint8_t>(v < 0 ? 0 : (v > 255 ? 255 : v));
    };

    const auto* src = static_cast<const uint8_t*>(srcPixels);
    for (int j = 0; j < height; ++j) {
        const uint8_t* inRow = src + j * info.stride;
        uint8_t* yRow = yPtr + j * yRowStride;
        const bool sampleUvRow = (j & 1) == 0 && (j + 1 < height);
        uint8_t* uRow = sampleUvRow ? (uPtr + (j >> 1) * uRowStride) : nullptr;
        uint8_t* vRow = sampleUvRow ? (vPtr + (j >> 1) * vRowStride) : nullptr;

        for (int i = 0; i < width; ++i) {
            const int r = inRow[i * 4 + 0];
            const int g = inRow[i * 4 + 1];
            const int b = inRow[i * 4 + 2];

            const int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
            yRow[i] = clampByte(y);

            if (sampleUvRow && (i & 1) == 0 && (i + 1 < width)) {
                const int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                const int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                const int uvIdx = i >> 1;
                uRow[uvIdx * uPixelStride] = clampByte(u);
                vRow[uvIdx * vPixelStride] = clampByte(v);
            }
        }
    }

    AndroidBitmap_unlockPixels(env, srcBitmap);
    return JNI_TRUE;
}

} // extern "C"
