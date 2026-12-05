package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考档位滑块同步的纯判定逻辑（[shouldSyncExternalLevel]、[levelToSubmit]）。
 *
 * 覆盖 issue #32 的核心判定：快拖后松手，外部回写不能把滑块拉回已越过的中间档位；
 * 松手提交与拖动提交都要忽略回声更新。
 * 时序部分（回写等外部档位稳定 300ms 再同步、fling 动画）不在这里测，
 * 由交互层回归覆盖。
 */
class ReasoningPickerSyncTest {

    // ---- shouldSyncExternalLevel ----

    @Test
    fun `idle and different index syncs`() {
        assertTrue(shouldSyncExternalLevel(isDragging = false, sliderIndex = 4, externalIndex = 1))
    }

    @Test
    fun `idle and same index does not sync`() {
        assertFalse(shouldSyncExternalLevel(isDragging = false, sliderIndex = 1, externalIndex = 1))
    }

    @Test
    fun `dragging does not sync even when index differs`() {
        assertFalse(shouldSyncExternalLevel(isDragging = true, sliderIndex = 4, externalIndex = 1))
    }

    // ---- levelToSubmit ----

    @Test
    fun `different level is submitted`() {
        assertEquals(ReasoningLevel.MAX, levelToSubmit(snappedIndex = 6, current = ReasoningLevel.AUTO))
    }

    @Test
    fun `same level is ignored as echo`() {
        assertNull(levelToSubmit(snappedIndex = 1, current = ReasoningLevel.AUTO))
    }

    @Test
    fun `negative index coerces to OFF`() {
        assertEquals(ReasoningLevel.OFF, levelToSubmit(snappedIndex = -2, current = ReasoningLevel.MAX))
    }

    @Test
    fun `overflow index coerces to MAX`() {
        assertEquals(ReasoningLevel.MAX, levelToSubmit(snappedIndex = 99, current = ReasoningLevel.OFF))
    }

    @Test
    fun `coerced OFF echo is ignored`() {
        assertNull(levelToSubmit(snappedIndex = -1, current = ReasoningLevel.OFF))
    }

    @Test
    fun `coerced MAX echo is ignored`() {
        assertNull(levelToSubmit(snappedIndex = 7, current = ReasoningLevel.MAX))
    }

    @Test
    fun `mid level maps by index`() {
        // 档位顺序 OFF(0) AUTO(1) LOW(2) MEDIUM(3) HIGH(4) XHIGH(5) MAX(6)。
        assertEquals(ReasoningLevel.HIGH, levelToSubmit(snappedIndex = 4, current = ReasoningLevel.LOW))
        assertEquals(ReasoningLevel.LOW, levelToSubmit(snappedIndex = 2, current = ReasoningLevel.HIGH))
    }
}
