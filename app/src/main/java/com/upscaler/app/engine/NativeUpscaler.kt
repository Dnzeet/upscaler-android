package com.upscaler.app.engine

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import com.upscaler.app.data.UpscaleModel

fun interface TileProgressCallback {
    fun onProgress(completedTiles: Int, totalTiles: Int)
}

object NativeUpscaler {
    init {
        System.loadLibrary("upscaler_native")
    }

    private var loadedKey: String? = null

    private external fun nativeIsVulkanAvailable(): Boolean
    private external fun nativeGetGpuName(): String
    private external fun nativeGetLastError(): String
    private external fun nativeCancel()
    private external fun nativeLoadModel(
        assetManager: AssetManager,
        paramPath: String,
        binPath: String,
        modelScale: Int,
        useVulkan: Boolean
    ): Boolean
    private external fun nativeUnloadModel()
    private external fun nativeUpscaleBitmap(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        tileSize: Int,
        tilePad: Int,
        progressCallback: TileProgressCallback?
    ): Boolean

    fun isVulkanAvailable(): Boolean = nativeIsVulkanAvailable()

    fun getGpuName(): String = nativeGetGpuName()

    fun getLastError(): String = nativeGetLastError()

    fun cancel() {
        nativeCancel()
    }

    fun unload() {
        loadedKey = null
        nativeUnloadModel()
    }

    @Synchronized
    fun ensureModelLoaded(
        context: Context,
        model: UpscaleModel,
        targetScale: Int,
        useVulkan: Boolean
    ): Result<Unit> {
        val paramPath = model.paramAssetPath(targetScale)
        val binPath = model.binAssetPath(targetScale)
        val nativeScale = model.nativeModelScale(targetScale)
        val key = "$paramPath|$binPath|$nativeScale|$useVulkan"
        if (loadedKey == key) {
            return Result.success(Unit)
        }
        val ok = nativeLoadModel(
            context.assets,
            paramPath,
            binPath,
            nativeScale,
            useVulkan
        )
        return if (ok) {
            loadedKey = key
            Result.success(Unit)
        } else {
            loadedKey = null
            Result.failure(IllegalStateException(nativeGetLastError().ifBlank { "Gagal memuat model" }))
        }
    }

    fun upscaleBitmap(
        context: Context,
        source: Bitmap,
        model: UpscaleModel,
        targetScale: Int,
        tileSize: Int,
        useVulkan: Boolean,
        onProgress: (completedTiles: Int, totalTiles: Int) -> Unit
    ): Result<Bitmap> {
        val loadResult = ensureModelLoaded(context, model, targetScale, useVulkan)
        if (loadResult.isFailure) {
            return Result.failure(loadResult.exceptionOrNull()!!)
        }

        val argbSrc = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val nativeScale = model.nativeModelScale(targetScale)
        val nativeOutW = argbSrc.width * nativeScale
        val nativeOutH = argbSrc.height * nativeScale
        val nativeOut = Bitmap.createBitmap(nativeOutW, nativeOutH, Bitmap.Config.ARGB_8888)

        val callback = TileProgressCallback { done, total ->
            onProgress(done, total)
        }

        val ok = nativeUpscaleBitmap(
            argbSrc,
            nativeOut,
            tileSize,
            10,
            callback
        )

        if (argbSrc !== source) {
            argbSrc.recycle()
        }

        if (!ok) {
            nativeOut.recycle()
            return Result.failure(IllegalStateException(nativeGetLastError().ifBlank { "Proses upscale gagal" }))
        }

        if (targetScale == nativeScale) {
            return Result.success(nativeOut)
        }

        val finalW = source.width * targetScale
        val finalH = source.height * targetScale
        val resized = Bitmap.createScaledBitmap(nativeOut, finalW, finalH, true)
        if (resized !== nativeOut) {
            nativeOut.recycle()
        }
        return Result.success(resized)
    }
}
