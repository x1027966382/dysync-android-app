package com.example.dysync

import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.common.Format
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.RecyclerView
import androidx.preference.PreferenceManager

/**
 * MainActivity 拆分：双播放器控制（挂载/预载/重试/播完切换）（纯搬移，逻辑不变）。
 * 以扩展函数形式访问 Activity 的 internal 成员，MainActivity 只负责组装协调。
 */

// ---------- 播放器 ----------

internal fun MainActivity.initPlayers() {
    playersProxyKey = ApiClient.proxyKey(this)
    val dataSourceFactory = OkHttpDataSource.Factory(api.httpClient)
        .setUserAgent(AppUserAgent.of(this))
    players = (0..1).map {
        // 每个播放器必须用独立的 LoadControl：共享同一实例但播放线程不同会抛
        // "Players that share the same LoadControl must share the same playback thread"
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(8_000, 25_000, 1_000, 2_500)
            .build()
        // 解码兜底：硬解初始化失败时 Media3 自动试下一个解码器；
        // 当前条目已标记软解兜底时，选择器把软件解码器排到最前面（见 onPlayerError）。
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(MediaCodecSelector { mimeType, secure, tunneling ->
                val infos = MediaCodecUtil.getDecoderInfos(mimeType, secure, tunneling)
                if (playbackState.decoderFallbackId != null) {
                    infos.sortedByDescending { it.softwareOnly }
                } else {
                    infos
                }
            })
        ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .build()
            .apply {
                // 不用 REPEAT_MODE_ONE：它会吞掉 ENDED 事件，三种模式统一在
                // onCurrentVideoEnded 里处理（循环=seek 回开头重播）
                repeatMode = Player.REPEAT_MODE_OFF
                // 音频焦点：来电/其他 App 播放时自动暂停（或压低音量），
                // 焦点恢复自动续播；耳机拔出自动暂停（becoming noisy）。
                // 双播放器都配：Media3 只在 playWhenReady=true 且非 IDLE/ENDED
                // 时请求焦点，预载播放器恒 playWhenReady=false（preloadNext 设置、
                // 切页时旧当前先 pause 再轮换），不会抢焦点；被提升为当前后
                // play() 才请求。
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    /* handleAudioFocus = */ true
                )
                setHandleAudioBecomingNoisy(true)
                addListener(playerListener(this))
                addAnalyticsListener(diagnosticsListener(this))
            }
    }.toMutableList()
}

