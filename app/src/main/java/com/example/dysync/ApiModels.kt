package com.example.dysync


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
