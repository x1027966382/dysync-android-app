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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 服务器模式：
 * - [BRIDGE] 连 dysync-bridge 中间层（登录时探活 /api/health 自动识别）；
 * - [DIRECT] 直连抖小云（新版 feed 接口或旧版 paged 降级，见 ApiClient）。
 * 按服务器地址分别持久化，切换地址互不影响；未探测过的地址默认直连，
 * 保证老用户升级后行为不变。
 */
enum class ServerMode(val storageValue: String, val label: String) {
    BRIDGE("bridge", "dysync-bridge 中间层"),
    DIRECT("direct", "直连抖小云");

    companion object {
        fun fromStorage(value: String?): ServerMode =
            entries.firstOrNull { it.storageValue == value } ?: DIRECT
    }
}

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

    fun token(context: Context): String? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val stored = prefs.getString(KEY_TOKEN, null) ?: return null
        if (SecureToken.isEncrypted(stored)) return SecureToken.decrypt(stored)
        // 旧版明文 token：读到即加密迁移，明文不再落盘（迁移失败也不影响本次使用）
        runCatching { prefs.edit().putString(KEY_TOKEN, SecureToken.encrypt(stored)).apply() }
        return stored
    }

    fun userName(context: Context): String? =
        PreferenceManager.getDefaultSharedPreferences(context).getString(KEY_USER, null)

    fun saveSession(context: Context, token: String, userName: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(KEY_TOKEN, SecureToken.encrypt(token)).putString(KEY_USER, userName).apply()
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

    private fun modeKey(baseUrl: String) = "server_mode_$baseUrl"

    /** 该地址上次探测到的模式；从未探测过返回直连（老用户升级行为不变）。 */
    fun serverMode(context: Context, baseUrl: String): ServerMode =
        ServerMode.fromStorage(
            PreferenceManager.getDefaultSharedPreferences(context)
                .getString(modeKey(baseUrl), null)
        )

    fun setServerMode(context: Context, baseUrl: String, mode: ServerMode) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(modeKey(baseUrl), mode.storageValue).apply()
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
    val avatarUrl: String = "",
    /** bridge 返回的相对播放路径，ApiClient 解析成带 token 的绝对地址后填入。 */
    val playUrl: String = "",
    /** bridge：自定义收藏夹/合集/短剧的分类 id 与名称。 */
    val cateId: String = "",
    val cateName: String = "",
    val tags: List<String> = emptyList(),
    /** bridge 详情字段（阶段三补全前多为 0）。 */
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** bridge 风格分类（官方标签+规则映射，如 舞蹈/美食）；未分类为空。 */
    val category: String = ""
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

/** bridge summary 里的收藏夹/合集/短剧条目（type: 5收藏夹 6合集 7短剧）。 */
data class CollectionItem(
    val id: String,
    val name: String,
    val type: Int,
    val count: Int,
    val coverUrl: String = ""
)

data class FeedSummary(
    val total: Int, val favorite: Int, val collect: Int,
    val follow: Int, val mix: Int, val series: Int, val authors: Int,
    /** bridge 独有：自定义收藏夹（type=5）总数与收藏夹/合集/短剧列表。 */
    val customCollect: Int = 0,
    val collections: List<CollectionItem> = emptyList()
)

/** bridge 风格分类条目（GET /api/categories）。 */
data class StyleCategory(val name: String, val count: Int)

/** categories 响应：items 风格列表、total 视频总数、categorized 已分类数。 */
data class CategoriesResult(
    val items: List<StyleCategory>,
    val total: Int,
    val categorized: Int
)

/** 登录结果：token、用户名与探测到的服务器模式。 */
data class LoginResult(val token: String, val userName: String, val mode: ServerMode)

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

    /**
     * 判断 /api/health 响应是不是 dysync-bridge。
     * bridge 免登录 health 已瘦身为只回 status=ok + version（不再带总量/上游状态），
     * 探测只依赖 status（信封 data 内或顶层均可，code 存在时须为 0），
     * 并要求 version/totalVideos/upstream 任一 bridge 标识字段在场，
     * 避免把其它服务的 status=ok 健康检查误判成 bridge。
     * 任何解析失败都返回 false（按直连抖小云处理）。
     */
    fun isBridgeHealth(body: String): Boolean {
        if (isHtml(body)) return false
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        if (root.has("code") && root.optInt("code", -1) != 0) return false
        val data = root.optJSONObject("data")
        val status = data?.optString("status").orEmpty()
            .ifBlank { root.optString("status") }
        if (status != "ok") return false
        return listOf("version", "totalVideos", "upstream").any { key ->
            (data?.has(key) == true) || root.has(key)
        }
    }

    /**
     * 解析 bridge /api/health 的视频总数；不是 bridge、或瘦身响应未带总量时返回 null。
     * 设置页「测试连接」用 isBridgeHealth 判模式，总量有才展示、没有不算失败。
     */
    fun bridgeHealthTotalVideos(body: String): Long? {
        if (!isBridgeHealth(body)) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data")
        return when {
            data?.has("totalVideos") == true -> data.optLong("totalVideos", 0L)
            root.has("totalVideos") -> root.optLong("totalVideos", 0L)
            else -> null
        }
    }

    /** 时间字段兼容字符串（直连）与 epoch 毫秒数字（bridge）；数字转字符串交给 DetailFormat。 */
    private fun timeString(obj: JSONObject, key: String): String {
        val value = obj.opt(key) ?: return ""
        return when (value) {
            is Number -> if (value.toLong() > 0) value.toLong().toString() else ""
            else -> value.toString().takeIf { it != "null" }.orEmpty()
        }
    }

    /** 可空字符串字段：JSON null 时 optString 会返回 "null"，统一洗成空串。 */
    private fun cleanString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key).takeIf { it != "null" }.orEmpty()

    private fun stringList(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).takeIf { it.isNotBlank() }
        }
    }

    /**
     * 信息流条目：直连新版与 bridge 字段同名，bridge 额外带相对媒体路径
     * （coverUrl/avatarUrl/playUrl）、cateId/cateName/tags 与数值时间。
     * 相对路径在这里原样保留，ApiClient 负责拼服务器地址与 token。
     */
    fun parseFeedItem(obj: JSONObject): FeedItem = FeedItem(
        id = obj.optString("id"),
        title = obj.optString("title"),
        author = obj.optString("author"),
        authorId = obj.optString("authorId"),
        type = obj.optString("type"),
        typeName = obj.optString("typeName"),
        createTime = timeString(obj, "createTime"),
        syncTime = timeString(obj, "syncTime"),
        resolution = obj.optString("resolution"),
        fileSize = obj.optLong("fileSize", 0L),
        isImagePost = obj.optBoolean("isImagePost", false) || obj.optString("type") == "image",
        coverUrl = cleanString(obj, "coverUrl"),
        avatarUrl = cleanString(obj, "avatarUrl"),
        playUrl = cleanString(obj, "playUrl"),
        cateId = cleanString(obj, "cateId"),
        cateName = cleanString(obj, "cateName"),
        tags = stringList(obj, "tags"),
        durationMs = obj.optLong("durationMs", 0L),
        width = obj.optInt("width", 0),
        height = obj.optInt("height", 0),
        category = cleanString(obj, "category")
    )

    /** bridge 视频详情：信封 data 就是单个条目对象。 */
    fun parseVideoDetail(body: String): FeedItem? {
        val data = parseEnvelope(body) ?: return null
        return parseFeedItem(data).takeIf { it.id.isNotBlank() }
    }

    fun parseFeedPage(body: String): FeedPage {
        val data = parseEnvelope(body) ?: return FeedPage(emptyList(), 0, 1, 0)
        // 直连新版列表在 data.data，bridge 同时给 data.items 与 data.data
        val arr: JSONArray = data.optJSONArray("items")
            ?: data.optJSONArray("data") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseFeedItem(it) }?.takeIf { it.id.isNotBlank() }
        }
        return FeedPage(
            items = items,
            total = data.optInt("total", items.size),
            // bridge 页码字段是 page（也兼容 pageIndex），直连是 pageIndex
            pageIndex = data.optInt("pageIndex", data.optInt("page", 1)),
            pageSize = data.optInt("pageSize", items.size)
        )
    }

    fun parseAuthorPage(body: String): AuthorPage {
        val data = parseEnvelope(body) ?: return AuthorPage(emptyList(), 0, 1, 0)
        val arr: JSONArray = data.optJSONArray("items")
            ?: data.optJSONArray("data") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                AuthorItem(
                    authorId = it.optString("authorId"),
                    name = it.optString("name"),
                    count = it.optInt("count", 0),
                    latestSyncTime = timeString(it, "latestSyncTime"),
                    sampleVideoId = it.optString("sampleVideoId"),
                    avatarUrl = cleanString(it, "avatarUrl")
                )
            }?.takeIf { it.authorId.isNotBlank() }
        }
        return AuthorPage(
            items = items,
            total = data.optInt("total", items.size),
            pageIndex = data.optInt("pageIndex", data.optInt("page", 1)),
            pageSize = data.optInt("pageSize", items.size)
        )
    }

    fun parseSummary(body: String): FeedSummary {
        val data = parseEnvelope(body) ?: return FeedSummary(0, 0, 0, 0, 0, 0, 0)
        val collectionsArr = data.optJSONArray("collections") ?: JSONArray()
        val collections = (0 until collectionsArr.length()).mapNotNull { i ->
            collectionsArr.optJSONObject(i)?.let {
                CollectionItem(
                    id = it.optString("id"),
                    name = it.optString("name"),
                    type = it.optInt("type", 0),
                    count = it.optInt("count", 0),
                    coverUrl = cleanString(it, "coverUrl")
                )
            }?.takeIf { it.id.isNotBlank() }
        }
        return FeedSummary(
            total = data.optInt("total"), favorite = data.optInt("favorite"),
            collect = data.optInt("collect"), follow = data.optInt("follow"),
            mix = data.optInt("mix"), series = data.optInt("series"),
            authors = data.optInt("authors"),
            customCollect = data.optInt("customCollect"),
            collections = collections
        )
    }

    /** bridge GET /api/categories：{items:[{name,count}],total,categorized}。 */
    fun parseCategories(body: String): CategoriesResult {
        val data = parseEnvelope(body) ?: return CategoriesResult(emptyList(), 0, 0)
        val arr = data.optJSONArray("items") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let {
                StyleCategory(
                    name = cleanString(it, "name"),
                    count = it.optInt("count", 0)
                )
            }?.takeIf { it.name.isNotBlank() }
        }
        return CategoriesResult(
            items = items,
            total = data.optInt("total", 0),
            categorized = data.optInt("categorized", 0)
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
 * 媒体地址解析（纯逻辑，可单测）：
 * - bridge 返回相对路径（/api/video/{id}/play 等），拼服务器地址，
 *   并带 ?token= 鉴权（ExoPlayer/Coil/系统下载都走这个地址，无需请求头）；
 * - 直连模式媒体接口匿名，绝对 URL 原样返回，相对路径只拼地址不带 token。
 */
object MediaUrls {

    fun resolve(baseUrl: String, raw: String, token: String?, bridge: Boolean): String {
        val value = raw.trim()
        if (value.isEmpty() || value == "null") return ""
        val absolute = when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("/") -> baseUrl.trimEnd('/') + value
            else -> baseUrl.trimEnd('/') + "/" + value
        }
        if (!bridge || token.isNullOrBlank()) return absolute
        // 只给本服务器的地址带 token，第三方 CDN 地址不带（也避免泄露）
        if (!sameOrigin(baseUrl, absolute)) return absolute
        if (absolute.contains("token=")) return absolute
        val sep = if (absolute.contains('?')) "&" else "?"
        return absolute + sep + "token=" + encodeQueryValue(token)
    }

    /**
     * 头像地址加版本参数：bridge 旧版把上游 SPA 网页当头像缓存并带了
     * Cache-Control，Coil/OkHttp 可能继续用那份坏缓存；换 URL 绕开。
     * 只处理本服务器的 /avatar 地址，第三方 CDN 不动。
     */
    fun withAvatarVersion(url: String, baseUrl: String): String {
        if (url.isBlank() || !sameOrigin(baseUrl, url)) return url
        if (!url.contains("/avatar") || url.contains("v=")) return url
        val sep = if (url.contains('?')) "&" else "?"
        return url + sep + "v=2"
    }

    /**
     * 同源判断按 scheme/host/port 三元组比较，不能用字符串前缀：
     * http://<base主机:端口>@evil.com/ 前缀相同但实际主机是 evil.com，
     * 前缀判断会把 token 发到第三方。
     * 只解析 scheme://authority 段：path/query 里有未编码字符（空格、中文等）
     * 时整串 URI 解析会抛异常，把同源地址误判成异源（头像不加版本参数、
     * 媒体不带 token）；authority 段仍走 URI 解析，userinfo 绕过照样识破，
     * authority 本身不合法则解析失败、按异源处理（fail-closed）。
     */
    internal fun sameOrigin(baseUrl: String, url: String): Boolean {
        fun originOf(u: String): Triple<String, String, Int>? {
            return try {
                val trimmed = u.trim()
                val schemeEnd = trimmed.indexOf("://")
                if (schemeEnd <= 0) return null
                val authorityStart = schemeEnd + 3
                val authorityEnd = trimmed.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
                    .let { if (it == -1) trimmed.length else it }
                val uri = java.net.URI(trimmed.substring(0, authorityEnd))
                val scheme = uri.scheme?.lowercase() ?: return null
                val host = uri.host?.lowercase() ?: return null
                val port = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
                Triple(scheme, host, port)
            } catch (e: Exception) { null }
        }
        val a = originOf(baseUrl) ?: return false
        val b = originOf(url) ?: return false
        return a == b
    }

    /** JWT 只含 URL 安全字符，这里仍做保守编码，空格用 %20 而不是 +。 */
    private fun encodeQueryValue(value: String): String {
        val sb = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt().toChar()
            if (c.isLetterOrDigit() || c in "-._~") sb.append(c)
            else sb.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
        return sb.toString()
    }
}

