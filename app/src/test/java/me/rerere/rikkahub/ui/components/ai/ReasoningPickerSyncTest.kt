package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.geometry.Offset
import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考档位滑块同步的纯判定逻辑（[shouldSyncExternalLevel]、[levelToSubmit]、
 * [shouldSkipSyncAwaitingParent]）。
 *
 * 覆盖 issue #32 的核心判定：快拖后松手，外部回写不能把滑块拉回已越过的中间档位；
 * 松手提交要忽略回声更新；提交后父级还没追上时外部回写要跳过（等父级追上）。
 * 提交时机（拖动中不提交、松手提交一次最终档）是 Compose 接线，
 * 由 [ReasoningPickerSubmitTest]（Robolectric + Compose 测试）覆盖。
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

    // ---- shouldSkipSyncAwaitingParent ----

    @Test
    fun `skip sync while parent has not caught up with submitted level`() {
        // 刚提交 HIGH(4)，父级仍是旧档 AUTO(1)：跳过，等父级追上。
        assertTrue(
            shouldSkipSyncAwaitingParent(
                sliderIndex = 4,
                externalIndex = 1,
                submittedIndex = 4,
                submittedFromIndex = 1,
            )
        )
    }

    @Test
    fun `do not skip sync once parent converged to submitted level`() {
        // 父级已追上 HIGH(4)：不再是窗口期（是否同步由 shouldSyncExternalLevel 定）。
        assertFalse(
            shouldSkipSyncAwaitingParent(
                sliderIndex = 4,
                externalIndex = 4,
                submittedIndex = 4,
                submittedFromIndex = 1,
            )
        )
    }

    @Test
    fun `do not skip sync when parent moved to a third level externally`() {
        // 父级变成 LOW(2)（既不是已提交的 HIGH 也不是旧档 AUTO）：外部改动优先，同步。
        assertFalse(
            shouldSkipSyncAwaitingParent(
                sliderIndex = 4,
                externalIndex = 2,
                submittedIndex = 4,
                submittedFromIndex = 1,
            )
        )
    }

    @Test
    fun `do not skip sync when slider moved away from submitted level`() {
        // 用户又拖走了，滑块已不在已提交档：窗口期已过。
        assertFalse(
            shouldSkipSyncAwaitingParent(
                sliderIndex = 2,
                externalIndex = 1,
                submittedIndex = 4,
                submittedFromIndex = 1,
            )
        )
    }

    @Test
    fun `do not skip sync when nothing was submitted`() {
        assertFalse(
            shouldSkipSyncAwaitingParent(
                sliderIndex = 4,
                externalIndex = 1,
                submittedIndex = null,
                submittedFromIndex = null,
            )
        )
    }

    // ---- draggingAfter ----

    @Test
    fun `press starts dragging`() {
        assertEquals(true, draggingAfter(PressInteraction.Press(Offset.Zero)))
    }

    @Test
    fun `press release and cancel stop dragging`() {
        assertEquals(false, draggingAfter(PressInteraction.Release(PressInteraction.Press(Offset.Zero))))
        assertEquals(false, draggingAfter(PressInteraction.Cancel(PressInteraction.Press(Offset.Zero))))
    }

    @Test
    fun `drag start keeps dragging after press cancel`() {
        // 拖过阈值时 Press 先 Cancel、随后 Drag Start 才到；两路都要认，
        // 否则拖动中 isDragging 变回 false，300ms 同步把滑块拉回原档。
        assertEquals(false, draggingAfter(PressInteraction.Cancel(PressInteraction.Press(Offset.Zero))))
        assertEquals(true, draggingAfter(DragInteraction.Start()))
    }

    @Test
    fun `drag stop and cancel stop dragging`() {
        val start = DragInteraction.Start()
        assertEquals(true, draggingAfter(start))
        assertEquals(false, draggingAfter(DragInteraction.Stop(start)))
        assertEquals(false, draggingAfter(DragInteraction.Cancel(start)))
    }

    @Test
    fun `unrelated interaction keeps dragging state`() {
        assertNull(draggingAfter(HoverInteraction.Enter()))
    }
}
