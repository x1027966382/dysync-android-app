package com.example.dysync

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.HorizontalScrollView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import kotlin.random.Random

/**
 * 原生竖屏播放页（抖音式信息流）。
 * 数据走抖小云 API（/api/video/feed），播放走 /api/video/play/{id}，
 * 不再套 WebView；WebView 管理页在设置里进入（WebActivity）。
 */
class MainActivity : AppCompatActivity(), FeedActions {

    private data class Category(val label: String, val type: String?)

    // bridge 模式多一个「收藏夹」页签（自定义收藏夹 type=custom，
    // 长按页签可选单个收藏夹）；直连旧版拿不到自定义收藏夹，不显示。
    private val categories: List<Category>
        get() = if (::api.isInitialized && api.isBridge) {
            listOf(
                Category("全部", null),
                Category("喜欢", "favorite"),
                Category("收藏", "collect"),
                Category("收藏夹", "custom"),
                Category("关注", "follow"),
                Category("合集", "mix"),
                Category("短剧", "series")
            )
        } else {
            listOf(
                Category("全部", null),
                Category("喜欢", "favorite"),
                Category("收藏", "collect"),
                Category("关注", "follow"),
                Category("合集", "mix"),
                Category("短剧", "series")
            )
        }

    private lateinit var api: ApiClient
    private lateinit var pager: ViewPager2
    private lateinit var adapter: FeedAdapter
    private lateinit var tabs: TabLayout
    private lateinit var categoryChipsScroll: HorizontalScrollView
    private lateinit var categoryChipsRow: LinearLayout
    private lateinit var feedTitle: TextView
    private lateinit var stateContainer: View
    private lateinit var stateProgress: ProgressBar
    private lateinit var stateMessage: TextView
    private lateinit var stateRetry: Button

    // 当前筛选条件
    private var currentType: String? = null
    /** bridge 单个收藏夹/合集/短剧筛选（长按收藏夹页签选择），null 表示该分类全部。 */
    private var currentCateId: String? = null
    private var currentCateName: String? = null
    private var summaryCollections: List<CollectionItem> = emptyList()
    private var currentAuthorId: String? = null
    private var currentAuthorName: String? = null
    private var currentKeyword: String? = null
    /** bridge 风格分类筛选（chips），与页签/博主/搜索正交；仅会话内，不持久化。 */
    private var currentCategory: String? = null
    private var styleCategories: List<StyleCategory> = emptyList()
    private var categoriesTotal: Int = 0
    private var seed: Int = Random.nextInt()
    private var nextPage = 1
    private var total = 0
    private var loading = false
    private var loadGeneration = 0
    private var feedPageSize = 20
    /** 顺序模式播到已加载末尾、等下一页加载完再自动前进。 */
    private var pendingAdvanceAfterLoad = false
    /** 程序跳转（播完切换/博主点选）的目标页，避免被随机上滑逻辑误判为手动滑动。 */
    private var programmaticTarget = -1
    /** 从博主列表点选进来要定位播放的视频 id（可能不在第一页）。 */
    private var pendingStartVideoId: String? = null
    private var pendingStartPagesLeft = 0
    /** 返回导航快照栈：进博主/搜索/收藏夹前压栈，返回原地恢复。 */
    private val backStack = FeedStateStack()
    private val doubleBackExit = DoubleBackExit()
    /** 从博主网格点选进来的播放页（网格 Activity 还活在下面，返回 finish 回网格）。 */
    private var fromAuthors = false
    /** 程序化切页签（快照恢复/返回回全部）时抑制页签监听，避免重复 reload。 */
    private var suppressTabListener = false

