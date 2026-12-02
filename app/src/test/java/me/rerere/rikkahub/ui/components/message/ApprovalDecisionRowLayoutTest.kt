package me.rerere.rikkahub.ui.components.message

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalDecisionRowLayoutTest {
    @Test
    fun englishFourButtonsUseTwoRowsOnPhoneWidth() {
        val labels = listOf("Deny", "Allow in this chat", "Always allow", "Allow once")
        assertTrue(shouldUseTwoRowApprovalLayout(labels, availableWidthDp = 340))
    }

    @Test
    fun englishFourButtonsStaySingleRowOnTabletWidth() {
        val labels = listOf("Deny", "Allow in this chat", "Always allow", "Allow once")
        assertFalse(shouldUseTwoRowApprovalLayout(labels, availableWidthDp = 520))
    }

    @Test
    fun chineseFourButtonsStaySingleRowOnPhoneWidth() {
        val labels = listOf("拒绝", "本会话允许", "总是允许", "允许一次")
        assertFalse(shouldUseTwoRowApprovalLayout(labels, availableWidthDp = 340))
    }

    @Test
    fun narrowScreenForcesTwoRowsEvenForShortLabels() {
        val labels = listOf("拒绝", "本会话允许", "总是允许", "允许一次")
        assertTrue(shouldUseTwoRowApprovalLayout(labels, availableWidthDp = 280))
    }

    @Test
    fun twoButtonsNeverWrapToTwoRows() {
        val labels = listOf("Deny", "Allow once")
        assertFalse(shouldUseTwoRowApprovalLayout(labels, availableWidthDp = 260))
    }
}
