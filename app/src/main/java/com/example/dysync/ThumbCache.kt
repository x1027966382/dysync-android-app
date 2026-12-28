package com.example.dysync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import coil.dispose
import coil.load
import java.io.File
import java.lang.ref.WeakReference
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * App 端缩略图临时缓存：服务端封面（实体封面 / bridge 抽帧图）加载失败或为空时，
 * 本地用 MediaMetadataRetriever 从播放地址抽一帧存 filesDir/thumbs/{videoId}.jpg，
 * 下次直接命中缓存。只在条目可见（bind）时触发、并发 2、失败冷却防重试风暴、
 * LRU 上限 200MB / 2000 张自动清理。占位图始终兜底。
 *
 * 封面链：本地抽帧缓存 -> 实体/bridge 封面 -> 本地抽帧生成 -> 占位。
 */
object ThumbCache {

    const val MAX_BYTES = 200L * 1024 * 1024
    const val MAX_FILES = 2000
    private const val TARGET_WIDTH = 360
    private const val TIMEOUT_MS = 12_000L
    private const val PREFS = "thumb_cache"
    private const val KEY_FAILURES = "failures"

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "thumb-extract").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 正在抽帧的 videoId -> 等待回填的 ImageView 弱引用（不强留已回收的 View，
     *  回填前再靠 tag 校验防错位）。 */
    private val inFlight = ConcurrentHashMap<String, MutableList<WeakReference<ImageView>>>()

    private fun dir(context: Context): File =
        File(context.filesDir, "thumbs").apply { mkdirs() }

    fun cacheFile(context: Context, videoId: String): File =
        File(dir(context), ThumbCachePolicy.fileName(videoId))

    /** 已缓存的缩略图文件；命中时更新访问时间供 LRU 排序。 */
    fun cached(context: Context, videoId: String): File? {
        val file = cacheFile(context, videoId)
        if (!file.isFile || file.length() <= 0) return null
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    fun stats(context: Context): Pair<Int, Long> {
        val files = dir(context).listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
            ?: return 0 to 0L
        return files.size to files.sumOf { it.length() }
    }

    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
        prefs(context).edit().remove(KEY_FAILURES).apply()
        AppLogger.i("Thumb", "缩略图缓存已清空")
    }

    /**
     * 加载条目封面：先本地缓存，其次远程封面，失败/为空则本地抽帧生成后回填。
     * [playUrl] 为带 token 的播放地址；[coverUrl] 可为空。
     */
    fun loadCover(view: ImageView, videoId: String, coverUrl: String, playUrl: String) {
        view.tag = videoId
        val placeholder = ColorDrawable(Color.rgb(0x2A, 0x2A, 0x2E))
        cached(view.context, videoId)?.let { file ->
            view.load(file) { placeholder(placeholder); error(placeholder); crossfade(true) }
            return
        }
        if (coverUrl.isBlank()) {
            view.setImageDrawable(placeholder)
            generate(view, videoId, playUrl)
            return
        }
        view.load(coverUrl) {
            placeholder(placeholder)
            error(placeholder)
            crossfade(true)
            listener(onError = { _, _ ->
                // 远程封面失败（失效/防盗链/bridge 还没补齐）-> 本地抽帧
                if (view.tag == videoId) generate(view, videoId, playUrl)
            })
        }
    }

    /** 条目回收时调用：清 tag 防抽帧结果回填到已复用的 View，并取消在途 Coil 请求。 */
    fun unbind(view: ImageView) {
        view.tag = null
        view.dispose()
    }

    private fun generate(view: ImageView, videoId: String, playUrl: String) {
        if (playUrl.isBlank() || videoId.isBlank()) return
        val context = view.context.applicationContext
        if (!ThumbCachePolicy.shouldRetry(failures(context)[videoId], System.currentTimeMillis())) {
            return
        }
        val waiters = inFlight.putIfAbsent(videoId, mutableListOf(WeakReference(view)))
        if (waiters != null) {
            synchronized(waiters) {
                waiters.removeAll { it.get() == null }
                if (waiters.none { it.get() === view }) waiters.add(WeakReference(view))
            }
            return // 已有同 id 抽帧在跑，去重
        }
        val startedAt = System.currentTimeMillis()
        var finished = false
        // 超时看门狗：Retriever 原生调用无法中断，超时先记失败并释放去重位，
        // 任务若最终完成仍会写缓存，下次直接命中。
        mainHandler.postDelayed({
            if (!finished) {
                finished = true
                inFlight.remove(videoId)
                recordFailure(context, videoId)
                AppLogger.w("Thumb", "抽帧超时 id=$videoId")
            }
        }, TIMEOUT_MS)
        executor.execute {
            val ok = runCatching { extract(context, videoId, playUrl) }
                .onFailure { AppLogger.w("Thumb", "抽帧失败 id=$videoId: ${it.message}") }
                .getOrDefault(false)
            val views = inFlight.remove(videoId).orEmpty()
            if (!finished) {
                finished = true
                if (ok) clearFailure(context, videoId) else recordFailure(context, videoId)
            }
            if (ok) {
                evict(context)
                AppLogger.i(
                    "Thumb",
                    "抽帧完成 id=$videoId ${System.currentTimeMillis() - startedAt}ms"
                )
                val file = cacheFile(context, videoId)
                mainHandler.post {
                    views.mapNotNull { it.get() }
                        .filter { it.tag == videoId }
                        .forEach { target -> target.load(file) { crossfade(true) } }
                }
            }
        }
    }

    /** 从播放地址抽帧（1 秒处，失败退 0 秒），缩放 360 宽存 JPEG。阻塞调用，跑在抽帧线程。 */
    private fun extract(context: Context, videoId: String, playUrl: String): Boolean {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(
                playUrl,
                mapOf("User-Agent" to AppUserAgent.of(context))
            )
            val bitmap = frameAt(retriever, 1_000_000L)
                ?: frameAt(retriever, 0L)
                ?: return false
            val scaled = scaleToWidth(bitmap, TARGET_WIDTH)
            val target = cacheFile(context, videoId)
            val tmp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)) return false
            }
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
            if (tmp.length() <= 0) {
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target.setLastModified(System.currentTimeMillis())
            return true
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun frameAt(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            // 高度按 16:9 上限给，竖屏视频由 retriever 保持宽高比缩放
            retriever.getScaledFrameAtTime(
                timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, TARGET_WIDTH, TARGET_WIDTH * 2
            )
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }

    private fun scaleToWidth(bitmap: Bitmap, width: Int): Bitmap {
        if (bitmap.width <= width) return bitmap
        val height = (bitmap.height.toLong() * width / bitmap.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    /** 超上限时按最久未访问删旧图（纯决策在 ThumbCachePolicy）。 */
    private fun evict(context: Context) {
        val files = dir(context).listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
            ?: return
        val entries = files.map {
            ThumbCachePolicy.Entry(it.name, it.length(), it.lastModified())
        }
        val doomed = ThumbCachePolicy.evictionCandidates(entries, MAX_BYTES, MAX_FILES)
        if (doomed.isEmpty()) return
        val byName = files.associateBy { it.name }
        doomed.forEach { byName[it]?.delete() }
        AppLogger.i("Thumb", "LRU 清理 ${doomed.size} 张缩略图")
    }

    // ---- 失败冷却（持久化，重启后也不重试风暴） ----

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun failures(context: Context): Map<String, ThumbCachePolicy.Failure> =
        ThumbCachePolicy.decodeFailures(prefs(context).getString(KEY_FAILURES, "") ?: "")

    private fun recordFailure(context: Context, videoId: String) {
        val map = failures(context).toMutableMap()
        val prev = map[videoId]
        map[videoId] = ThumbCachePolicy.Failure(
            (prev?.count ?: 0) + 1, System.currentTimeMillis()
        )
        // 只留最近 500 条失败记录防无限膨胀
        val trimmed = map.entries.sortedByDescending { it.value.lastFailMs }.take(500)
        prefs(context).edit()
            .putString(KEY_FAILURES, ThumbCachePolicy.encodeFailures(trimmed.associate { it.toPair() }))
            .apply()
    }

    private fun clearFailure(context: Context, videoId: String) {
        val map = failures(context).toMutableMap()
        if (map.remove(videoId) != null) {
            prefs(context).edit()
                .putString(KEY_FAILURES, ThumbCachePolicy.encodeFailures(map))
                .apply()
        }
    }
}

/** 纯逻辑：LRU 淘汰决策、失败冷却、文件名与失败记录编解码。可单测。 */
object ThumbCachePolicy {

    data class Entry(val name: String, val sizeBytes: Long, val lastAccessMs: Long)
    data class Failure(val count: Int, val lastFailMs: Long)

    /** videoId 转安全文件名（id 本身是数字串，仍做兜底清洗）。 */
    fun fileName(videoId: String): String =
        videoId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".jpg"

    /**
     * 超过字节/文件数上限时，返回应删除的文件名（最久未访问优先），
     * 直到两者都回到上限内；未超限返回空。
     */
    fun evictionCandidates(
        entries: List<Entry>,
        maxBytes: Long,
        maxFiles: Int
    ): List<String> {
        var totalBytes = entries.sumOf { it.sizeBytes }
        var count = entries.size
        if (totalBytes <= maxBytes && count <= maxFiles) return emptyList()
        val doomed = mutableListOf<String>()
        for (entry in entries.sortedBy { it.lastAccessMs }) {
            if (totalBytes <= maxBytes && count <= maxFiles) break
            doomed.add(entry.name)
            totalBytes -= entry.sizeBytes
            count--
        }
        return doomed
    }

    /** 第 n 次失败后的冷却时长：10 分钟 -> 1 小时 -> 6 小时封顶。 */
    fun cooldownMs(failureCount: Int): Long = when {
        failureCount <= 1 -> 10 * 60_000L
        failureCount == 2 -> 60 * 60_000L
        else -> 6 * 60 * 60_000L
    }

    fun shouldRetry(failure: Failure?, nowMs: Long): Boolean {
        if (failure == null) return true
        return nowMs - failure.lastFailMs >= cooldownMs(failure.count)
    }

    /** 失败记录编解码：`id:count:lastFailMs;...` */
    fun encodeFailures(map: Map<String, Failure>): String =
        map.entries.joinToString(";") { "${it.key}:${it.value.count}:${it.value.lastFailMs}" }

    fun decodeFailures(raw: String): Map<String, Failure> {
        if (raw.isBlank()) return emptyMap()
        return raw.split(";").mapNotNull { part ->
            val fields = part.split(":")
            if (fields.size != 3) return@mapNotNull null
            val count = fields[1].toIntOrNull() ?: return@mapNotNull null
            val last = fields[2].toLongOrNull() ?: return@mapNotNull null
            fields[0] to Failure(count, last)
        }.toMap()
    }
}
