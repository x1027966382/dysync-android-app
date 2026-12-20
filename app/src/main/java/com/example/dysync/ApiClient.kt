package com.example.dysync

import android.content.Context
import androidx.preference.PreferenceManager
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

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
    val isImagePost: Boolean
)

data class FeedPage(val items: List<FeedItem>, val total: Int, val pageIndex: Int, val pageSize: Int)

data class AuthorItem(
    val authorId: String,
    val name: String,
    val count: Int,
    val latestSyncTime: String,
    val sampleVideoId: String
)

data class AuthorPage(val items: List<AuthorItem>, val total: Int, val pageIndex: Int, val pageSize: Int)

data class FeedSummary(
    val total: Int, val favorite: Int, val collect: Int,
    val follow: Int, val mix: Int, val series: Int, val authors: Int
)

class ApiException(message: String, val unauthorized: Boolean = false) : Exception(message)

/** 纯 JSON 解析（不依赖 Android），方便单元测试。 */
object ApiParser {

    /** 解析 {code,data,message} 信封；code!=0 抛 ApiException。返回 data 对象（可能为 null）。 */
    fun parseEnvelope(body: String): JSONObject? {
        val root = JSONObject(body)
        val code = root.optInt("code", -1)
        if (code != 0) {
            throw ApiException(root.optString("message").ifBlank { "服务器返回错误（code=$code）" })
        }
        return if (root.isNull("data")) null else root.optJSONObject("data")
    }

    fun parseLogin(body: String): Pair<String, String> {
        val data = parseEnvelope(body) ?: throw ApiException("登录响应为空")
        val token = data.optString("token")
        if (token.isBlank()) throw ApiException("登录响应缺少 token")
        return token to data.optString("userName")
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
}

/**
 * 抖小云 API 客户端。所有请求走同一个 OkHttpClient，
 * 代理开启时与 WebView 一样走 HTTP 代理，播放流也复用它。
 * 回调在 OkHttp 线程触发，调用方负责切回主线程。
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
    }

    fun playUrl(videoId: String) = "$baseUrl/api/video/play/$videoId"
    fun coverUrl(videoId: String) = "$baseUrl/api/video/cover/$videoId"
    fun avatarUrl(videoId: String) = "$baseUrl/api/video/avatar/$videoId"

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

    private fun enqueue(request: Request, onResult: (Result<String>) -> Unit) {
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onResult(Result.failure(ApiException("网络错误：${e.message ?: "无法连接服务器"}")))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val body = it.body?.string().orEmpty()
                    when {
                        it.code == 401 ->
                            onResult(Result.failure(ApiException("登录已过期，请重新登录", unauthorized = true)))
                        !it.isSuccessful ->
                            onResult(Result.failure(ApiException("服务器错误 HTTP ${it.code}")))
                        else -> onResult(Result.success(body))
                    }
                }
            }
        })
    }

    fun login(username: String, password: String, onResult: (Result<Pair<String, String>>) -> Unit) {
        val json = JSONObject().put("username", username).put("password", password).toString()
        val request = Request.Builder()
            .url(url("/api/auth/login"))
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        enqueue(request) { result ->
            onResult(result.mapCatching { ApiParser.parseLogin(it) })
        }
    }

    fun session(onResult: (Result<String>) -> Unit) {
        enqueue(request("/api/auth/session").build()) { result ->
            onResult(result.mapCatching { body ->
                ApiParser.parseEnvelope(body)?.optString("userName").orEmpty()
            })
        }
    }

    fun feed(
        type: String?, authorId: String?, keyword: String?,
        order: String, seed: Int, pageIndex: Int, pageSize: Int = 20,
        onResult: (Result<FeedPage>) -> Unit
    ) {
        val params = mapOf(
            "type" to type, "authorId" to authorId, "keyword" to keyword,
            "order" to order, "seed" to seed.toString(),
            "pageIndex" to pageIndex.toString(), "pageSize" to pageSize.toString()
        )
        enqueue(request("/api/video/feed", params).build()) { result ->
            onResult(result.mapCatching { ApiParser.parseFeedPage(it) })
        }
    }

    fun summary(onResult: (Result<FeedSummary>) -> Unit) {
        enqueue(request("/api/video/feed/summary").build()) { result ->
            onResult(result.mapCatching { ApiParser.parseSummary(it) })
        }
    }

    fun authors(
        keyword: String?, order: String = "count", pageIndex: Int, pageSize: Int = 36,
        onResult: (Result<AuthorPage>) -> Unit
    ) {
        val params = mapOf(
            "keyword" to keyword, "order" to order,
            "pageIndex" to pageIndex.toString(), "pageSize" to pageSize.toString()
        )
        enqueue(request("/api/video/feed/authors", params).build()) { result ->
            onResult(result.mapCatching { ApiParser.parseAuthorPage(it) })
        }
    }
}
