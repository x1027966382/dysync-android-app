package com.example.dysync

import android.content.Context
import androidx.preference.PreferenceManager
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** 登录会话与服务器地址，存默认 SharedPreferences（与设置页 target_url 共用）。 */
object SessionStore {
    private const val KEY_TOKEN = "auth_token"
    private const val KEY_USER = "auth_user"
    private const val KEY_TARGET_URL = "target_url"

    fun baseUrl(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return ProxyUtils.normalizeTargetUrl(
            prefs.getString(KEY_TARGET_URL, ProxyUtils.DEFAULT_TARGET_URL)
                ?: ProxyUtils.DEFAULT_TARGET_URL
        )
    }

    fun saveBaseUrl(context: Context, url: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(KEY_TARGET_URL, ProxyUtils.normalizeTargetUrl(url)).apply()
    }

    fun token(context: Context): String? =
        PreferenceManager.getDefaultSharedPreferences(context).getString(KEY_TOKEN, null)

    fun userName(context: Context): String? =
        PreferenceManager.getDefaultSharedPreferences(context).getString(KEY_USER, null)

    fun saveSession(context: Context, token: String, userName: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(KEY_TOKEN, token).putString(KEY_USER, userName).apply()
    }

    fun clearSession(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(KEY_TOKEN).remove(KEY_USER).apply()
    }

    /**
     * 旧版服务端标记（按服务器地址分别记录）：没有 feed 系列接口的旧版 dysync.net，
     * 数据改走 POST /api/video/paged。探测到一次后记住，下次直接走旧接口。
     */
    private fun legacyKey(baseUrl: String) = "legacy_server_$baseUrl"

    fun isLegacyServer(context: Context, baseUrl: String): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(legacyKey(baseUrl), false)

    fun setLegacyServer(context: Context, baseUrl: String, legacy: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(legacyKey(baseUrl), legacy).apply()
    }
}

data class FeedItem(
    val id: String,
    val title: String,
    val author: String,
    val authorId: String,
    val type: String,
    val typeName: String,
    val createTime: String,
    val syncTime: String,
    val resolution: String,
    val fileSize: Long,
    val isImagePost: Boolean,
    /** 旧版服务端没有 cover 接口，封面/头像直接用实体里的远程 URL；为空时拼接口地址。 */
    val coverUrl: String = "",
    val avatarUrl: String = ""
)

data class FeedPage(val items: List<FeedItem>, val total: Int, val pageIndex: Int, val pageSize: Int)

data class AuthorItem(
    val authorId: String,
    val name: String,
    val count: Int,
    val latestSyncTime: String,
    val sampleVideoId: String,
    val avatarUrl: String = ""
)

data class AuthorPage(val items: List<AuthorItem>, val total: Int, val pageIndex: Int, val pageSize: Int)

data class FeedSummary(
    val total: Int, val favorite: Int, val collect: Int,
    val follow: Int, val mix: Int, val series: Int, val authors: Int
)

/**
 * @param unauthorized 登录失效（401），调用方应回登录页。
 * @param notJson 服务器返回的不是 JSON（多半是旧版服务端对不存在的接口回了 SPA 网页），
 *                调用方据此降级到旧接口，而不是直接报错。
 */
class ApiException(
    message: String,
    val unauthorized: Boolean = false,
    val notJson: Boolean = false
) : Exception(message)

/** 纯 JSON 解析（不依赖 Android），方便单元测试。 */
object ApiParser {

    /** 响应是不是网页（SPA 回退页）而不是 JSON。 */
    fun isHtml(body: String): Boolean {
        val trimmed = body.trimStart()
        return trimmed.startsWith("<") ||
            trimmed.contains("<!doctype", ignoreCase = true) ||
            trimmed.contains("<html", ignoreCase = true)
    }

    private fun parseRoot(body: String): JSONObject {
        if (isHtml(body)) {
            throw ApiException(
                "服务器返回了网页而不是数据，可能是服务端版本较旧或服务器地址不对",
                notJson = true
            )
        }
        return try {
            JSONObject(body)
        } catch (e: JSONException) {
            throw ApiException("服务器返回的数据无法解析", notJson = true)
        }
    }