internal fun MainActivity.playerListener(player: ExoPlayer) = object : Player.Listener {
    override fun onRenderedFirstFrame() {
        // 只认真正挂着这个播放器的当前页，避免帧渲染到旧 Surface 时误揭封面露黑屏
        if (player == currentPlayer) {
            currentHolder()?.takeIf { it.playerView.player === player }?.hideCover()
        }
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (player != currentPlayer) return
        // 按设置「画面填充」策略：智能/铺满裁切/完整显示（见 VideoQuality）
        val policy = ResizePolicy.fromPref(
            PreferenceManager.getDefaultSharedPreferences(this@playerListener)
                .getString(ResizePolicy.PREF_KEY, null)
        )
        val metrics = resources.displayMetrics
        currentHolder()?.playerView?.resizeMode =
            if (VideoQuality.shouldZoom(
                    policy, videoSize.width, videoSize.height,
                    metrics.widthPixels, metrics.heightPixels
                )
            ) {
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (player == currentPlayer) updateKeepScreenOn()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (player == currentPlayer) updateKeepScreenOn()
    }

    override fun onPlaybackSuppressionReasonChanged(reason: Int) {
        // 音频焦点被抢/恢复的留痕，真机验证来电、其他 App 播放时看这条
        if (player == currentPlayer) {
            AppLogger.i(
                "Player",
                "播放抑制 reason=$reason id=${playerItemIds[player]} " +
                    "playing=${player.isPlaying} playWhenReady=${player.playWhenReady}"
            )
            updateKeepScreenOn()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (player == currentPlayer) updateKeepScreenOn()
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
            // 解码类错误（硬解失败/格式不支持）：标记软解兜底，重试时选择器优先软件解码器
            if (VideoQuality.isDecoderErrorCode(error.errorCode)) {
                playbackState.decoderFallbackId = playerItemIds[player]
                AppLogger.w("Player", "解码错误切软解兜底 id=$errorRetryId code=${error.errorCodeName}")
            }
            AppLogger.w("Player", "自动重试一次 id=$errorRetryId")
            pager.postDelayed({
                if (player == currentPlayer &&
                    player.playbackState == Player.STATE_IDLE
                ) { player.prepare(); player.play() }
            }, 800)
        } else if (player == currentPlayer) {
            Toast.makeText(
                this@playerListener,
                "播放失败：${error.errorCodeName}，下滑换一条试试",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}

/** 画质诊断采集：实际解码分辨率/码率/编码/解码器名，入日志并供详情弹层展示。 */
internal fun MainActivity.diagnosticsListener(player: ExoPlayer) = object : AnalyticsListener {
    override fun onVideoInputFormatChanged(
        eventTime: AnalyticsListener.EventTime,
        format: Format,
        decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
    ) {
        if (player != currentPlayer) return
        val prev = if (diagnosticsItemId == playerItemIds[player]) currentDiagnostics else null
        currentDiagnostics = VideoDiagnostics(
            width = format.width,
            height = format.height,
            bitrate = format.bitrate,
            codec = format.codecs ?: format.sampleMimeType ?: "",
            frameRate = format.frameRate,
            decoderName = prev?.decoderName ?: ""
        )
        diagnosticsItemId = playerItemIds[player]
        AppLogger.i(
            "Quality",
            "id=${playerItemIds[player]} ${currentDiagnostics?.formatLine()}"
        )
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime,
        decoderName: String,
        initializedTimestampMs: Long,
        initializationDurationMs: Long
    ) {
        if (player != currentPlayer) return
        if (diagnosticsItemId == playerItemIds[player]) {
            currentDiagnostics = (currentDiagnostics ?: VideoDiagnostics())
                .copy(decoderName = decoderName)
        }
        AppLogger.i("Quality", "解码器 id=${playerItemIds[player]} $decoderName")
    }
}

/**
 * 屏幕常亮只在当前条播放/缓冲中保持，暂停（手动/焦点被抢）/播完/退后台清除，
 * 不再进播放页就无条件常亮耗电（决策见 KeepScreenOnLogic）。
 */
internal fun MainActivity.updateKeepScreenOn() {
    val keep = players.isNotEmpty() && KeepScreenOnLogic.shouldKeep(
        isPlaying = currentPlayer.isPlaying,
        isBuffering = currentPlayer.playbackState == Player.STATE_BUFFERING,
        playWhenReady = currentPlayer.playWhenReady,
        userPaused = userPaused
    )
    if (keep) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    } else {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

internal fun MainActivity.currentHolder(): FeedAdapter.FeedViewHolder? {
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
internal fun MainActivity.detachPlayer(player: ExoPlayer, except: FeedAdapter.FeedViewHolder? = null) {
    val recycler = pager.getChildAt(0) as? RecyclerView ?: return
    for (i in 0 until recycler.childCount) {
        val holder = recycler.getChildViewHolder(recycler.getChildAt(i))
            as? FeedAdapter.FeedViewHolder ?: continue
        if (holder !== except && holder.playerView.player === player) {
            holder.playerView.player = null
        }
    }
}

internal fun MainActivity.playAt(position: Int) {
    endBoost()
    val item = adapter.itemAt(position) ?: return
    if (position == currentPosition && playerItemIds[currentPlayer] == item.id &&
        currentPlayer.playbackState != Player.STATE_IDLE
    ) {
        attachPlayerToHolder(position)
        return
    }
    // 出错后播放器停在 IDLE：同一条也要重新 prepare 才能恢复，不能直接 return
    if (playbackState.decoderFallbackId != item.id) playbackState.decoderFallbackId = null
    playbackState.noteMove(currentPosition, position)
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
    // 进程恢复定位到上次条目时续播进度（只认 id 匹配，避免串条）
    if (pendingRestoreVideoId == item.id) {
        if (pendingRestoreProgressMs > 3_000) currentPlayer.seekTo(pendingRestoreProgressMs)
        pendingRestoreVideoId = null
        pendingRestoreProgressMs = 0L
    }
    currentPlayer.playWhenReady = true
    currentPlayer.play()
    updateKeepScreenOn()
    saveFeedStateForRestore(item.id)

    // 当前条先播稳再预载，避免双路抢带宽/解码器导致卡屏；
    // 新切页先取消上一条排的预载，快速连刷不堆积
    preloadRunnable?.let { pager.removeCallbacks(it) }
    preloadRunnable = null
    val pos = currentPosition
    val policy = preloadPolicy()
    if (policy.shouldPreload(playbackMode)) {
        val runnable = Runnable { if (pos == currentPosition) preloadNext() }
        preloadRunnable = runnable
        pager.postDelayed(runnable, policy.delayMs)
    }
}

/**
 * 按当前模式预加载“播完要播的那条”：随机模式预先选好随机条目，
 * 顺序模式预加载下一条，循环模式不需要预加载。
 * 切换模式时也调用，让新模式立刻生效而不是等播完才现选。
 */
internal fun MainActivity.preloadPolicy(): PreloadPolicy {
    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
    return PreloadPolicy.fromPrefs(
        prefs.getBoolean(PreloadPolicy.PREF_ENABLED, true),
        prefs.getLong(PreloadPolicy.PREF_DELAY_MS, PreloadPolicy.DEFAULT_DELAY_MS)
    )
}

internal fun MainActivity.preloadNext() {
    val position = currentPosition
    if (position < 0 || players.isEmpty()) return
    if (!preloadPolicy().shouldPreload(playbackMode)) return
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
        PlaybackMode.SEQUENTIAL -> preloadPolicy().targetPosition(
            playbackMode, position, adapter.size(), -1, playbackState.lastDirection
        )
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

internal fun MainActivity.attachPlayerToHolder(position: Int) {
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

internal fun MainActivity.applyPlaybackSettings(player: ExoPlayer) {
    player.setPlaybackSpeed(speedState.effectiveSpeed)
    player.volume = if (muted) 0f else 1f
    player.repeatMode = Player.REPEAT_MODE_OFF
}

/** 结束长按加速并恢复选定倍速；所有松手/切页/暂停路径都走这里。 */
internal fun MainActivity.endBoost() {
    if (!speedState.endBoost()) return
    AppLogger.d("Player", "长按加速结束，恢复倍速=${speedState.effectiveSpeed}")
    if (players.isNotEmpty()) applyPlaybackSettings(currentPlayer)
    currentHolder()?.boostIndicator?.visibility = View.GONE
}

/** 当前视频播完：循环重播 / 随机跳一条 / 顺序下一条（末尾自动加载下一页）。 */
internal fun MainActivity.onCurrentVideoEnded() {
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

internal fun MainActivity.updateProgress() {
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

internal fun MainActivity.formatTime(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(totalSec / 60, totalSec % 60)
}
