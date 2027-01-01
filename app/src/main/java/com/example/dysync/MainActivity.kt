package com.example.dysync

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.HorizontalScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.viewpager2.widget.ViewPager2
import androidx.preference.PreferenceManager
import com.google.android.material.tabs.TabLayout
import kotlin.random.Random

/**
 * 原生竖屏播放页（抖音式信息流）。
 * 数据走抖小云 API（/api/video/feed），播放走 /api/video/play/{id}，
 * 不再套 WebView；WebView 管理页在设置里进入（WebActivity）。
 */
class MainActivity : AppCompatActivity(), FeedActions {

    internal data class Category(val label: String, val type: String?)

    // bridge 模式多一个「收藏夹」页签（自定义收藏夹 type=custom，
    // 长按页签可选单个收藏夹）；直连旧版拿不到自定义收藏夹，不显示。
    internal val categories: List<Category>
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

    internal lateinit var api: ApiClient
    internal lateinit var pager: ViewPager2
    internal lateinit var adapter: FeedAdapter
    internal lateinit var tabs: TabLayout
    internal lateinit var categoryChipsScroll: HorizontalScrollView
    internal lateinit var categoryChipsRow: LinearLayout
    internal lateinit var feedTitle: TextView
    internal lateinit var stateContainer: View
    internal lateinit var stateProgress: ProgressBar
    internal lateinit var stateMessage: TextView
    internal lateinit var stateRetry: Button

    /** 扩展文件不能直接查 lateinit 的 isInitialized（backing field 不可见），经此暴露。 */
    internal val categoryChipsRowInitialized: Boolean
        get() = ::categoryChipsRow.isInitialized

    /** onPause 保存恢复状态前确认已完成初始化（未登录直接 finish 时跳过）。 */
    internal val feedInitialized: Boolean
        get() = ::api.isInitialized && ::adapter.isInitialized

    // 当前筛选条件
    internal var currentType: String? = null
    /** bridge 单个收藏夹/合集/短剧筛选（长按收藏夹页签选择），null 表示该分类全部。 */
    internal var currentCateId: String? = null
    internal var currentCateName: String? = null
    internal var summaryCollections: List<CollectionItem> = emptyList()
    internal var currentAuthorId: String? = null
    internal var currentAuthorName: String? = null
    internal var currentKeyword: String? = null
    /** bridge 风格分类筛选（chips），与页签/博主/搜索正交；仅会话内，不持久化。 */
    internal var currentCategory: String? = null
    internal var styleCategories: List<StyleCategory> = emptyList()
    internal var categoriesTotal: Int = 0
    internal var seed: Int = Random.nextInt()
    internal var nextPage = 1
    internal var total = 0
    internal var loading = false
    internal var loadGeneration = 0
    internal var feedPageSize = 20
    /** 顺序模式播到已加载末尾、等下一页加载完再自动前进。 */
    internal var pendingAdvanceAfterLoad = false
    /** 程序跳转（播完切换/博主点选）的目标页，避免被随机上滑逻辑误判为手动滑动。 */
    internal var programmaticTarget = -1
    /** 从博主列表点选进来要定位播放的视频 id（可能不在第一页）。 */
    internal var pendingStartVideoId: String? = null
    internal var pendingStartPagesLeft = 0
    /** 进程恢复待定位条目与进度（冷启动恢复上次位置，见 MainActivityNav）。 */
    internal var pendingRestoreVideoId: String? = null
    internal var pendingRestoreProgressMs = 0L
    /** 待执行的延迟预载，快速连刷/拖动时取消，避免与当前条抢带宽。 */
    internal var preloadRunnable: Runnable? = null
    /** 返回导航快照栈：进博主/搜索/收藏夹前压栈，返回原地恢复。 */
    internal val backStack = FeedStateStack()
    internal val doubleBackExit = DoubleBackExit()
    /** 从博主网格点选进来的播放页（网格 Activity 还活在下面，返回 finish 回网格）。 */
    internal var fromAuthors = false
    /** 程序化切页签（快照恢复/返回回全部）时抑制页签监听，避免重复 reload。 */
    internal var suppressTabListener = false

    // 播放器：两个实例轮换，当前播放 + 下一条预加载
    internal var players = mutableListOf<ExoPlayer>()
    /** 播放状态集中持有（当前页/双播放器轮换/预载/暂停），见 FeedPlaybackState。 */
    internal val playbackState = FeedPlaybackState()
    internal var currentPlayerIndex: Int
        get() = playbackState.currentPlayerIndex
        set(value) { if (value != playbackState.currentPlayerIndex) playbackState.swapToPreload() }
    internal val playerItemIds = mutableMapOf<ExoPlayer, String>()
    internal var errorRetryId: String? by playbackState::errorRetryId
    /** 当前条目实际解码诊断（分辨率/码率/编码/解码器），详情弹层展示。 */
    internal var currentDiagnostics: VideoDiagnostics? = null
    internal var diagnosticsItemId: String? = null
    internal var currentPosition: Int by playbackState::currentPosition
    internal var userPaused: Boolean by playbackState::userPaused
    internal val speedState = SpeedState()
    internal var muted = false
    internal var playbackMode = PlaybackMode.LOOP
    /** 随机模式下预先选好并预加载的下一条位置；-1 表示未选。 */
    internal var nextRandomPosition: Int by playbackState::nextRandomPosition
    /** downloadId -> 视频 id，用于记录下载完成/失败。 */
    internal val pendingDownloads = mutableMapOf<Long, String>()
    internal val downloadReceiver = object : BroadcastReceiver() {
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

    internal val handler = Handler(Looper.getMainLooper())
    internal val progressRunnable = object : Runnable {
        override fun run() {
            updateProgress()
            handler.postDelayed(this, 250)
        }
    }

    private val localPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            AppLogger.i("App", "局域网权限申请结果 granted=$granted")
            if (granted) {
                reloadFeed(keepPendingStart = true)
                loadSummary()
                loadCategories()
            } else {
                showState(
                    loading = false,
                    message = "未允许「附近设备」权限，局域网服务器会被系统拦掉（表现为连接超时）\n" +
                        "请在系统设置里允许本应用的附近设备权限后重试",
                    retry = true
                )
            }
        }

