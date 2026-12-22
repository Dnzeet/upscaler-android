package com.upscaler.app.video

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import kotlin.math.min
import kotlin.math.roundToInt

data class EncoderCapabilityResult(
    val outputWidth: Int,
    val outputHeight: Int,
    val maxSupportedWidth: Int,
    val maxSupportedHeight: Int,
    val wasClamped: Boolean,
    val mimeType: String
)

object CodecCapabilitiesHelper {

    fun computeSafeOutputSize(
        srcWidth: Int,
        srcHeight: Int,
        scale: Int,
        mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
    ): EncoderCapabilityResult {
        val desiredW = srcWidth * scale
        val desiredH = srcHeight * scale

        val videoCaps = findEncoderCapabilities(mimeType)
            ?: return EncoderCapabilityResult(
                outputWidth = desiredW and 1.inv(),
                outputHeight = desiredH and 1.inv(),
                maxSupportedWidth = desiredW,
                maxSupportedHeight = desiredH,
                wasClamped = false,
                mimeType = mimeType
            )

        val wAlign = videoCaps.widthAlignment.coerceAtLeast(2)
        val hAlign = videoCaps.heightAlignment.coerceAtLeast(2)
        val maxW = videoCaps.supportedWidths.upper
        val maxH = videoCaps.supportedHeights.upper

        fun alignDown(value: Int, align: Int): Int = (value / align) * align

        var candidateW = alignDown(desiredW, wAlign).coerceAtLeast(wAlign)
        var candidateH = alignDown(desiredH, hAlign).coerceAtLeast(hAlign)

        if (videoCaps.isSizeSupported(candidateW, candidateH)) {
            return EncoderCapabilityResult(
                outputWidth = candidateW,
                outputHeight = candidateH,
                maxSupportedWidth = maxW,
                maxSupportedHeight = maxH,
                wasClamped = false,
                mimeType = mimeType
            )
        }

        // Clamp proportionally to fit encoder max bounds and macroblock/pixel limits
        val ratio = min(
            maxW.toDouble() / desiredW.toDouble(),
            maxH.toDouble() / desiredH.toDouble()
        ).coerceAtMost(1.0)

        var factor = ratio
        repeat(20) {
            val w = alignDown((desiredW * factor).roundToInt(), wAlign).coerceAtLeast(wAlign)
            val h = alignDown((desiredH * factor).roundToInt(), hAlign).coerceAtLeast(hAlign)
            if (videoCaps.isSizeSupported(w, h)) {
                return EncoderCapabilityResult(
                    outputWidth = w,
                    outputHeight = h,
                    maxSupportedWidth = maxW,
                    maxSupportedHeight = maxH,
                    wasClamped = true,
                    mimeType = mimeType
                )
            }
            factor *= 0.92
        }

        return EncoderCapabilityResult(
            outputWidth = alignDown(min(desiredW, maxW), wAlign).coerceAtLeast(wAlign),
            outputHeight = alignDown(min(desiredH, maxH), hAlign).coerceAtLeast(hAlign),
            maxSupportedWidth = maxW,
            maxSupportedHeight = maxH,
            wasClamped = true,
            mimeType = mimeType
        )
    }

    private fun findEncoderCapabilities(mimeType: String): MediaCodecInfo.VideoCapabilities? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (!info.isEncoder) continue
            if (mimeType in info.supportedTypes) {
                return runCatching {
                    info.getCapabilitiesForType(mimeType).videoCapabilities
                }.getOrNull()
            }
        }
        return null
    }
}
