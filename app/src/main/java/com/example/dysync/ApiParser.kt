package com.example.dysync

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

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
