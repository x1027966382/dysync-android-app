package com.example.dysync

/**
 * 返回导航栈（方案 B）：进入新筛选层（博主/搜索/收藏夹）前把当前信息流
 * 状态压栈，按返回时原地恢复，不重新请求、不丢位置。
 * 这里只放纯逻辑，便于单元测试；Activity 负责采集/恢复。
 */

/** 一层信息流的完整快照。items 已按上限裁剪（见 [FeedStateStack.trimItems]）。 */
data class FeedStateSnapshot(
    val type: String?,
    val cateId: String?,
    val cateName: String?,
    val authorId: String?,
    val authorName: String?,
    val keyword: String?,
    val seed: Int,
    val items: List<FeedItem>,
    val nextPage: Int,
    val total: Int,
    val feedPageSize: Int,
    val currentPosition: Int,
    val playbackPositionMs: Long,
    val userPaused: Boolean,
    val tabIndex: Int,
    /** bridge 风格分类筛选（与页签/博主/搜索正交），null 表示全部风格。 */
    val category: String? = null
) {
    val hasFilter: Boolean
        get() = authorId != null || keyword != null || cateId != null || category != null
}

class FeedStateStack(
    private val maxDepth: Int = MAX_DEPTH
) {
    private val stack = ArrayDeque<FeedStateSnapshot>()

    val size: Int get() = stack.size
    val isEmpty: Boolean get() = stack.isEmpty()

    /** 压栈；超过深度上限丢弃最旧的一层，避免无限堆积。 */
    fun push(snapshot: FeedStateSnapshot) {
        stack.addLast(snapshot)
        while (stack.size > maxDepth) stack.removeFirst()
    }

    fun pop(): FeedStateSnapshot? = if (stack.isEmpty()) null else stack.removeLast()

    fun peek(): FeedStateSnapshot? = stack.lastOrNull()

    fun clear() = stack.clear()

    companion object {
        const val MAX_DEPTH = 10
        const val MAX_ITEMS = 300

        /**
         * 裁剪快照条目到 [MAX_ITEMS]：以当前位置为中心取窗口，
         * 返回 (裁剪后条目, 调整后的位置)。窗口外的条目返回后靠分页去重补回，
         * nextPage 不变，appendItems 按 id 去重所以不会重复。
         */
        fun trimItems(
            items: List<FeedItem>,
            currentPosition: Int,
            maxItems: Int = MAX_ITEMS
        ): Pair<List<FeedItem>, Int> {
            if (items.size <= maxItems) {
                return items.toList() to currentPosition.coerceIn(-1, items.size - 1)
            }
            val pos = currentPosition.coerceIn(0, items.size - 1)
            var start = pos - maxItems / 2
            start = start.coerceIn(0, items.size - maxItems)
            val end = start + maxItems
            return items.subList(start, end).toList() to (pos - start)
        }
    }
}

/** 双击返回退出判定：窗口内第二次返回才退出。 */
class DoubleBackExit(private val windowMs: Long = WINDOW_MS) {
    private var lastBackAtMs: Long = Long.MIN_VALUE

    /** 返回 true 表示这次应该退出；false 表示先提示「再按一次退出」。 */
    fun onBack(nowMs: Long): Boolean {
        val within = lastBackAtMs != Long.MIN_VALUE && nowMs - lastBackAtMs in 0..windowMs
        lastBackAtMs = if (within) Long.MIN_VALUE else nowMs
        return within
    }

    fun reset() {
        lastBackAtMs = Long.MIN_VALUE
    }

    companion object {
        const val WINDOW_MS = 2_000L
    }
}

enum class BackAction {
    /** 弹出快照原地恢复。 */
    POP_SNAPSHOT,

    /** 无快照但有筛选（冷启动进博主等）：清筛选回当前页签无筛选流。 */
    CLEAR_FILTER,

    /** 不在「全部」页签：先回「全部」。 */
    SWITCH_TO_ALL_TAB,

    /** 从博主网格进来的播放页：finish 回网格原位。 */
    RETURN_TO_AUTHORS,

    /** 提示再按一次退出。 */
    TOAST_EXIT_HINT,

    /** 真正退出。 */
    EXIT
}

object BackNavigation {
    /**
     * 返回优先级：快照栈 > 清筛选 > 回全部页签 > 回博主网格 > 双击退出。
     * 弹层/对话框的关闭由系统处理，不进这里（它们在 Activity 之上先消费返回）。
     */
    fun decide(
        stackEmpty: Boolean,
        hasFilter: Boolean,
        isAllTab: Boolean,
        fromAuthors: Boolean,
        doubleBack: DoubleBackExit,
        nowMs: Long
    ): BackAction = when {
        !stackEmpty -> BackAction.POP_SNAPSHOT
        hasFilter -> BackAction.CLEAR_FILTER
        !isAllTab -> BackAction.SWITCH_TO_ALL_TAB
        fromAuthors -> BackAction.RETURN_TO_AUTHORS
        doubleBack.onBack(nowMs) -> BackAction.EXIT
        else -> BackAction.TOAST_EXIT_HINT
    }
}
