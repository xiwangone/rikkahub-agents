package me.rerere.rikkahub.ui.components.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebViewContentCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `stores large content outside navigation state`() {
        val content = "<html>${"preview".repeat(50_000)}</html>"

        val id = requireNotNull(WebViewContentCache.store(temporaryFolder.root, content))

        assertEquals(64, id.length)
        assertEquals(content, WebViewContentCache.load(temporaryFolder.root, id))
    }

    @Test
    fun `reuses the same cache entry for identical content`() {
        val content = "<html>preview</html>"

        val firstId = WebViewContentCache.store(temporaryFolder.root, content)
        val secondId = WebViewContentCache.store(temporaryFolder.root, content)
        assertNotNull(firstId)

        assertEquals(firstId, secondId)
        assertEquals(1, temporaryFolder.root.resolve("webview_content").listFiles()?.size)
    }

    @Test
    fun `rejects invalid cache ids`() {
        assertNull(WebViewContentCache.load(temporaryFolder.root, "../content"))
    }

    @Test
    fun `oversized content is refused on store and load`() {
        val oversized = "x".repeat(WebViewContentCache.MAX_ENTRY_BYTES + 1)
        assertNull(WebViewContentCache.store(temporaryFolder.root, oversized))

        val dir = temporaryFolder.root.resolve("webview_content").apply { mkdirs() }
        val id = "a".repeat(64)
        dir.resolve(id).writeText(oversized)
        assertEquals(
            WebViewContentLoad.TooLarge,
            WebViewContentCache.loadResult(temporaryFolder.root, id),
        )
        assertNull(WebViewContentCache.load(temporaryFolder.root, id))
    }

    @Test
    fun `missing entry is reported as missing`() {
        assertEquals(
            WebViewContentLoad.Missing,
            WebViewContentCache.loadResult(temporaryFolder.root, "b".repeat(64)),
        )
    }

    @Test
    fun `entry count quota evicts oldest entries`() {
        repeat(WebViewContentCache.MAX_ENTRIES + 5) { index ->
            val id = WebViewContentCache.store(temporaryFolder.root, "<html>$index</html>")
            assertNotNull(id)
            // Keep modification times strictly increasing for eviction order.
            val file = temporaryFolder.root.resolve("webview_content").resolve(requireNotNull(id))
            file.setLastModified(1_000_000L + index)
        }
        val files = temporaryFolder.root.resolve("webview_content").listFiles().orEmpty()
        assertTrue(files.size <= WebViewContentCache.MAX_ENTRIES)
    }
}