/**
 * 抖小云 API 客户端。所有请求走同一个 OkHttpClient，
 * 代理开启时与 WebView 一样走 HTTP 代理，播放流也复用它。
 * 回调在后台线程触发，调用方负责切回主线程。
 *
 * 兼容旧版服务端：新版 feed 系列接口不存在时（返回 SPA 网页），
 * 自动降级到 POST /api/video/paged，并按服务器地址记住。
 *
 * 服务器模式：登录/校验会话时先探活 GET /api/health，识别为 dysync-bridge
 * 就走 bridge 接口（/api/feed、/api/summary、/api/authors、媒体带 token），
 * 否则直连抖小云（新版 feed + 旧版 paged 降级）。模式按地址持久化，
 * 日常请求直接用记住的模式，不再每次探活。
 */
class ApiClient private constructor(context: Context) {

    private val appContext = context.applicationContext
    val baseUrl: String = SessionStore.baseUrl(appContext)

    /** 当前模式（构造时读持久化值，登录探测后更新；后台线程写、主线程读，需 volatile）。 */
    @Volatile var mode: ServerMode = SessionStore.serverMode(appContext, baseUrl)
        private set

    val isBridge: Boolean get() = mode == ServerMode.BRIDGE

    /**
     * 每次取当前共享客户端：设置里改代理后 buildClient 按新配置重建，
     * API/探活立刻走新代理，不再握构造时的旧客户端。
     * 播放器 DataSource 在 initPlayers 时捕获实例，靠 MainActivity.onResume
     * 检测代理变化 recreate 刷新；Coil 同理在 recreate 前换新 ImageLoader。
     */
    val httpClient: OkHttpClient get() = buildClient(appContext)

