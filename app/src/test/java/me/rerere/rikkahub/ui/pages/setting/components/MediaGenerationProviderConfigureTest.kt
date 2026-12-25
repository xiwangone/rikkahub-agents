package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaGenerationProviderConfigureTest {

    @Test
    fun `duplicate kind and model id are removed keeping first`() {
        val models = listOf(
            MediaGenerationModel("img-1", MediaKind.IMAGE, "First"),
            MediaGenerationModel("img-1", MediaKind.IMAGE, "Duplicate"),
            MediaGenerationModel("IMG-1", MediaKind.IMAGE, "Case duplicate"),
            MediaGenerationModel("img-1", MediaKind.VIDEO, "Same id other kind"),
            MediaGenerationModel("img-2", MediaKind.IMAGE, "Other"),
        )
        val distinct = distinctMediaModels(models)
        assertEquals(
            listOf("First", "Same id other kind", "Other"),
            distinct.map { it.displayName },
        )
        // LazyColumn key 口径下无重复。
        assertEquals(
            distinct.size,
            distinct.map { "${it.kind}:${it.modelId}" }.distinct().size,
        )
    }
}
