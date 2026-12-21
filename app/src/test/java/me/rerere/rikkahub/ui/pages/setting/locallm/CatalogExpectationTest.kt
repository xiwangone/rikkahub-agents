package me.rerere.rikkahub.ui.pages.setting.locallm

import me.rerere.llamacpp.LlamaCppCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 只有 URL 与目录项 resolveUrl() 完全一致才带 size/sha256 预期（N3）。 */
class CatalogExpectationTest {
    private val entry = LlamaCppCatalog.ENTRIES.first()

    @Test
    fun `catalog url carries expectation`() {
        assertEquals(entry.sizeBytes to entry.sha256, catalogExpectation(entry.resolveUrl()))
    }

    @Test
    fun `same file name from another repo carries no expectation`() {
        val other = "https://huggingface.co/someone/requant-GGUF/resolve/main/${entry.file}"
        assertNull(catalogExpectation(other))
    }

    @Test
    fun `same repo at another revision carries no expectation`() {
        val pinned = entry.resolveUrl().replace("/resolve/main/", "/resolve/0123456789abcdef0123456789abcdef01234567/")
        assertNull(catalogExpectation(pinned))
    }
}
