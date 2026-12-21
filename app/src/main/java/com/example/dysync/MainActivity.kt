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
    private var seed: Int = Random.nextInt()
    private var nextPage = 1
    private var total = 0
    private var loading = false
    private var loadGeneration = 0

    // 播放器：两个实例轮换，当前播放 + 下一条预加载
    private var players = mutableListOf<ExoPlayer>()
    private var currentPlayerIndex = 0
    private val playerItemIds = mutableMapOf<ExoPlayer, String>()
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
                playAt(position)
                if (position >= adapter.size() - 5) loadNextPage()
            }
        })

        categories.forEach { tabs.addTab(tabs.newTab().setText(it.label)) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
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
                seed = Random.nextInt()
                reloadFeed()
            }
        })

        findViewById<View>(R.id.searchButton).setOnClickListener { showSearchDialog() }
        findViewById<View>(R.id.authorsButton).setOnClickListener {
            startActivity(Intent(this, AuthorsActivity::class.java))
        }
        findViewById<View>(R.id.refreshButton).setOnClickListener {
            seed = Random.nextInt()
            reloadFeed()
            Toast.makeText(this, "换一批", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        stateRetry.setOnClickListener { reloadFeed() }

        // 从博主页点进来的作者信息流
        intent.getStringExtra(EXTRA_AUTHOR_ID)?.let { authorId ->
            currentAuthorId = authorId
            currentAuthorName = intent.getStringExtra(EXTRA_AUTHOR_NAME)
        }

        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
        initPlayers()
        loadSummary()
        reloadFeed()
        setupBackPressed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleSchemeIntent(intent) != null) return
        intent.getStringExtra(EXTRA_AUTHOR_ID)?.let { authorId ->
            currentAuthorId = authorId
            currentAuthorName = intent.getStringExtra(EXTRA_AUTHOR_NAME)
            currentKeyword = null
            reloadFeed()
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

    private fun setupBackPressed() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentAuthorId != null || currentKeyword != null || currentCateId != null) {
                    currentCateId = null
                    currentCateName = null
                    currentAuthorId = null
                    currentAuthorName = null
                    currentKeyword = null
                    reloadFeed()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    // ---------- 数据加载 ----------

    private fun currentOrder(): String =
        if (currentType == null && currentAuthorId == null && currentKeyword == null) "random" else "latest"

    private fun reloadFeed() {
        endBoost()
        nextRandomPosition = -1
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
            authorName = currentAuthorName, cateId = currentCateId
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
                            showState(loading = false, message = "这里还没有视频\n先去管理页同步一些抖音视频吧", retry = true)
                        } else {
                            hideState()
                            pager.setCurrentItem(0, false)
                            playAt(0)
                        }
                    } else {
                        adapter.appendItems(feedPage.items)
                    }
                }.onFailure { e -> handleApiError(e, replace) }
            }
        }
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
                reloadFeed()
            }
            .show()
    }

    private fun handleApiError(e: Throwable, replace: Boolean) {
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
        val title = when {
            currentCateId != null -> "收藏夹：${currentCateName ?: currentCateId}"
            currentAuthorId != null -> "@${currentAuthorName ?: "博主"} 的视频"
            currentKeyword != null -> "搜索：$currentKeyword"
            else -> null
        }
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
                .setBufferDurationsMs(15_000, 60_000, 1_500, 3_000)
                .build()
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setLoadControl(loadControl)
                .build()
                .apply {
                    repeatMode = repeatModeFor(playbackMode)
                    addListener(playerListener(this))
                }
        }.toMutableList()
    }

    private fun playerListener(player: ExoPlayer) = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            if (player == currentPlayer) currentHolder()?.hideCover()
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
            if (player == currentPlayer) {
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

        // 预加载的正好是这一条就直接切换，避免重新缓冲
        if (playerItemIds[preloadPlayer] == item.id &&
            preloadPlayer.playbackState != Player.STATE_IDLE
        ) {
            currentPlayer.pause()
            currentPlayerIndex = 1 - currentPlayerIndex
        } else {
            currentPlayer.setMediaItem(MediaItem.fromUri(api.playUrl(item)))
            playerItemIds[currentPlayer] = item.id
            currentPlayer.prepare()
        }
        applyPlaybackSettings(currentPlayer)
        attachPlayerToHolder(position)
        currentPlayer.playWhenReady = true
        currentPlayer.play()

        // 预加载下一条：随机模式预加载预先选好的随机条目，其余模式预加载顺序下一条
        val preloadPosition = when (playbackMode) {
            PlaybackMode.RANDOM -> {
                if (nextRandomPosition == position || nextRandomPosition !in 0 until adapter.size()) {
                    nextRandomPosition = PlaybackModeLogic.nextPosition(
                        PlaybackMode.RANDOM, position, adapter.size()
                    ) ?: -1
                }
                nextRandomPosition
            }
            else -> position + 1
        }
        // 随机池太小就顺手多拉一页，扩大随机范围
        if (playbackMode == PlaybackMode.RANDOM && adapter.size() < total) loadNextPage()
        adapter.itemAt(preloadPosition)?.let { next ->
            if (playerItemIds[preloadPlayer] != next.id ||
                preloadPlayer.playbackState == Player.STATE_IDLE
            ) {
                preloadPlayer.pause()
                preloadPlayer.setMediaItem(MediaItem.fromUri(api.playUrl(next)))
                playerItemIds[preloadPlayer] = next.id
                preloadPlayer.volume = 0f
                preloadPlayer.playWhenReady = false
                preloadPlayer.prepare()
            }
        }
    }

    private fun attachPlayerToHolder(position: Int) {
        // ViewHolder 可能还没布局好，post 到下一帧再挂
        pager.post {
            if (position != currentPosition) return@post
            val holder = currentHolder() ?: return@post
            if (holder.playerView.player !== currentPlayer) {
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
        player.repeatMode = repeatModeFor(playbackMode)
    }

    private fun repeatModeFor(mode: PlaybackMode): Int =
        if (mode == PlaybackMode.LOOP) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    /** 结束长按加速并恢复选定倍速；所有松手/切页/暂停路径都走这里。 */
    private fun endBoost() {
        if (!speedState.endBoost()) return
        AppLogger.d("Player", "长按加速结束，恢复倍速=${speedState.effectiveSpeed}")
        if (players.isNotEmpty()) applyPlaybackSettings(currentPlayer)
        currentHolder()?.boostIndicator?.visibility = View.GONE
    }

    /** 非循环模式下当前视频播完：随机跳一条或顺序下一条。 */
    private fun onCurrentVideoEnded() {
        if (userPaused || currentPosition < 0) return
        val target = when (playbackMode) {
            PlaybackMode.LOOP -> null
            PlaybackMode.RANDOM ->
                if (nextRandomPosition in 0 until adapter.size() &&
                    nextRandomPosition != currentPosition
                ) {
                    nextRandomPosition
                } else {
                    PlaybackModeLogic.nextPosition(
                        PlaybackMode.RANDOM, currentPosition, adapter.size()
                    )
                }
            PlaybackMode.SEQUENTIAL -> {
                val next = PlaybackModeLogic.nextPosition(
                    PlaybackMode.SEQUENTIAL, currentPosition, adapter.size()
                )
                if (next == null && adapter.size() < total) loadNextPage()
                next
            }
        }
        if (target != null) {
            AppLogger.i(
                "Player",
                "播完自动切换 mode=${playbackMode.label} from=$currentPosition to=$target " +
                    "id=${adapter.itemAt(target)?.id}"
            )
            nextRandomPosition = -1
            pager.setCurrentItem(target, true)
        } else if (playbackMode != PlaybackMode.LOOP) {
            AppLogger.w("Player", "播完无下一条 mode=${playbackMode.label} pos=$currentPosition size=${adapter.size()} total=$total")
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

    override fun onAuthorClick(item: FeedItem) {
        if (item.authorId.isBlank() || item.authorId == currentAuthorId) return
        currentAuthorId = item.authorId
        currentAuthorName = item.author
        currentKeyword = null
        currentCateId = null
        currentCateName = null
        reloadFeed()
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
        players.forEach { it.repeatMode = repeatModeFor(playbackMode) }
        currentHolder()?.modeButton?.text = playbackMode.label
        AppLogger.i("Player", "播放模式切换 -> ${playbackMode.label}")
        val message = when (playbackMode) {
            PlaybackMode.LOOP -> "单曲循环"
            PlaybackMode.RANDOM -> "随机播放"
            PlaybackMode.SEQUENTIAL -> "顺序播放"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        // 切到随机/顺序时按新模式预加载下一条（复用 playAt 的预加载逻辑需切页，
        // 这里只清掉随机目标，播完跳转时现选也来得及）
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
        fillDetailRows(container, item, playerDurationMs)
        // bridge 模式再拉一次详情接口补全字段（标签/收藏夹/宽高/时长）
        if (api.isBridge) {
            api.videoDetail(item.id) { result ->
                runOnUiThread {
                    result.onSuccess { detail ->
                        if (dialog.isShowing) {
                            view.findViewById<TextView>(R.id.detailTitle).text =
                                detail.title.ifBlank { "（无标题）" }
                            fillDetailRows(container, detail, playerDurationMs)
                        }
                    }.onFailure { e ->
                        AppLogger.w("Feed", "视频详情接口失败 id=${item.id}: ${e.message}")
                    }
                }
            }
        }
        view.findViewById<View>(R.id.detailCopyTitle).setOnClickListener {
            copyToClipboard("视频标题", item.title)
        }
        view.findViewById<View>(R.id.detailCopyId).setOnClickListener {
            copyToClipboard("视频ID", item.id)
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
                dialog.dismiss()
                onAuthorClick(item)
            }
        }
        dialog.show()
    }

    private fun fillDetailRows(container: LinearLayout, item: FeedItem, playerDurationMs: Long) {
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
                text = value
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                setTextIsSelectable(true)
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
    }
}