    // 播放器：两个实例轮换，当前播放 + 下一条预加载
    private var players = mutableListOf<ExoPlayer>()
    private var currentPlayerIndex = 0
    private val playerItemIds = mutableMapOf<ExoPlayer, String>()
    private var errorRetryId: String? = null
    private var currentPosition = -1
    private var userPaused = false
    private val speedState = SpeedState()
    private var muted = false
    private var playbackMode = PlaybackMode.LOOP
    /** 随机模式下预先选好并预加载的下一条位置；-1 表示未选。 */
    private var nextRandomPosition = -1
    /** downloadId -> 视频 id，用于记录下载完成/失败。 */
    private val pendingDownloads = mutableMapOf<Long, String>()
    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            val videoId = pendingDownloads.remove(id) ?: return
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            dm.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val status = cursor.getInt(
                        cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    )
                    val reason = cursor.getInt(
                        cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                    )
                    if (status == DownloadManager.STATUS_SUCCESSFUL) {
                        AppLogger.i("Download", "下载完成 id=$videoId downloadId=$id")
                    } else {
                        AppLogger.w(
                            "Download",
                            "下载结束(非成功) id=$videoId downloadId=$id status=$status reason=$reason"
                        )
                    }
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 250)
        }
    }

    private val currentPlayer: ExoPlayer get() = players[currentPlayerIndex]
    private val preloadPlayer: ExoPlayer get() = players[1 - currentPlayerIndex]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleSchemeIntent(intent)?.let { return }
        if (SessionStore.token(this) == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_feed)

        api = ApiClient(this)
        pager = findViewById(R.id.feedPager)
        tabs = findViewById(R.id.categoryTabs)
        categoryChipsScroll = findViewById(R.id.categoryChipsScroll)
        categoryChipsRow = findViewById(R.id.categoryChipsRow)
        feedTitle = findViewById(R.id.feedTitle)
        stateContainer = findViewById(R.id.stateContainer)
        stateProgress = findViewById(R.id.stateProgress)
        stateMessage = findViewById(R.id.stateMessage)
        stateRetry = findViewById(R.id.stateRetry)

        playbackMode = PlaybackMode.fromStorage(
            PreferenceManager.getDefaultSharedPreferences(this)
                .getString(PREF_PLAYBACK_MODE, null)
        )
        adapter = FeedAdapter(api, this).apply {
            speedLabel = speedState.label()
            modeLabel = playbackMode.label
        }
        pager.orientation = ViewPager2.ORIENTATION_VERTICAL
        pager.offscreenPageLimit = 1
        pager.adapter = adapter
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                val wasProgrammatic = programmaticTarget != -1
                if (wasProgrammatic) programmaticTarget = -1
                // 随机模式手动上滑也随机跳一条（下滑回看仍是相邻上一条）
                if (playbackMode == PlaybackMode.RANDOM && !wasProgrammatic &&
                    currentPosition >= 0 && position == currentPosition + 1
                ) {
                    val target = PlaybackModeLogic.randomSwipeTarget(
                        currentPosition, adapter.size()
                    )
                    if (target != null && target != position) {
                        AppLogger.i(
                            "Player",
                            "随机上滑 from=$currentPosition to=$target id=${adapter.itemAt(target)?.id}"
                        )
                        nextRandomPosition = -1
                        jumpTo(target)
                        return
                    }
                }
                playAt(position)
                if (position >= adapter.size() - 5) loadNextPage()
            }
        })

        categories.forEach { tabs.addTab(tabs.newTab().setText(it.label)) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (suppressTabListener) return
                // 页签切换是换根层级：清空返回栈，不压栈（避免栈膨胀）；
                // 风格分类与页签正交，切换页签保留 currentCategory
                backStack.clear()
                doubleBackExit.reset()
                currentType = categories[tab.position].type
                currentCateId = null
                currentCateName = null
                currentAuthorId = null
                currentAuthorName = null
                currentKeyword = null
                reloadFeed()
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (suppressTabListener) return
                backStack.clear()
                seed = Random.nextInt()
                reloadFeed()
            }
        })

        findViewById<View>(R.id.searchButton).setOnClickListener { showSearchDialog() }
        findViewById<View>(R.id.authorsButton).setOnClickListener {
            startActivity(Intent(this, AuthorsActivity::class.java))
        }
        findViewById<View>(R.id.refreshButton).setOnClickListener {
            backStack.clear()
            seed = Random.nextInt()
            reloadFeed()
            Toast.makeText(this, "换一批", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        stateRetry.setOnClickListener { reloadFeed() }

        // 从博主页点进来的作者信息流（可能带点选的视频 id）
        fromAuthors = intent.getBooleanExtra(EXTRA_FROM_AUTHORS, false)
        intent.getStringExtra(EXTRA_AUTHOR_ID)?.let { authorId ->
            pushSnapshot("博主入口")
            currentAuthorId = authorId
            currentAuthorName = intent.getStringExtra(EXTRA_AUTHOR_NAME)
            pendingStartVideoId = intent.getStringExtra(EXTRA_VIDEO_ID)
            pendingStartPagesLeft = if (pendingStartVideoId != null) 10 else 0
        }

        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
        initPlayers()
        // 启动并行：先用本地缓存立刻显示风格 chips，feed 先行出画面，
        // summary/categories 后台并行刷新（各自独立线程），谁慢都不挡首屏。
        showCachedCategories()
        reloadFeed(keepPendingStart = true)
        loadSummary()
        loadCategories()
        setupBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleSchemeIntent(intent) != null) return
        intent.getStringExtra(EXTRA_AUTHOR_ID)?.let { authorId ->
            currentAuthorId = authorId
            currentAuthorName = intent.getStringExtra(EXTRA_AUTHOR_NAME)
            pendingStartVideoId = intent.getStringExtra(EXTRA_VIDEO_ID)
            pendingStartPagesLeft = if (pendingStartVideoId != null) 10 else 0
            currentKeyword = null
            reloadFeed(keepPendingStart = true)
        }
    }

    /** dysync:// 唤起：带路径的打开 Web 管理页，只带主机则更新服务器地址进播放页。 */
    private fun handleSchemeIntent(intent: Intent?): Unit? {
        val data = intent?.data ?: return null
        val http = ProxyUtils.dysyncUriToHttp(data.toString()) ?: return null
        val uri = Uri.parse(http)
        val origin = "${uri.scheme}://${uri.authority}"
        if (origin != SessionStore.baseUrl(this)) {
            SessionStore.saveBaseUrl(this, origin)
            SessionStore.clearSession(this)
        }
        val path = uri.path.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            startActivity(
                Intent(this, WebActivity::class.java)
                    .putExtra(WebActivity.EXTRA_TARGET_URL, http)
            )
            finish()
            return Unit
        }
        return null
    }

    // ---------- 返回导航（方案 B：快照栈） ----------

    private fun hasFilter(): Boolean =
        currentAuthorId != null || currentKeyword != null || currentCateId != null ||
            currentCategory != null

    /** 进入新筛选层前把当前信息流状态压栈，返回时原地恢复。 */
    private fun pushSnapshot(reason: String) {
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
    private fun restoreSnapshot(snapshot: FeedStateSnapshot) {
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

    private fun setupBackPressed() {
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
                            this@MainActivity, "再按一次退出", Toast.LENGTH_SHORT
                        ).show()
                    BackAction.EXIT -> finish()
                }
            }
        })
    }

    // ---------- 数据加载 ----------

    private fun currentOrder(): String =
        if (currentType == null && currentAuthorId == null && currentKeyword == null) "random" else "latest"

    private fun reloadFeed(keepPendingStart: Boolean = false) {
        endBoost()
        nextRandomPosition = -1
        pendingAdvanceAfterLoad = false
        if (!keepPendingStart) {
            pendingStartVideoId = null
            pendingStartPagesLeft = 0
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

    private fun loadNextPage() {
        if (loading) return
        if (total > 0 && adapter.size() >= total) return
        loadPage(generation = loadGeneration, replace = false)
    }

    private fun loadPage(generation: Int, replace: Boolean) {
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
    private fun jumpTo(position: Int) {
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
    private fun handlePendingStart(): Boolean {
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
        AppLogger.w("Feed", "博主点选视频未找到 id=$targetId，从第一条播放")
        return false
    }

    private fun loadSummary() {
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
    private fun showCachedCategories() {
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
    private fun loadCategories() {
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
    private fun refreshCategoryChips() {
        if (!::categoryChipsRow.isInitialized) return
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

    private fun categoryChip(
        label: String,
        count: Int,
        selected: Boolean,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = if (count > 0) "$label $count" else label
        textSize = 13f
        setTextColor(if (selected) Color.WHITE else 0xDDFFFFFF.toInt())
        setPadding(14.dp(), 6.dp(), 14.dp(), 6.dp())
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(if (selected) 0xFFFE2C55.toInt() else 0x66000000)
            if (!selected) setStroke(1.dp(), 0x55FFFFFF)
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = 8.dp() }
        setOnClickListener { onClick() }
    }

    /** 点 chips 筛选风格：与页签/博主/搜索正交叠加，压栈以便返回恢复。 */
    private fun selectCategory(name: String?) {
        if (name == currentCategory) return
        pushSnapshot("风格")
        currentCategory = name
        AppLogger.i("Feed", "选择风格 category=${name ?: "全部"}")
        refreshCategoryChips()
        reloadFeed()
    }

    /** 详情页点风格：切到该风格流（保留当前页签，清博主/搜索/收藏夹筛选）。 */
    private fun applyCategoryFromDetail(name: String) {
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
    private fun bindCollectionLongPress() {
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

    private fun showCollectionPicker() {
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

    private fun handleApiError(e: Throwable, replace: Boolean) {
        pendingAdvanceAfterLoad = false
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

    private fun updateFeedTitle() {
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

    private fun showState(loading: Boolean, message: String, retry: Boolean = false) {
        stateContainer.visibility = View.VISIBLE
        stateProgress.visibility = if (loading) View.VISIBLE else View.GONE
        stateMessage.text = message
        stateRetry.visibility = if (retry) View.VISIBLE else View.GONE
    }

    private fun hideState() {
        stateContainer.visibility = View.GONE
    }

    private fun showSearchDialog() {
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

    // ---------- 播放器 ----------

    private fun initPlayers() {
        val dataSourceFactory = OkHttpDataSource.Factory(api.httpClient)
            .setUserAgent("DysyncApp/2.0")
        players = (0..1).map {
            // 每个播放器必须用独立的 LoadControl：共享同一实例但播放线程不同会抛
            // "Players that share the same LoadControl must share the same playback thread"
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(8_000, 25_000, 1_000, 2_500)
                .build()
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setLoadControl(loadControl)
                .build()
                .apply {
                    // 不用 REPEAT_MODE_ONE：它会吞掉 ENDED 事件，三种模式统一在
                    // onCurrentVideoEnded 里处理（循环=seek 回开头重播）
                    repeatMode = Player.REPEAT_MODE_OFF
                    addListener(playerListener(this))
                }
        }.toMutableList()
    }

    private fun playerListener(player: ExoPlayer) = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            // 只认真正挂着这个播放器的当前页，避免帧渲染到旧 Surface 时误揭封面露黑屏
            if (player == currentPlayer) {
                currentHolder()?.takeIf { it.playerView.player === player }?.hideCover()
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (player != currentPlayer) return
            // 竖屏视频铺满裁切（抖音式），横屏视频完整显示不裁切
            currentHolder()?.playerView?.resizeMode =
                if (videoSize.width > videoSize.height) {
                    AspectRatioFrameLayout.RESIZE_MODE_FIT
                } else {
                    AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (player == currentPlayer) {
                val name = when (playbackState) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> playbackState.toString()
                }
                AppLogger.d(
                    "Player",
                    "状态 $name id=${playerItemIds[player]} pos=${player.currentPosition}ms " +
                        "dur=${player.duration}ms speed=${speedState.effectiveSpeed}"
                )
            }
            if (playbackState == Player.STATE_ENDED && player == currentPlayer) {
                onCurrentVideoEnded()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            AppLogger.e(
                "Player",
                "播放错误 id=${playerItemIds[player]} code=${error.errorCodeName} " +
                    "(${error.errorCode}) ${error.message}",
                error
            )
            if (player == currentPlayer && errorRetryId != playerItemIds[player]) {
                errorRetryId = playerItemIds[player]
                AppLogger.w("Player", "自动重试一次 id=$errorRetryId")
                pager.postDelayed({
                    if (player == currentPlayer &&
                        player.playbackState == Player.STATE_IDLE
                    ) { player.prepare(); player.play() }
                }, 800)
            } else if (player == currentPlayer) {
                Toast.makeText(
                    this@MainActivity,
                    "播放失败：${error.errorCodeName}，下滑换一条试试",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun currentHolder(): FeedAdapter.FeedViewHolder? {
        if (currentPosition < 0) return null
        val recycler = pager.getChildAt(0) as? RecyclerView ?: return null
        return recycler.findViewHolderForAdapterPosition(currentPosition)
            as? FeedAdapter.FeedViewHolder
    }

    /**
     * 把播放器从所有页面上摘下（except 除外）。
     * 不变量：一个播放器最多挂一个 PlayerView，且只有当前播放器挂当前页；
     * 预载播放器不挂任何页。旧实现切页不摘旧页、预载复用上一页的播放器时
     * 还挂在上一页 Surface 上，同一播放器被两个 PlayerView 争抢，旧页回收/
     * Surface 销毁后当前页只剩声音、画面卡住或黑屏（返回上一条/上两条复现）。
     */
    private fun detachPlayer(player: ExoPlayer, except: FeedAdapter.FeedViewHolder? = null) {
        val recycler = pager.getChildAt(0) as? RecyclerView ?: return
        for (i in 0 until recycler.childCount) {
            val holder = recycler.getChildViewHolder(recycler.getChildAt(i))
                as? FeedAdapter.FeedViewHolder ?: continue
            if (holder !== except && holder.playerView.player === player) {
                holder.playerView.player = null
            }
        }
    }

    private fun playAt(position: Int) {
        endBoost()
        val item = adapter.itemAt(position) ?: return
        if (position == currentPosition && playerItemIds[currentPlayer] == item.id &&
            currentPlayer.playbackState != Player.STATE_IDLE
        ) {
            attachPlayerToHolder(position)
            return
        }
        // 出错后播放器停在 IDLE：同一条也要重新 prepare 才能恢复，不能直接 return
        currentPosition = position
        userPaused = false
        AppLogger.i(
            "Player",
            "播放 pos=$position id=${item.id} type=${item.typeName} author=${item.author} " +
                "mode=${playbackMode.label} speed=${speedState.effectiveSpeed}"
        )

        // 切页先把两个播放器从所有旧页摘下，再挂到目标页（见 detachPlayer 不变量）。
        // 注意不能用 currentHolder() 摘旧页：currentPosition 已更新，它指向的是目标页。
        players.forEach { detachPlayer(it) }
        // 预加载的正好是这一条就直接切换，避免重新缓冲
        if (playerItemIds[preloadPlayer] == item.id &&
            preloadPlayer.playbackState != Player.STATE_IDLE
        ) {
            currentPlayer.pause()
            currentPlayerIndex = 1 - currentPlayerIndex
            if (currentPlayer.playbackState == Player.STATE_ENDED ||
                currentPlayer.currentPosition > 500
            ) currentPlayer.seekTo(0)
        } else {
            currentPlayer.setMediaItem(MediaItem.fromUri(api.playUrl(item)))
            playerItemIds[currentPlayer] = item.id
            currentPlayer.prepare()
        }
        applyPlaybackSettings(currentPlayer)
        attachPlayerToHolder(position)
        currentPlayer.playWhenReady = true
        currentPlayer.play()

        // 当前条先播稳再预载，避免双路抢带宽/解码器导致卡屏
        val pos = currentPosition
        pager.postDelayed({ if (pos == currentPosition) preloadNext() }, 1_500)
    }

    /**
     * 按当前模式预加载“播完要播的那条”：随机模式预先选好随机条目，
     * 顺序模式预加载下一条，循环模式不需要预加载。
     * 切换模式时也调用，让新模式立刻生效而不是等播完才现选。
     */
    private fun preloadNext() {
        val position = currentPosition
        if (position < 0 || players.isEmpty()) return
        val preloadPosition = when (playbackMode) {
            PlaybackMode.RANDOM -> {
                if (nextRandomPosition == position ||
                    nextRandomPosition !in 0 until adapter.size()
                ) {
                    nextRandomPosition = PlaybackModeLogic.nextPosition(
                        PlaybackMode.RANDOM, position, adapter.size()
                    ) ?: -1
                }
                // 随机池太小就顺手多拉一页，扩大随机范围
                if (adapter.size() < total) loadNextPage()
                nextRandomPosition
            }
            PlaybackMode.SEQUENTIAL -> position + 1
            PlaybackMode.LOOP -> -1
        }
        val next = adapter.itemAt(preloadPosition) ?: return
        if (playerItemIds[preloadPlayer] != next.id ||
            preloadPlayer.playbackState == Player.STATE_IDLE
        ) {
            // 预载播放器可能还挂在它上一条的页面上，先摘下再装新条目，
            // 否则预载帧会渲染到上一页、回滑时与当前页争抢 Surface
            detachPlayer(preloadPlayer)
            preloadPlayer.pause()
            preloadPlayer.setMediaItem(MediaItem.fromUri(api.playUrl(next)))
            playerItemIds[preloadPlayer] = next.id
            preloadPlayer.volume = 0f
            preloadPlayer.playWhenReady = false
            preloadPlayer.repeatMode = Player.REPEAT_MODE_OFF
            preloadPlayer.prepare()
            AppLogger.d(
                "Player",
                "预加载 mode=${playbackMode.label} pos=$preloadPosition id=${next.id}"
            )
        }
    }

    private fun attachPlayerToHolder(position: Int) {
        // ViewHolder 可能还没布局好，post 到下一帧再挂
        pager.post {
            if (position != currentPosition) return@post
            val holder = currentHolder() ?: return@post
            if (holder.playerView.player !== currentPlayer) {
                // 换 Surface 挂载：先盖封面，首帧渲染到本页后再揭（onRenderedFirstFrame）
                holder.showCover()
                detachPlayer(currentPlayer, except = holder)
                holder.playerView.player = currentPlayer
            }
            holder.speedButton.text = speedState.label()
            holder.modeButton.text = playbackMode.label
            holder.boostIndicator.visibility =
                if (speedState.boosting) View.VISIBLE else View.GONE
            holder.muteButton.setImageResource(
                if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume
            )
            holder.centerPlayIcon.visibility = if (userPaused) View.VISIBLE else View.GONE
        }
    }

    private fun applyPlaybackSettings(player: ExoPlayer) {
        player.setPlaybackSpeed(speedState.effectiveSpeed)
        player.volume = if (muted) 0f else 1f
        player.repeatMode = Player.REPEAT_MODE_OFF
    }

    /** 结束长按加速并恢复选定倍速；所有松手/切页/暂停路径都走这里。 */
    private fun endBoost() {
        if (!speedState.endBoost()) return
        AppLogger.d("Player", "长按加速结束，恢复倍速=${speedState.effectiveSpeed}")
        if (players.isNotEmpty()) applyPlaybackSettings(currentPlayer)
        currentHolder()?.boostIndicator?.visibility = View.GONE
    }

    /** 当前视频播完：循环重播 / 随机跳一条 / 顺序下一条（末尾自动加载下一页）。 */
    private fun onCurrentVideoEnded() {
        if (userPaused || currentPosition < 0) return
        val hasMore = total > 0 && adapter.size() < total
        // 随机模式优先用已预加载的那条，保证播完无缝切换
        val action = if (playbackMode == PlaybackMode.RANDOM &&
            nextRandomPosition in 0 until adapter.size() &&
            nextRandomPosition != currentPosition
        ) {
            EndedAction.GoTo(nextRandomPosition)
        } else {
            PlaybackModeLogic.onEnded(
                playbackMode, currentPosition, adapter.size(), hasMore
            )
        }
        AppLogger.i(
            "Player",
            "播完 mode=${playbackMode.label} pos=$currentPosition size=${adapter.size()} " +
                "total=$total action=$action"
        )
        when (action) {
            EndedAction.Replay -> {
                currentPlayer.seekTo(0)
                currentPlayer.playWhenReady = true
                currentPlayer.play()
            }
            is EndedAction.GoTo -> {
                nextRandomPosition = -1
                jumpTo(action.position)
            }
            EndedAction.LoadMoreThenNext -> {
                pendingAdvanceAfterLoad = true
                if (!loading) loadNextPage() else AppLogger.d("Player", "等当前分页加载完成再前进")
            }
            EndedAction.Stop ->
                AppLogger.w("Player", "播完无下一条 mode=${playbackMode.label} pos=$currentPosition")
        }
    }

    private fun updateProgress() {
        val holder = currentHolder() ?: return
        val duration = currentPlayer.duration
        if (duration > 0) {
            val pos = currentPlayer.currentPosition
            if (!holder.progressBar.isPressed) {
                holder.progressBar.progress = (pos * 1000 / duration).toInt()
            }
            holder.timeText.text = "${formatTime(pos)} / ${formatTime(duration)}"
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }

    // ---------- FeedActions ----------

    override fun onTogglePlay() {
        endBoost()
        AppLogger.d("Player", "单击切换播放 playing=${currentPlayer.isPlaying} pos=$currentPosition")
        if (currentPlayer.isPlaying) {
            currentPlayer.pause()
            userPaused = true
        } else {
            currentPlayer.play()
            userPaused = false
        }
        currentHolder()?.centerPlayIcon?.visibility =
            if (userPaused) View.VISIBLE else View.GONE
    }

    override fun onAuthorClick(item: FeedItem) = showAuthorSheet(item, underDialog = null)

    /**
     * 弹博主视频列表。underDialog 非空时（从详情页进来）详情不关、压在弹层下面，
     * 返回/关闭弹层先回详情；点选播放时才把详情一起关掉。
     */
    private fun showAuthorSheet(item: FeedItem, underDialog: BottomSheetDialog?) {
        if (item.authorId.isBlank()) {
            Toast.makeText(this, "这位博主没有可用的 ID", Toast.LENGTH_SHORT).show()
            return
        }
        AuthorVideosSheet(
            this, api, item.authorId, item.author,
            item.avatarUrl.ifBlank { api.avatarUrl(item.id) }
        ) { items, index, authorTotal, authorNextPage ->
            underDialog?.dismiss()
            playAuthorSelection(item, items, index, authorTotal, authorNextPage)
        }.show()
    }

    /** 博主列表点选后：信息流切到该博主，定位到点选条目播放，之后可继续上下滑/分页。 */
    private fun playAuthorSelection(
        authorItem: FeedItem,
        items: List<FeedItem>,
        index: Int,
        authorTotal: Int,
        authorNextPage: Int
    ) {
        val selected = items.getOrNull(index) ?: return
        if (selected.id == adapter.itemAt(currentPosition)?.id &&
            currentAuthorId == authorItem.authorId
        ) {
            return // 就是正在播的这条，不打断
        }
        pushSnapshot("博主点选")
        endBoost()
        loadGeneration++ // 作废在途的旧信息流请求
        loading = false
        pendingAdvanceAfterLoad = false
        pendingStartVideoId = null
        nextRandomPosition = -1
        currentType = null
        currentCateId = null
        currentCateName = null
        currentKeyword = null
        // 弹层条目未按风格过滤，切博主流时清风格（快照可恢复）
        currentCategory = null
        refreshCategoryChips()
        currentAuthorId = authorItem.authorId
        currentAuthorName = authorItem.author
        feedPageSize = 30 // 与弹层分页一致，后续 loadNextPage 页码才对得上
        total = authorTotal
        nextPage = authorNextPage
        currentPosition = -1
        adapter.setItems(items)
        updateFeedTitle()
        hideState()
        AppLogger.i(
            "Feed",
            "切换博主信息流 author=${authorItem.author} index=$index id=${selected.id} total=$authorTotal"
        )
        jumpTo(index)
    }

    override fun onDownload(item: FeedItem) {
        val fileName = "dysync-${item.id}.mp4"
        val request = DownloadManager.Request(Uri.parse(api.playUrl(item))).apply {
            setTitle(item.title.ifBlank { fileName })
            setDescription("来自抖小云 · @${item.author}")
            setMimeType("video/mp4")
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val downloadId =
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        pendingDownloads[downloadId] = item.id
        AppLogger.i("Download", "开始下载 id=${item.id} file=$fileName downloadId=$downloadId")
        Toast.makeText(this, "开始下载到 Download 文件夹", Toast.LENGTH_SHORT).show()
    }

    override fun onSpeedClick() {
        speedState.cycle()
        AppLogger.i("Player", "倍速切换 selected=${speedState.selectedSpeed} effective=${speedState.effectiveSpeed}")
        adapter.speedLabel = speedState.label()
        applyPlaybackSettings(currentPlayer)
        currentHolder()?.speedButton?.text = speedState.label()
    }

    override fun onModeClick() {
        playbackMode = playbackMode.next()
        PreferenceManager.getDefaultSharedPreferences(this).edit()
            .putString(PREF_PLAYBACK_MODE, playbackMode.storageValue).apply()
        adapter.modeLabel = playbackMode.label
        nextRandomPosition = -1
        players.forEach { it.repeatMode = Player.REPEAT_MODE_OFF }
        currentHolder()?.modeButton?.text = playbackMode.label
        AppLogger.i("Player", "播放模式切换 -> ${playbackMode.label}")
        val message = when (playbackMode) {
            PlaybackMode.LOOP -> "单曲循环：播完重播当前条"
            PlaybackMode.RANDOM -> "随机播放：播完/上滑随机下一条"
            PlaybackMode.SEQUENTIAL -> "顺序播放：播完自动下一条"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        // 立刻按新模式预加载播完要播的那条，切换马上生效
        preloadNext()
    }

    override fun onDetailClick(item: FeedItem) {
        showVideoDetail(item)
    }

    private fun showVideoDetail(item: FeedItem) {
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_video_detail, null)
        dialog.setContentView(view)
        view.findViewById<TextView>(R.id.detailTitle).text =
            item.title.ifBlank { "（无标题）" }
        val playerDurationMs =
            if (adapter.itemAt(currentPosition)?.id == item.id && players.isNotEmpty()) {
                currentPlayer.duration
            } else {
                0L
            }
        val container = view.findViewById<LinearLayout>(R.id.detailRows)
        var detailItem = item
        fillDetailRows(container, item, playerDurationMs) { category ->
            dialog.dismiss()
            applyCategoryFromDetail(category)
        }
        // bridge 模式再拉一次详情接口补全字段（标签/收藏夹/宽高/时长）
        if (api.isBridge) {
            api.videoDetail(item.id) { result ->
                runOnUiThread {
                    result.onSuccess { detail ->
                        detailItem = detail
                        if (dialog.isShowing) {
                            view.findViewById<TextView>(R.id.detailTitle).text =
                                detail.title.ifBlank { "（无标题）" }
                            fillDetailRows(container, detail, playerDurationMs) { category ->
                                dialog.dismiss()
                                applyCategoryFromDetail(category)
                            }
                        }
                    }.onFailure { e ->
                        AppLogger.w("Feed", "视频详情接口失败 id=${item.id}: ${e.message}")
                    }
                }
            }
        }
        view.findViewById<View>(R.id.detailCopyTitle).setOnClickListener {
            copyToClipboard("视频标题", detailItem.title)
        }
        view.findViewById<View>(R.id.detailCopyId).setOnClickListener {
            copyToClipboard("视频ID", detailItem.id)
        }
        view.findViewById<View>(R.id.detailDownload).setOnClickListener {
            dialog.dismiss()
            onDownload(item)
        }
        val authorButton = view.findViewById<View>(R.id.detailAuthor)
        if (item.authorId.isBlank()) {
            authorButton.visibility = View.GONE
        } else {
            authorButton.setOnClickListener {
                // 详情不关：博主列表弹层叠在上面，返回先回详情
                showAuthorSheet(item, underDialog = dialog)
            }
        }
        dialog.show()
    }

    private fun fillDetailRows(
        container: LinearLayout,
        item: FeedItem,
        playerDurationMs: Long,
        onCategoryClick: (String) -> Unit = {}
    ) {
        container.removeAllViews()
        val durationMs = if (item.durationMs > 0) item.durationMs else playerDurationMs
        val resolution = when {
            item.width > 0 && item.height > 0 -> "${item.width}x${item.height}"
            else -> item.resolution.ifBlank { "未知" }
        }
        val rows = mutableListOf(
            "博主" to item.author.ifBlank { "未知" },
            "分类" to item.typeName.ifBlank { "未知" }
        )
        if (item.category.isNotBlank()) rows.add("风格" to item.category)
        if (item.cateName.isNotBlank()) rows.add("收藏夹/合集" to item.cateName)
        if (item.tags.isNotEmpty()) rows.add("标签" to item.tags.joinToString("、"))
        rows += listOf(
            "类型" to if (item.isImagePost) "图文合成视频" else "视频",
            "发布时间" to DetailFormat.dateTime(item.createTime),
            "同步时间" to DetailFormat.dateTime(item.syncTime),
            "分辨率" to resolution,
            "时长" to DetailFormat.duration(durationMs),
            "文件大小" to DetailFormat.fileSize(item.fileSize),
            "视频ID" to item.id
        )
        rows.forEach { (label, value) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 6, 0, 6)
            }
            row.addView(TextView(this).apply {
                text = label
                setTextColor(0xFF9E9E9E.toInt())
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(96.dp(), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            row.addView(TextView(this).apply {
                val isCategory = label == "风格"
                text = if (isCategory) "$value  ›" else value
                setTextColor(if (isCategory) 0xFFFE2C55.toInt() else 0xFFFFFFFF.toInt())
                textSize = 13f
                setTextIsSelectable(!isCategory)
                if (isCategory) {
                    setOnClickListener { onCategoryClick(value) }
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            container.addView(row)
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    override fun onMuteClick() {
        muted = !muted
        AppLogger.d("Player", "静音 -> $muted")
        applyPlaybackSettings(currentPlayer)
        currentHolder()?.muteButton?.setImageResource(
            if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume
        )
    }

    override fun onSeek(fraction: Float) {
        val duration = currentPlayer.duration
        if (duration > 0) currentPlayer.seekTo((duration * fraction).toLong())
    }

    override fun onLongPressSpeed(start: Boolean) {
        if (start) {
            if (!speedState.startBoost()) return
            AppLogger.d("Player", "长按加速开始 effective=${speedState.effectiveSpeed}")
            if (players.isNotEmpty()) applyPlaybackSettings(currentPlayer)
            currentHolder()?.boostIndicator?.visibility = View.VISIBLE
        } else {
            endBoost()
        }
    }

    // ---------- 生命周期 ----------

    override fun onResume() {
        super.onResume()
        if (::api.isInitialized && api.baseUrl != SessionStore.baseUrl(this)) {
            // 设置里改了服务器地址，重启播放页重新登录校验
            recreate()
            return
        }
        if (players.isNotEmpty() && !userPaused && currentPosition >= 0) {
            currentPlayer.play()
        }
        handler.post(progressRunnable)
    }

    override fun onPause() {
        endBoost()
        handler.removeCallbacks(progressRunnable)
        if (players.isNotEmpty()) currentPlayer.pause()
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(downloadReceiver) }
        handler.removeCallbacks(progressRunnable)
        players.forEach { it.release() }
        players.clear()
        super.onDestroy()
    }

    companion object {
        private const val PREF_PLAYBACK_MODE = "playback_mode"
        const val EXTRA_AUTHOR_ID = "extra_author_id"
        const val EXTRA_AUTHOR_NAME = "extra_author_name"
        const val EXTRA_VIDEO_ID = "extra_video_id"
        const val EXTRA_FROM_AUTHORS = "extra_from_authors"
    }
}
