package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainThreadToastTest {

    @Test
    fun `already on main thread runs block directly without posting`() {
        var ran = false
        var posted = false
        runOnMainThread(
            isMainThread = true,
            postToMain = { posted = true },
        ) { ran = true }
        assertTrue(ran)
        assertFalse(posted)
    }

    @Test
    fun `background thread posts block instead of running it inline`() {
        val events = mutableListOf<String>()
        var postedBlock: (() -> Unit)? = null
        runOnMainThread(
            isMainThread = false,
            postToMain = { block ->
                events += "posted"
                postedBlock = block
            },
        ) { events += "ran" }
        // Nothing runs on the calling (background) thread; the block only
        // executes once the main thread drains the posted runnable.
        assertEquals(listOf("posted"), events)
        postedBlock?.invoke()
        assertEquals(listOf("posted", "ran"), events)
    }
}
