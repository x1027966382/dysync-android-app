package com.example.dysync

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * MainActivity 拆分：信息流数据加载、风格分类 chips、收藏夹选择、搜索与状态提示（纯搬移，逻辑不变）。
 * 以扩展函数形式访问 Activity 的 internal 成员，MainActivity 只负责组装协调。
 */

// ---------- 数据加载 ----------

internal fun MainActivity.currentOrder(): String =
    if (currentType == null && currentAuthorId == null && currentKeyword == null) "random" else "latest"

internal fun MainActivity.reloadFeed(keepPendingStart: Boolean = false) {
    endBoost()
    nextRandomPosition = -1
    pendingAdvanceAfterLoad = false
    if (!keepPendingStart) {
        pendingStartVideoId = null
        pendingStartPagesLeft = 0
        // 手动换筛选/刷新：进程恢复的待恢复进度作废，防止之后意外 seek
        clearPendingRestore()
    }
    programmaticTarget = -1
    feedPageSize = 20
    loadGeneration++
    nextPage = 1
    total = 0
    currentPosition = -1
    updateFeedTitle()
    showState(loading = true, message = "加载中…")
    loadPage(generation = loadGeneration, replace = true)
}

internal fun MainActivity.loadNextPage() {
    if (loading) return
    if (total > 0 && adapter.size() >= total) return
    loadPage(generation = loadGeneration, replace = false)
}

internal fun MainActivity.loadPage(generation: Int, replace: Boolean) {
    loading = true
    val page = nextPage
    api.feed(
        type = currentType, authorId = currentAuthorId, keyword = currentKeyword,
        order = currentOrder(), seed = seed, pageIndex = page,
        pageSize = feedPageSize,
        authorName = currentAuthorName, cateId = currentCateId,
        category = currentCategory
    ) { result ->
        runOnUiThread {
            if (generation != loadGeneration) return@runOnUiThread
            loading = false
            result.onSuccess { feedPage ->
                AppLogger.i(
                    "Feed",
                    "加载成功 page=$page items=${feedPage.items.size} total=${feedPage.total} replace=$replace"
                )
                total = feedPage.total
                nextPage = page + 1
                if (replace) {
                    adapter.setItems(feedPage.items)
                    if (feedPage.items.isEmpty()) {
                        clearPendingRestore(pendingStartVideoId)
                        pendingStartVideoId = null
                        showState(loading = false, message = "这里还没有视频\n先去管理页同步一些抖音视频吧", retry = true)
                    } else if (!handlePendingStart()) {
                        hideState()
                        programmaticTarget = 0
                        pager.setCurrentItem(0, false)
                        playAt(0)
                    }
                } else {
                    val sizeBefore = adapter.size()
                    adapter.appendItems(feedPage.items)
                    if (pendingAdvanceAfterLoad) {
                        if (adapter.size() > sizeBefore &&
                            currentPosition + 1 < adapter.size()
                        ) {
                            pendingAdvanceAfterLoad = false
                            AppLogger.i("Player", "下一页加载完成，顺序前进 to=${currentPosition + 1}")
                            jumpTo(currentPosition + 1)
                        } else if (adapter.size() < total) {
                            // 本页全是重复条目（旧版分页常见），继续拉下一页
                            loadNextPage()
                        } else {
                            pendingAdvanceAfterLoad = false
                        }
                    } else {
                        handlePendingStart()
                    }
                }
            }.onFailure { e -> handleApiError(e, replace) }
        }
    }
}

/** 程序跳转到某条并播放；相邻位置平滑滚动，远距离直接切避免中间条目误播。 */
internal fun MainActivity.jumpTo(position: Int) {
    if (position !in 0 until adapter.size()) return
    // 已在目标页时 setCurrentItem 不触发回调，设标志会残留误伤下一次手动滑动
    programmaticTarget = if (position == pager.currentItem) -1 else position
    pager.setCurrentItem(position, kotlin.math.abs(position - currentPosition) == 1)
    playAt(position)
    if (position >= adapter.size() - 5) loadNextPage()
}

/**
 * 博主列表点选定位：目标在已加载列表里就跳过去播；
 * 不在就继续翻页找（最多 10 页），找不到则从第一条播。
 * 返回 true 表示已接管（跳转或继续加载中），调用方不要再默认播第一条。
 */
internal fun MainActivity.handlePendingStart(): Boolean {
    val targetId = pendingStartVideoId ?: return false
    val index = adapter.indexOfId(targetId)
    if (index >= 0) {
        pendingStartVideoId = null
        hideState()
        AppLogger.i("Feed", "博主点选定位 id=$targetId index=$index")
        jumpTo(index)
        return true
    }
    if (pendingStartPagesLeft > 0 && adapter.size() < total) {
        pendingStartPagesLeft--
        showState(loading = true, message = "定位视频中…")
        loadNextPage()
        return true
    }
    pendingStartVideoId = null
    clearPendingRestore(targetId)
    AppLogger.w("Feed", "博主点选视频未找到 id=$targetId，从第一条播放")
    return false
}

