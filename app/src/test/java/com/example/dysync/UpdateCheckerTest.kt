package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun parseTagVariants() {
        assertEquals("2.7.15" to 80, UpdateChecker.parseTag("v2.7.15-build80"))
        assertEquals("2.7.15" to null, UpdateChecker.parseTag("v2.7.15"))
        assertEquals("2.7.15" to null, UpdateChecker.parseTag("2.7.15"))
        assertNull(UpdateChecker.parseTag("latest"))
        assertNull(UpdateChecker.parseTag(""))
    }

    @Test
    fun versionCompare() {
        assertTrue(UpdateChecker.isNewer("2.7.16", "2.7.15"))
        assertTrue(UpdateChecker.isNewer("2.8.0", "2.7.15"))
        assertFalse(UpdateChecker.isNewer("2.7.15", "2.7.15"))
        assertFalse(UpdateChecker.isNewer("2.7.14", "2.7.15"))
        assertTrue(UpdateChecker.isNewer("2.7.15.1", "2.7.15"))
    }

    @Test
    fun silentCheckGate() {
        val now = 1_000_000_000L
        assertFalse(UpdateChecker.shouldSilentCheck(false, 0L, now))
        assertTrue(UpdateChecker.shouldSilentCheck(true, 0L, now))
        assertFalse(UpdateChecker.shouldSilentCheck(true, now - 1000, now))
        assertTrue(
            UpdateChecker.shouldSilentCheck(
                true, now - UpdateChecker.SILENT_INTERVAL_MS, now
            )
        )
    }

    @Test
    fun candidatesMirrorsPlusDirectFallback() {
        val apk = "https://github.com/x1027966382/dysync-android-app" +
            "/releases/download/v2.7.16-build81/DysyncApp-v2.7.16-build81.apk"
        val list = UpdateChecker.candidates(apk)
        assertEquals(UpdateChecker.MIRROR_PREFIXES.size + 1, list.size)
        // 镜像 = 前缀 + 官方直链；最后一条是直连兜底
        assertTrue(list.dropLast(1).all { it.url.endsWith(apk) && it.url != apk })
        assertEquals(apk, list.last().url)
        assertEquals("GitHub 直连", list.last().label)
    }

    @Test
    fun candidatesRejectForeignUrl() {
        assertTrue(UpdateChecker.candidates("https://evil.example.com/app.apk").isEmpty())
        assertTrue(
            UpdateChecker.candidates(
                "https://github.com/someone/else/releases/download/v1/app.apk"
            ).isEmpty()
        )
        assertTrue(
            UpdateChecker.candidates(
                "https://github.com/x1027966382/dysync-android-app/releases/download/v1/notes.txt"
            ).isEmpty()
        )
    }

    @Test
    fun rankProbesFastestFirstDropsFailures() {
        val a = UpdateChecker.Candidate("a", "https://a/x.apk")
        val b = UpdateChecker.Candidate("b", "https://b/x.apk")
        val c = UpdateChecker.Candidate("c", "https://c/x.apk")
        val ranked = UpdateChecker.rankProbes(
            listOf(
                UpdateChecker.ProbeResult(a, 300, true),
                UpdateChecker.ProbeResult(b, null, false),
                UpdateChecker.ProbeResult(c, 120, true),
            )
        )
        assertEquals(listOf(c, a), ranked)
        assertTrue(
            UpdateChecker.rankProbes(
                listOf(UpdateChecker.ProbeResult(b, null, false))
            ).isEmpty()
        )
    }

    @Test
    fun parseReleaseJsonPicksApkAsset() {
        val json = """
            {"tag_name":"v2.7.16-build81","name":"v2.7.16",
             "html_url":"https://github.com/x1027966382/dysync-android-app/releases/tag/v2.7.16-build81",
             "body":"修复若干问题\n第二行",
             "assets":[
               {"browser_download_url":"https://github.com/x1027966382/dysync-android-app/releases/download/v2.7.16-build81/notes.txt"},
               {"browser_download_url":"https://github.com/x1027966382/dysync-android-app/releases/download/v2.7.16-build81/DysyncApp-v2.7.16-build81.apk"}
             ]}
        """.trimIndent()
        val release = UpdateChecker.parseReleaseJson(json)!!
        assertEquals("2.7.16", release.version)
        assertEquals(81, release.build)
        assertTrue(release.apkUrl!!.endsWith("DysyncApp-v2.7.16-build81.apk"))
        assertTrue(release.notes.contains("第二行"))
        assertNull(UpdateChecker.parseReleaseJson("{}"))
        assertNull(UpdateChecker.parseReleaseJson("not json"))
    }

    @Test
    fun parseLatestRedirectBuildsApkUrl() {
        val release = UpdateChecker.parseLatestRedirect(
            "https://github.com/x1027966382/dysync-android-app/releases/tag/v2.7.16-build81"
        )!!
        assertEquals("2.7.16", release.version)
        assertEquals(
            "https://github.com/x1027966382/dysync-android-app" +
                "/releases/download/v2.7.16-build81/DysyncApp-v2.7.16-build81.apk",
            release.apkUrl
        )
        assertNull(UpdateChecker.parseLatestRedirect(null))
        assertNull(UpdateChecker.parseLatestRedirect("https://github.com/login"))
    }

    @Test
    fun parseLatestRedirectFromMirrorHost() {
        // 镜像转发 latest 页时 Location 可能落在镜像域名下，tag 照样解析，
        // APK 直链仍构造官方地址，不信任镜像给的下载地址
        val release = UpdateChecker.parseLatestRedirect(
            "https://gh-proxy.com/https://github.com/x1027966382/" +
                "dysync-android-app/releases/tag/v2.7.17-build87"
        )!!
        assertEquals("2.7.17", release.version)
        assertTrue(release.apkUrl!!.startsWith("https://github.com/"))
    }

    @Test
    fun routeLabelsProxyThenDirect() {
        assertEquals(listOf("代理", "直连"), UpdateChecker.routeLabels(true))
        assertEquals(listOf("直连"), UpdateChecker.routeLabels(false))
    }

    @Test
    fun mirrorCheckUrlsApiThenPage() {
        val urls = UpdateChecker.mirrorCheckUrls("https://gh-proxy.com/")
        assertEquals(
            "https://gh-proxy.com/https://api.github.com/repos/" +
                "x1027966382/dysync-android-app/releases/latest",
            urls[0]
        )
        assertEquals(
            "https://gh-proxy.com/https://github.com/" +
                "x1027966382/dysync-android-app/releases/latest",
            urls[1]
        )
    }

    @Test
    fun failureReasonNamesRateLimit() {
        assertTrue(
            UpdateChecker.failureReason(
                listOf("API HTTP 403", "重定向 HTTP 403", "镜像未连通")
            ).contains("限流")
        )
        assertTrue(
            UpdateChecker.failureReason(listOf("API HTTP 429")).contains("限流")
        )
        assertEquals("网络不可用", UpdateChecker.failureReason(emptyList()))
        assertEquals(
            "API 网络不可用；镜像未连通",
            UpdateChecker.failureReason(listOf("API 网络不可用", "镜像未连通"))
        )
    }
}