    private fun checkCode(root: JSONObject) {
        val code = root.optInt("code", -1)
        if (code != 0) {
            throw ApiException(root.optString("message").ifBlank { "服务器返回错误（code=$code）" })
        }
    }

    /** 解析 {code,data,message} 信封；code!=0 抛 ApiException。返回 data 对象（可能为 null）。 */
    fun parseEnvelope(body: String): JSONObject? {
        val root = parseRoot(body)
        checkCode(root)
        return if (root.isNull("data")) null else root.optJSONObject("data")
    }

    /**
     * 登录响应兼容三种形态：
     * - 新版 {code:0, data:{token, userName}}
     * - 旧版 {code:0, token, expires}（token 在根上）
     * - data 直接是 token 字符串
     * userName 缺失时回退到登录时输入的用户名。
     */
    fun parseLogin(body: String, fallbackUserName: String = ""): Pair<String, String> {
        val root = parseRoot(body)
        checkCode(root)
        val dataObj = if (root.isNull("data")) null else root.optJSONObject("data")
        val dataStr = if (root.isNull("data")) "" else root.optString("data")
        val token = dataObj?.optString("token").orEmpty()
            .ifBlank { root.optString("token") }
            .ifBlank { dataStr }
        if (token.isBlank()) throw ApiException("登录响应缺少 token")
        val userName = dataObj?.optString("userName").orEmpty()
            .ifBlank { root.optString("userName") }
            .ifBlank { fallbackUserName }
        return token to userName
    }

    fun parseFeedItem(obj: JSONObject): FeedItem = FeedItem(
        id = obj.optString("id"),
        title = obj.optString("title"),
        author = obj.optString("author"),
        authorId = obj.optString("authorId"),
        type = obj.optString("type"),
        typeName = obj.optString("typeName"),
        createTime = obj.optString("createTime"),
        syncTime = obj.optString("syncTime"),
        resolution = obj.optString("resolution"),
        fileSize = obj.optLong("fileSize", 0L),
        isImagePost = obj.optBoolean("isImagePost", false)
    )

