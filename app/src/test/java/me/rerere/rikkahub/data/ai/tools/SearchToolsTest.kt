package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchToolsTest {
    @Test
    fun `exa search tool exposes optional evidence parameters`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val searchTool = createSearchTools(settings).single { it.name == "search_web" }
        val schema = searchTool.parameters() as InputSchema.Obj

        assertEquals(listOf("query"), schema.required)
        assertTrue(schema.properties.containsKey("startPublishedDate"))
        assertTrue(schema.properties.containsKey("endPublishedDate"))
        assertTrue(schema.properties.containsKey("includeDomains"))
        assertTrue(schema.properties.containsKey("excludeDomains"))
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `exa scrape tool keeps url required and freshness optional`() {
        val settings = Settings(
            searchServices = listOf(SearchServiceOptions.ExaOptions()),
            searchServiceSelected = 0,
        )
        val scrapeTool = createSearchTools(settings).single { it.name == "scrape_web" }
        val schema = scrapeTool.parameters() as InputSchema.Obj

        assertEquals(listOf("url"), schema.required)
        assertTrue(schema.properties.containsKey("maxAgeHours"))
    }

    @Test
    fun `search description points at scrape_web only when scraping exists`() {
        val withScrape = createSearchTools(
            Settings(searchServices = listOf(SearchServiceOptions.ExaOptions()), searchServiceSelected = 0),
        )
        assertTrue(withScrape.any { it.name == "scrape_web" })
        assertTrue(withScrape.single { it.name == "search_web" }.description.contains("scrape_web"))

        // Brave has no scraping support: scrape_web is not registered, so the
        // search description must fall back to web_fetch instead of dangling.
        val withoutScrape = createSearchTools(
            Settings(searchServices = listOf(SearchServiceOptions.BraveOptions()), searchServiceSelected = 0),
        )
        assertFalse(withoutScrape.any { it.name == "scrape_web" })
        val description = withoutScrape.single { it.name == "search_web" }.description
        assertFalse(description.contains("scrape_web"))
        assertTrue(description.contains("web_fetch"))
    }
}
