package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Boundary cases for [parseMessagePart]: malformed parts are dropped (null)
 * instead of failing the whole message parse.
 */
class GoogleProviderHelpersTest {

    private fun part(json: String): UIMessagePart? =
        parseMessagePart(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun `parseMessagePart drops malformed functionCall without a usable name`() {
        assertNull(parseMessagePart(Json.parseToJsonElement("""{"functionCall":{"args":{}}}""").jsonObject))
        assertNull(part("""{"functionCall":null}"""))
        assertNull(part("""{"functionCall":"search"}"""))
        assertNull(part("""{"functionCall":{"name":""}}"""))
        assertNull(part("""{"functionCall":{"name":"   "}}"""))
        assertNull(part("""{"functionCall":{"name":null}}"""))
    }

    @Test
    fun `parseMessagePart drops invalid null-valued tool and inline data parts`() {
        assertNull(parseMessagePart(Json.parseToJsonElement("""{"toolCall":null}""").jsonObject))
        assertNull(part("""{"toolCall":"search"}"""))
        assertNull(part("""{"toolResponse":null}"""))
        assertNull(part("""{"inlineData":null}"""))
    }

    @Test
    fun `parseMessagePart drops empty and unrecognized parts`() {
        assertNull(parseMessagePart(Json.parseToJsonElement("""{}""").jsonObject))
        assertNull(part("""{"unknownKey":1}"""))
    }

    @Test
    fun `parseMessagePart rejects invalid non-image inline data`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseMessagePart(
                Json.parseToJsonElement("""{"inlineData":{"mimeType":"audio/wav","data":"aGVsbG8="}}""").jsonObject,
            )
        }
    }

    @Test
    fun `parseMessagePart parses a plain text part`() {
        assertEquals(
            UIMessagePart.Text("hi"),
            parseMessagePart(Json.parseToJsonElement("""{"text":"hi"}""").jsonObject),
        )
    }
}
