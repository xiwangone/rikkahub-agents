package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnabledToolNamesTest {
    @Test
    fun `default assistant only has time tools enabled`() {
        val names = enabledToolNamesFor(Assistant())
        assertTrue(names.isNotEmpty())
        assertFalse("search_web" in names)
        assertFalse("vault_credential_names" in names)
    }

    @Test
    fun `vault and search follow assistant switches`() {
        val names = enabledToolNamesFor(
            Assistant(
                localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.VaultTools),
                enableWebSearch = true,
            )
        )
        assertTrue("vault_credential_names" in names)
        assertTrue("search_web" in names)
    }
}
