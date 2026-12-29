package com.example.dysync

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.preference.PreferenceManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 应用内更新：查 GitHub Releases latest（API 优先；未认证 API 限流
 * 60 次/小时/IP，共享出口下常回 403，单条重定向兜底同出口也可能不通，
 * 故兜底走多路：代理/直连双出口 × 网页重定向 HEAD/GET，再并行问加速
 * 镜像），有新版时自动测速选择最快的加速下载线路。
 *
 * 加速线路 = 公开 GitHub 代理镜像前缀 + 官方直连，并行发 Range 探活请求
 * 按响应耗时排序，下载从最快一条开始、失败自动换下一条。镜像只是转发
 * 官方 Release 资产，APK 仍靠固定签名校验：签名不一致系统拒绝覆盖安装，
 * 下载后另校验 ZIP 头与完整大小，镜像返回错误页不会被当 APK 装。
 *
 * 版本比对只看 versionName：每版都升 versionName，同版本重建不提示。
 */
object UpdateChecker {

    private const val REPO = "x1027966382/dysync-android-app"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val LATEST_PAGE = "https://github.com/$REPO/releases/latest"
    private const val RELEASES_BASE = "https://github.com/$REPO/releases"
    private const val APK_URL_PREFIX = "$RELEASES_BASE/download/"

    /** 静默检查间隔：每天最多一次 */
    const val SILENT_INTERVAL_MS = 24L * 60 * 60 * 1000

