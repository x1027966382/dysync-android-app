package com.example.dysync

import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback

/**
 * MainActivity 拆分：返回导航（快照栈恢复）（纯搬移，逻辑不变）。
 * 以扩展函数形式访问 Activity 的 internal 成员，MainActivity 只负责组装协调。
 */

// ---------- 返回导航（方案 B：快照栈） ----------

internal fun MainActivity.hasFilter(): Boolean =
    currentAuthorId != null || currentKeyword != null || currentCateId != null ||
        currentCategory != null

/** 进入新筛选层前把当前信息流状态压栈，返回时原地恢复。 */
internal fun MainActivity.pushSnapshot(reason: String) {
    val (items, position) = FeedStateStack.trimItems(
        adapter.snapshotItems(), currentPosition
    )
    backStack.push(
        FeedStateSnapshot(
            type = currentType,
            cateId = currentCateId,
            cateName = currentCateName,
            authorId = currentAuthorId,
            authorName = currentAuthorName,
            keyword = currentKeyword,
            seed = seed,
            items = items,
            nextPage = nextPage,
            total = total,
            feedPageSize = feedPageSize,
            currentPosition = position,
            playbackPositionMs = if (players.isNotEmpty() && currentPosition >= 0) {
                currentPlayer.currentPosition.coerceAtLeast(0)
            } else {
                0L
            },
            userPaused = userPaused,
            tabIndex = tabs.selectedTabPosition.coerceAtLeast(0),
            category = currentCategory
        )
    )
    doubleBackExit.reset()
    AppLogger.i(
        "Nav",
        "压栈 reason=$reason depth=${backStack.size} items=${items.size} pos=$position"
    )
}

/** 弹出快照原地恢复：列表/位置/进度/页签/标题全部还原，不重新请求。 */
internal fun MainActivity.restoreSnapshot(snapshot: FeedStateSnapshot) {
    endBoost()
    loadGeneration++ // 作废在途请求，避免覆盖恢复的列表
    loading = false
    pendingAdvanceAfterLoad = false
    pendingStartVideoId = null
    pendingStartPagesLeft = 0
    nextRandomPosition = -1 // 清随机预选，恢复后按当前条目重新预加载
    programmaticTarget = -1
    currentType = snapshot.type
    currentCateId = snapshot.cateId
    currentCateName = snapshot.cateName
    currentAuthorId = snapshot.authorId
    currentAuthorName = snapshot.authorName
    currentKeyword = snapshot.keyword
    currentCategory = snapshot.category
    refreshCategoryChips()
    seed = snapshot.seed
    total = snapshot.total
    nextPage = snapshot.nextPage
    feedPageSize = snapshot.feedPageSize
    adapter.setItems(snapshot.items)
    updateFeedTitle()
    // 同步页签高亮但不触发监听的 reload
    val tabIndex = snapshot.tabIndex.coerceIn(0, categories.size - 1)
    if (tabs.selectedTabPosition != tabIndex) {
        suppressTabListener = true
        tabs.getTabAt(tabIndex)?.select()
        suppressTabListener = false
    }
    AppLogger.i(
        "Nav",
        "恢复快照 depth=${backStack.size} items=${snapshot.items.size} " +
            "pos=${snapshot.currentPosition} type=${snapshot.type} " +
            "author=${snapshot.authorName ?: "-"} keyword=${snapshot.keyword ?: "-"} " +
            "category=${snapshot.category ?: "-"}"
    )
    if (snapshot.items.isEmpty() || snapshot.currentPosition < 0) {
        currentPosition = -1
        reloadFeed()
        return
    }
    hideState()
    val position = snapshot.currentPosition.coerceIn(0, snapshot.items.size - 1)
    currentPosition = -1 // 强制 playAt 重新装载，避免同 id 早返回跳过 seek
    programmaticTarget = if (position == pager.currentItem) -1 else position
    pager.setCurrentItem(position, false)
    playAt(position)
    if (snapshot.playbackPositionMs > 0) {
        currentPlayer.seekTo(snapshot.playbackPositionMs)
    }
    if (snapshot.userPaused) {
        currentPlayer.pause()
        userPaused = true
        currentHolder()?.centerPlayIcon?.visibility = View.VISIBLE
    }
    // playAt 已按当前模式预加载下一条（随机预选已清），对齐完成
}

internal fun MainActivity.setupBackPressed() {
    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            // 弹层/对话框在 Activity 之上先消费返回，不会走到这里
            val action = BackNavigation.decide(
                stackEmpty = backStack.isEmpty,
                hasFilter = hasFilter(),
                isAllTab = currentType == null,
                fromAuthors = fromAuthors,
                doubleBack = doubleBackExit,
                nowMs = System.currentTimeMillis()
            )
            AppLogger.i("Nav", "返回 action=$action depth=${backStack.size}")
            when (action) {
                BackAction.POP_SNAPSHOT -> {
                    doubleBackExit.reset()
                    backStack.pop()?.let { restoreSnapshot(it) }
                }
                BackAction.CLEAR_FILTER -> {
                    doubleBackExit.reset()
                    currentCateId = null
                    currentCateName = null
                    currentAuthorId = null
                    currentAuthorName = null
                    currentKeyword = null
                    currentCategory = null
                    refreshCategoryChips()
                    reloadFeed()
                }
                BackAction.SWITCH_TO_ALL_TAB -> {
                    doubleBackExit.reset()
                    // 走页签监听：清筛选+清栈+reload 全部
                    tabs.getTabAt(0)?.select()
                }
                BackAction.RETURN_TO_AUTHORS -> finish()
                BackAction.TOAST_EXIT_HINT ->
                    Toast.makeText(
                        this@setupBackPressed, "再按一次退出", Toast.LENGTH_SHORT
                    ).show()
                BackAction.EXIT -> finish()
            }
        }
    })
}
