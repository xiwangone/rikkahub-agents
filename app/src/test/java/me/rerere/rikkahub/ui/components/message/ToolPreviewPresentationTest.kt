package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolPreviewPresentationTest {
    @Test
    fun activityWindowUsesBottomSheet() {
        assertEquals(ToolPreviewPresentation.SHEET, toolPreviewPresentation(hasActivityWindow = true))
    }

    @Test
    fun floatingWindowExpandsInline() {
        // 悬浮窗无 Activity token，弹窗会 BadTokenException 闪退（#40）
        assertEquals(ToolPreviewPresentation.INLINE, toolPreviewPresentation(hasActivityWindow = false))
    }
}