    companion object {
        @Volatile private var instance: ApiClient? = null
        @Volatile private var sharedClient: OkHttpClient? = null
        @Volatile private var sharedProxyKey: String? = null

        /** 全仓共用固定线程池：分页/预载/探活并发有上限，不再每请求裸 Thread。 */
        val executor = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "dysync-api").apply { isDaemon = true }
        }

        /**
         * Application 级单例：API、播放流、Coil 共用一个连接池。
         * 服务器地址变更时重建（baseUrl/mode 在构造时读持久化值）。
         */
        fun get(context: Context): ApiClient {
            val base = SessionStore.baseUrl(context.applicationContext)
            instance?.takeIf { it.baseUrl == base }?.let { return it }
            return synchronized(this) {
                instance?.takeIf { it.baseUrl == base }
                    ?: ApiClient(context).also { instance = it }
            }
        }

        /** 当前代理配置标识，播放页据此检测代理变更并刷新播放器/图片客户端。 */
        fun proxyKey(context: Context): String =
            ProxyUtils.proxyKey(ProxyUtils.getProxyConfig(context))

        /** 共享 OkHttpClient；代理配置变更时重建并关闭旧连接池/调度器。 */
        fun buildClient(context: Context): OkHttpClient {
            val config = ProxyUtils.getProxyConfig(context)
            val key = ProxyUtils.proxyKey(config)
            sharedClient?.takeIf { sharedProxyKey == key }?.let { return it }
            return synchronized(this) {
                sharedClient?.takeIf { sharedProxyKey == key } ?: run {
                    val builder = OkHttpClient.Builder()
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS)
                    ProxyUtils.createProxy(config)?.let { builder.proxy(it) }
                    val old = sharedClient
                    builder.build().also {
                        sharedClient = it; sharedProxyKey = key
                        // 旧客户端不再发新请求：关调度器并淘汰空闲连接，
                        // 避免频繁改代理累积连接池与线程。
                        old?.let { c ->
                            c.dispatcher.executorService.shutdown()
                            c.connectionPool.evictAll()
                        }
                    }
                }
            }
        }

        /** feed 页签 type -> 旧版 viedoType（服务端只支持单值，收藏只含默认收藏夹 2）。 */
        private val LEGACY_TYPE = mapOf(
            "favorite" to "1", "collect" to "2", "follow" to "3",
            "mix" to "6", "series" to "7"
        )
        private const val LEGACY_RAW_PAGE_SIZE = 60
        private const val LEGACY_MAX_FETCHES = 5
    }

    private fun mediaUrl(path: String): String =
        MediaUrls.resolve(baseUrl, path, SessionStore.token(appContext), isBridge)

    /** 播放地址：bridge 为 /api/video/{id}/play?token=，直连为匿名 /api/video/play/{id}。 */
    fun playUrl(videoId: String): String =
        if (isBridge) mediaUrl("/api/video/$videoId/play")
        else "$baseUrl/api/video/play/$videoId"

    /** 优先用条目自带的 playUrl（bridge 相对路径），没有再按 id 拼。 */
    fun playUrl(item: FeedItem): String =
        item.playUrl.takeIf { it.isNotBlank() }
            ?.let { MediaUrls.resolve(baseUrl, it, SessionStore.token(appContext), isBridge) }
            ?: playUrl(item.id)

    fun coverUrl(videoId: String): String =
        if (isBridge) mediaUrl("/api/video/$videoId/cover")
        else "$baseUrl/api/video/cover/$videoId"

    fun avatarUrl(videoId: String): String =
        if (isBridge) MediaUrls.withAvatarVersion(mediaUrl("/api/video/$videoId/avatar"), baseUrl)
        else "$baseUrl/api/video/avatar/$videoId"

    /** 把 bridge 条目里的相对媒体路径解析成可直接加载的绝对地址（带 token）。 */
    private fun resolveItem(item: FeedItem): FeedItem {
        if (!isBridge) return item
        val token = SessionStore.token(appContext)
        return item.copy(
            coverUrl = MediaUrls.resolve(baseUrl, item.coverUrl, token, bridge = true),
            avatarUrl = MediaUrls.withAvatarVersion(
                MediaUrls.resolve(baseUrl, item.avatarUrl, token, bridge = true), baseUrl
            ),
            playUrl = MediaUrls.resolve(baseUrl, item.playUrl, token, bridge = true)
        )
    }

    private fun resolvePage(page: FeedPage): FeedPage =
        if (isBridge) page.copy(items = page.items.map { resolveItem(it) }) else page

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
     *
     * @param unauthorizedAsExpired 401 是否按“登录过期”处理。登录请求本身传 false：
     *        bridge 密码错误回 HTTP 401 + {code:401,message}，要把服务端消息
     *        原样给用户，而不是误报“登录已过期”。
     */
    private fun execute(request: Request, unauthorizedAsExpired: Boolean = true): String {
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
            // bridge 的错误信封 {code:<HTTP状态>,message}，把 message 透传给用户
            val serverMessage = runCatching {
                JSONObject(body).optString("message")
            }.getOrDefault("")
            when {
                it.code == 401 && unauthorizedAsExpired ->
                    throw ApiException("登录已过期，请重新登录", unauthorized = true)
                it.code == 401 ->
                    throw ApiException(serverMessage.ifBlank { "用户名或密码错误" })
                !it.isSuccessful ->
                    throw ApiException(
                        serverMessage.ifBlank { "服务器错误 HTTP ${it.code}" }
                    )
                else -> return body
            }
        }
    }

    private fun <T> async(onResult: (Result<T>) -> Unit, block: () -> T) {
        executor.execute { onResult(runCatching(block)) }
    }

    /**
     * 探活识别服务器模式（同步，必须在后台线程调用）。
     * 返回 BRIDGE/DIRECT 表示服务器有响应且已判定；返回 null 表示网络层
     * 没连上（无法判定），调用方不要因此覆盖已记住的模式。
     * 探测用短超时，避免直连旧版时登录多等太久。
     */
    private fun probeMode(): ServerMode? {
        val probeClient = httpClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(url("/api/health")).build()
        return try {
            probeClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val detected = if (response.isSuccessful && ApiParser.isBridgeHealth(body)) {
                    ServerMode.BRIDGE
                } else {
                    ServerMode.DIRECT
                }
                AppLogger.i(
                    "Auth",
                    "服务器模式探测 server=$baseUrl health=HTTP ${response.code} -> ${detected.label}"
                )
                detected
            }
        } catch (e: IOException) {
            AppLogger.w("Auth", "服务器模式探测失败（按已记住的模式继续）server=$baseUrl: ${e.message}")
            null
        }
    }

    private fun rememberMode(detected: ServerMode) {
        mode = detected
        SessionStore.setServerMode(appContext, baseUrl, detected)
    }

    fun login(username: String, password: String, onResult: (Result<LoginResult>) -> Unit) {
        // 只记用户名与服务器，绝不记密码
        AppLogger.i("Auth", "登录尝试 user=$username server=$baseUrl")
        val json = JSONObject().put("username", username).put("password", password)
        async(onResult) {
            try {
                // 先探活识别模式：bridge 与直连登录接口同路径同字段，
                // 区别在后续数据接口与媒体鉴权，探测结果决定走哪套。
                val detected = probeMode()
                val (token, userName) = ApiParser.parseLogin(
                    execute(
                        jsonPost("/api/auth/login", json, withAuth = false),
                        unauthorizedAsExpired = false
                    ),
                    username
                )
                // 探测没连上但登录成功：health 不通说明大概率不是 bridge，按直连记。
                val finalMode = detected ?: ServerMode.DIRECT
                rememberMode(finalMode)
                AppLogger.i(
                    "Auth",
                    "登录成功 user=$userName mode=${finalMode.label} " +
                        "token=${LogCore.maskToken(token)}"
                )
                LoginResult(token, userName, finalMode)
            } catch (e: Exception) {
                AppLogger.w("Auth", "登录失败 user=$username: ${e.message}")
                throw e
            }
        }
    }

    fun session(onResult: (Result<String>) -> Unit) {
        async(onResult) {
            // 地址没变但服务端换了（比如刚部署 bridge）也能识别：
            // 探活有明确结果就更新模式，网络不通则沿用记住的模式。
            probeMode()?.let { rememberMode(it) }
            AppLogger.d(
                "Auth",
                "校验登录态 server=$baseUrl mode=${mode.label} legacy=${isLegacy()}"
            )
            if (isBridge) {
                // bridge 没有 session 接口，用 summary 验 token（401 即过期）
                ApiParser.parseSummary(execute(request("/api/summary").build()))
                AppLogger.i("Auth", "bridge 登录态有效 user=${SessionStore.userName(appContext)}")
                SessionStore.userName(appContext).orEmpty()
            } else {
                try {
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
    }

    fun feed(
        type: String?, authorId: String?, keyword: String?,
        order: String, seed: Int, pageIndex: Int, pageSize: Int = 20,
        authorName: String? = null,
        cateId: String? = null,
        category: String? = null,
        onResult: (Result<FeedPage>) -> Unit
    ) {
        AppLogger.d(
            "Feed",
            "加载 type=${type ?: "全部"} cate=${cateId ?: "-"} " +
                "author=${authorName ?: authorId ?: "-"} " +
                "keyword=${keyword ?: "-"} category=${category ?: "-"} " +
                "order=$order page=$pageIndex " +
                "mode=${mode.label} legacy=${isLegacy()}"
        )
        async(onResult) {
            when {
                isBridge -> {
                    // bridge: type=all|favorite|collect|follow|custom|mix|series，
                    // cateId 指定单个收藏夹/合集/短剧，seed 保证随机翻页不重不漏
                    val params = mapOf(
                        "type" to (type ?: "all"), "cateId" to cateId,
                        "authorId" to authorId, "keyword" to keyword,
                        "category" to category,
                        "order" to order, "seed" to seed.toString(),
                        "page" to pageIndex.toString(), "pageSize" to pageSize.toString()
                    )
                    resolvePage(
                        ApiParser.parseFeedPage(execute(request("/api/feed", params).build()))
                    )
                }
                isLegacy() ->
                    legacyFeed(type, authorId, authorName, keyword, order, seed, pageIndex, pageSize)
                else -> {
                    try {
                        val params = mapOf(
                            "type" to type, "authorId" to authorId, "keyword" to keyword,
                            "order" to order, "seed" to seed.toString(),
                            "pageIndex" to pageIndex.toString(), "pageSize" to pageSize.toString()
                        )
                        ApiParser.parseFeedPage(
                            execute(request("/api/video/feed", params).build())
                        )
                    } catch (e: ApiException) {
                        if (!e.notJson) throw e
                        markLegacy()
                        legacyFeed(
                            type, authorId, authorName, keyword, order, seed, pageIndex, pageSize
                        )
                    }
                }
            }
        }
    }

    fun summary(onResult: (Result<FeedSummary>) -> Unit) {
        async(onResult) {
            when {
                isBridge ->
                    ApiParser.parseSummary(execute(request("/api/summary").build()))
                isLegacy() -> legacySummary()
                else -> {
                    try {
                        ApiParser.parseSummary(
                            execute(request("/api/video/feed/summary").build())
                        )
                    } catch (e: ApiException) {
                        if (!e.notJson) throw e
                        markLegacy()
                        legacySummary()
                    }
                }
            }
        }
    }

    fun authors(
        keyword: String?, order: String = "count", pageIndex: Int, pageSize: Int = 36,
        onResult: (Result<AuthorPage>) -> Unit
    ) {
        async(onResult) {
            when {
                isBridge -> {
                    // bridge 博主排序参数是 sort=count|recent，页码是 page
                    val params = mapOf(
                        "keyword" to keyword,
                        "sort" to if (order == "recent") "recent" else "count",
                        "page" to pageIndex.toString(), "pageSize" to pageSize.toString()
                    )
                    val page = ApiParser.parseAuthorPage(
                        execute(request("/api/authors", params).build())
                    )
                    val token = SessionStore.token(appContext)
                    page.copy(
                        items = page.items.map { author ->
                            author.copy(
                                avatarUrl = MediaUrls.withAvatarVersion(
                                    MediaUrls.resolve(
                                        baseUrl, author.avatarUrl, token, bridge = true
                                    ), baseUrl
                                )
                            )
                        }
                    )
                }
                isLegacy() -> legacyAuthors(keyword)
                else -> {
                    try {
                        val params = mapOf(
                            "keyword" to keyword, "order" to order,
                            "pageIndex" to pageIndex.toString(),
                            "pageSize" to pageSize.toString()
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
    }

    /** bridge 风格分类列表（GET /api/categories）；直连/旧 bridge 不支持时返回失败，UI 隐藏 chips。 */
    fun categories(onResult: (Result<CategoriesResult>) -> Unit) {
        async(onResult) {
            if (!isBridge) throw ApiException("直连模式无风格分类接口")
            ApiParser.parseCategories(execute(request("/api/categories").build()))
        }
    }

    /** bridge 视频详情（GET /api/video/{id}）；直连模式没有对应接口，返回失败。 */
    fun videoDetail(videoId: String, onResult: (Result<FeedItem>) -> Unit) {
        async(onResult) {
            if (!isBridge) throw ApiException("直连模式无视频详情接口")
            val item = ApiParser.parseVideoDetail(
                execute(request("/api/video/$videoId").build())
            ) ?: throw ApiException("视频不存在")
            resolveItem(item)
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
