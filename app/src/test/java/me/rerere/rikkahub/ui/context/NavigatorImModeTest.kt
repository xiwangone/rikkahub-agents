package me.rerere.rikkahub.ui.context

import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigatorImModeTest {
    private val chatA = Screen.Chat("a")
    private val chatB = Screen.Chat("b")

    @Test
    fun classicStackIsNotImMode() {
        assertFalse(isImModeStack(listOf(chatA)))
        assertFalse(isImModeStack(emptyList()))
    }

    @Test
    fun homeAtBottomIsImMode() {
        assertTrue(isImModeStack(listOf(Screen.Home)))
        assertTrue(isImModeStack(listOf(Screen.Home, chatA)))
    }

    @Test
    fun navigateToChatInClassicModeClearsStack() {
        val stack = mutableListOf<NavKey>(chatA, Screen.Setting)
        navigateToChatInStack(stack, chatB)
        assertEquals(listOf<NavKey>(chatB), stack)
    }

    @Test
    fun navigateToChatInImModeKeepsHomeBottom() {
        val stack = mutableListOf<NavKey>(Screen.Home, chatA, Screen.Setting)
        navigateToChatInStack(stack, chatB)
        assertEquals(listOf<NavKey>(Screen.Home, chatB), stack)
    }

    @Test
    fun enablingImModeInsertsHomeAtBottom() {
        val stack = mutableListOf<NavKey>(chatA, Screen.Setting)
        applyImModeToStack(stack, enabled = true, fallbackChat = chatB)
        assertEquals(listOf<NavKey>(Screen.Home, chatA, Screen.Setting), stack)
    }

    @Test
    fun enablingImModeTwiceIsIdempotent() {
        val stack = mutableListOf<NavKey>(Screen.Home, chatA)
        applyImModeToStack(stack, enabled = true, fallbackChat = chatB)
        assertEquals(listOf<NavKey>(Screen.Home, chatA), stack)
    }

    @Test
    fun disablingImModeRemovesHomeAndKeepsChat() {
        val stack = mutableListOf<NavKey>(Screen.Home, chatA, Screen.Setting)
        applyImModeToStack(stack, enabled = false, fallbackChat = chatB)
        assertEquals(listOf<NavKey>(chatA, Screen.Setting), stack)
    }

    @Test
    fun disablingImModeFromSettingsOnlyInsertsFallbackChat() {
        val stack = mutableListOf<NavKey>(Screen.Home, Screen.Setting)
        applyImModeToStack(stack, enabled = false, fallbackChat = chatB)
        assertEquals(listOf<NavKey>(chatB, Screen.Setting), stack)
    }

    @Test
    fun disablingImModeOnHomeOnlyLeavesFallbackChat() {
        val stack = mutableListOf<NavKey>(Screen.Home)
        applyImModeToStack(stack, enabled = false, fallbackChat = chatB)
        assertEquals(listOf<NavKey>(chatB), stack)
    }

    @Test
    fun disablingImModeInClassicModeIsNoOp() {
        val stack = mutableListOf<NavKey>(chatA)
        applyImModeToStack(stack, enabled = false, fallbackChat = chatB)
        assertEquals(listOf<NavKey>(chatA), stack)
    }
}
