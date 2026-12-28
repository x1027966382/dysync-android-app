package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApiParserTest {

    @Test
    fun parseLogin_extractsTokenAndUser() {
        val body = """{"code":0,"data":{"token":"abc.def","expires":"2027-01-01","userName":"douyin"},"message":"ok"}"""
        val (token, user) = ApiParser.parseLogin(body)
        assertEquals("abc.def", token)
        assertEquals("douyin", user)
    }

    @Test
    fun parseEnvelope_businessFailureThrowsWithMessage() {
        val body = """{"code":-1,"data":null,"message":"用户名或密码错误"}"""
        try {
            ApiParser.parseEnvelope(body)
            fail("应抛出 ApiException")
        } catch (e: ApiException) {
            assertEquals("用户名或密码错误", e.message)
            assertFalse(e.unauthorized)
        }
    }

    @Test
    fun parseFeedPage_parsesItemsAndPaging() {
        val body = """
            {"code":0,"message":"","data":{"total":42,"pageIndex":2,"pageSize":20,"data":[
              {"id":"7312345678901234567","title":"标题一","author":"博主A","authorId":"1001",
               "type":"favorite","typeName":"喜欢","createTime":"2026-12-01T10:00:00",
               "syncTime":"2026-12-02T10:00:00","resolution":"1080x1920","fileSize":12345678,
               "isImagePost":false},
              {"id":"7312345678901234568","title":"","author":"博主B","authorId":"1002",
               "type":"","typeName":"视频","createTime":"","syncTime":"","resolution":"",
               "fileSize":0,"isImagePost":true},
              {"id":"","title":"无 id 应被过滤"}
            ]}}
        """.trimIndent()
        val page = ApiParser.parseFeedPage(body)
        assertEquals(42, page.total)
        assertEquals(2, page.pageIndex)
        assertEquals(20, page.pageSize)
        assertEquals(2, page.items.size)
        val first = page.items[0]
        assertEquals("7312345678901234567", first.id)
        assertEquals("博主A", first.author)
        assertEquals("喜欢", first.typeName)
        assertEquals(12345678L, first.fileSize)
        assertFalse(first.isImagePost)
        assertTrue(page.items[1].isImagePost)
    }

    @Test
    fun parseFeedPage_emptyData() {
        val page = ApiParser.parseFeedPage("""{"code":0,"data":{"data":[],"total":0,"pageIndex":1,"pageSize":20}}""")
        assertTrue(page.items.isEmpty())
        assertEquals(0, page.total)
    }

    @Test
    fun parseAuthorPage_parsesAuthors() {
        val body = """
            {"code":0,"data":{"total":2,"pageIndex":1,"pageSize":36,"data":[
              {"authorId":"1001","name":"博主A","count":128,
               "latestSyncTime":"2026-12-19T08:00:00","sampleVideoId":"7312"},
              {"authorId":"1002","name":"博主B","count":3,
               "latestSyncTime":"","sampleVideoId":""}
            ]}}
        """.trimIndent()
        val page = ApiParser.parseAuthorPage(body)
        assertEquals(2, page.total)
        assertEquals("博主A", page.items[0].name)
        assertEquals(128, page.items[0].count)
        assertEquals("7312", page.items[0].sampleVideoId)
    }

    @Test
    fun parseLogin_rootTokenLegacyServer() {
        // 旧版服务端：token 在根上，没有 data.userName
        val body = """{"code":0,"token":"legacy.jwt","expires":604800000}"""
        val (token, user) = ApiParser.parseLogin(body, fallbackUserName = "douyin")
        assertEquals("legacy.jwt", token)
        assertEquals("douyin", user)
    }

    @Test
    fun parseLogin_dataAsStringToken() {
        val (token, user) = ApiParser.parseLogin(
            """{"code":0,"data":"plain-token"}""", fallbackUserName = "douyin"
        )
        assertEquals("plain-token", token)
        assertEquals("douyin", user)
    }

    @Test
    fun parseLogin_wrongPasswordThrowsServerMessage() {
        try {
            ApiParser.parseLogin("""{"code":-1,"data":null,"message":"用户名或密码不正确"}""")
            fail("应抛出 ApiException")
        } catch (e: ApiException) {
            assertEquals("用户名或密码不正确", e.message)
        }
    }

    @Test
    fun parseLegacyPage_mapsEntitiesAndFiltersNonMp4() {
        val body = """
            {"code":0,"message":"","data":{"total":3,"pageIndex":1,"pageSize":60,"data":[
              {"id":"111","videoTitle":"喜欢的视频","author":"博主A","authorId":"1001",
               "videoCoverUrl":"https://cdn.example.com/cover.jpg",
               "authorAvatarUrl":"https://cdn.example.com/avatar.jpg",
               "videoSavePath":"/app/favorite/a.mp4","fileSize":999,
               "resolution":"1080x1920","viedoType":1,
               "createTime":"2026-12-01T10:00:00","syncTime":"2026-12-02T10:00:00"},
              {"id":"222","videoTitle":"只有图片","author":"博主B","authorId":"1002",
               "videoSavePath":"/app/images/b.jpg","viedoType":2},
              {"id":"333","videoTitle":"还没下载","author":"博主A","authorId":"1001",
               "videoSavePath":"","viedoType":3}
            ]}}
        """.trimIndent()
        val page = ApiParser.parseLegacyPage(body)
        assertEquals(3, page.total)
        assertEquals(1, page.items.size)
        val item = page.items[0]
        assertEquals("111", item.id)
        assertEquals("喜欢的视频", item.title)
        assertEquals("favorite", item.type)
        assertEquals("喜欢", item.typeName)
        assertEquals("https://cdn.example.com/cover.jpg", item.coverUrl)
        assertEquals("https://cdn.example.com/avatar.jpg", item.avatarUrl)
    }

    @Test
    fun aggregateAuthors_groupsByAuthorId() {
        fun item(id: String, authorId: String, author: String) = FeedItem(
            id = id, title = "", author = author, authorId = authorId,
            type = "", typeName = "", createTime = "", syncTime = "2026-12-0${id}T00:00:00",
            resolution = "", fileSize = 0, isImagePost = false,
            avatarUrl = "https://cdn.example.com/$authorId.jpg"
        )
        val authors = ApiParser.aggregateAuthors(
            listOf(item("1", "1001", "博主A"), item("2", "1001", "博主A"), item("3", "1002", "博主B"))
        )
        assertEquals(2, authors.size)
        assertEquals("1001", authors[0].authorId)
        assertEquals(2, authors[0].count)
        assertEquals("1", authors[0].sampleVideoId)
        assertEquals("https://cdn.example.com/1001.jpg", authors[0].avatarUrl)
    }

    @Test
    fun htmlResponse_detectedAsNotJson() {
        val html = "<!DOCTYPE html><html><head><title>抖小云</title></head><body></body></html>"
        assertTrue(ApiParser.isHtml(html))
        assertFalse(ApiParser.isHtml("""{"code":0,"data":{}}"""))
        try {
            ApiParser.parseFeedPage(html)
            fail("应抛出 ApiException")
        } catch (e: ApiException) {
            assertTrue(e.notJson)
            assertFalse(e.unauthorized)
        }
    }

    // ---------- dysync-bridge ----------

    @Test
    fun isBridgeHealth_recognizesBridgeOnly() {
        assertTrue(
            ApiParser.isBridgeHealth(
                """{"code":0,"data":{"status":"ok","version":"0.1.0","upstream":"ok","totalVideos":55974}}"""
            )
        )
        // 瘦身响应：只回 status=ok + version（信封内/顶层均可）也认 bridge
        assertTrue(
            ApiParser.isBridgeHealth(
                """{"code":0,"data":{"status":"ok","version":"0.2.0"}}"""
            )
        )
        assertTrue(ApiParser.isBridgeHealth("""{"status":"ok","version":"0.2.0"}"""))
        // 直连抖小云旧版：health 路径回 SPA 网页
        assertFalse(ApiParser.isBridgeHealth("<!DOCTYPE html><html></html>"))
        // 其它服务的健康检查（只有 status、无 bridge 标识字段）不误判
        assertFalse(ApiParser.isBridgeHealth("""{"code":0,"data":{"status":"ok"}}"""))
        assertFalse(ApiParser.isBridgeHealth("""{"code":404,"message":"not found"}"""))
        assertFalse(ApiParser.isBridgeHealth("not json"))
    }

    @Test
    fun bridgeHealthTotalVideos_extractsCountForTestConnection() {
        assertEquals(
            55972L,
            ApiParser.bridgeHealthTotalVideos(
                """{"code":0,"data":{"status":"ok","version":"0.1.0","upstream":"ok","totalVideos":55972}}"""
            )
        )
        // 瘦身响应是 bridge 但不带总量：总量 null（设置页不展示条数、不算失败）
        assertNull(
            ApiParser.bridgeHealthTotalVideos(
                """{"code":0,"data":{"status":"ok","version":"0.2.0"}}"""
            )
        )
        // 非 bridge 一律 null
        assertNull(ApiParser.bridgeHealthTotalVideos("<!DOCTYPE html><html></html>"))
        assertNull(ApiParser.bridgeHealthTotalVideos("""{"code":404,"message":"not found"}"""))
        assertNull(ApiParser.bridgeHealthTotalVideos("""{"code":0,"data":{"status":"ok"}}"""))
    }

    @Test
    fun parseBridgeFeedPage_itemsRelativeUrlsAndNumericTimes() {
        val body = """
            {"code":0,"data":{"items":[
              {"id":"2102552555455557632","awemeId":null,"title":"标题","authorId":"u1",
               "author":"博主A","type":"custom","typeName":"收藏夹","typeCode":5,
               "cateId":"cate9","cateName":"美食收藏","category":"美食","tags":["美食","探店"],
               "coverUrl":"/api/video/2102552555455557632/cover",
               "avatarUrl":"/api/video/2102552555455557632/avatar",
               "playUrl":"/api/video/2102552555455557632/play",
               "fileSize":12345678,"fileHash":null,"resolution":"1080x1920",
               "durationMs":null,"width":null,"height":null,
               "createTime":1735689600000,"syncTime":1735776000000,"playable":true},
              {"id":"2","title":"无收藏夹","authorId":"u2","author":"博主B",
               "type":"follow","typeName":"关注","cateId":null,"cateName":null,"tags":[],
               "coverUrl":"/api/video/2/cover","avatarUrl":"/api/video/2/avatar",
               "playUrl":"/api/video/2/play","fileSize":1,"resolution":"",
               "createTime":0,"syncTime":0,"playable":true}
            ],"data":[],"total":955,"page":3,"pageIndex":3,"pageSize":20,"hasMore":true}}
        """.trimIndent()
        val page = ApiParser.parseFeedPage(body)
        assertEquals(955, page.total)
        assertEquals(3, page.pageIndex)
        assertEquals(2, page.items.size)
        val first = page.items[0]
        assertEquals("custom", first.type)
        assertEquals("cate9", first.cateId)
        assertEquals("美食收藏", first.cateName)
        assertEquals("美食", first.category)
        assertEquals(listOf("美食", "探店"), first.tags)
        assertEquals("/api/video/2102552555455557632/play", first.playUrl)
        assertEquals("1735689600000", first.createTime)
        assertEquals(0L, first.durationMs)
        // JSON null 洗成空串而不是 "null"
        assertEquals("", page.items[1].cateId)
        assertEquals("", page.items[1].cateName)
        assertEquals("", page.items[1].category)
        assertEquals("", page.items[1].createTime)
    }

    @Test
    fun parseBridgeSummary_customCollectAndCollections() {
        val body = """{"code":0,"data":{"total":55974,"favorite":100,"collect":200,
            "follow":55019,"customCollect":955,"mix":10,"series":5,"authors":321,
            "collections":[
              {"id":"c1","name":"美食","type":5,"coverUrl":"","count":800},
              {"id":"m1","name":"某合集","type":6,"coverUrl":"","count":10}
            ]}}"""
        val s = ApiParser.parseSummary(body)
        assertEquals(55974, s.total)
        assertEquals(955, s.customCollect)
        assertEquals(321, s.authors)
        assertEquals(2, s.collections.size)
        assertEquals("美食", s.collections[0].name)
        assertEquals(5, s.collections[0].type)
        assertEquals(800, s.collections[0].count)
    }

    @Test
    fun parseBridgeAuthorPage_itemsAndNumericSyncTime() {
        val body = """{"code":0,"data":{"items":[
            {"authorId":"u1","name":"博主A","avatarUrl":"/api/video/9/avatar",
             "count":128,"latestSyncTime":1735776000000,"sampleVideoId":"9"}
            ],"data":[],"total":1,"page":1,"pageSize":36,"hasMore":false}}"""
        val page = ApiParser.parseAuthorPage(body)
        assertEquals(1, page.total)
        assertEquals(128, page.items[0].count)
        assertEquals("/api/video/9/avatar", page.items[0].avatarUrl)
        assertEquals("1735776000000", page.items[0].latestSyncTime)
    }

    @Test
    fun parseBridgeVideoDetail_singleObject() {
        val body = """{"code":0,"data":{"id":"42","title":"详情","authorId":"u1",
            "author":"博主A","type":"collect","typeName":"收藏","cateId":null,
            "cateName":null,"tags":["日常"],"coverUrl":"/api/video/42/cover",
            "avatarUrl":"/api/video/42/avatar","playUrl":"/api/video/42/play",
            "fileSize":999,"resolution":"720x1280","durationMs":15000,
            "width":720,"height":1280,"createTime":1735689600000,
            "syncTime":1735689600000,"playable":true}}"""
        val item = ApiParser.parseVideoDetail(body)
        assertEquals("42", item?.id)
        assertEquals(15000L, item?.durationMs)
        assertEquals(720, item?.width)
        assertEquals(listOf("日常"), item?.tags)
    }

    @Test
    fun mediaUrls_bridgeAppendsTokenDirectDoesNot() {
        val base = "http://192.168.5.9:10202"
        assertEquals(
            "$base/api/video/1/play?token=abc.def",
            MediaUrls.resolve(base, "/api/video/1/play", "abc.def", bridge = true)
        )
        assertEquals(
            "$base/api/video/1/play",
            MediaUrls.resolve(base, "/api/video/1/play", "abc.def", bridge = false)
        )
        // 第三方 CDN 地址不带 token，避免泄露
        assertEquals(
            "https://cdn.example.com/cover.jpg",
            MediaUrls.resolve(base, "https://cdn.example.com/cover.jpg", "abc", bridge = true)
        )
        // userinfo 绕过：前缀相同但实际主机是 evil.com，绝不能带 token
        assertEquals(
            "http://192.168.5.9:10202@evil.com/play",
            MediaUrls.resolve(base, "http://192.168.5.9:10202@evil.com/play", "abc", bridge = true)
        )
        assertEquals(
            "http://192.168.5.9:10202@evil.com/avatar",
            MediaUrls.withAvatarVersion("http://192.168.5.9:10202@evil.com/avatar", base)
        )
        // 默认端口等价：https 无端口与 :443 同源
        assertEquals(true, MediaUrls.sameOrigin("https://nas.example.com", "https://nas.example.com:443/x"))
        assertEquals(false, MediaUrls.sameOrigin(base, "http://192.168.5.9:9999/x"))
        // query 里有未编码字符也不误判异源；userinfo 绕过带脏 query 仍识破
        assertEquals(true, MediaUrls.sameOrigin(base, "$base/avatar?name=中文 头像"))
        assertEquals(false, MediaUrls.sameOrigin(base, "http://192.168.5.9:10202@evil.com/avatar?name=中文 头像"))
        // 已有 token 不重复拼；空地址保持空
        assertEquals(
            "$base/api/video/1/play?token=old",
            MediaUrls.resolve(base, "/api/video/1/play?token=old", "abc", bridge = true)
        )
        assertEquals("", MediaUrls.resolve(base, "", "abc", bridge = true))
        assertEquals("", MediaUrls.resolve(base, "null", "abc", bridge = true))
        // 头像版本参数：绕开 bridge 旧版坏缓存；只动本服务器 /avatar 地址
        assertEquals(
            "http://192.168.5.9:10202/api/video/1/avatar?token=abc.def&v=2",
            MediaUrls.withAvatarVersion(
                "http://192.168.5.9:10202/api/video/1/avatar?token=abc.def", base
            )
        )
        assertEquals(
            "https://cdn.example.com/avatar.jpg",
            MediaUrls.withAvatarVersion("https://cdn.example.com/avatar.jpg", base)
        )
        assertEquals(
            "http://192.168.5.9:10202/api/video/1/cover?token=abc.def",
            MediaUrls.withAvatarVersion(
                "http://192.168.5.9:10202/api/video/1/cover?token=abc.def", base
            )
        )
    }

    @Test
    fun serverMode_storageRoundTripDefaultsDirect() {
        assertEquals(ServerMode.BRIDGE, ServerMode.fromStorage("bridge"))
        assertEquals(ServerMode.DIRECT, ServerMode.fromStorage("direct"))
        assertEquals(ServerMode.DIRECT, ServerMode.fromStorage(null))
        assertEquals(ServerMode.DIRECT, ServerMode.fromStorage("unknown"))
    }

    @Test
    fun parseSummary_parsesCounts() {
        val body = """{"code":0,"data":{"accounts":[{"id":"1","name":"主账号"}],
            "total":1000,"favorite":300,"collect":200,"follow":400,"mix":50,"series":10,"authors":88}}"""
        val s = ApiParser.parseSummary(body)
        assertEquals(1000, s.total)
        assertEquals(300, s.favorite)
        assertEquals(88, s.authors)
    }

    @Test
    fun parseCategories_itemsTotalCategorized() {
        val body = """{"code":0,"data":{"items":[
            {"name":"舞蹈","count":1200},{"name":"美食","count":800},
            {"name":"","count":5},{"name":null,"count":3}],
            "total":55974,"categorized":40000}}"""
        val result = ApiParser.parseCategories(body)
        assertEquals(55974, result.total)
        assertEquals(40000, result.categorized)
        // 空名/null 名条目被过滤
        assertEquals(2, result.items.size)
        assertEquals("舞蹈", result.items[0].name)
        assertEquals(1200, result.items[0].count)
        // 空 data 不崩
        val empty = ApiParser.parseCategories("""{"code":0,"data":null}""")
        assertEquals(0, empty.items.size)
        assertEquals(0, empty.total)
    }
}
