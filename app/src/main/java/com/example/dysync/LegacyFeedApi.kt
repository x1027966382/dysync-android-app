package com.example.dysync

import org.json.JSONObject
import kotlin.random.Random

/**
 * 旧版服务端实现（POST /api/video/paged，结构第 2 步从 ApiClient 拆出）：
 * 顺序分页游标凑满可播放条目、随机抓页、summary/authors 降级聚合。
 * 状态（游标）随 ApiClient 单例存活，与拆分前一致。
 */
internal class LegacyFeedApi(private val transport: ApiTransport) {

    companion object {
        /** feed 页签 type -> 旧版 viedoType（服务端只支持单值，收藏只含默认收藏夹 2）。 */
        private val LEGACY_TYPE = mapOf(
            "favorite" to "1", "collect" to "2", "follow" to "3",
            "mix" to "6", "series" to "7"
        )
        private const val LEGACY_RAW_PAGE_SIZE = 60
        private const val LEGACY_MAX_FETCHES = 5
    }

    internal fun paged(
        pageIndex: Int, pageSize: Int,
        type: String? = null, title: String? = null, author: String? = null
    ): FeedPage {
        val json = JSONObject()
            .put("pageIndex", pageIndex)
            .put("pageSize", pageSize)
        LEGACY_TYPE[type]?.let { json.put("viedoType", it) }
        if (!title.isNullOrBlank()) json.put("title", title)
        if (!author.isNullOrBlank()) json.put("author", author)
        return ApiParser.parseLegacyPage(transport.execute(transport.jsonPost("/api/video/paged", json)))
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

    internal fun feed(
        type: String?, authorId: String?, authorName: String?, keyword: String?,
        order: String, seed: Int, pageIndex: Int, pageSize: Int
    ): FeedPage {
        // 旧版 paged 没有 authorId 过滤，按作者名过滤（名字从博主页/信息流条目带过来）
        val author = if (authorId.isNullOrBlank()) null else authorName
        if (order == "random") {
            return randomFeed(type, keyword, author, seed, pageIndex, pageSize)
        }
        val key = listOf(type, author, keyword).joinToString("|")
        val cursor = synchronized(legacyCursors) {
            if (pageIndex == 1) legacyCursors.remove(key)
            legacyCursors.getOrPut(key) { LegacyCursor() }
        }
        var fetches = 0
        while (cursor.buffer.size < pageSize && !cursor.exhausted && fetches < LEGACY_MAX_FETCHES) {
            val raw = paged(cursor.nextRawPage, LEGACY_RAW_PAGE_SIZE, type, keyword, author)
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
    internal fun randomFeed(
        type: String?, keyword: String?, author: String?,
        seed: Int, pageIndex: Int, pageSize: Int
    ): FeedPage {
        val probe = paged(1, 1, type, keyword, author)
        if (probe.total == 0) return FeedPage(emptyList(), 0, pageIndex, pageSize)
        val maxPage = (probe.total + LEGACY_RAW_PAGE_SIZE - 1) / LEGACY_RAW_PAGE_SIZE
        val random = Random(seed.toLong() * 31 + pageIndex)
        val collected = LinkedHashMap<String, FeedItem>()
        var fetches = 0
        while (collected.size < pageSize && fetches < LEGACY_MAX_FETCHES) {
            val page = if (maxPage == 1) 1 else random.nextInt(1, maxPage + 1)
            paged(page, LEGACY_RAW_PAGE_SIZE, type, keyword, author).items
                .forEach { collected[it.id] = it }
            fetches++
            if (maxPage == 1) break
        }
        val items = collected.values.shuffled(random).take(pageSize)
        return FeedPage(items, probe.total, pageIndex, pageSize)
    }

    internal fun summary(): FeedSummary {
        fun count(type: String?) = paged(1, 1, type).total
        return FeedSummary(
            total = count(null), favorite = count("favorite"), collect = count("collect"),
            follow = count("follow"), mix = count("mix"), series = count("series"),
            authors = 0
        )
    }

    internal fun authors(keyword: String?): AuthorPage {
        val items = mutableListOf<FeedItem>()
        for (page in 1..LEGACY_MAX_FETCHES) {
            val raw = paged(page, LEGACY_RAW_PAGE_SIZE, author = keyword)
            items.addAll(raw.items)
            if (page * LEGACY_RAW_PAGE_SIZE >= raw.total) break
        }
        val authors = ApiParser.aggregateAuthors(items)
        // 一次性返回全部聚合结果，total 与条数一致，上层不会再翻页
        return AuthorPage(authors, authors.size, 1, authors.size)
    }
}
