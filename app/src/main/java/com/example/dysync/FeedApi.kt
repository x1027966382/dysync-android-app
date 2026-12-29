package com.example.dysync

/**
 * 信息流域（结构第 2 步从 ApiClient 拆出）：feed/summary/authors/categories/详情，
 * bridge、直连新版、旧版 paged 降级三路分发与拆分前一致。
 */
internal class FeedApi(
    private val transport: ApiTransport,
    private val legacy: LegacyFeedApi
) {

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
                "mode=${transport.mode.label} legacy=${transport.isLegacy()}"
        )
        transport.async(onResult) {
            when {
                transport.isBridge -> {
                    // bridge: type=all|favorite|collect|follow|custom|mix|series，
                    // cateId 指定单个收藏夹/合集/短剧，seed 保证随机翻页不重不漏
                    val params = mapOf(
                        "type" to (type ?: "all"), "cateId" to cateId,
                        "authorId" to authorId, "keyword" to keyword,
                        "category" to category,
                        "order" to order, "seed" to seed.toString(),
                        "page" to pageIndex.toString(), "pageSize" to pageSize.toString()
                    )
                    transport.resolvePage(
                        ApiParser.parseFeedPage(transport.execute(transport.request("/api/feed", params).build()))
                    )
                }
                transport.isLegacy() ->
                    legacy.feed(type, authorId, authorName, keyword, order, seed, pageIndex, pageSize)
                else -> {
                    try {
                        val params = mapOf(
                            "type" to type, "authorId" to authorId, "keyword" to keyword,
                            "order" to order, "seed" to seed.toString(),
                            "pageIndex" to pageIndex.toString(), "pageSize" to pageSize.toString()
                        )
                        ApiParser.parseFeedPage(
                            transport.execute(transport.request("/api/video/feed", params).build())
                        )
                    } catch (e: ApiException) {
                        if (!e.notJson) throw e
                        transport.markLegacy()
                        legacy.feed(
                            type, authorId, authorName, keyword, order, seed, pageIndex, pageSize
                        )
                    }
                }
            }
        }
    }

    fun summary(onResult: (Result<FeedSummary>) -> Unit) {
        transport.async(onResult) {
            when {
                transport.isBridge ->
                    ApiParser.parseSummary(transport.execute(transport.request("/api/summary").build()))
                transport.isLegacy() -> legacy.summary()
                else -> {
                    try {
                        ApiParser.parseSummary(
                            transport.execute(transport.request("/api/video/feed/summary").build())
                        )
                    } catch (e: ApiException) {
                        if (!e.notJson) throw e
                        transport.markLegacy()
                        legacy.summary()
                    }
                }
            }
        }
    }

    fun authors(
        keyword: String?, order: String = "count", pageIndex: Int, pageSize: Int = 36,
        onResult: (Result<AuthorPage>) -> Unit
    ) {
        transport.async(onResult) {
            when {
                transport.isBridge -> {
                    // bridge 博主排序参数是 sort=count|recent，页码是 page
                    val params = mapOf(
                        "keyword" to keyword,
                        "sort" to if (order == "recent") "recent" else "count",
                        "page" to pageIndex.toString(), "pageSize" to pageSize.toString()
                    )
                    val page = ApiParser.parseAuthorPage(
                        transport.execute(transport.request("/api/authors", params).build())
                    )
                    val token = SessionStore.token(transport.appContext)
                    page.copy(
                        items = page.items.map { author ->
                            author.copy(
                                avatarUrl = MediaUrls.withAvatarVersion(
                                    MediaUrls.resolve(
                                        transport.baseUrl, author.avatarUrl, token, bridge = true
                                    ), transport.baseUrl
                                )
                            )
                        }
                    )
                }
                transport.isLegacy() -> legacy.authors(keyword)
                else -> {
                    try {
                        val params = mapOf(
                            "keyword" to keyword, "order" to order,
                            "pageIndex" to pageIndex.toString(),
                            "pageSize" to pageSize.toString()
                        )
                        ApiParser.parseAuthorPage(
                            transport.execute(transport.request("/api/video/feed/authors", params).build())
                        )
                    } catch (e: ApiException) {
                        if (!e.notJson) throw e
                        transport.markLegacy()
                        legacy.authors(keyword)
                    }
                }
            }
        }
    }

    /** bridge 风格分类列表（GET /api/categories）；直连/旧 bridge 不支持时返回失败，UI 隐藏 chips。 */
    fun categories(onResult: (Result<CategoriesResult>) -> Unit) {
        transport.async(onResult) {
            if (!transport.isBridge) throw ApiException("直连模式无风格分类接口")
            ApiParser.parseCategories(transport.execute(transport.request("/api/categories").build()))
        }
    }

    /** bridge 视频详情（GET /api/video/{id}）；直连模式没有对应接口，返回失败。 */
    fun videoDetail(videoId: String, onResult: (Result<FeedItem>) -> Unit) {
        transport.async(onResult) {
            if (!transport.isBridge) throw ApiException("直连模式无视频详情接口")
            val item = ApiParser.parseVideoDetail(
                transport.execute(transport.request("/api/video/$videoId").build())
            ) ?: throw ApiException("视频不存在")
            transport.resolveItem(item)
        }
    }
}
