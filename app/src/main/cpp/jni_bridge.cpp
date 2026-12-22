#include <android/asset_manager_jni.h>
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
    jobject assetManager,
    jstring paramPath,
    jstring binPath,
    jint modelScale,
    jboolean useVulkan
) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    if (!gEngine) {
        gEngine = std::make_unique<RealEsrganEngine>();
    }
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManager);
    std::string err;
    const bool ok = gEngine->loadModel(
        mgr,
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

} // extern "C"
