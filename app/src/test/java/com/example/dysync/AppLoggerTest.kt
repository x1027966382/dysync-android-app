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
