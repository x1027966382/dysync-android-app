package com.example.dysync

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 数据层传输底座（结构第 2 步从 ApiClient 拆出）：共享 OkHttpClient 与固定线程池、
 * 请求构造/执行/日志、服务器模式探测、媒体地址解析。
 * AuthApi/FeedApi/LegacyFeedApi 共用同一实例，行为与拆分前一致；
 * 回调在后台线程触发，调用方负责切回主线程。
 */
internal class ApiTransport(context: Context) {

    internal val appContext = context.applicationContext
    val baseUrl: String = SessionStore.baseUrl(appContext)

    /** 当前模式（构造时读持久化值，登录探测后更新；后台线程写、主线程读，需 volatile）。 */
    @Volatile var mode: ServerMode = SessionStore.serverMode(appContext, baseUrl)
        private set

    val isBridge: Boolean get() = mode == ServerMode.BRIDGE

    /** 共享直连客户端：API、播放流、封面/头像共用一个连接池。 */
    val httpClient: OkHttpClient get() = buildClient(appContext)

    companion object {
        @Volatile private var sharedClient: OkHttpClient? = null

        /** 全仓共用固定线程池：分页/预载/探活并发有上限，不再每请求裸 Thread。 */
        val executor = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "dysync-api").apply { isDaemon = true }
        }

        /**
         * 共享 OkHttpClient，显式直连（NO_PROXY）：OkHttp 默认走系统
         * ProxySelector，系统/Wi-Fi 残留代理会劫走 NAS 局域网请求。
         */
        fun buildClient(context: Context): OkHttpClient {
            sharedClient?.let { return it }
            return synchronized(this) {
                sharedClient ?: OkHttpClient.Builder()
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .build()
                    .also { sharedClient = it }
            }
        }

    }

    internal fun mediaUrl(path: String): String =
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
    internal fun resolveItem(item: FeedItem): FeedItem {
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

    internal fun resolvePage(page: FeedPage): FeedPage =
        if (isBridge) page.copy(items = page.items.map { resolveItem(it) }) else page

    internal fun isLegacy() = SessionStore.isLegacyServer(appContext, baseUrl)

    internal fun markLegacy() {
        if (!isLegacy()) {
            AppLogger.w("Api", "检测到旧版服务端（无 feed 接口），降级 paged 接口 server=$baseUrl")
        }
        SessionStore.setLegacyServer(appContext, baseUrl, true)
    }

    internal fun url(path: String, params: Map<String, String?> = emptyMap()): String {
        val builder = (baseUrl + path).toHttpUrlOrNull()?.newBuilder()
            ?: throw ApiException("服务器地址不合法：$baseUrl")
        params.forEach { (k, v) -> if (!v.isNullOrBlank()) builder.addQueryParameter(k, v) }
        return builder.build().toString()
    }

    internal fun request(path: String, params: Map<String, String?> = emptyMap()): Request.Builder {
        val builder = Request.Builder().url(url(path, params))
        SessionStore.token(appContext)?.let { builder.header("Authorization", "Bearer $it") }
        return builder
    }

    internal fun jsonPost(path: String, json: JSONObject, withAuth: Boolean = true): Request {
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
    internal fun execute(request: Request, unauthorizedAsExpired: Boolean = true): String {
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

    internal fun <T> async(onResult: (Result<T>) -> Unit, block: () -> T) {
        executor.execute { onResult(runCatching(block)) }
    }

    /**
     * 探活识别服务器模式（同步，必须在后台线程调用）。
     * 返回 BRIDGE/DIRECT 表示服务器有响应且已判定；返回 null 表示网络层
     * 没连上（无法判定），调用方不要因此覆盖已记住的模式。
     * 探测用短超时，避免直连旧版时登录多等太久。
     */
    internal fun probeMode(): ServerMode? {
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

    internal fun rememberMode(detected: ServerMode) {
        mode = detected
        SessionStore.setServerMode(appContext, baseUrl, detected)
    }
}
