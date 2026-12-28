package com.example.dysync

import kotlin.random.Random

/**
 * 播放速度状态：用户选定的倍速是唯一数据源，
 * 长按只是按住期间的临时加速，松手必须恢复到选定倍速。
 * 纯逻辑，不依赖 Android，方便单元测试。
 */
class SpeedState(
    val speeds: List<Float> = listOf(1.0f, 1.25f, 1.5f, 2.0f)
) {
    var selectedIndex: Int = 0
        private set

    var boosting: Boolean = false
        private set

    val selectedSpeed: Float get() = speeds[selectedIndex]

    /** 实际应用到播放器的速度：长按加速时至少 2.0x，否则为选定倍速。 */
    val effectiveSpeed: Float
        get() = if (boosting) maxOf(BOOST_SPEED, selectedSpeed) else selectedSpeed

    /** 循环切换选定倍速，返回新的选定倍速。加速中切换也不影响松手后的恢复值。 */
    fun cycle(): Float {
        selectedIndex = (selectedIndex + 1) % speeds.size
        return selectedSpeed
    }

    /** 开始长按加速；状态发生变化时返回 true。 */
    fun startBoost(): Boolean {
        if (boosting) return false
        boosting = true
        return true
    }

    /** 结束长按加速（松手/取消/切页/暂停都应调用）；状态发生变化时返回 true。 */
    fun endBoost(): Boolean {
        if (!boosting) return false
        boosting = false
        return true
    }

    fun label(): String = "${selectedSpeed}x"

    companion object {
        const val BOOST_SPEED = 2.0f
    }
}

/** 播放模式：单曲循环 / 随机播放 / 顺序播放。 */
enum class PlaybackMode(val storageValue: String, val label: String) {
    LOOP("loop", "循环"),
    RANDOM("random", "随机"),
    SEQUENTIAL("sequential", "顺序");

    fun next(): PlaybackMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromStorage(value: String?): PlaybackMode =
            entries.firstOrNull { it.storageValue == value } ?: LOOP
    }
}

/** 当前视频播完（ENDED）后要执行的动作。 */
sealed interface EndedAction {
    /** 单曲循环：回到开头重播当前条。 */
    data object Replay : EndedAction

    /** 跳到指定位置播放（随机/顺序下一条）。 */
    data class GoTo(val position: Int) : EndedAction

    /** 已在已加载列表末尾但服务端还有更多：先加载下一页，加载完再前进。 */
    data object LoadMoreThenNext : EndedAction

    /** 没有下一条，停住。 */
    data object Stop : EndedAction
}

object PlaybackModeLogic {

    /**
     * 播完决策（纯逻辑）：三种模式都由 ENDED 事件统一处理，
     * 不再依赖 ExoPlayer repeatMode（REPEAT_MODE_ONE 会吞掉 ENDED，
     * 且预加载播放器切换时 repeat 状态容易与模式不一致，用户感知为“按钮没作用”）。
     * [hasMore] 表示服务端还有未加载的条目。
     */
    fun onEnded(
        mode: PlaybackMode,
        current: Int,
        size: Int,
        hasMore: Boolean,
        random: Random = Random.Default
    ): EndedAction {
        if (size <= 0 || current !in 0 until size) return EndedAction.Stop
        return when (mode) {
            PlaybackMode.LOOP -> EndedAction.Replay
            PlaybackMode.SEQUENTIAL -> when {
                current + 1 < size -> EndedAction.GoTo(current + 1)
                hasMore -> EndedAction.LoadMoreThenNext
                else -> EndedAction.Stop
            }
            PlaybackMode.RANDOM -> {
                val target = nextPosition(mode, current, size, random)
                when {
                    target != null -> EndedAction.GoTo(target)
                    hasMore -> EndedAction.LoadMoreThenNext
                    else -> EndedAction.Replay
                }
            }
        }
    }

    /**
     * 随机模式下用户上滑（手动下一条）时应跳到的位置：
     * 在已加载列表里随机选一条（不与当前重复）；列表太小时返回 null 走正常相邻切换。
     */
    fun randomSwipeTarget(current: Int, size: Int, random: Random = Random.Default): Int? =
        if (size > 2) nextPosition(PlaybackMode.RANDOM, current, size, random) else null

    /**
     * 当前视频播放结束时应跳到的位置；返回 null 表示不跳转。
     * 随机模式保证不与当前条目重复（列表多于 1 条时）。
     */
    fun nextPosition(
        mode: PlaybackMode,
        current: Int,
        size: Int,
        random: Random = Random.Default
    ): Int? {
        if (size <= 0 || current !in 0 until size) return null
        return when (mode) {
            PlaybackMode.LOOP -> null
            PlaybackMode.SEQUENTIAL -> if (current + 1 < size) current + 1 else null
            PlaybackMode.RANDOM -> {
                if (size == 1) null
                else {
                    var target = random.nextInt(size - 1)
                    if (target >= current) target++
                    target
                }
            }
        }
    }
}

/** 屏幕常亮决策（纯逻辑，可测）：只在真正播放/缓冲中保持，暂停即清除。 */
object KeepScreenOnLogic {

    /**
     * [isPlaying] 实际出画出声中；[isBuffering] 缓冲中（首帧/卡顿恢复期别让屏幕暗下去）；
     * [playWhenReady] 用户意图播放；[userPaused] 用户手动暂停。
     * 音频焦点被抢（来电/其他 App）时 isPlaying=false 且不在缓冲 -> 清除常亮；
     * 焦点恢复自动续播后由播放事件重新点亮。
     */
    fun shouldKeep(
        isPlaying: Boolean,
        isBuffering: Boolean,
        playWhenReady: Boolean,
        userPaused: Boolean
    ): Boolean = !userPaused && playWhenReady && (isPlaying || isBuffering)
}

/** 进程恢复待恢复进度的清理决策（纯逻辑，可测）。 */
object PendingRestoreLogic {

    /**
     * 定位目标失败（条目已删/翻页未找到/加载失败）时，是否清掉待恢复进度。
     * 只清与失败目标同一 id 的待恢复：不清的话之后手动滑到该条会被意外 seek
     * 到旧进度；误清别的 id 则会丢掉本可恢复的进度。
     */
    fun shouldClearOnLocateFailure(pendingRestoreId: String?, failedTargetId: String?): Boolean =
        pendingRestoreId != null && pendingRestoreId == failedTargetId
}

/** 详情页用的格式化工具（纯逻辑，可测）。 */
object DetailFormat {

    fun fileSize(bytes: Long): String = when {
        bytes <= 0 -> "未知"
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    }

    /** 毫秒时长 -> m:ss 或 h:mm:ss；未知（<=0）返回“未知”。 */
    fun duration(ms: Long): String {
        if (ms <= 0) return "未知"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /**
     * 服务端时间 -> "2026-12-01 20:30"；空返回“未知”。
     * 直连是 ISO 字符串 "2026-12-01T20:30:00"，bridge 是 epoch 毫秒数字字符串。
     */
    fun dateTime(raw: String): String {
        val text = raw.trim()
        if (text.isBlank() || text == "0") return "未知"
        text.toLongOrNull()?.let { epoch ->
            val ms = if (epoch > 10_000_000_000L) epoch else epoch * 1000
            return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date(ms))
        }
        val normalized = text.replace('T', ' ')
        // 去掉秒和小数部分，只保留到分钟
        val minutePart = normalized.substringBeforeLast(':', normalized)
        return if (minutePart.length >= 16) minutePart.substring(0, 16) else normalized
    }
}
