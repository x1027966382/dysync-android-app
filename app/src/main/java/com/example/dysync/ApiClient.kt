package com.example.dysync

import android.content.Context
import okhttp3.OkHttpClient
import java.util.concurrent.ExecutorService

/**
 * 抖小云 API 客户端门面（结构第 2 步拆分后）：对外 API 与拆分前完全一致，
 * 内部按域分工——[ApiTransport] 传输底座（共享连接池/线程池/模式探测/媒体地址）、
 * [AuthApi] 登录与会话、[FeedApi] 信息流/分类/博主/详情、
 * [LegacyFeedApi] 旧版 paged 降级；模型/会话/解析见 ApiModels/SessionStore/ApiParser/MediaUrls。
 * 所有请求走同一个 OkHttpClient，代理开启时与 WebView 一样走 HTTP 代理，播放流也复用它。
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

    private val transport = ApiTransport(context)
    private val legacy = LegacyFeedApi(transport)
    private val auth = AuthApi(transport, legacy)
    private val feedApi = FeedApi(transport, legacy)

    val baseUrl: String get() = transport.baseUrl

    /** 当前模式（构造时读持久化值，登录探测后更新）。 */
    val mode: ServerMode get() = transport.mode

    val isBridge: Boolean get() = transport.isBridge

    /**
     * 每次取当前共享客户端：设置里改代理后立刻走新代理，
     * 不再握构造时的旧客户端（见 ApiTransport）。
     */
    val httpClient: OkHttpClient get() = transport.httpClient

    companion object {
        @Volatile private var instance: ApiClient? = null

        /** 全仓共用固定线程池：分页/预载/探活并发有上限，不再每请求裸 Thread。 */
        val executor: ExecutorService get() = ApiTransport.executor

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
        fun proxyKey(context: Context): String = ApiTransport.proxyKey(context)

        /** 共享 OkHttpClient；代理配置变更时重建并关闭旧连接池/调度器。 */
        fun buildClient(context: Context): OkHttpClient = ApiTransport.buildClient(context)
    }

    /** 播放地址：bridge 为 /api/video/{id}/play?token=，直连为匿名 /api/video/play/{id}。 */
    fun playUrl(videoId: String): String = transport.playUrl(videoId)

    /** 优先用条目自带的 playUrl（bridge 相对路径），没有再按 id 拼。 */
    fun playUrl(item: FeedItem): String = transport.playUrl(item)

    fun coverUrl(videoId: String): String = transport.coverUrl(videoId)

    fun avatarUrl(videoId: String): String = transport.avatarUrl(videoId)

    fun login(username: String, password: String, onResult: (Result<LoginResult>) -> Unit) =
        auth.login(username, password, onResult)

    fun session(onResult: (Result<String>) -> Unit) = auth.session(onResult)

    fun feed(
        type: String?, authorId: String?, keyword: String?,
        order: String, seed: Int, pageIndex: Int, pageSize: Int = 20,
        authorName: String? = null,
        cateId: String? = null,
        category: String? = null,
        onResult: (Result<FeedPage>) -> Unit
    ) = feedApi.feed(
        type, authorId, keyword, order, seed, pageIndex, pageSize,
        authorName, cateId, category, onResult
    )

    fun summary(onResult: (Result<FeedSummary>) -> Unit) = feedApi.summary(onResult)

    fun authors(
        keyword: String?, order: String = "count", pageIndex: Int, pageSize: Int = 36,
        onResult: (Result<AuthorPage>) -> Unit
    ) = feedApi.authors(keyword, order, pageIndex, pageSize, onResult)

    /** bridge 风格分类列表（GET /api/categories）；直连/旧 bridge 不支持时返回失败，UI 隐藏 chips。 */
    fun categories(onResult: (Result<CategoriesResult>) -> Unit) = feedApi.categories(onResult)

    /** bridge 视频详情（GET /api/video/{id}）；直连模式没有对应接口，返回失败。 */
    fun videoDetail(videoId: String, onResult: (Result<FeedItem>) -> Unit) =
        feedApi.videoDetail(videoId, onResult)
}
