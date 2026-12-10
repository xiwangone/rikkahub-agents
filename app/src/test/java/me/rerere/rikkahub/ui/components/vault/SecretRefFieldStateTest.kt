package me.rerere.rikkahub.ui.components.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretRefFieldStateTest {

    @Test
    fun `commitAll invokes every registered committer once`() {
        val state = SecretRefFieldState()
        val calls = mutableListOf<String>()
        state.register { calls += "a" }
        state.register { calls += "b" }
        state.commitAll()
        assertEquals(listOf("a", "b"), calls)
    }

    @Test
    fun `unregistered committer is not invoked`() {
        val state = SecretRefFieldState()
        val calls = mutableListOf<String>()
        val commit: () -> Unit = { calls += "a" }
        state.register(commit)
        state.unregister(commit)
        state.commitAll()
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `commitAll on empty state does nothing`() {
        SecretRefFieldState().commitAll()
    }

    @Test
    fun `same committer registered twice runs once`() {
        val state = SecretRefFieldState()
        var count = 0
        val commit: () -> Unit = { count++ }
        state.register(commit)
        state.register(commit)
        state.commitAll()
        assertEquals(1, count)
    }

    @Test
    fun `commitAll runs remaining committers in registration order`() {
        val state = SecretRefFieldState()
        val calls = mutableListOf<String>()
        state.register { calls += "first" }
        val second: () -> Unit = { calls += "second" }
        state.register(second)
        state.register { calls += "third" }
        state.unregister(second)
        state.commitAll()
        assertEquals(listOf("first", "third"), calls)
    }
}
