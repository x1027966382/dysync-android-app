package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun parseSummary_parsesCounts() {
        val body = """{"code":0,"data":{"accounts":[{"id":"1","name":"主账号"}],
            "total":1000,"favorite":300,"collect":200,"follow":400,"mix":50,"series":10,"authors":88}}"""
        val s = ApiParser.parseSummary(body)
        assertEquals(1000, s.total)
        assertEquals(300, s.favorite)
        assertEquals(88, s.authors)
    }
}
