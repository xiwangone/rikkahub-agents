package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MermaidExportBudgetTest {

    @Test
    fun `ordinary export fits the budget`() {
        assertTrue(mermaidExportWithinBudget(base64Length = 100_000, width = 1200, height = 800))
    }

    @Test
    fun `oversized encoded payload is refused`() {
        assertFalse(
            mermaidExportWithinBudget(
                base64Length = MAX_MERMAID_BASE64_CHARS + 1,
                width = 100,
                height = 100,
            ),
        )
    }

    @Test
    fun `oversized dimensions are refused`() {
        assertFalse(mermaidExportWithinBudget(1000, MAX_MERMAID_SIDE_PX + 1, 10))
        assertFalse(mermaidExportWithinBudget(1000, 8192, 8192))
        assertFalse(mermaidExportWithinBudget(1000, 0, 100))
        assertFalse(mermaidExportWithinBudget(0, 100, 100))
    }
}