internal fun MainActivity.loadSummary() {
    api.summary { result ->
        runOnUiThread {
            result.onSuccess { s ->
                summaryCollections = s.collections
                val counts = mapOf(
                    null to s.total, "favorite" to s.favorite, "collect" to s.collect,
                    "custom" to s.customCollect, "follow" to s.follow,
                    "mix" to s.mix, "series" to s.series
                )
                categories.forEachIndexed { i, cat ->
                    tabs.getTabAt(i)?.text = "${cat.label} ${counts[cat.type] ?: 0}"
                }
                bindCollectionLongPress()
            }
        }
    }
}


// ---------- 风格分类 chips（bridge） ----------

/** 启动先显示本地缓存的 chips（按服务器地址存），后台刷新到了再覆盖。 */
internal fun MainActivity.showCachedCategories() {
    if (!api.isBridge) return
    val cached = CategoriesCacheStore.load(this, api.baseUrl) ?: return
    styleCategories = cached.items
    categoriesTotal = cached.total
    AppLogger.i(
        "Feed",
        "风格分类缓存命中 items=${cached.items.size} total=${cached.total}（后台刷新中）"
    )
    refreshCategoryChips()
}

/**
 * 后台刷新风格分类（stale-while-revalidate）：成功覆盖 chips 并回写缓存；
 * 失败时若已有缓存 chips 就保留显示，没有才隐藏，不打扰刷视频。
 */
internal fun MainActivity.loadCategories() {
    if (!api.isBridge) return
    api.categories { result ->
        runOnUiThread {
            result.onSuccess { categories ->
                styleCategories = categories.items
                categoriesTotal = categories.total
                CategoriesCacheStore.save(this, api.baseUrl, categories)
                AppLogger.i(
                    "Feed",
                    "风格分类 items=${categories.items.size} total=${categories.total} " +
                        "categorized=${categories.categorized}"
                )
                refreshCategoryChips()
            }.onFailure { e ->
                if (styleCategories.isEmpty()) {
                    AppLogger.w("Feed", "风格分类加载失败（隐藏 chips）: ${e.message}")
                    categoryChipsScroll.visibility = View.GONE
                } else {
                    AppLogger.w("Feed", "风格分类刷新失败（保留缓存 chips）: ${e.message}")
                }
            }
        }
    }
}

/** 重建 chips：全部 + 各风格（带数量），选中态高亮。无数据时整行隐藏。 */
internal fun MainActivity.refreshCategoryChips() {
    if (!categoryChipsRowInitialized) return
    if (styleCategories.isEmpty()) {
        categoryChipsScroll.visibility = View.GONE
        return
    }
    categoryChipsScroll.visibility = View.VISIBLE
    categoryChipsRow.removeAllViews()
    categoryChipsRow.addView(categoryChip("全部", categoriesTotal, currentCategory == null) {
        selectCategory(null)
    })
    styleCategories.forEach { style ->
        categoryChipsRow.addView(
            categoryChip(style.name, style.count, currentCategory == style.name) {
                selectCategory(style.name)
            }
        )
    }
}

internal fun MainActivity.categoryChip(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit
): TextView = TextView(this).apply {
    text = if (count > 0) "$label $count" else label
    textSize = 13f
    setTextColor(if (selected) Color.WHITE else 0xDDFFFFFF.toInt())
    setPadding(dpOf(14), dpOf(6), dpOf(14), dpOf(6))
    background = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 999f
        setColor(if (selected) 0xFFFE2C55.toInt() else 0x66000000)
        if (!selected) setStroke(dpOf(1), 0x55FFFFFF)
    }
    layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { marginEnd = dpOf(8) }
    setOnClickListener { onClick() }
}

/** 点 chips 筛选风格：与页签/博主/搜索正交叠加，压栈以便返回恢复。 */
internal fun MainActivity.selectCategory(name: String?) {
    if (name == currentCategory) return
    pushSnapshot("风格")
    currentCategory = name
    AppLogger.i("Feed", "选择风格 category=${name ?: "全部"}")
    refreshCategoryChips()
    reloadFeed()
}

