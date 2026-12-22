package com.upscaler.app.data

enum class UpscaleModel(
    val id: String,
    val displayName: String,
    val description: String,
    val supportedScales: List<Int>
) {
    REALESRGAN_X4PLUS(
        id = "realesrgan-x4plus",
        displayName = "Real-ESRGAN x4plus",
        description = "Terbaik untuk foto nyata & detail tekstur",
        supportedScales = listOf(2, 3, 4)
    ),
    REALESRGAN_X4PLUS_ANIME(
        id = "realesrgan-x4plus-anime",
        displayName = "Real-ESRGAN x4plus Anime",
        description = "Khusus ilustrasi & gambar anime resolusi tinggi",
        supportedScales = listOf(2, 3, 4)
    ),
    REALESR_ANIMEVIDEOV3(
        id = "realesr-animevideov3",
        displayName = "RealESR AnimeVideo v3",
        description = "Ringan & cepat untuk video anime maupun foto",
        supportedScales = listOf(2, 3, 4)
    );

    fun paramAssetPath(targetScale: Int): String = when (this) {
        REALESRGAN_X4PLUS -> "models/realesrgan-x4plus.param"
        REALESRGAN_X4PLUS_ANIME -> "models/realesrgan-x4plus-anime.param"
        REALESR_ANIMEVIDEOV3 -> "models/realesr-animevideov3-x$targetScale.param"
    }

    fun binAssetPath(targetScale: Int): String = when (this) {
        REALESRGAN_X4PLUS -> "models/realesrgan-x4plus.bin"
        REALESRGAN_X4PLUS_ANIME -> "models/realesrgan-x4plus-anime.bin"
        REALESR_ANIMEVIDEOV3 -> "models/realesr-animevideov3-x$targetScale.bin"
    }

    fun nativeModelScale(targetScale: Int): Int = when (this) {
        REALESRGAN_X4PLUS, REALESRGAN_X4PLUS_ANIME -> 4
        REALESR_ANIMEVIDEOV3 -> targetScale
    }
}