    fun parseFeedPage(body: String): FeedPage {
        val data = parseEnvelope(body) ?: return FeedPage(emptyList(), 0, 1, 0)
        val arr: JSONArray = data.optJSONArray("data") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseFeedItem(it) }?.takeIf { it.id.isNotBlank() }
        }
        return FeedPage(
            items = items,
            total = data.optInt("total", items.size),
            pageIndex = data.optInt("pageIndex", 1),
            pageSize = data.optInt("pageSize", items.size)
        )
    }

    fun parseAuthorPage(body: String): AuthorPage {
        val data = parseEnvelope(body) ?: return AuthorPage(emptyList(), 0, 1, 0)
        val arr: JSONArray = data.optJSONArray("data") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                AuthorItem(
                    authorId = it.optString("authorId"),
                    name = it.optString("name"),
                    count = it.optInt("count", 0),
                    latestSyncTime = it.optString("latestSyncTime"),
                    sampleVideoId = it.optString("sampleVideoId")
                )
            }?.takeIf { it.authorId.isNotBlank() }
        }
        return AuthorPage(
            items = items,
            total = data.optInt("total", items.size),
            pageIndex = data.optInt("pageIndex", 1),
            pageSize = data.optInt("pageSize", items.size)
        )
    }

    fun parseSummary(body: String): FeedSummary {
        val data = parseEnvelope(body) ?: return FeedSummary(0, 0, 0, 0, 0, 0, 0)
        return FeedSummary(
            total = data.optInt("total"), favorite = data.optInt("favorite"),
            collect = data.optInt("collect"), follow = data.optInt("follow"),
            mix = data.optInt("mix"), series = data.optInt("series"),
            authors = data.optInt("authors")
        )
    }

    // ---------- 旧版服务端（POST /api/video/paged，DouyinVideo 实体） ----------

    /** viedoType 数字枚举 -> (type, typeName)。1喜欢 2收藏 3关注 5自定义收藏夹 6合集 7短剧。 */
    fun legacyType(viedoType: Int): Pair<String, String> = when (viedoType) {
        1 -> "favorite" to "喜欢"
        2 -> "collect" to "收藏"
        3 -> "follow" to "关注"
        5 -> "collect" to "收藏夹"
        6 -> "mix" to "合集"
        7 -> "series" to "短剧"
        else -> "" to "视频"
    }

    private fun httpUrlOrBlank(value: String): String =
        if (value.startsWith("http://") || value.startsWith("https://")) value else ""

    /** 实体 -> FeedItem；没有本地 mp4 文件（不可播放）时返回 null。 */
    fun parseLegacyItem(obj: JSONObject): FeedItem? {
        val savePath = obj.optString("videoSavePath")
        if (!savePath.endsWith(".mp4", ignoreCase = true)) return null
        val id = obj.optString("id")
        if (id.isBlank()) return null
        val (type, typeName) = legacyType(obj.optInt("viedoType", 0))
        return FeedItem(
            id = id,
            title = obj.optString("videoTitle"),
            author = obj.optString("author"),
            authorId = obj.optString("authorId"),
            type = type,
            typeName = typeName,
            createTime = obj.optString("createTime"),
            syncTime = obj.optString("syncTime"),
            resolution = obj.optString("resolution"),
            fileSize = obj.optLong("fileSize", 0L),
            isImagePost = obj.optInt("isMergeVideo", 0) == 1,
            coverUrl = httpUrlOrBlank(obj.optString("videoCoverUrl")),
            avatarUrl = httpUrlOrBlank(obj.optString("authorAvatarUrl"))
                .ifBlank { httpUrlOrBlank(obj.optString("authorAvatar")) }
        )
    }

    /** 解析 paged 响应，过滤掉不可播放的记录；total 是未过滤的原始总数。 */
    fun parseLegacyPage(body: String): FeedPage {
        val data = parseEnvelope(body) ?: return FeedPage(emptyList(), 0, 1, 0)
        val arr: JSONArray = data.optJSONArray("data") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseLegacyItem(it) }
        }
        return FeedPage(
            items = items,
            total = data.optInt("total", items.size),
            pageIndex = data.optInt("pageIndex", 1),
            pageSize = data.optInt("pageSize", items.size)
        )
    }

    /** 旧版没有博主列表接口，从一批视频里按 authorId 聚合（count 只是样本内数量）。 */
    fun aggregateAuthors(items: List<FeedItem>): List<AuthorItem> =
        items.filter { it.authorId.isNotBlank() }
            .groupBy { it.authorId }
            .map { (authorId, videos) ->
                val first = videos.first()
                AuthorItem(
                    authorId = authorId,
                    name = first.author,
                    count = videos.size,
                    latestSyncTime = videos.maxOfOrNull { it.syncTime }.orEmpty(),
                    sampleVideoId = first.id,
                    avatarUrl = videos.firstOrNull { it.avatarUrl.isNotBlank() }?.avatarUrl.orEmpty()
                )
            }
            .sortedByDescending { it.count }
}

/**
 * 抖小云 API 客户端。所有请求走同一个 OkHttpClient，
 * 代理开启时与 WebView 一样走 HTTP 代理，播放流也复用它。
 * 回调在后台线程触发，调用方负责切回主线程。
 *
 * 兼容旧版服务端：新版 feed 系列接口不存在时（返回 SPA 网页），
 * 自动降级到 POST /api/video/paged，并按服务器地址记住。
 */
class ApiClient(context: Context) {

    private val appContext = context.applicationContext
    val baseUrl: String = SessionStore.baseUrl(appContext)

    val httpClient: OkHttpClient = buildClient(appContext)

    companion object {
        fun buildClient(context: Context): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
            ProxyUtils.createProxy(ProxyUtils.getProxyConfig(context))?.let { builder.proxy(it) }
            return builder.build()
        }

