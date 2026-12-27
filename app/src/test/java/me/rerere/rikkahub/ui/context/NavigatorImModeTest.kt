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
    private val tempChat = Screen.Chat("t", temporary = true)
    private val tempChat2 = Screen.Chat("t2", temporary = true)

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

    @Test
    fun temporaryChatStacksOnTopOfOriginChat() {
        val stack = mutableListOf<NavKey>(chatA)
        pushTemporaryChatInStack(stack, tempChat)
        assertEquals(listOf<NavKey>(chatA, tempChat), stack)
    }

    @Test
    fun temporaryChatStacksOnTopInImMode() {
        val stack = mutableListOf<NavKey>(Screen.Home, chatA)
        pushTemporaryChatInStack(stack, tempChat)
        assertEquals(listOf<NavKey>(Screen.Home, chatA, tempChat), stack)
    }

    @Test
    fun newTemporaryChatReplacesCurrentTemporaryChat() {
        val stack = mutableListOf<NavKey>(chatA, tempChat)
        pushTemporaryChatInStack(stack, tempChat2)
        assertEquals(listOf<NavKey>(chatA, tempChat2), stack)
    }

    @Test
    fun closingTemporaryChatReturnsToOriginChat() {
        val stack = mutableListOf<NavKey>(chatA, tempChat)
        assertTrue(closeTemporaryChatInStack(stack))
        assertEquals(listOf<NavKey>(chatA), stack)
    }

    @Test
    fun closingTemporaryChatFromHomeReturnsToHome() {
        val stack = mutableListOf<NavKey>(Screen.Home, tempChat)
        assertTrue(closeTemporaryChatInStack(stack))
        assertEquals(listOf<NavKey>(Screen.Home), stack)
    }

    @Test
    fun closingSoleTemporaryChatReportsNothingUnderneath() {
        val stack = mutableListOf<NavKey>(tempChat)
        assertFalse(closeTemporaryChatInStack(stack))
        assertEquals(listOf<NavKey>(tempChat), stack)
    }

    @Test
    fun closingNonTemporaryTopIsNoOp() {
        val stack = mutableListOf<NavKey>(chatA, chatB)
        assertFalse(closeTemporaryChatInStack(stack))
        assertEquals(listOf<NavKey>(chatA, chatB), stack)
    }

    @Test
    fun popBackStackRunsBeforePopHookBeforeRemoving() {
        val stack = mutableListOf<NavKey>(chatA, Screen.Setting)
        var sizeAtHook = -1
        val navigator = Navigator(stack, onBeforePop = { sizeAtHook = stack.size })
        navigator.popBackStack()
        assertEquals(2, sizeAtHook)
        assertEquals(listOf<NavKey>(chatA), stack)
    }

    @Test
    fun popBackStackAtRootSkipsHookAndKeepsStack() {
        val stack = mutableListOf<NavKey>(chatA)
        var hookCalls = 0
        val navigator = Navigator(stack, onBeforePop = { hookCalls++ })
        navigator.popBackStack()
        assertEquals(0, hookCalls)
        assertEquals(listOf<NavKey>(chatA), stack)
    }
}
