package com.upscaler.app.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import com.upscaler.app.data.UpscaleModel
import com.upscaler.app.engine.NativeUpscaler
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class VideoMetadata(
    val width: Int,
    val height: Int,
    val durationUs: Long,
    val frameRate: Int,
    val rotation: Int,
    val hasAudio: Boolean
)

data class VideoProgress(
    val processedFrames: Int,
    val estimatedTotalFrames: Int,
    val progressFraction: Float,
    val etaSeconds: Long,
    val decodeMs: Long,
    val colorConvertMs: Long,
    val inferenceMs: Long,
    val encodeMs: Long,
    val usingVulkan: Boolean,
    val gpuName: String,
    val vulkanError: String
)

object VideoProcessor {

    fun readMetadata(context: Context, uri: Uri): VideoMetadata? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            var videoFormat: MediaFormat? = null
            var hasAudio = false
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoFormat == null) {
                    videoFormat = fmt
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                }
            }
            val vf = videoFormat ?: return null
            val width = vf.getInteger(MediaFormat.KEY_WIDTH)
            val height = vf.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (vf.containsKey(MediaFormat.KEY_DURATION)) {
                vf.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val fps = if (vf.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                vf.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 120)
            } else 30
            val rotation = if (vf.containsKey(MediaFormat.KEY_ROTATION)) {
                vf.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            VideoMetadata(width, height, durationUs, fps, rotation, hasAudio)
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    fun processVideoStreaming(
        context: Context,
        inputUri: Uri,
        outputFile: File,
        model: UpscaleModel,
        targetScale: Int,
        tileSize: Int,
        useVulkan: Boolean,
        cancelFlag: AtomicBoolean,
        onProgress: (VideoProgress) -> Unit
    ): Result<File> {
        val loadRes = NativeUpscaler.ensureModelLoaded(context, model, targetScale, useVulkan)
        if (loadRes.isFailure) {
            return Result.failure(loadRes.exceptionOrNull()!!)
        }

        val videoExtractor = MediaExtractor()
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        var srcFrameBmp: Bitmap? = null

        return try {
            videoExtractor.setDataSource(context, inputUri, null)

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrackIndex < 0) {
                    videoTrackIndex = i
                    videoFormat = fmt
                } else if (mime.startsWith("audio/") && audioTrackIndex < 0) {
                    audioTrackIndex = i
                    audioFormat = fmt
                }
            }

            if (videoTrackIndex < 0 || videoFormat == null) {
                return Result.failure(IllegalStateException("Track video tidak ditemukan"))
            }

            videoExtractor.selectTrack(videoTrackIndex)

            val srcW = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val fps = if (videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 120)
            } else 30
            val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else 0

            val cap = CodecCapabilitiesHelper.computeSafeOutputSize(srcW, srcH, targetScale)
            val outW = cap.outputWidth
            val outH = cap.outputHeight
            val nativeScale = model.nativeModelScale(targetScale)

            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
            videoFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )

            decoder = MediaCodec.createDecoderByType(videoMime).apply {
                configure(videoFormat, null, null, 0)
                start()
            }

            val bitrate = (outW.toLong() * outH * fps * 0.14)
                .roundToInt()
                .coerceIn(2_000_000, 40_000_000)

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            if (outputFile.exists()) outputFile.delete()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                if (rotation != 0) setOrientationHint(rotation)
            }

            var muxerAudioTrack = -1
            if (audioTrackIndex >= 0 && audioFormat != null) {
                muxerAudioTrack = muxer.addTrack(audioFormat)
            }
            var muxerVideoTrack = -1

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()

            var inputDone = false
            var decoderDone = false
            var encoderDone = false

            srcFrameBmp = Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888)

            val estimatedTotalFrames = if (durationUs > 0) {
                max(1, ((durationUs / 1_000_000.0) * fps).roundToInt())
            } else 1
            var processedFrames = 0
            val startTimeMs = System.currentTimeMillis()
            val gpuName = NativeUpscaler.getGpuName()
            var decodeAccumNs = 0L

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    val inIdx = encoder!!.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        encoder!!.queueInputBuffer(
                            inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                    }
                }
                while (true) {
                    val outIdx = encoder!!.dequeueOutputBuffer(encInfo, if (endOfStream) 10_000 else 0)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerVideoTrack = muxer!!.addTrack(encoder!!.outputFormat)
                                muxer!!.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val encodedBuf = encoder!!.getOutputBuffer(outIdx)
                            if (encodedBuf != null && encInfo.size > 0 &&
                                (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted
                            ) {
                                encodedBuf.position(encInfo.offset)
                                encodedBuf.limit(encInfo.offset + encInfo.size)
                                muxer!!.writeSampleData(muxerVideoTrack, encodedBuf, encInfo)
                            }
                            val isEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder!!.releaseOutputBuffer(outIdx, false)
                            if (isEos) {
                                encoderDone = true
                                break
                            }
                        }
                    }
                }
            }

            while (!encoderDone && !cancelFlag.get()) {
                // Feed decoder
                if (!inputDone) {
                    val tDec0 = System.nanoTime()
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
                        val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val pts = videoExtractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            videoExtractor.advance()
                        }
                    }
                    decodeAccumNs += System.nanoTime() - tDec0
                }

                // Drain decoder -> Upscale -> Feed encoder
                if (!decoderDone) {
                    val tDecOut0 = System.nanoTime()
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                    decodeAccumNs += System.nanoTime() - tDecOut0
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                        outIdx >= 0 -> {
                            val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            val hasFrame = decInfo.size > 0
                            if (hasFrame && !cancelFlag.get()) {
                                val tImg0 = System.nanoTime()
                                val decImage = decoder.getOutputImage(outIdx)
                                decodeAccumNs += System.nanoTime() - tImg0
                                if (decImage != null) {
                                    val tYuvToRgb0 = System.nanoTime()
                                    NativeUpscaler.yuv420ImageToBitmap(decImage, srcFrameBmp)
                                    decImage.close()
                                    var colorNs = System.nanoTime() - tYuvToRgb0

                                    val tInf0 = System.nanoTime()
                                    val upscaleRes = NativeUpscaler.upscaleBitmap(
                                        context = context,
                                        source = srcFrameBmp,
                                        model = model,
                                        targetScale = targetScale,
                                        tileSize = tileSize,
                                        useVulkan = useVulkan,
                                        onProgress = { _, _ -> }
                                    )
                                    val infMs = (System.nanoTime() - tInf0) / 1_000_000L

                                    if (upscaleRes.isFailure) {
                                        decoder.releaseOutputBuffer(outIdx, false)
                                        return Result.failure(upscaleRes.exceptionOrNull()!!)
                                    }

                                    val tScale0 = System.nanoTime()
                                    val upscaledBmp = upscaleRes.getOrThrow()
                                    val encInputBmp = if (upscaledBmp.width != outW || upscaledBmp.height != outH) {
                                        Bitmap.createScaledBitmap(upscaledBmp, outW, outH, true).also {
                                            if (it !== upscaledBmp) upscaledBmp.recycle()
                                        }
                                    } else {
                                        upscaledBmp
                                    }
                                    colorNs += System.nanoTime() - tScale0

                                    // Feed into encoder
                                    val tEnc0 = System.nanoTime()
                                    var encDrainNs = 0L
                                    var queued = false
                                    while (!queued && !cancelFlag.get()) {
                                        val encInIdx = encoder.dequeueInputBuffer(10_000)
                                        if (encInIdx >= 0) {
                                            val encImage = encoder.getInputImage(encInIdx)
                                            if (encImage != null) {
                                                val tRgbToYuv0 = System.nanoTime()
                                                NativeUpscaler.bitmapToYuv420Image(encInputBmp, encImage)
                                                encImage.close()
                                                colorNs += System.nanoTime() - tRgbToYuv0
                                                encoder.queueInputBuffer(
                                                    encInIdx, 0,
                                                    outW * outH * 3 / 2,
                                                    decInfo.presentationTimeUs,
                                                    0
                                                )
                                                queued = true
                                            } else {
                                                encoder.queueInputBuffer(encInIdx, 0, 0, decInfo.presentationTimeUs, 0)
                                                queued = true
                                            }
                                        } else {
                                            drainEncoder(false)
                                        }
                                    }
                                    encInputBmp.recycle()
                                    encDrainNs = System.nanoTime() - tEnc0

                                    val tRelease0 = System.nanoTime()
                                    decoder.releaseOutputBuffer(outIdx, false)
                                    val releaseNs = System.nanoTime() - tRelease0

                                    val tDrain0 = System.nanoTime()
                                    if (isEos) {
                                        decoderDone = true
                                        drainEncoder(true)
                                    } else {
                                        drainEncoder(false)
                                    }
                                    val drainNs = System.nanoTime() - tDrain0

                                    val decMs = (decodeAccumNs + releaseNs) / 1_000_000L
                                    decodeAccumNs = 0L
                                    val colorMs = colorNs / 1_000_000L
                                    val encMs = (encDrainNs + drainNs - colorNs.coerceAtMost(encDrainNs)) / 1_000_000L

                                    processedFrames++
                                    val elapsedMs = max(1L, System.currentTimeMillis() - startTimeMs)
                                    val progress = if (durationUs > 0) {
                                        (decInfo.presentationTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
                                    } else {
                                        (processedFrames.toFloat() / estimatedTotalFrames).coerceIn(0f, 1f)
                                    }
                                    val etaSec = if (processedFrames >= 2 && progress > 0.01f) {
                                        (((elapsedMs / progress) - elapsedMs) / 1000.0).roundToLong().coerceAtLeast(0L)
                                    } else -1L

                                    onProgress(
                                        VideoProgress(
                                            processedFrames = processedFrames,
                                            estimatedTotalFrames = max(processedFrames, estimatedTotalFrames),
                                            progressFraction = progress,
                                            etaSeconds = etaSec,
                                            decodeMs = decMs,
                                            colorConvertMs = colorMs,
                                            inferenceMs = infMs,
                                            encodeMs = encMs.coerceAtLeast(0L),
                                            usingVulkan = NativeUpscaler.isUsingVulkan(),
                                            gpuName = gpuName,
                                            vulkanError = NativeUpscaler.getVulkanErrorReason()
                                        )
                                    )
                                    continue
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if (isEos) {
                                decoderDone = true
                                drainEncoder(true)
                            } else {
                                drainEncoder(false)
                            }
                        }
                    }
                }
            }

            if (cancelFlag.get()) {
                outputFile.delete()
                return Result.failure(IllegalStateException("Dibatalkan oleh pengguna"))
            }

            // Passthrough original audio track without re-encoding
            if (muxerAudioTrack >= 0 && muxerStarted) {
                audioExtractor = MediaExtractor().apply {
                    setDataSource(context, inputUri, null)
                    selectTrack(audioTrackIndex)
                }
                val audioBuf = ByteBuffer.allocate(512 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (!cancelFlag.get()) {
                    audioBuf.clear()
                    val sampleSize = audioExtractor.readSampleData(audioBuf, 0)
                    if (sampleSize < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = audioExtractor.sampleTime
                    audioInfo.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo)
                    audioExtractor.advance()
                }
            }

            Result.success(outputFile)
        } catch (t: Throwable) {
            outputFile.delete()
            Result.failure(t)
        } finally {
            srcFrameBmp?.recycle()
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor?.release() }
        }
    }
}