    /**
     * 加速镜像前缀（拼在官方直链前面）。公开代理站可用性随时间变化，
     * 靠并行探活自动淘汰失效的，不写死单条；直连永远作为兜底候选。
     */
    val MIRROR_PREFIXES = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
        "https://ghproxy.net/",
        "https://mirror.ghproxy.com/",
        "https://git.820828.xyz/",
    )

    data class ReleaseInfo(
        val tag: String,
        val version: String,
        val build: Int?,
        val notes: String,
        val pageUrl: String,
        val apkUrl: String?,
    ) {
        val displayVersion: String
            get() = if (build != null) "v$version-build$build" else "v$version"
    }

    sealed class Outcome {
        data class Latest(val release: ReleaseInfo) : Outcome()
        data class UpdateAvailable(val release: ReleaseInfo) : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    /** 一条下载候选线路：label 给用户/日志看，url 为实际请求地址 */
    data class Candidate(val label: String, val url: String)

    data class ProbeResult(val candidate: Candidate, val elapsedMs: Long?, val ok: Boolean)

    // ---------- 纯逻辑（可单测） ----------

    /** 解析 tag：v2.7.15-build80 / v2.7.15 / 2.7.15 → (version, build) */
    fun parseTag(tag: String): Pair<String, Int?>? {
        val m = Regex("""^v?(\d+(?:\.\d+)*)(?:-build(\d+))?$""")
            .matchEntire(tag.trim()) ?: return null
        return m.groupValues[1] to m.groupValues[2].toIntOrNull()
    }

    /** 版本号逐段数值比较：>0 表示 a 更新 */
    fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    fun isNewer(remoteVersion: String, currentVersion: String): Boolean =
        compareVersions(remoteVersion, currentVersion) > 0

    /** 静默检查是否到期：关了开关永不查；从未查过或距上次满一天才查 */
    fun shouldSilentCheck(autoEnabled: Boolean, lastCheckAt: Long, now: Long): Boolean {
        if (!autoEnabled) return false
        if (lastCheckAt <= 0L) return true
        return now - lastCheckAt >= SILENT_INTERVAL_MS
    }

    /**
     * 检查更新的出口顺序：配了代理先走代理、再直连兜底——API 限流按
     * 出口 IP 计，代理出口被限流时直连可能是另一个 IP，反之亦然。
     * 没配代理时共享客户端本身就是直连，只查一遍不重复。
     */
    fun routeLabels(proxyUsable: Boolean): List<String> =
        if (proxyUsable) listOf("代理", "直连") else listOf("直连")

    /** 镜像查最新版的两个地址：API（有说明/资产链接）与 latest 页重定向 */
    fun mirrorCheckUrls(prefix: String): List<String> =
        listOf(prefix + LATEST_API, prefix + LATEST_PAGE)

    /** 全线路失败时给用户的一句话：限流要说清是限流，不是笼统的 403 */
    fun failureReason(reasons: List<String>): String {
        val limited = reasons.any { "403" in it || "429" in it }
        return when {
            limited -> "GitHub 限流（403/429），兜底线路也未连通"
            reasons.isEmpty() -> "网络不可用"
            else -> reasons.distinct().joinToString("；")
        }
    }

    /**
     * 由官方 APK 直链生成候选线路：镜像在前、直连兜底。
     * 直链不是本仓库 Release 资产时返回空（拒绝下载来路不明的包）。
     */
    fun candidates(apkUrl: String): List<Candidate> {
        if (!apkUrl.startsWith(APK_URL_PREFIX) || !apkUrl.endsWith(".apk", ignoreCase = true)) {
            return emptyList()
        }
        val mirrors = MIRROR_PREFIXES.map { prefix ->
            Candidate(label = prefix.removePrefix("https://").trimEnd('/'), url = prefix + apkUrl)
        }
        return mirrors + Candidate(label = "GitHub 直连", url = apkUrl)
    }

    /** 探活结果排序：成功的按耗时升序，失败的丢弃；全失败返回空 */
    fun rankProbes(results: List<ProbeResult>): List<Candidate> =
        results.filter { it.ok }
            .sortedBy { it.elapsedMs ?: Long.MAX_VALUE }
            .map { it.candidate }

    /** 解析 Releases API latest 响应；只抽需要的字段，缺失返回 null 不崩 */
    fun parseReleaseJson(json: String): ReleaseInfo? {
        val tag = extractJsonString(json, "tag_name") ?: return null
        val (version, build) = parseTag(tag) ?: return null
        val pageUrl = extractJsonString(json, "html_url").orEmpty()
            .ifBlank { "$RELEASES_BASE/tag/$tag" }
        val notes = extractJsonString(json, "body").orEmpty().trim()
        val apkUrl = Regex(""""browser_download_url"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .findAll(json)
            .map { unescapeJsonString(it.groupValues[1]) }
            .firstOrNull { it.startsWith(APK_URL_PREFIX) && it.endsWith(".apk", ignoreCase = true) }
            ?: "$APK_URL_PREFIX$tag/DysyncApp-$tag.apk"
        return ReleaseInfo(tag, version, build, notes, pageUrl, apkUrl)
    }

    /** 解析 releases/latest 的 302 Location；APK 直链按 CI 命名约定构造 */
    fun parseLatestRedirect(location: String?): ReleaseInfo? {
        val loc = location?.trim().orEmpty()
        val marker = "/releases/tag/"
        val idx = loc.indexOf(marker)
        if (idx < 0) return null
        val tag = loc.substring(idx + marker.length)
            .substringBefore('?').substringBefore('#').trimEnd('/')
        if (tag.isEmpty() || '/' in tag) return null
        val (version, build) = parseTag(tag) ?: return null
        return ReleaseInfo(
            tag = tag,
            version = version,
            build = build,
            notes = "",
            pageUrl = "$RELEASES_BASE/tag/$tag",
            apkUrl = "$APK_URL_PREFIX$tag/DysyncApp-$tag.apk",
        )
    }

    private fun extractJsonString(json: String, field: String): String? =
        Regex(""""$field"\s*:\s*"((?:\\.|[^"\\])*)"""")
            .find(json)?.let { unescapeJsonString(it.groupValues[1]) }

    private fun unescapeJsonString(s: String): String {
        if ('\\' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val e = s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        val hex = s.substring(i + 2, minOf(i + 6, s.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            sb.append(code.toChar()); i += 6
                        } else {
                            sb.append(e); i += 2
                        }
                    }
                    else -> { sb.append(e); i += 2 }
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    // ---------- 网络（调用方放后台线程） ----------

    fun currentVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty()

    /**
     * 同步检查更新，多路兜底任一成功即返回：
     * 每个出口（代理/直连）依次试 API（有更新说明和真实资产链接）、
     * 网页重定向 HEAD、重定向 GET（个别代理拦 HEAD）；全失败再并行
     * 问加速镜像。单条请求限时 10 秒，避免多路串行等太久。
     */
    fun check(context: Context): Outcome {
        val current = currentVersion(context)
        val reasons = mutableListOf<String>()
        for ((label, client) in clients(context)) {
            checkViaApi(context, client, label, reasons)?.let {
                return outcomeOf(it, current)
            }
            checkViaRedirect(context, client, label, head = true, reasons)?.let {
                return outcomeOf(it, current)
            }
            checkViaRedirect(context, client, label, head = false, reasons)?.let {
                return outcomeOf(it, current)
            }
        }
        checkViaMirrors(context, reasons)?.let { return outcomeOf(it, current) }
        AppLogger.i("Update", "检查更新全线路失败：${reasons.joinToString("；")}")
        return Outcome.Failed(failureReason(reasons))
    }

    /** 出口客户端：共享客户端尊重代理配置；直连兜底显式绕开代理换出口 IP */
    private fun clients(context: Context): List<Pair<String, OkHttpClient>> {
        val shared = ApiClient.buildClient(context)
        val proxyUsable = ProxyUtils.getProxyConfig(context).isUsable
        return routeLabels(proxyUsable).map { label ->
            val base = if (label == "直连" && proxyUsable) {
                shared.newBuilder().proxy(Proxy.NO_PROXY)
            } else {
                shared.newBuilder()
            }
            label to base.callTimeout(10, TimeUnit.SECONDS).build()
        }
    }

    private fun checkViaApi(
        context: Context,
        client: OkHttpClient,
        label: String,
        reasons: MutableList<String>,
    ): ReleaseInfo? = try {
        val request = Request.Builder()
            .url(LATEST_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", AppUserAgent.of(context))
            .build()
        client.newCall(request).execute().use { resp ->
            val release = if (resp.isSuccessful) {
                parseReleaseJson(resp.body?.string().orEmpty())
            } else {
                null
            }
            if (release == null) {
                AppLogger.i("Update", "检查更新 API($label) 失败 HTTP ${resp.code}")
                reasons += "API HTTP ${resp.code}"
            }
            release
        }
    } catch (t: Throwable) {
        AppLogger.i(
            "Update",
            "检查更新 API($label) 失败：${t.javaClass.simpleName} ${t.message ?: ""}"
        )
        reasons += "API 网络不可用"
        null
    }

    private fun outcomeOf(release: ReleaseInfo, current: String): Outcome {
        AppLogger.i("Update", "检查更新：当前 v$current，最新 ${release.displayVersion}")
        return if (isNewer(release.version, current)) {
            Outcome.UpdateAvailable(release)
        } else {
            Outcome.Latest(release)
        }
    }

    /** 网页重定向兜底：不跟随跳转，从 Location 解析 tag */
    private fun checkViaRedirect(
        context: Context,
        client: OkHttpClient,
        label: String,
        head: Boolean,
        reasons: MutableList<String>,
    ): ReleaseInfo? = try {
        val noFollow = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val builder = Request.Builder()
            .url(LATEST_PAGE)
            .header("User-Agent", AppUserAgent.of(context))
        if (head) builder.head()
        noFollow.newCall(builder.build()).execute().use { resp ->
            val release = parseLatestRedirect(resp.header("Location"))
            if (release == null) {
                AppLogger.i(
                    "Update",
                    "检查更新重定向($label/${if (head) "HEAD" else "GET"}) 失败 HTTP ${resp.code}"
                )
                reasons += "重定向 HTTP ${resp.code}"
            } else {
                AppLogger.i("Update", "检查更新重定向($label) 成功：${release.displayVersion}")
            }
            release
        }
    } catch (t: Throwable) {
        AppLogger.i(
            "Update",
            "检查更新重定向($label/${if (head) "HEAD" else "GET"}) 失败：" +
                "${t.javaClass.simpleName} ${t.message ?: ""}"
        )
        reasons += "重定向网络不可用"
        null
    }

    /**
     * 最后一路：并行问加速镜像的 API/latest 页，任一答出 tag 即用。
     * 镜像只是转发，版本信息最终仍落到官方直链 + 固定签名校验，
     * 镜像谎报新版也装不上异签名包。单镜像限时 6 秒、总等 10 秒。
     */
    private fun checkViaMirrors(
        context: Context,
        reasons: MutableList<String>,
    ): ReleaseInfo? {
        val client = ApiClient.buildClient(context).newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
        val found = AtomicReference<ReleaseInfo?>(null)
        val latch = CountDownLatch(MIRROR_PREFIXES.size)
        val pool = Executors.newFixedThreadPool(MIRROR_PREFIXES.size) { r ->
            Thread(r, "dysync-update-mirror").apply { isDaemon = true }
        }
        for (prefix in MIRROR_PREFIXES) {
            pool.execute {
                try {
                    if (found.get() == null) {
                        val (apiUrl, pageUrl) = mirrorCheckUrls(prefix)
                        val release = mirrorRelease(context, client, apiUrl, json = true)
                            ?: mirrorRelease(context, client, pageUrl, json = false)
                        if (release != null) {
                            AppLogger.i(
                                "Update",
                                "检查更新镜像(${prefix}) 成功：${release.displayVersion}"
                            )
                            found.compareAndSet(null, release)
                        }
                    }
                } catch (t: Throwable) {
                    // 单镜像失败不影响其他镜像，日志汇总在全失败时打
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await(10, TimeUnit.SECONDS)
        pool.shutdownNow()
        return found.get().also {
            if (it == null) reasons += "镜像未连通"
        }
    }

    private fun mirrorRelease(
        context: Context,
        client: OkHttpClient,
        url: String,
        json: Boolean,
    ): ReleaseInfo? = try {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", AppUserAgent.of(context))
        if (!json) builder.head()
        client.newCall(builder.build()).execute().use { resp ->
            when {
                json && resp.isSuccessful ->
                    parseReleaseJson(resp.body?.string().orEmpty())
                !json -> parseLatestRedirect(resp.header("Location"))
                else -> null
            }
        }
    } catch (t: Throwable) {
        null
    }

    /**
     * 并行探活全部候选线路（Range 只取首字节、拿到响应头即断开，
     * 不真下文件），返回按速度排序的可用线路；全不可用返回空。
     */
    fun probeFastest(context: Context, apkUrl: String): List<Candidate> {
        val all = candidates(apkUrl)
        if (all.isEmpty()) return emptyList()
        val client = ApiClient.buildClient(context).newBuilder()
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val results = arrayOfNulls<ProbeResult>(all.size)
        val latch = CountDownLatch(all.size)
        val pool = Executors.newFixedThreadPool(all.size) { r ->
            Thread(r, "dysync-update-probe").apply { isDaemon = true }
        }
        all.forEachIndexed { index, candidate ->
            pool.execute {
                val start = System.nanoTime()
                val ok = try {
                    val request = Request.Builder()
                        .url(candidate.url)
                        .header("Range", "bytes=0-0")
                        .header("User-Agent", AppUserAgent.of(context))
                        .build()
                    client.newCall(request).execute().use { resp ->
                        val type = resp.header("Content-Type").orEmpty()
                        // 镜像失效常回 200 的 HTML 错误页，不能算可用线路
                        (resp.code == 200 || resp.code == 206) &&
                            !type.contains("text/html", ignoreCase = true)
                    }
                } catch (t: Throwable) {
                    false
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000
                results[index] = ProbeResult(candidate, if (ok) elapsed else null, ok)
                latch.countDown()
            }
        }
        latch.await(10, TimeUnit.SECONDS)
        pool.shutdownNow()
        val ranked = rankProbes(results.filterNotNull())
        AppLogger.i(
            "Update",
            "加速线路测速：" + results.filterNotNull().joinToString("，") {
                "${it.candidate.label}=${if (it.ok) "${it.elapsedMs}ms" else "不可用"}"
            }
        )
        return ranked
    }

    data class Downloaded(val file: File, val sourceLabel: String)

    /**
     * 按测速顺序逐条尝试下载 APK 到 cacheDir/update，进度 0..1 回调
     * （含当前线路名）；一条失败自动换下一条。校验完整大小与 ZIP 头。
     * 全部失败抛最后一个异常；cancelled 置位后尽快中止。
     */
    fun download(
        context: Context,
        release: ReleaseInfo,
        cancelled: AtomicBoolean,
        onProgress: (label: String, fraction: Float) -> Unit,
    ): Downloaded {
        val apkUrl = release.apkUrl ?: throw IllegalStateException("该版本没有 APK 下载地址")
        val ordered = probeFastest(context, apkUrl)
            .ifEmpty { candidates(apkUrl) } // 探活全挂也按默认顺序硬试一遍
        if (ordered.isEmpty()) throw IllegalStateException("下载地址异常")
        var lastError: Throwable? = null
        for (candidate in ordered) {
            if (cancelled.get()) throw InterruptedException("已取消")
            try {
                val file = downloadFrom(context, candidate, release.tag, cancelled, onProgress)
                AppLogger.i("Update", "更新包下载完成：${release.displayVersion} 经 ${candidate.label}")
                return Downloaded(file, candidate.label)
            } catch (t: Throwable) {
                if (cancelled.get()) throw InterruptedException("已取消")
                AppLogger.i(
                    "Update",
                    "线路 ${candidate.label} 下载失败：${t.javaClass.simpleName} ${t.message ?: ""}，换下一条"
                )
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("下载失败")
    }

    private fun downloadFrom(
        context: Context,
        candidate: Candidate,
        tag: String,
        cancelled: AtomicBoolean,
        onProgress: (label: String, fraction: Float) -> Unit,
    ): File {
        val dir = File(context.cacheDir, "update").apply { mkdirs() }
        val target = File(dir, "DysyncApp-$tag.apk")
        val part = File(dir, target.name + ".part")
        val client = ApiClient.buildClient(context).newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url(candidate.url)
            .header("User-Agent", AppUserAgent.of(context))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val type = resp.header("Content-Type").orEmpty()
            if (type.contains("text/html", ignoreCase = true)) {
                throw IllegalStateException("线路返回网页而非安装包")
            }
            val body = resp.body ?: throw IllegalStateException("响应为空")
            val total = body.contentLength()
            var done = 0L
            var lastPercent = -1
            try {
                body.byteStream().use { input ->
                    part.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled.get()) throw InterruptedException("已取消")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val percent = (done * 100 / total).toInt()
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(candidate.label, done.toFloat() / total)
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                part.delete()
                throw t
            }
            if (total > 0 && done != total) {
                part.delete()
                throw IllegalStateException("下载不完整（$done/$total）")
            }
            if (done < 1_000_000 || !isZipFile(part)) {
                part.delete()
                throw IllegalStateException("下载文件异常（${done}B）")
            }
        }
        if (target.exists()) target.delete()
        check(part.renameTo(target)) { "保存下载文件失败" }
        return target
    }

    /** APK 是 ZIP：校验文件头 PK\x03\x04，挡镜像错误页/截断文件 */
    private fun isZipFile(file: File): Boolean = runCatching {
        file.inputStream().use { input ->
            val head = ByteArray(4)
            input.read(head) == 4 &&
                head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
                head[2] == 3.toByte() && head[3] == 4.toByte()
        }
    }.getOrDefault(false)

    /** 拉起系统覆盖安装；未授权未知来源时先引导授权页（同 MuMusic） */
    fun install(context: Context, apk: File) {
        if (Build.VERSION.SDK_INT >= 26 &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                context,
                "请先允许 DysyncApp 安装未知应用，再点一次检查更新下载",
                Toast.LENGTH_LONG
            ).show()
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}

/** 更新弹窗与下载进度 UI：设置页手动检查与启动静默检查共用。 */
object UpdateUi {

    private const val PREF_AUTO_CHECK = "auto_update_check"
    private const val PREF_LAST_CHECK = "update_last_check_at"

    /** 本进程已发起过静默检查：失败不记账时靠它防页面重建反复联网 */
    private val silentStarted = AtomicBoolean(false)

    /**
     * 启动静默检查：开关开且距上次满一天才联网，有新版才弹窗，
     * 已是最新/失败都不打扰。须在主线程调用，检查本身走后台线程。
     */
    fun maybeSilentCheck(activity: Activity) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
        val auto = prefs.getBoolean(PREF_AUTO_CHECK, true)
        val last = prefs.getLong(PREF_LAST_CHECK, 0L)
        if (!UpdateChecker.shouldSilentCheck(auto, last, System.currentTimeMillis())) return
        if (!silentStarted.compareAndSet(false, true)) return
        ApiClient.executor.execute {
            val outcome = UpdateChecker.check(activity.applicationContext)
            // 失败（如 API 限流）不记账：限流约一小时恢复，下次冷启动
            // 就能再查，而不是被每天一次的门禁压满 24 小时
            if (outcome !is UpdateChecker.Outcome.Failed) {
                prefs.edit().putLong(PREF_LAST_CHECK, System.currentTimeMillis()).apply()
            }
            if (outcome is UpdateChecker.Outcome.UpdateAvailable) {
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        showUpdateDialog(activity, outcome.release)
                    }
                }
            }
        }
    }

    /** 发现新版本弹窗：下载安装走自动测速的加速线路，浏览器打开为兜底 */
    fun showUpdateDialog(activity: Activity, release: UpdateChecker.ReleaseInfo) {
        val notes = release.notes.take(600)
        val message = buildString {
            append("当前 v${UpdateChecker.currentVersion(activity)}，最新 ${release.displayVersion}。")
            if (notes.isNotBlank()) append("\n\n$notes")
            append("\n\n下载时自动测速选择最快的加速线路，失败自动换线。")
        }
        AlertDialog.Builder(activity)
            .setTitle("发现新版本 ${release.displayVersion}")
            .setMessage(message)
            .setPositiveButton("下载安装") { _, _ -> downloadAndInstall(activity, release) }
            .setNeutralButton("浏览器打开") { _, _ ->
                runCatching {
                    activity.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(release.pageUrl))
                    )
                }
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun downloadAndInstall(activity: Activity, release: UpdateChecker.ReleaseInfo) {
        val cancelled = AtomicBoolean(false)
        val label = TextView(activity).apply { text = "正在测速选择加速线路…" }
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(label)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("下载 ${release.displayVersion}")
            .setView(container)
            .setNegativeButton("取消") { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show()
        ApiClient.executor.execute {
            try {
                val result = UpdateChecker.download(
                    activity.applicationContext, release, cancelled
                ) { source, fraction ->
                    activity.runOnUiThread {
                        bar.isIndeterminate = false
                        bar.progress = (fraction * 100).toInt()
                        label.text = "经 $source 下载中 ${(fraction * 100).toInt()}%"
                    }
                }
                activity.runOnUiThread {
                    dialog.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(
                            activity,
                            "下载完成（经 ${result.sourceLabel}），拉起安装",
                            Toast.LENGTH_SHORT
                        ).show()
                        UpdateChecker.install(activity, result.file)
                    }
                }
            } catch (t: Throwable) {
                activity.runOnUiThread {
                    dialog.dismiss()
                    if (!cancelled.get() && !activity.isFinishing && !activity.isDestroyed) {
                        AlertDialog.Builder(activity)
                            .setTitle("下载失败")
                            .setMessage(
                                "${t.message ?: t.javaClass.simpleName}\n\n" +
                                    "可稍后重试，或用浏览器打开 Release 页面手动下载。"
                            )
                            .setPositiveButton("浏览器打开") { _, _ ->
                                runCatching {
                                    activity.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(release.pageUrl))
                                    )
                                }
                            }
                            .setNegativeButton("关闭", null)
                            .show()
                    }
                }
            }
        }
    }
}
