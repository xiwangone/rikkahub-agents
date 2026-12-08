package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthModelRefreshTest {
    private val existing = listOf(Model(modelId = "local-kept", displayName = "Local model"))

    @Test
    fun `success merges refreshed models and reports no error`() {
        val refreshed = listOf(Model(modelId = "gpt-5-codex", displayName = "Codex"))

        val outcome = applyOAuthModelRefresh(
            existing = existing,
            result = Result.success(refreshed),
            merge = { old, new -> old + new },
        )

        assertFalse(outcome.failed)
        assertNull(outcome.error)
        assertEquals(listOf(existing[0], refreshed[0]), outcome.models)
    }

    @Test
    fun `success plugs into the real Codex merge`() {
        // mergeCodexModels 只更新能力与模态，本地显示名等设置予以保留。
        val refreshed = listOf(
            Model(
                modelId = "local-kept",
                displayName = "Refreshed name",
                inputModalities = listOf(Modality.IMAGE),
                abilities = listOf(ModelAbility.TOOL),
            )
        )

        val outcome = applyOAuthModelRefresh(
            existing = existing,
            result = Result.success(refreshed),
            merge = ::mergeCodexModels,
        )

        assertFalse(outcome.failed)
        assertEquals(1, outcome.models.size)
        assertEquals("Local model", outcome.models[0].displayName)
        assertEquals(listOf(Modality.IMAGE), outcome.models[0].inputModalities)
        assertEquals(listOf(ModelAbility.TOOL), outcome.models[0].abilities)
    }

    @Test
    fun `failure keeps existing models and carries the error`() {
        val error = IllegalStateException("Failed to get models: 401 Unauthorized")

        val outcome = applyOAuthModelRefresh(
            existing = existing,
            result = Result.failure(error),
            merge = { old, new -> old + new },
        )

        assertTrue(outcome.failed)
        assertEquals(error, outcome.error)
        assertEquals(existing, outcome.models)
    }

    @Test
    fun `failure with no existing models yields empty list`() {
        val outcome = applyOAuthModelRefresh(
            existing = emptyList(),
            result = Result.failure(RuntimeException("network down")),
            merge = { old, new -> old + new },
        )

        assertTrue(outcome.failed)
        assertEquals(emptyList<Model>(), outcome.models)
    }
}