        /** feed 页签 type -> 旧版 viedoType（服务端只支持单值，收藏只含默认收藏夹 2）。 */
        private val LEGACY_TYPE = mapOf(
            "favorite" to "1", "collect" to "2", "follow" to "3",
            "mix" to "6", "series" to "7"
        )
        private const val LEGACY_RAW_PAGE_SIZE = 60
        private const val LEGACY_MAX_FETCHES = 5
    }

    fun playUrl(videoId: String) = "$baseUrl/api/video/play/$videoId"
    fun coverUrl(videoId: String) = "$baseUrl/api/video/cover/$videoId"
    fun avatarUrl(videoId: String) = "$baseUrl/api/video/avatar/$videoId"

    private fun isLegacy() = SessionStore.isLegacyServer(appContext, baseUrl)

    private fun markLegacy() {
        if (!isLegacy()) {
            AppLogger.w("Api", "检测到旧版服务端（无 feed 接口），降级 paged 接口 server=$baseUrl")
        }
        SessionStore.setLegacyServer(appContext, baseUrl, true)
    }

    private fun url(path: String, params: Map<String, String?> = emptyMap()): String {
        val builder = (baseUrl + path).toHttpUrlOrNull()?.newBuilder()
            ?: throw ApiException("服务器地址不合法：$baseUrl")
        params.forEach { (k, v) -> if (!v.isNullOrBlank()) builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    private fun request(path: String, params: Map<String, String?> = emptyMap()): Request.Builder {
        val builder = Request.Builder().url(url(path, params))
        SessionStore.token(appContext)?.let { builder.header("Authorization", "Bearer $it") }
        return builder
    }

    private fun jsonPost(path: String, json: JSONObject, withAuth: Boolean = true): Request {
        val builder = if (withAuth) request(path) else Request.Builder().url(url(path))
        return builder
            .post(json.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    /**
     * 同步执行（必须在后台线程调用），统一处理 401/HTTP 错误。
     * 日志只记方法/路径/状态码/耗时与业务错误信息，绝不记请求体与 token。
     */
    private fun execute(request: Request): String {
        val path = request.url.encodedPath
        val started = System.currentTimeMillis()
        val response = try {
            httpClient.newCall(request).execute()
        } catch (e: IOException) {
            AppLogger.e(
                "Api",
                "${request.method} $path 网络错误 ${System.currentTimeMillis() - started}ms: ${e.message}"
            )
            throw ApiException("网络错误：${e.message ?: "无法连接服务器"}")
        }
        response.use {
            val body = it.body?.string().orEmpty()
            val ms = System.currentTimeMillis() - started
            // 业务错误在信封里（HTTP 200 + code=-1），把 code/message 记进日志方便定位
            val envelope = runCatching {
                val root = JSONObject(body)
                val code = root.optInt("code", 0)
                if (code != 0) " code=$code msg=${root.optString("message")}" else ""
            }.getOrDefault(if (ApiParser.isHtml(body)) " (返回网页，非JSON)" else "")
            val line = "${request.method} $path HTTP ${it.code} ${ms}ms$envelope"
            if (it.isSuccessful && envelope.isEmpty()) AppLogger.d("Api", line)
            else AppLogger.w("Api", line)
            when {
                it.code == 401 ->
                    throw ApiException("登录已过期，请重新登录", unauthorized = true)
                !it.isSuccessful ->
                    throw ApiException("服务器错误 HTTP ${it.code}")
                else -> return body
            }
        }
    }

    private fun <T> async(onResult: (Result<T>) -> Unit, block: () -> T) {
        Thread {
            onResult(runCatching(block))
        }.start()
    }

    fun login(username: String, password: String, onResult: (Result<Pair<String, String>>) -> Unit) {
        // 只记用户名与服务器，绝不记密码
        AppLogger.i("Auth", "登录尝试 user=$username server=$baseUrl")
        val json = JSONObject().put("username", username).put("password", password)
        async(onResult) {
            try {
                val (token, userName) = ApiParser.parseLogin(
                    execute(jsonPost("/api/auth/login", json, withAuth = false)), username
                )
                AppLogger.i("Auth", "登录成功 user=$userName token=${LogCore.maskToken(token)}")
                token to userName
            } catch (e: Exception) {
                AppLogger.w("Auth", "登录失败 user=$username: ${e.message}")
                throw e
            }
        }
    }

    fun session(onResult: (Result<String>) -> Unit) {
        async(onResult) {
            try {
                AppLogger.d("Auth", "校验登录态 server=$baseUrl legacy=${isLegacy()}")
                ApiParser.parseEnvelope(execute(request("/api/auth/session").build()))
                    ?.optString("userName").orEmpty()
                    .ifBlank { SessionStore.userName(appContext).orEmpty() }
            } catch (e: ApiException) {
                if (!e.notJson) throw e
                // 旧版没有 session 接口，用 paged 探活：401 说明 token 失效
                markLegacy()
                legacyPaged(pageIndex = 1, pageSize = 1)
                AppLogger.i("Auth", "旧版服务端探活成功 user=${SessionStore.userName(appContext)}")
                SessionStore.userName(appContext).orEmpty()
            }
        }
    }

    fun feed(
        type: String?, authorId: String?, keyword: String?,
        order: String, seed: Int, pageIndex: Int, pageSize: Int = 20,
        authorName: String? = null,
        onResult: (Result<FeedPage>) -> Unit
    ) {
        AppLogger.d(
            "Feed",
            "加载 type=${type ?: "全部"} author=${authorName ?: authorId ?: "-"} " +
                "keyword=${keyword ?: "-"} order=$order page=$pageIndex legacy=${isLegacy()}"
        )
        async(onResult) {
            if (isLegacy()) {
                legacyFeed(type, authorId, authorName, keyword, order, seed, pageIndex, pageSize)
            } else {
                try {
                    val params = mapOf(
                        "type" to type, "authorId" to authorId, "keyword" to keyword,
                        "order" to order, "seed" to seed.toString(),
                        "pageIndex" to pageIndex.toString(), "pageSize" to pageSize.toString()
                    )
                    ApiParser.parseFeedPage(execute(request("/api/video/feed", params).build()))
                } catch (e: ApiException) {
                    if (!e.notJson) throw e
                    markLegacy()
                    legacyFeed(type, authorId, authorName, keyword, order, seed, pageIndex, pageSize)
                }
            }
        }
    }

    fun summary(onResult: (Result<FeedSummary>) -> Unit) {
        async(onResult) {
            if (isLegacy()) {
                legacySummary()
            } else {
                try {
                    ApiParser.parseSummary(execute(request("/api/video/feed/summary").build()))
                } catch (e: ApiException) {
                    if (!e.notJson) throw e
                    markLegacy()
                    legacySummary()
                }
            }
        }
    }

    fun authors(
        keyword: String?, order: String = "count", pageIndex: Int, pageSize: Int = 36,
        onResult: (Result<AuthorPage>) -> Unit
    ) {
        async(onResult) {
            if (isLegacy()) {
                legacyAuthors(keyword)
            } else {
                try {
                    val params = mapOf(
                        "keyword" to keyword, "order" to order,
                        "pageIndex" to pageIndex.toString(), "pageSize" to pageSize.toString()
                    )
                    ApiParser.parseAuthorPage(
                        execute(request("/api/video/feed/authors", params).build())
                    )
                } catch (e: ApiException) {
                    if (!e.notJson) throw e
                    markLegacy()
                    legacyAuthors(keyword)
                }
            }
        }
    }

    // ---------- 旧版服务端实现（POST /api/video/paged） ----------

    private fun legacyPaged(
        pageIndex: Int, pageSize: Int,
        type: String? = null, title: String? = null, author: String? = null
    ): FeedPage {
        val json = JSONObject()
            .put("pageIndex", pageIndex)
            .put("pageSize", pageSize)
        LEGACY_TYPE[type]?.let { json.put("viedoType", it) }
        if (!title.isNullOrBlank()) json.put("title", title)
        if (!author.isNullOrBlank()) json.put("author", author)
        return ApiParser.parseLegacyPage(execute(jsonPost("/api/video/paged", json)))
    }

    // 旧版顺序分页的游标：原始页里混着不可播放记录，要多抓几页凑满一页可播放的。
    private data class LegacyCursor(
        var nextRawPage: Int = 1,
        var rawTotal: Int = 0,
        var served: Int = 0,
        var exhausted: Boolean = false,
        val buffer: ArrayDeque<FeedItem> = ArrayDeque()
    )

    private val legacyCursors = mutableMapOf<String, LegacyCursor>()

    private fun legacyFeed(
        type: String?, authorId: String?, authorName: String?, keyword: String?,
        order: String, seed: Int, pageIndex: Int, pageSize: Int
    ): FeedPage {
        // 旧版 paged 没有 authorId 过滤，按作者名过滤（名字从博主页/信息流条目带过来）
        val author = if (authorId.isNullOrBlank()) null else authorName
        if (order == "random") {
            return legacyRandomFeed(type, keyword, author, seed, pageIndex, pageSize)
        }
        val key = listOf(type, author, keyword).joinToString("|")
        val cursor = synchronized(legacyCursors) {
            if (pageIndex == 1) legacyCursors.remove(key)
            legacyCursors.getOrPut(key) { LegacyCursor() }
        }
        var fetches = 0
        while (cursor.buffer.size < pageSize && !cursor.exhausted && fetches < LEGACY_MAX_FETCHES) {
            val raw = legacyPaged(cursor.nextRawPage, LEGACY_RAW_PAGE_SIZE, type, keyword, author)
            fetches++
            cursor.rawTotal = raw.total
            cursor.buffer.addAll(raw.items)
            val rawFetched = cursor.nextRawPage * LEGACY_RAW_PAGE_SIZE
            cursor.nextRawPage++
            if (rawFetched >= raw.total || raw.total == 0) cursor.exhausted = true
        }
        val items = mutableListOf<FeedItem>()
        while (items.size < pageSize && cursor.buffer.isNotEmpty()) {
            items.add(cursor.buffer.removeFirst())
        }
        cursor.served += items.size
        // 抓完了就把 total 收敛到已给出的数量，让上层停止翻页；
        // 还没抓完时用原始总数（含不可播放）保持可继续翻页。
        val total = if (cursor.exhausted && cursor.buffer.isEmpty()) cursor.served
        else maxOf(cursor.rawTotal, cursor.served)
        return FeedPage(items, total, pageIndex, pageSize)
    }

    /** 旧版随机刷：先探总数，随机抓一页（不够可播放的再抓），页内洗牌。刷新换 seed 即换一批。 */
    private fun legacyRandomFeed(
        type: String?, keyword: String?, author: String?,
        seed: Int, pageIndex: Int, pageSize: Int
    ): FeedPage {
        val probe = legacyPaged(1, 1, type, keyword, author)
        if (probe.total == 0) return FeedPage(emptyList(), 0, pageIndex, pageSize)
        val maxPage = (probe.total + LEGACY_RAW_PAGE_SIZE - 1) / LEGACY_RAW_PAGE_SIZE
        val random = Random(seed.toLong() * 31 + pageIndex)
        val collected = LinkedHashMap<String, FeedItem>()
        var fetches = 0
        while (collected.size < pageSize && fetches < LEGACY_MAX_FETCHES) {
            val page = if (maxPage == 1) 1 else random.nextInt(1, maxPage + 1)
            legacyPaged(page, LEGACY_RAW_PAGE_SIZE, type, keyword, author).items
                .forEach { collected[it.id] = it }
            fetches++
            if (maxPage == 1) break
        }
        val items = collected.values.shuffled(random).take(pageSize)
        return FeedPage(items, probe.total, pageIndex, pageSize)
    }

    private fun legacySummary(): FeedSummary {
        fun count(type: String?) = legacyPaged(1, 1, type).total
        return FeedSummary(
            total = count(null), favorite = count("favorite"), collect = count("collect"),
            follow = count("follow"), mix = count("mix"), series = count("series"),
            authors = 0
        )
    }

    private fun legacyAuthors(keyword: String?): AuthorPage {
        val items = mutableListOf<FeedItem>()
        for (page in 1..LEGACY_MAX_FETCHES) {
            val raw = legacyPaged(page, LEGACY_RAW_PAGE_SIZE, author = keyword)
            items.addAll(raw.items)
            if (page * LEGACY_RAW_PAGE_SIZE >= raw.total) break
        }
        val authors = ApiParser.aggregateAuthors(items)
        // 一次性返回全部聚合结果，total 与条数一致，上层不会再翻页
        return AuthorPage(authors, authors.size, 1, authors.size)
    }
}
