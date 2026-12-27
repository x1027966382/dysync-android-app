package com.example.dysync

/**
 * 信息流播放状态集中持有者：当前页、双播放器轮换、预载目标、暂停/重试状态
 * 的唯一数据源。MainActivity 通过属性委托读写，不再散落多个 var。
 * 纯逻辑可单测；播放器实例本身仍由 Activity 持有（生命周期绑定）。
 */
class FeedPlaybackState {
    var currentPosition: Int = -1
    var currentPlayerIndex: Int = 0
        private set
    var userPaused: Boolean = false
    var nextRandomPosition: Int = -1
    var errorRetryId: String? = null
    /** 已切软解兜底的条目 id；解码器选择器据此把软件解码器排前面。 */
    var decoderFallbackId: String? = null
    /** 最近一次切页方向：+1 上滑前进 / -1 下滑回看，预载据此选目标。 */
    var lastDirection: Int = 1
        private set

    fun noteMove(from: Int, to: Int) {
        if (from >= 0 && to != from) lastDirection = if (to > from) 1 else -1
    }

    val preloadPlayerIndex: Int get() = 1 - currentPlayerIndex

    /** 预载播放器切为当前播放器（双播放器轮换，保持预载不重新缓冲）。 */
    fun swapToPreload() {
        currentPlayerIndex = preloadPlayerIndex
    }

    /** 切到新条目：记录位置、清暂停与随机预选。 */
    fun moveTo(position: Int) {
        currentPosition = position
        userPaused = false
    }

    fun resetForNewFeed() {
        currentPosition = -1
        nextRandomPosition = -1
        userPaused = false
        errorRetryId = null
        decoderFallbackId = null
    }
}

/**
 * 预载策略（可配置）：是否预载、当前条播稳后延迟多久开始预载。
 * 循环模式不预载；关闭预载省流量/解码器，代价是切下一条要现缓冲。
 */
data class PreloadPolicy(
    val enabled: Boolean = true,
    val delayMs: Long = DEFAULT_DELAY_MS
) {
    fun shouldPreload(mode: PlaybackMode): Boolean =
        enabled && mode != PlaybackMode.LOOP

    /**
     * 预载目标位置；随机模式用预选位置，顺序模式按最近滑动方向取相邻条
     * （回看时预载上一条，方向端到头则回退另一侧），循环/关闭返回 -1。
     */
    fun targetPosition(
        mode: PlaybackMode, current: Int, size: Int, nextRandom: Int, direction: Int = 1
    ): Int {
        if (!shouldPreload(mode) || current < 0 || size <= 0) return -1
        return when (mode) {
            PlaybackMode.SEQUENTIAL -> {
                val dir = if (direction < 0) -1 else 1
                (current + dir).takeIf { it in 0 until size }
                    ?: (current - dir).takeIf { it in 0 until size } ?: -1
            }
            PlaybackMode.RANDOM -> nextRandom.takeIf { it in 0 until size && it != current } ?: -1
            PlaybackMode.LOOP -> -1
        }
    }

    companion object {
        const val DEFAULT_DELAY_MS = 1_500L
        const val PREF_ENABLED = "preload_enabled"
        const val PREF_DELAY_MS = "preload_delay_ms"

        fun fromPrefs(enabled: Boolean, delayMs: Long): PreloadPolicy =
            PreloadPolicy(enabled, delayMs.coerceIn(0L, 10_000L))
    }
}
