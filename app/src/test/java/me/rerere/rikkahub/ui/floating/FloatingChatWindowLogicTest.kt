package me.rerere.rikkahub.ui.floating

import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingChatWindowLogicTest {
    @Test
    fun nearBottomWithinThreshold() {
        assertTrue(floatingIsNearBottom(value = 1000, maxValue = 1000))
        assertTrue(floatingIsNearBottom(value = 950, maxValue = 1000))
        assertFalse(floatingIsNearBottom(value = 800, maxValue = 1000))
        assertTrue(floatingIsNearBottom(value = 0, maxValue = 0))
    }

    @Test
    fun followOnlyWhenPinnedAndGenerating() {
        assertTrue(floatingShouldFollow(pinnedToBottom = true, generating = true))
        assertFalse(floatingShouldFollow(pinnedToBottom = false, generating = true))
        assertFalse(floatingShouldFollow(pinnedToBottom = true, generating = false))
    }

    @Test
    fun initialNotScrollingEventKeepsPinnedToBottom() {
        // 打开面板时内容已超一屏：初始 isScrollInProgress=false 发射
        // 不能把默认贴底打掉，否则自动跟随一开始就失效。
        assertTrue(
            floatingPinnedAfterScrollEvent(
                scrolling = false,
                value = 0,
                maxValue = 5000,
                previous = true,
            ),
        )
        // 滚动结束事件同样不重算，贴底状态由滚动中的位置决定。
        assertFalse(
            floatingPinnedAfterScrollEvent(
                scrolling = false,
                value = 5000,
                maxValue = 5000,
                previous = false,
            ),
        )
    }

    @Test
    fun scrollingAwayUnpinsAndScrollingBackRepins() {
        assertFalse(
            floatingPinnedAfterScrollEvent(
                scrolling = true,
                value = 100,
                maxValue = 5000,
                previous = true,
            ),
        )
        assertTrue(
            floatingPinnedAfterScrollEvent(
                scrolling = true,
                value = 4950,
                maxValue = 5000,
                previous = false,
            ),
        )
        // 布局前 maxValue=Int.MAX_VALUE 时保持原状态。
        assertTrue(
            floatingPinnedAfterScrollEvent(
                scrolling = true,
                value = 0,
                maxValue = Int.MAX_VALUE,
                previous = true,
            ),
        )
    }

    @Test
    fun scrollableExcludesUnlaidOutMaxValue() {
        assertFalse(floatingIsScrollable(0))
        assertFalse(floatingIsScrollable(Int.MAX_VALUE))
        assertTrue(floatingIsScrollable(1))
        assertTrue(floatingIsScrollable(5000))
    }

    @Test
    fun jumperMatchesChatPageConditions() {
        assertTrue(
            floatingShowJumper(
                recentScroll = true,
                scrolling = false,
                settingEnabled = true,
                scrollable = true,
            ),
        )
        assertFalse(
            floatingShowJumper(
                recentScroll = true,
                scrolling = true,
                settingEnabled = true,
                scrollable = true,
            ),
        )
        assertFalse(
            floatingShowJumper(
                recentScroll = false,
                scrolling = false,
                settingEnabled = true,
                scrollable = true,
            ),
        )
        assertFalse(
            floatingShowJumper(
                recentScroll = true,
                scrolling = false,
                settingEnabled = false,
                scrollable = true,
            ),
        )
        assertFalse(
            floatingShowJumper(
                recentScroll = true,
                scrolling = false,
                settingEnabled = true,
                scrollable = false,
            ),
        )
    }

    @Test
    fun collapsedVisibleCountMatchesChatPage() {
        assertEquals(
            2,
            floatingCollapsedVisibleCount(ChainOfThoughtStyle.CARD, stepCount = 5, pendingStepCount = 0),
        )
        assertEquals(
            1,
            floatingCollapsedVisibleCount(ChainOfThoughtStyle.TEXT, stepCount = 1, pendingStepCount = 0),
        )
        assertEquals(
            0,
            floatingCollapsedVisibleCount(ChainOfThoughtStyle.TEXT, stepCount = 5, pendingStepCount = 0),
        )
        assertEquals(
            2,
            floatingCollapsedVisibleCount(ChainOfThoughtStyle.TEXT, stepCount = 5, pendingStepCount = 2),
        )
    }
}
