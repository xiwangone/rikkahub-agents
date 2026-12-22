package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashCommandProviderTest {
    private val provider = SlashCommandProvider(
        SlashCommandProvider.commandNames.map { SlashCommand(it, "description for $it") },
    )

    @Test
    fun `slash at empty input offers all seven commands`() = runBlocking {
        val result = provider.complete(ChatCompletionContext("/", TextRange(1)))
        assertEquals(SlashCommandProvider.commandNames, result?.items?.map { it.label })
        assertEquals(TextRange(0, 1), result?.replacementRange)
        assertEquals("new", result?.items?.firstOrNull()?.commandId)
    }

    @Test
    fun `query is case insensitive and filters command names`() = runBlocking {
        val result = provider.complete(ChatCompletionContext("/MO", TextRange(3)))
        assertEquals(listOf("/model"), result?.items?.map { it.label })
        assertEquals("model", result?.items?.singleOrNull()?.commandId)
    }

    @Test
    fun `exact match sorts ahead of longer matching commands`() = runBlocking {
        val result = provider.complete(ChatCompletionContext("/new", TextRange(4)))
        assertEquals("/new", result?.items?.firstOrNull()?.label)
        assertTrue(result?.items?.any { it.label == "/newer" } != true)
    }

    @Test
    fun `slash command is only active at token boundaries and without a selection`() = runBlocking {
        assertNull(provider.complete(ChatCompletionContext("hello/world", TextRange(11))))
        assertNull(provider.complete(ChatCompletionContext("/new extra", TextRange(10))))
        assertNull(provider.complete(ChatCompletionContext("/new", TextRange(0, 2))))
        assertNull(provider.complete(ChatCompletionContext("/unknown", TextRange(8))))
    }

    @Test
    fun `exact command parsing accepts only a bare known command`() {
        assertEquals("new", SlashCommandProvider.exactCommand(" /NEW "))
        assertEquals("compact", SlashCommandProvider.exactCommand("/compact"))
        assertEquals("clear", SlashCommandProvider.exactCommand("/clear"))
        assertNull(SlashCommandProvider.exactCommand("/new please"))
        assertNull(SlashCommandProvider.exactCommand("ordinary /new text"))
        assertNull(SlashCommandProvider.exactCommand("/unknown"))
    }

    @Test
    fun `mention text remains outside slash provider`() = runBlocking {
        assertNull(provider.complete(ChatCompletionContext("@src/Main.kt", TextRange(12))))
        val mixed = provider.complete(ChatCompletionContext("@src/Main.kt /re", TextRange(16)))
        assertEquals(listOf("/retry"), mixed?.items?.map { it.label })
        assertEquals(TextRange(13, 16), mixed?.replacementRange)
    }
}