    internal val currentPlayer: ExoPlayer get() = players[currentPlayerIndex]
    internal val preloadPlayer: ExoPlayer get() = players[1 - currentPlayerIndex]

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
        // 屏幕常亮不再无条件加：播放/缓冲中才保持（见 updateKeepScreenOn）
        setContentView(R.layout.activity_feed)

        api = ApiClient.get(this)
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

            override fun onPageScrollStateChanged(state: Int) {
                // 开始拖动就取消待执行预载，落页后 playAt 会重新排
                if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                    preloadRunnable?.let { pager.removeCallbacks(it) }
                    preloadRunnable = null
                }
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
        stateRetry.setOnClickListener {
            if (LocalNetworkPermission.needsRequest(this, SessionStore.baseUrl(this))) {
                localPermissionLauncher.launch(LocalNetworkPermission.PERMISSION)
            } else {
                reloadFeed()
            }
        }

        // 从博主页点进来的作者信息流（可能带点选的视频 id）
        fromAuthors = intent.getBooleanExtra(EXTRA_FROM_AUTHORS, false)
        intent.getStringExtra(EXTRA_AUTHOR_ID)?.let { authorId ->
            pushSnapshot("博主入口")
            currentAuthorId = authorId
            currentAuthorName = intent.getStringExtra(EXTRA_AUTHOR_NAME)
            pendingStartVideoId = intent.getStringExtra(EXTRA_VIDEO_ID)
            pendingStartPagesLeft = if (pendingStartVideoId != null) 10 else 0
        }

        // DownloadManager 完成广播由系统发出：NOT_EXPORTED 仍可收到系统广播，
        // 同时挡掉其他 App 伪造同名广播触发误报。
        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        // 进程被杀后冷启动恢复上次筛选/种子/条目（博主入口带目标时不覆盖）
        if (pendingStartVideoId == null && currentAuthorId == null) restoreSavedFeedState()
        initPlayers()
        // 启动并行：先用本地缓存立刻显示风格 chips，feed 先行出画面，
        // summary/categories 后台并行刷新（各自独立线程），谁慢都不挡首屏。
        showCachedCategories()
        // Android 17 局域网权限：未授予时先申请，授予后再加载，
        // 否则首屏请求全被系统拦成超时，看起来像服务器连不上
        if (LocalNetworkPermission.needsRequest(this, SessionStore.baseUrl(this))) {
            showState(loading = true, message = "需要允许「附近设备」权限才能连局域网服务器…")
            localPermissionLauncher.launch(LocalNetworkPermission.PERMISSION)
        } else {
            reloadFeed(keepPendingStart = true)
            loadSummary()
            loadCategories()
        }
        setupBackPressed()
        // 静默检查更新：每天最多一次，有新版才弹窗（设置里可关）
        UpdateUi.maybeSilentCheck(this)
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
            clearPendingRestore() // 博主入口接管定位，进程恢复残留作废
            currentKeyword = null
            reloadFeed(keepPendingStart = true)
        }
    }

    /**
     * dysync:// 唤起：同服务器带路径的打开 Web 管理页。
     * 换服务器必须用户确认——任意网页/App 都能发深链，
     * 未经确认直接改地址+清登录态会被钓鱼/强制登出。
     */
    private fun handleSchemeIntent(intent: Intent?): Unit? {
        val data = intent?.data ?: return null
        val http = ServerAddressUtils.dysyncUriToHttp(data.toString()) ?: return null
        val uri = Uri.parse(http)
        val origin = "${uri.scheme}://${uri.authority}"
        val path = uri.path.orEmpty()
        if (origin != SessionStore.baseUrl(this)) {
            AlertDialog.Builder(this)
                .setTitle("切换服务器？")
                .setMessage("链接要求把服务器改为：\n$origin\n\n当前登录状态会被清除，需重新登录。确认这是你自己的服务器再继续。")
                .setPositiveButton("切换") { _, _ ->
                    SessionStore.saveBaseUrl(this, origin)
                    SessionStore.clearSession(this)
                    if (path.isNotEmpty() && path != "/") {
                        startActivity(
                            Intent(this, WebActivity::class.java)
                                .putExtra(WebActivity.EXTRA_TARGET_URL, http)
                        )
                    } else {
                        startActivity(
                            Intent(this, LoginActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                    finish()
                }
                .setNegativeButton("取消") { _, _ ->
                    // 冷启动被深链拉起时取消则关掉本次唤起，不改任何配置
                    if (!::pager.isInitialized) finish()
                }
                .setOnCancelListener { if (!::pager.isInitialized) finish() }
                .show()
            return Unit
        }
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
        updateKeepScreenOn()
    }

    override fun onAuthorClick(item: FeedItem) = showAuthorSheet(item, underDialog = null)

    /** 博主列表点选后：信息流切到该博主，定位到点选条目播放，之后可继续上下滑/分页。 */
    internal fun playAuthorSelection(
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
        clearPendingRestore()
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
        if (players.isNotEmpty()) updateKeepScreenOn()
        handler.post(progressRunnable)
    }

    override fun onPause() {
        saveFeedStateForRestore()
        endBoost()
        handler.removeCallbacks(progressRunnable)
        if (players.isNotEmpty()) currentPlayer.pause()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
