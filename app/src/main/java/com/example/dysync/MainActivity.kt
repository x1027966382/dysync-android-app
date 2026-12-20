package com.example.dysync

import android.app.AlertDialog
import android.app.DownloadManager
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
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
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
import com.google.android.material.tabs.TabLayout
import kotlin.random.Random

/**
 * 原生竖屏播放页（抖音式信息流）。
 * 数据走抖小云 API（/api/video/feed），播放走 /api/video/play/{id}，
 * 不再套 WebView；WebView 管理页在设置里进入（WebActivity）。
 */
class MainActivity : AppCompatActivity(), FeedActions {

    private data class Category(val label: String, val type: String?)

    private val categories = listOf(
        Category("全部", null),
        Category("喜欢", "favorite"),
        Category("收藏", "collect"),
        Category("关注", "follow"),
        Category("合集", "mix"),
        Category("短剧", "series")
    )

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
    private var speedIndex = 0
    private val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f)
    private var muted = false
    private var longPressBoost = false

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

        adapter = FeedAdapter(api, this)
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
                if (currentAuthorId != null || currentKeyword != null) {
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
            authorName = currentAuthorName
        ) { result ->
            runOnUiThread {
                if (generation != loadGeneration) return@runOnUiThread
                loading = false
                result.onSuccess { feedPage ->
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
                    val counts = listOf(s.total, s.favorite, s.collect, s.follow, s.mix, s.series)
                    categories.forEachIndexed { i, cat ->
                        tabs.getTabAt(i)?.text = "${cat.label} ${counts[i]}"
                    }
                }
            }
        }
    }

    private fun handleApiError(e: Throwable, replace: Boolean) {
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
                reloadFeed()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 播放器 ----------

    private fun initPlayers() {
        val dataSourceFactory = OkHttpDataSource.Factory(api.httpClient)
            .setUserAgent("DysyncApp/2.0")
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 60_000, 1_500, 3_000)
            .build()
        players = (0..1).map {
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setLoadControl(loadControl)
                .build()
                .apply {
                    repeatMode = Player.REPEAT_MODE_ONE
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

        override fun onPlayerError(error: PlaybackException) {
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
        val item = adapter.itemAt(position) ?: return
        if (position == currentPosition && playerItemIds[currentPlayer] == item.id) {
            attachPlayerToHolder(position)
            return
        }
        currentPosition = position
        userPaused = false

        // 预加载的正好是这一条就直接切换，避免重新缓冲
        if (playerItemIds[preloadPlayer] == item.id) {
            currentPlayer.pause()
            currentPlayerIndex = 1 - currentPlayerIndex
        } else {
            currentPlayer.setMediaItem(MediaItem.fromUri(api.playUrl(item.id)))
            playerItemIds[currentPlayer] = item.id
            currentPlayer.prepare()
        }
        applyPlaybackSettings(currentPlayer)
        attachPlayerToHolder(position)
        currentPlayer.playWhenReady = true
        currentPlayer.play()

        // 预加载下一条
        adapter.itemAt(position + 1)?.let { next ->
            if (playerItemIds[preloadPlayer] != next.id) {
                preloadPlayer.pause()
                preloadPlayer.setMediaItem(MediaItem.fromUri(api.playUrl(next.id)))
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
            holder.speedButton.text = "${speeds[speedIndex]}x"
            holder.muteButton.setImageResource(
                if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume
            )
            holder.centerPlayIcon.visibility = if (userPaused) View.VISIBLE else View.GONE
        }
    }

    private fun applyPlaybackSettings(player: ExoPlayer) {
        player.setPlaybackSpeed(if (longPressBoost) 2.0f else speeds[speedIndex])
        player.volume = if (muted) 0f else 1f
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
        reloadFeed()
    }

    override fun onDownload(item: FeedItem) {
        val fileName = "dysync-${item.id}.mp4"
        val request = DownloadManager.Request(Uri.parse(api.playUrl(item.id))).apply {
            setTitle(item.title.ifBlank { fileName })
            setDescription("来自抖小云 · @${item.author}")
            setMimeType("video/mp4")
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        Toast.makeText(this, "开始下载到 Download 文件夹", Toast.LENGTH_SHORT).show()
    }

    override fun onSpeedClick() {
        speedIndex = (speedIndex + 1) % speeds.size
        applyPlaybackSettings(currentPlayer)
        currentHolder()?.speedButton?.text = "${speeds[speedIndex]}x"
    }

    override fun onMuteClick() {
        muted = !muted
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
        if (longPressBoost == start) return
        longPressBoost = start
        applyPlaybackSettings(currentPlayer)
        if (start) Toast.makeText(this, "2.0x", Toast.LENGTH_SHORT).show()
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
        handler.removeCallbacks(progressRunnable)
        if (players.isNotEmpty()) currentPlayer.pause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(progressRunnable)
        players.forEach { it.release() }
        players.clear()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_AUTHOR_ID = "extra_author_id"
        const val EXTRA_AUTHOR_NAME = "extra_author_name"
    }
}
