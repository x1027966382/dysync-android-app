package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLoggerTest {

    @Test
    fun ringBufferKeepsOnlyLatest() {
        val buffer = LogRingBuffer(capacity = 3)
        repeat(5) { buffer.add("entry-$it") }
        assertEquals(3, buffer.size())
        assertEquals(listOf("entry-2", "entry-3", "entry-4"), buffer.snapshot())
        buffer.clear()
        assertEquals(0, buffer.size())
    }

    @Test
    fun redactBearerAndAuthorization() {
        val out = LogCore.redact("Authorization: Bearer abc.def.ghi token=secret123")
        assertFalse(out.contains("abc.def.ghi"))
        assertFalse(out.contains("secret123"))
        assertTrue(out.contains("***"))
    }

    @Test
    fun redactJsonPasswordAndToken() {
        val out = LogCore.redact("""{"username":"douyin","password":"douyin2026","token":"xyz"}""")
        assertFalse(out.contains("douyin2026"))
        assertFalse(out.contains("\"xyz\""))
        assertTrue(out.contains("\"douyin\""))
    }

    @Test
    fun redactJwt() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturepart"
        val out = LogCore.redact("token is $jwt ok")
        assertFalse(out.contains(jwt))
        assertTrue(out.contains("***jwt***"))
    }

    @Test
    fun redactSecretKeyVariants() {
        val out = LogCore.redact(
            "accessToken=aaa111 api_key=bbb222 apiKey=ccc333 X-Api-Key: ddd444 " +
                "refreshToken=eee555 client_secret=fff666 cookie=session=ggg777; theme=dark " +
                "author=博主A videoId=12345"
        )
        listOf("aaa111", "bbb222", "ccc333", "ddd444", "eee555", "fff666", "ggg777")
            .forEach { assertFalse("未脱敏: $it in $out", out.contains(it)) }
        // 非密钥字段不误伤
        assertTrue(out.contains("author=博主A"))
        assertTrue(out.contains("videoId=12345"))
        // JSON 变体键名
        val json = LogCore.redact(
            """{"accessToken":"h1","api_key":"h2","cookie":"h3","username":"douyin"}"""
        )
        listOf("\"h1\"", "\"h2\"", "\"h3\"").forEach { assertFalse(json.contains(it)) }
        assertTrue(json.contains("\"douyin\""))
        // Cookie 头整行盖掉
        val header = LogCore.redact("Cookie: session=zzz999; other=yyy888")
        assertFalse(header.contains("zzz999"))
        assertFalse(header.contains("yyy888"))
    }

    @Test
    fun truncateForClipboardKeepsHeadAndTail() {
        val text = "HEADER\n" + (1..5000).joinToString("\n") { "line-$it" }
        val out = LogCore.truncateForClipboard(text, maxChars = 1000)
        assertTrue(out.length <= 1000)
        assertTrue(out.startsWith("HEADER"))
        assertTrue(out.endsWith("line-5000"))
        assertTrue(out.contains("中间已省略"))
        // 未超限原样返回
        assertEquals("short", LogCore.truncateForClipboard("short", maxChars = 1000))
    }

    @Test
    fun userAgentFormat() {
        assertEquals("DysyncApp/2.7.15 (Android)", AppUserAgent.format("2.7.15"))
        assertEquals("DysyncApp (Android)", AppUserAgent.format(null))
        assertEquals("DysyncApp (Android)", AppUserAgent.format("  "))
    }

    @Test
    fun maskTokenKeepsOnlyPrefix() {
        assertEquals("(无)", LogCore.maskToken(null))
        assertEquals("(无)", LogCore.maskToken(""))
        val masked = LogCore.maskToken("abcdefghij")
        assertTrue(masked.startsWith("abcd***"))
        assertFalse(masked.contains("efghij"))
    }

    @Test
    fun rotationKeepsTailAlignedToLine() {
        val content = (1..100).joinToString("\n") { "line-$it" } + "\n"
        val tail = LogCore.tailForRotation(content, keepBytes = 100)
        assertTrue(tail.toByteArray(Charsets.UTF_8).size <= 100)
        assertTrue(tail.startsWith("line-"))
        assertTrue(tail.endsWith("line-100\n"))
        // 未超上限时原样返回
        assertEquals("short", LogCore.tailForRotation("short", keepBytes = 100))
    }

    @Test
    fun formatEntryRedactsMessage() {
        val entry = LogCore.formatEntry("12-21 10:00:00.000", "I", "Auth", "password=hunter2")
        assertTrue(entry.startsWith("12-21 10:00:00.000 I/Auth: "))
        assertFalse(entry.contains("hunter2"))
    }

    @Test
    fun asyncLogFlushMakesEntriesVisible() {
        val marker = "async-flush-marker-${System.nanoTime()}"
        AppLogger.i("Test", marker)
        AppLogger.flushPending()
        assertTrue(AppLogger.dump().contains(marker))
    }
}
