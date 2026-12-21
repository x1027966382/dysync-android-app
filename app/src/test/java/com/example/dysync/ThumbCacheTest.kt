package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbCacheTest {

    private fun entry(name: String, size: Long, access: Long) =
        ThumbCachePolicy.Entry(name, size, access)

    @Test
    fun evictionNoopUnderCaps() {
        val entries = listOf(entry("a.jpg", 100, 1), entry("b.jpg", 100, 2))
        assertTrue(ThumbCachePolicy.evictionCandidates(entries, 1000, 10).isEmpty())
    }

    @Test
    fun evictionByBytesOldestFirst() {
        val entries = listOf(
            entry("new.jpg", 600, 30),
            entry("old.jpg", 600, 10),
            entry("mid.jpg", 600, 20)
        )
        // 总 1800 > 1000：删最旧两张后剩 600
        assertEquals(
            listOf("old.jpg", "mid.jpg"),
            ThumbCachePolicy.evictionCandidates(entries, 1000, 10)
        )
    }

    @Test
    fun evictionByCountOldestFirst() {
        val entries = (1..5).map { entry("$it.jpg", 10, it.toLong()) }
        assertEquals(
            listOf("1.jpg", "2.jpg", "3.jpg"),
            ThumbCachePolicy.evictionCandidates(entries, Long.MAX_VALUE, 2)
        )
    }

    @Test
    fun evictionStopsAsSoonAsUnderBothCaps() {
        val entries = listOf(
            entry("a.jpg", 900, 1),
            entry("b.jpg", 900, 2),
            entry("c.jpg", 100, 3)
        )
        // 删 a 后 1000 字节 / 2 张，刚好达标，不多删
        assertEquals(
            listOf("a.jpg"),
            ThumbCachePolicy.evictionCandidates(entries, 1000, 2)
        )
    }

    @Test
    fun cooldownEscalatesAndCaps() {
        assertEquals(10 * 60_000L, ThumbCachePolicy.cooldownMs(1))
        assertEquals(60 * 60_000L, ThumbCachePolicy.cooldownMs(2))
        assertEquals(6 * 60 * 60_000L, ThumbCachePolicy.cooldownMs(3))
        assertEquals(6 * 60 * 60_000L, ThumbCachePolicy.cooldownMs(99))
    }

    @Test
    fun shouldRetryRespectsCooldown() {
        val now = 10_000_000L
        assertTrue(ThumbCachePolicy.shouldRetry(null, now))
        val failed = ThumbCachePolicy.Failure(1, now)
        assertFalse(ThumbCachePolicy.shouldRetry(failed, now + 9 * 60_000L))
        assertTrue(ThumbCachePolicy.shouldRetry(failed, now + 10 * 60_000L))
        val failedTwice = ThumbCachePolicy.Failure(2, now)
        assertFalse(ThumbCachePolicy.shouldRetry(failedTwice, now + 59 * 60_000L))
        assertTrue(ThumbCachePolicy.shouldRetry(failedTwice, now + 60 * 60_000L))
    }

    @Test
    fun failureCodecRoundTripAndGarbage() {
        val map = mapOf(
            "123" to ThumbCachePolicy.Failure(2, 456L),
            "789" to ThumbCachePolicy.Failure(1, 100L)
        )
        assertEquals(map, ThumbCachePolicy.decodeFailures(ThumbCachePolicy.encodeFailures(map)))
        assertTrue(ThumbCachePolicy.decodeFailures("").isEmpty())
        assertTrue(ThumbCachePolicy.decodeFailures("garbage;;x:y:z").isEmpty())
    }

    @Test
    fun fileNameSanitized() {
        assertEquals("123.jpg", ThumbCachePolicy.fileName("123"))
        assertEquals("a_b_c.jpg", ThumbCachePolicy.fileName("a/b.c"))
    }
}
