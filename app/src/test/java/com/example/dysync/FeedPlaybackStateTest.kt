package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedPlaybackStateTest {
    @Test fun swapAlternatesPlayers() {
        val s = FeedPlaybackState()
        assertEquals(0, s.currentPlayerIndex); assertEquals(1, s.preloadPlayerIndex)
        s.swapToPreload()
        assertEquals(1, s.currentPlayerIndex); assertEquals(0, s.preloadPlayerIndex)
        s.swapToPreload(); assertEquals(0, s.currentPlayerIndex)
    }
    @Test fun moveAndReset() {
        val s = FeedPlaybackState()
        s.userPaused = true; s.moveTo(5)
        assertEquals(5, s.currentPosition); assertFalse(s.userPaused)
        s.nextRandomPosition = 9; s.errorRetryId = "x"; s.resetForNewFeed()
        assertEquals(-1, s.currentPosition); assertEquals(-1, s.nextRandomPosition)
        assertEquals(null, s.errorRetryId)
    }
    @Test fun preloadPolicyTargets() {
        val p = PreloadPolicy()
        assertEquals(3, p.targetPosition(PlaybackMode.SEQUENTIAL, 2, 10, -1))
        // 2.7.11 起方向端到头回退另一侧：末条前进预载回退上一条；只有一条则无可预载
        assertEquals(8, p.targetPosition(PlaybackMode.SEQUENTIAL, 9, 10, -1))
        assertEquals(-1, p.targetPosition(PlaybackMode.SEQUENTIAL, 0, 1, -1))
        assertEquals(7, p.targetPosition(PlaybackMode.RANDOM, 2, 10, 7))
        assertEquals(-1, p.targetPosition(PlaybackMode.RANDOM, 2, 10, 2))
        assertEquals(-1, p.targetPosition(PlaybackMode.LOOP, 2, 10, 3))
        assertFalse(PreloadPolicy(enabled = false).shouldPreload(PlaybackMode.SEQUENTIAL))
        assertTrue(p.shouldPreload(PlaybackMode.RANDOM))
    }
    @Test fun preloadFollowsSwipeDirection() {
        val p = PreloadPolicy()
        // 回看方向预载上一条，前进方向预载下一条，端到头回退另一侧
        assertEquals(1, p.targetPosition(PlaybackMode.SEQUENTIAL, 2, 10, -1, -1))
        assertEquals(3, p.targetPosition(PlaybackMode.SEQUENTIAL, 2, 10, -1, 1))
        assertEquals(1, p.targetPosition(PlaybackMode.SEQUENTIAL, 0, 10, -1, -1))
        assertEquals(8, p.targetPosition(PlaybackMode.SEQUENTIAL, 9, 10, -1, 1))
        val s = FeedPlaybackState()
        s.noteMove(3, 2); assertEquals(-1, s.lastDirection)
        s.noteMove(2, 5); assertEquals(1, s.lastDirection)
        s.noteMove(-1, 0); assertEquals(1, s.lastDirection)
    }
    @Test fun preloadDelayClamped() {
        assertEquals(0L, PreloadPolicy.fromPrefs(true, -5).delayMs)
        assertEquals(10_000L, PreloadPolicy.fromPrefs(true, 99_999).delayMs)
    }
    /** 返回上一条/上两条恢复路径：快照栈逐层弹出位置与进度不串层。 */
    @Test fun backRestorePreviousLayers() {
        fun snap(pos: Int, ms: Long) = FeedStateSnapshot(
            null, null, null, "a$pos", "n", null, 1, emptyList(), 2, 100, 20, pos, ms, false, 0
        )
        val stack = FeedStateStack()
        stack.push(snap(3, 3000)); stack.push(snap(8, 8000))
        val top = stack.pop()!!; assertEquals(8, top.currentPosition); assertEquals(8000L, top.playbackPositionMs)
        val prev = stack.pop()!!; assertEquals(3, prev.currentPosition); assertEquals(3000L, prev.playbackPositionMs)
        assertTrue(stack.isEmpty)
    }
}
