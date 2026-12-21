package com.example.dysync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackStackTest {

    private fun item(id: Int) = FeedItem(
        id = id.toString(), title = "t$id", author = "a", authorId = "1",
        type = "follow", typeName = "关注", createTime = "", syncTime = "",
        resolution = "", fileSize = 0, isImagePost = false
    )

    private fun snapshot(keyword: String? = null, position: Int = 0, category: String? = null) = FeedStateSnapshot(
        type = null, cateId = null, cateName = null, authorId = null,
        authorName = null, keyword = keyword, seed = 42,
        items = listOf(item(1), item(2)), nextPage = 2, total = 100,
        feedPageSize = 20, currentPosition = position,
        playbackPositionMs = 1234, userPaused = false, tabIndex = 0, category = category
    )

    @Test
    fun pushPopIsLifo() {
        val stack = FeedStateStack()
        assertTrue(stack.isEmpty)
        stack.push(snapshot(keyword = "一"))
        stack.push(snapshot(keyword = "二"))
        assertEquals(2, stack.size)
        assertEquals("二", stack.pop()?.keyword)
        assertEquals("一", stack.pop()?.keyword)
        assertNull(stack.pop())
    }

    @Test
    fun stackCapsDepthDroppingOldest() {
        val stack = FeedStateStack(maxDepth = 3)
        repeat(5) { stack.push(snapshot(keyword = "k$it")) }
        assertEquals(3, stack.size)
        assertEquals("k4", stack.pop()?.keyword)
        assertEquals("k3", stack.pop()?.keyword)
        assertEquals("k2", stack.pop()?.keyword) // k0/k1 已被丢弃
        assertNull(stack.pop())
    }

    @Test
    fun clearEmptiesStack() {
        val stack = FeedStateStack()
        stack.push(snapshot())
        stack.clear()
        assertTrue(stack.isEmpty)
        assertNull(stack.peek())
    }

    @Test
    fun trimItemsKeepsWindowAroundPosition() {
        val items = (0 until 1000).map { item(it) }
        val (trimmed, pos) = FeedStateStack.trimItems(items, currentPosition = 500)
        assertEquals(FeedStateStack.MAX_ITEMS, trimmed.size)
        assertEquals("500", trimmed[pos].id)
        // 窗口靠边时不越界
        val (head, headPos) = FeedStateStack.trimItems(items, currentPosition = 0)
        assertEquals("0", head[headPos].id)
        assertEquals("0", head.first().id)
        val (tail, tailPos) = FeedStateStack.trimItems(items, currentPosition = 999)
        assertEquals("999", tail[tailPos].id)
        assertEquals("999", tail.last().id)
    }

    @Test
    fun trimItemsSmallListUnchanged() {
        val items = (0 until 20).map { item(it) }
        val (trimmed, pos) = FeedStateStack.trimItems(items, currentPosition = 7)
        assertEquals(20, trimmed.size)
        assertEquals(7, pos)
        val (_, emptyPos) = FeedStateStack.trimItems(emptyList(), currentPosition = -1)
        assertEquals(-1, emptyPos)
    }

    @Test
    fun doubleBackWithinWindowExits() {
        val gate = DoubleBackExit(windowMs = 2_000)
        assertFalse(gate.onBack(10_000)) // 第一次只提示
        assertTrue(gate.onBack(11_999)) // 窗口内第二次退出
        assertFalse(gate.onBack(12_500)) // 退出后状态已重置
    }

    @Test
    fun doubleBackAfterWindowDoesNotExit() {
        val gate = DoubleBackExit(windowMs = 2_000)
        assertFalse(gate.onBack(10_000))
        assertFalse(gate.onBack(12_001)) // 超窗，重新计时
        assertTrue(gate.onBack(13_000))
    }

    @Test
    fun doubleBackResetClearsWindow() {
        val gate = DoubleBackExit(windowMs = 2_000)
        assertFalse(gate.onBack(10_000))
        gate.reset()
        assertFalse(gate.onBack(10_500))
    }

    @Test
    fun decidePriority() {
        val gate = DoubleBackExit()
        // 有快照优先弹出，哪怕有筛选/不在全部
        assertEquals(
            BackAction.POP_SNAPSHOT,
            BackNavigation.decide(false, true, false, false, gate, 0)
        )
        // 无快照有筛选先清筛选
        assertEquals(
            BackAction.CLEAR_FILTER,
            BackNavigation.decide(true, true, true, false, gate, 0)
        )
        // 非全部页签回全部
        assertEquals(
            BackAction.SWITCH_TO_ALL_TAB,
            BackNavigation.decide(true, false, false, false, gate, 0)
        )
        // 博主网格进来：回网格，不走双击退出
        assertEquals(
            BackAction.RETURN_TO_AUTHORS,
            BackNavigation.decide(true, false, true, true, gate, 0)
        )
        // 全部页签根层：第一次提示，第二次退出
        assertEquals(
            BackAction.TOAST_EXIT_HINT,
            BackNavigation.decide(true, false, true, false, gate, 1_000)
        )
        assertEquals(
            BackAction.EXIT,
            BackNavigation.decide(true, false, true, false, gate, 2_000)
        )
    }

    @Test
    fun snapshotCategoryCountsAsFilterAndRoundTrips() {
        val stack = FeedStateStack()
        stack.push(snapshot(category = "舞蹈"))
        val restored = stack.pop()
        assertEquals("舞蹈", restored?.category)
        assertTrue(restored!!.hasFilter)
        assertFalse(snapshot().hasFilter)
    }
}
