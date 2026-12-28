package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PlaybackLogicTest {

    @Test
    fun boostRestoresSelectedSpeed() {
        val state = SpeedState()
        assertEquals(1.0f, state.effectiveSpeed)
        assertTrue(state.startBoost())
        assertEquals(2.0f, state.effectiveSpeed)
        assertFalse(state.startBoost()) // 重复开始不重复触发
        assertTrue(state.endBoost())
        assertEquals(1.0f, state.effectiveSpeed)
        assertFalse(state.endBoost())
    }

    @Test
    fun cycleDuringBoostKeepsBoostUntilRelease() {
        val state = SpeedState()
        state.cycle() // 1.25
        state.startBoost()
        assertEquals(2.0f, state.effectiveSpeed)
        state.cycle() // 选定 1.5，加速中实际速度仍是 2.0
        assertEquals(1.5f, state.selectedSpeed)
        assertEquals(2.0f, state.effectiveSpeed)
        state.endBoost()
        assertEquals(1.5f, state.effectiveSpeed) // 松手恢复到新选定倍速
    }

    @Test
    fun cycleWrapsAround() {
        val state = SpeedState()
        repeat(4) { state.cycle() }
        assertEquals(1.0f, state.selectedSpeed)
        assertEquals("1.0x", state.label())
    }

    @Test
    fun modeCycleAndStorage() {
        assertEquals(PlaybackMode.RANDOM, PlaybackMode.LOOP.next())
        assertEquals(PlaybackMode.SEQUENTIAL, PlaybackMode.RANDOM.next())
        assertEquals(PlaybackMode.LOOP, PlaybackMode.SEQUENTIAL.next())
        assertEquals(PlaybackMode.RANDOM, PlaybackMode.fromStorage("random"))
        assertEquals(PlaybackMode.LOOP, PlaybackMode.fromStorage(null))
        assertEquals(PlaybackMode.LOOP, PlaybackMode.fromStorage("bogus"))
    }

    @Test
    fun loopAndSequentialNextPosition() {
        assertNull(PlaybackModeLogic.nextPosition(PlaybackMode.LOOP, 0, 10))
        assertEquals(1, PlaybackModeLogic.nextPosition(PlaybackMode.SEQUENTIAL, 0, 10))
        assertNull(PlaybackModeLogic.nextPosition(PlaybackMode.SEQUENTIAL, 9, 10))
        assertNull(PlaybackModeLogic.nextPosition(PlaybackMode.RANDOM, 0, 1))
        assertNull(PlaybackModeLogic.nextPosition(PlaybackMode.RANDOM, 0, 0))
    }

    @Test
    fun randomNeverRepeatsCurrent() {
        val random = Random(42)
        repeat(200) {
            val target = PlaybackModeLogic.nextPosition(PlaybackMode.RANDOM, 3, 10, random)
            assertTrue(target != null && target in 0 until 10 && target != 3)
        }
        // 只有两条时必然跳到另一条
        assertEquals(1, PlaybackModeLogic.nextPosition(PlaybackMode.RANDOM, 0, 2, Random(1)))
        assertEquals(0, PlaybackModeLogic.nextPosition(PlaybackMode.RANDOM, 1, 2, Random(1)))
    }

    @Test
    fun endedActionsPerMode() {
        // 循环：永远重播当前
        assertEquals(
            EndedAction.Replay,
            PlaybackModeLogic.onEnded(PlaybackMode.LOOP, 3, 10, hasMore = true)
        )
        // 顺序：下一条 / 末尾加载下一页 / 真末尾停住
        assertEquals(
            EndedAction.GoTo(4),
            PlaybackModeLogic.onEnded(PlaybackMode.SEQUENTIAL, 3, 10, hasMore = true)
        )
        assertEquals(
            EndedAction.LoadMoreThenNext,
            PlaybackModeLogic.onEnded(PlaybackMode.SEQUENTIAL, 9, 10, hasMore = true)
        )
        assertEquals(
            EndedAction.Stop,
            PlaybackModeLogic.onEnded(PlaybackMode.SEQUENTIAL, 9, 10, hasMore = false)
        )
        // 随机：跳到非当前条；只有一条且无更多时重播，有更多时先加载
        val random = Random(7)
        repeat(100) {
            val action = PlaybackModeLogic.onEnded(
                PlaybackMode.RANDOM, 3, 10, hasMore = false, random = random
            )
            assertTrue(action is EndedAction.GoTo && action.position != 3)
        }
        assertEquals(
            EndedAction.Replay,
            PlaybackModeLogic.onEnded(PlaybackMode.RANDOM, 0, 1, hasMore = false)
        )
        assertEquals(
            EndedAction.LoadMoreThenNext,
            PlaybackModeLogic.onEnded(PlaybackMode.RANDOM, 0, 1, hasMore = true)
        )
        // 异常输入停住
        assertEquals(
            EndedAction.Stop,
            PlaybackModeLogic.onEnded(PlaybackMode.SEQUENTIAL, 0, 0, hasMore = true)
        )
        assertEquals(
            EndedAction.Stop,
            PlaybackModeLogic.onEnded(PlaybackMode.RANDOM, 5, 3, hasMore = true)
        )
    }

    @Test
    fun randomSwipeTarget() {
        val random = Random(3)
        repeat(100) {
            val target = PlaybackModeLogic.randomSwipeTarget(2, 20, random)
            assertTrue(target != null && target in 0 until 20 && target != 2)
        }
        // 列表太小走正常相邻切换
        assertNull(PlaybackModeLogic.randomSwipeTarget(0, 2))
        assertNull(PlaybackModeLogic.randomSwipeTarget(0, 1))
        assertNull(PlaybackModeLogic.randomSwipeTarget(0, 0))
    }

    @Test
    fun avatarInitialAndColor() {
        assertEquals("骆", AvatarImage.initialOf("骆姨～"))
        assertEquals("C", AvatarImage.initialOf("@Chen"))
        assertEquals("博", AvatarImage.initialOf(""))
        assertEquals("博", AvatarImage.initialOf("  @ "))
        // 同名同色
        assertEquals(
            AvatarImage.colorIndexOf("骆姨～"),
            AvatarImage.colorIndexOf("骆姨～")
        )
    }

    @Test
    fun detailFormatting() {
        assertEquals("未知", DetailFormat.fileSize(0))
        assertEquals("512 B", DetailFormat.fileSize(512))
        assertEquals("1.5 MB", DetailFormat.fileSize(1536 * 1024))
        assertEquals("未知", DetailFormat.duration(0))
        assertEquals("1:05", DetailFormat.duration(65_000))
        assertEquals("1:02:03", DetailFormat.duration(3_723_000))
        assertEquals("2026-12-01 20:30", DetailFormat.dateTime("2026-12-01T20:30:00"))
        assertEquals("未知", DetailFormat.dateTime(""))
        // bridge epoch 毫秒：格式与时区有关，只断言形态与未知处理
        val epoch = DetailFormat.dateTime("1735689600000")
        assertEquals(16, epoch.length)
        assertEquals("未知", DetailFormat.dateTime("0"))
    }

    @Test
    fun keepScreenOnOnlyWhilePlayingOrBuffering() {
        // 播放中 / 缓冲中（意图播放）-> 常亮
        assertTrue(KeepScreenOnLogic.shouldKeep(true, false, true, false))
        assertTrue(KeepScreenOnLogic.shouldKeep(false, true, true, false))
        // 手动暂停 -> 清除
        assertFalse(KeepScreenOnLogic.shouldKeep(false, false, false, true))
        // 音频焦点被抢：意图仍播放但已抑制（非播放非缓冲）-> 清除
        assertFalse(KeepScreenOnLogic.shouldKeep(false, false, true, false))
        // 播完/未开始 -> 清除
        assertFalse(KeepScreenOnLogic.shouldKeep(false, false, false, false))
    }

    @Test
    fun pendingRestoreClearedWhenTargetNotFound() {
        // 定位失败的是待恢复条目本身 -> 清，避免之后手动滑到意外 seek
        assertTrue(PendingRestoreLogic.shouldClearOnLocateFailure("v1", "v1"))
        // 失败的是别的条目 -> 不误清本可恢复的进度
        assertFalse(PendingRestoreLogic.shouldClearOnLocateFailure("v1", "v2"))
        assertFalse(PendingRestoreLogic.shouldClearOnLocateFailure(null, "v1"))
        assertFalse(PendingRestoreLogic.shouldClearOnLocateFailure("v1", null))
    }
}
