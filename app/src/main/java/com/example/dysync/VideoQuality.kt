package com.example.dysync

/**
 * 播放画质纯逻辑：画面填充策略、画质诊断文案、解码错误判定。
 * 源文件是 bridge Range 透传的原画，App 侧能做的是不额外损失 + 显示优化；
 * 诊断信息让「糊是源的问题还是播放的问题」可判定。纯逻辑可单测。
 */

/** 画面填充：智能（宽高比接近才铺满）/ 铺满裁切 / 完整显示。 */
enum class ResizePolicy(val prefValue: String, val label: String) {
    SMART("smart", "智能填充"),
    FILL("fill", "铺满裁切"),
    FIT("fit", "完整显示");

    companion object {
        const val PREF_KEY = "resize_mode"

        fun fromPref(value: String?): ResizePolicy =
            entries.firstOrNull { it.prefValue == value } ?: SMART
    }
}

object VideoQuality {
    /**
     * 智能模式允许的最大裁切比例：铺满时被裁掉的画面占比超过它就完整显示。
     * 9:16 竖屏源在 19.5:9 长屏上裁切约 20%（抖音式铺满，可接受）；
     * 4:5/1:1 源裁切 40%+，完整显示少裁切也少放大。
     */
    const val SMART_MAX_CROP_FRACTION = 0.28

    /** 返回 true=铺满裁切（ZOOM），false=完整显示（FIT）。尺寸未知时完整显示。 */
    fun shouldZoom(
        policy: ResizePolicy,
        videoWidth: Int,
        videoHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (videoWidth <= 0 || videoHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) {
            return false
        }
        return when (policy) {
            ResizePolicy.FILL -> true
            ResizePolicy.FIT -> false
            ResizePolicy.SMART -> {
                // 横屏视频完整显示不裁切（与旧行为一致）
                if (videoWidth > videoHeight) return false
                val videoAspect = videoWidth.toDouble() / videoHeight
                val screenAspect = screenWidth.toDouble() / screenHeight
                val crop = 1.0 - minOf(videoAspect, screenAspect) / maxOf(videoAspect, screenAspect)
                crop <= SMART_MAX_CROP_FRACTION
            }
        }
    }

    /** Media3 PlaybackException 解码类错误码 4001–4006（硬解失败/格式不支持等）。 */
    fun isDecoderErrorCode(errorCode: Int): Boolean = errorCode in 4001..4006

    fun bitrateText(bitrate: Int): String = when {
        bitrate <= 0 -> "未知"
        bitrate >= 1_000_000 -> "%.1f Mbps".format(bitrate / 1_000_000.0)
        else -> "${bitrate / 1000} kbps"
    }
}

/** 当前条目的实际解码诊断（详情弹层 + 日志共用）。 */
data class VideoDiagnostics(
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Int = 0,
    val codec: String = "",
    val frameRate: Float = 0f,
    val decoderName: String = ""
) {
    fun formatLine(): String {
        val parts = mutableListOf<String>()
        if (width > 0 && height > 0) parts += "${width}x${height}"
        if (frameRate > 0f) parts += "${frameRate.toInt()}fps"
        parts += VideoQuality.bitrateText(bitrate)
        if (codec.isNotBlank()) parts += codec
        if (decoderName.isNotBlank()) parts += decoderName
        return parts.joinToString(" · ")
    }
}
