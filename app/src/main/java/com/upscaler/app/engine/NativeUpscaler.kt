package com.upscaler.app.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import com.upscaler.app.data.UpscaleModel
import java.io.File
import java.nio.ByteBuffer

fun interface TileProgressCallback {
    fun onProgress(completedTiles: Int, totalTiles: Int)
}

object NativeUpscaler {
    init {
        System.loadLibrary("upscaler_native")
    }

    private var loadedKey: String? = null
    @Volatile
    private var vulkanFailedForSession: Boolean = false
    @Volatile
    private var lastVulkanError: String = ""

    private external fun nativeIsVulkanAvailable(): Boolean
    private external fun nativeIsUsingVulkan(): Boolean
    private external fun nativeGetGpuName(): String
    private external fun nativeGetVulkanFallbackReason(): String
    private external fun nativeGetLastError(): String
    private external fun nativeRunSingleTileDiagnostic(
        paramPath: String,
        binPath: String,
        tileSize: Int,
        useFp16: Boolean
    ): String
    private external fun nativeCancel()
    private external fun nativeLoadModel(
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
    private external fun nativeYuv420ToBitmap(
        yBuffer: ByteBuffer,
        yRowStride: Int,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        uvRowStride: Int,
        uvPixelStride: Int,
        width: Int,
        height: Int,
        dstBitmap: Bitmap
    ): Boolean
    private external fun nativeBitmapToYuv420(
        srcBitmap: Bitmap,
        yBuffer: ByteBuffer,
        yRowStride: Int,
        uBuffer: ByteBuffer,
        uRowStride: Int,
        uPixelStride: Int,
        vBuffer: ByteBuffer,
        vRowStride: Int,
        vPixelStride: Int,
        width: Int,
        height: Int
    ): Boolean

    fun yuv420ImageToBitmap(image: Image, dstBitmap: Bitmap): Boolean {
        val planes = image.planes
        return nativeYuv420ToBitmap(
            planes[0].buffer,
            planes[0].rowStride,
            planes[1].buffer,
            planes[2].buffer,
            planes[1].rowStride,
            planes[1].pixelStride,
            image.width,
            image.height,
            dstBitmap
        )
    }

    fun bitmapToYuv420Image(srcBitmap: Bitmap, dstImage: Image): Boolean {
        val planes = dstImage.planes
        return nativeBitmapToYuv420(
            srcBitmap,
            planes[0].buffer,
            planes[0].rowStride,
            planes[1].buffer,
            planes[1].rowStride,
            planes[1].pixelStride,
            planes[2].buffer,
            planes[2].rowStride,
            planes[2].pixelStride,
            dstImage.width,
            dstImage.height
        )
    }

    fun isVulkanAvailable(): Boolean = nativeIsVulkanAvailable()

    fun isUsingVulkan(): Boolean = nativeIsUsingVulkan()

    fun getGpuName(): String = nativeGetGpuName()

    fun getVulkanErrorReason(): String = lastVulkanError.ifBlank { nativeGetVulkanFallbackReason() }

    fun runSingleTileDiagnostic(
        context: Context,
        model: UpscaleModel,
        targetScale: Int,
        tileSize: Int,
        useFp16: Boolean
    ): String {
        val paramFile = extractAssetIfNeeded(context, model.paramAssetPath(targetScale))
        val binFile = extractAssetIfNeeded(context, model.binAssetPath(targetScale))
        return nativeRunSingleTileDiagnostic(
            paramFile.absolutePath,
            binFile.absolutePath,
            tileSize,
            useFp16
        )
    }

    fun getLastError(): String = nativeGetLastError()

    fun resetVulkanFailure() {
        vulkanFailedForSession = false
        lastVulkanError = ""
    }

    fun cancel() {
        nativeCancel()
    }

    fun unload() {
        loadedKey = null
        nativeUnloadModel()
    }

    private fun extractAssetIfNeeded(context: Context, assetPath: String): File {
        val outFile = File(context.filesDir, assetPath)
        outFile.parentFile?.mkdirs()
        if (outFile.exists() && outFile.length() > 0L) {
            return outFile
        }
        context.assets.open(assetPath).use { input ->
            outFile.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        return outFile
    }

    @Synchronized
    fun ensureModelLoaded(
        context: Context,
        model: UpscaleModel,
        targetScale: Int,
        useVulkan: Boolean
    ): Result<Unit> {
        val effectiveVulkan = useVulkan && !vulkanFailedForSession
        val paramAsset = model.paramAssetPath(targetScale)
        val binAsset = model.binAssetPath(targetScale)
        val nativeScale = model.nativeModelScale(targetScale)
        val key = "$paramAsset|$binAsset|$nativeScale|$effectiveVulkan"
        if (loadedKey == key) {
            return Result.success(Unit)
        }
        val paramFile = extractAssetIfNeeded(context, paramAsset)
        val binFile = extractAssetIfNeeded(context, binAsset)
        val ok = nativeLoadModel(
            paramFile.absolutePath,
            binFile.absolutePath,
            nativeScale,
            effectiveVulkan
        )
        return if (ok) {
            if (effectiveVulkan && !nativeIsUsingVulkan()) {
                vulkanFailedForSession = true
                lastVulkanError = nativeGetVulkanFallbackReason()
                val cpuKey = "$paramAsset|$binAsset|$nativeScale|false"
                loadedKey = cpuKey
            } else {
                loadedKey = key
            }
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
        val effectiveVulkan = useVulkan && !vulkanFailedForSession
        var loadResult = ensureModelLoaded(context, model, targetScale, effectiveVulkan)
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

        var ok = nativeUpscaleBitmap(
            argbSrc,
            nativeOut,
            tileSize,
            10,
            callback
        )

        // If Vulkan inference failed, record exact error, disable Vulkan for this session, and retry on CPU once
        if (!ok && effectiveVulkan && !nativeGetLastError().contains("Cancelled", ignoreCase = true)) {
            lastVulkanError = nativeGetLastError()
            vulkanFailedForSession = true
            loadedKey = null
            loadResult = ensureModelLoaded(context, model, targetScale, false)
            if (loadResult.isSuccess) {
                ok = nativeUpscaleBitmap(
                    argbSrc,
                    nativeOut,
                    tileSize,
                    10,
                    callback
                )
            }
        }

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
