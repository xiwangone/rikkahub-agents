package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import me.rerere.ai.ui.UIMessageAnnotation
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Boundary cases for [parseAnnotations]: malformed entries are skipped or read
 * as missing fields instead of failing the whole response parse.
 */
class ChatCompletionsResponseParserTest {

    @Test
    fun `parseAnnotations drops malformed elements and keeps valid citations`() {
        val annotations = parseAnnotations(
            Json.parseToJsonElement(
                """["junk",42,null,{"type":"file_citation","file_citation":{}},{"no_type":true},""" +
                    """{"type":123},{"type":"url_citation",""" +
                    """"url_citation":{"title":"T","url":"https://example.com"}}]""",
            ).jsonArray,
        )
        assertEquals(
            listOf(UIMessageAnnotation.UrlCitation(title = "T", url = "https://example.com")),
            annotations,
        )
    }

    @Test
    fun `parseAnnotations reads malformed url_citation as empty fields`() {
        val annotations = parseAnnotations(
            Json.parseToJsonElement(
                """[{"type":"url_citation","url_citation":"junk"},{"type":"url_citation"},""" +
                    """{"type":"url_citation","url_citation":{"title":{},"url":[]}}]""",
            ).jsonArray,
        )
        assertEquals(
            listOf(
                UIMessageAnnotation.UrlCitation(title = "", url = ""),
                UIMessageAnnotation.UrlCitation(title = "", url = ""),
                UIMessageAnnotation.UrlCitation(title = "", url = ""),
            ),
            annotations,
        )
    }

    @Test
    fun `parseAnnotations returns an empty list for an empty array`() {
        assertEquals(
            emptyList<UIMessageAnnotation>(),
            parseAnnotations(Json.parseToJsonElement("[]").jsonArray),
        )
    }
}