/** 详情页点风格：切到该风格流（保留当前页签，清博主/搜索/收藏夹筛选）。 */
internal fun MainActivity.applyCategoryFromDetail(name: String) {
    if (name.isBlank()) return
    pushSnapshot("详情风格")
    currentCategory = name
    currentAuthorId = null
    currentAuthorName = null
    currentKeyword = null
    currentCateId = null
    currentCateName = null
    AppLogger.i("Feed", "详情进入风格 category=$name")
    refreshCategoryChips()
    reloadFeed()
}

/** bridge：长按「收藏夹」页签弹出收藏夹列表，可只刷某一个收藏夹。 */
internal fun MainActivity.bindCollectionLongPress() {
    if (!api.isBridge) return
    val customIndex = categories.indexOfFirst { it.type == "custom" }
    if (customIndex < 0) return
    val tabView = (tabs.getChildAt(0) as? android.view.ViewGroup)
        ?.getChildAt(customIndex) ?: return
    tabView.setOnLongClickListener {
        showCollectionPicker()
        true
    }
}

internal fun MainActivity.showCollectionPicker() {
    val folders = summaryCollections.filter { it.type == 5 }
    if (folders.isEmpty()) {
        Toast.makeText(this, "暂无自定义收藏夹（等 bridge 同步完成）", Toast.LENGTH_SHORT).show()
        return
    }
    val labels = listOf("全部收藏夹") +
        folders.map { "${it.name.ifBlank { "未命名收藏夹" }}（${it.count}）" }
    AlertDialog.Builder(this)
        .setTitle("选择收藏夹")
        .setItems(labels.toTypedArray()) { _, which ->
            pushSnapshot("收藏夹")
            currentType = "custom"
            if (which == 0) {
                currentCateId = null
                currentCateName = null
            } else {
                currentCateId = folders[which - 1].id
                currentCateName = folders[which - 1].name
            }
            currentAuthorId = null
            currentAuthorName = null
            currentKeyword = null
            AppLogger.i(
                "Feed",
                "选择收藏夹 cateId=${currentCateId ?: "全部"} name=${currentCateName ?: "-"}"
            )
            val customIndex = categories.indexOfFirst { it.type == "custom" }
            if (customIndex >= 0 && tabs.selectedTabPosition != customIndex) {
                suppressTabListener = true
                tabs.getTabAt(customIndex)?.select()
                suppressTabListener = false
            }
            reloadFeed()
        }
        .show()
}

internal fun MainActivity.handleApiError(e: Throwable, replace: Boolean) {
    pendingAdvanceAfterLoad = false
    clearPendingRestore(pendingStartVideoId)
    pendingStartVideoId = null
    AppLogger.e("Feed", "加载失败 replace=$replace: ${e.message}")
    if ((e as? ApiException)?.unauthorized == true) {
        SessionStore.clearSession(this)
        Toast.makeText(this, "登录已过期，请重新登录", Toast.LENGTH_LONG).show()
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
        return
    }
    val msg = e.message ?: "加载失败"
    if (replace) {
        showState(loading = false, message = "$msg\n\n服务器：${api.baseUrl}", retry = true)
    } else {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}

internal fun MainActivity.updateFeedTitle() {
    val parts = mutableListOf<String>()
    when {
        currentCateId != null -> parts.add("收藏夹：${currentCateName ?: currentCateId}")
        currentAuthorId != null -> parts.add("@${currentAuthorName ?: "博主"} 的视频")
        currentKeyword != null -> parts.add("搜索：$currentKeyword")
    }
    currentCategory?.let { parts.add("风格：$it") }
    val title = parts.joinToString(" · ").ifBlank { null }
    feedTitle.text = title
    feedTitle.visibility = if (title == null) View.GONE else View.VISIBLE
}

internal fun MainActivity.showState(loading: Boolean, message: String, retry: Boolean = false) {
    stateContainer.visibility = View.VISIBLE
    stateProgress.visibility = if (loading) View.VISIBLE else View.GONE
    stateMessage.text = message
    stateRetry.visibility = if (retry) View.VISIBLE else View.GONE
}

internal fun MainActivity.hideState() {
    stateContainer.visibility = View.GONE
}

internal fun MainActivity.showSearchDialog() {
    val input = EditText(this).apply {
        hint = "按标题或博主搜索"
        setText(currentKeyword.orEmpty())
        setSelection(text.length)
    }
    AlertDialog.Builder(this)
        .setTitle("搜索视频")
        .setView(input)
        .setPositiveButton("搜索") { _, _ ->
            val keyword = input.text.toString().trim()
            if (keyword.ifBlank { null } != currentKeyword || hasFilter()) {
                pushSnapshot("搜索")
            }
            currentKeyword = keyword.ifBlank { null }
            currentAuthorId = null
            currentAuthorName = null
            currentCateId = null
            currentCateName = null
            reloadFeed()
        }
        .setNegativeButton("取消", null)
        .show()
}
