package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [hasSkillWebviewMeta] - the predicate used by [ChatMessageToolStep] to
 * decide whether a `run_js` tool's nested output Text parts should be rendered as a
 * skill webview card. It must agree with the extraction logic actually used to render
 * the card (see #38: nested webview parts never rendered because nothing checked them).
 */
class SkillWebviewCardMetaTest {

    @Test
    fun `well-formed webview metadata returns true`() {
        val part = UIMessagePart.Text(
            text = "Open the piano",
            metadata = buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("url", "https://example.com/piano")
                    put("iframe", true)
                    put("source", "js_skill:virtual-piano")
                })
            },
        )
        assertTrue(part.hasSkillWebviewMeta())
    }

    @Test
    fun `no metadata returns false`() {
        val part = UIMessagePart.Text(text = "plain output")
        assertFalse(part.hasSkillWebviewMeta())
    }

    @Test
    fun `unrelated metadata returns false`() {
        val part = UIMessagePart.Text(
            text = "plain output",
            metadata = buildJsonObject {
                put("some.other.key", JsonPrimitive("value"))
            },
        )
        assertFalse(part.hasSkillWebviewMeta())
    }

    @Test
    fun `malformed webview block missing url returns false`() {
        val part = UIMessagePart.Text(
            text = "broken",
            metadata = buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("iframe", true)
                })
            },
        )
        assertFalse(part.hasSkillWebviewMeta())
    }

    @Test
    fun `webview block with blank url returns false`() {
        val part = UIMessagePart.Text(
            text = "broken",
            metadata = buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("url", "")
                })
            },
        )
        assertFalse(part.hasSkillWebviewMeta())
    }

    @Test
    fun `webview block with wrong field types returns false instead of throwing`() {
        val cases = listOf(
            buildJsonObject { put("rikkahub.webview", JsonPrimitive("nope")) },
            buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("url", buildJsonObject { put("href", "https://example.com") })
                })
            },
            buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("url", buildJsonArray { add(JsonPrimitive("https://example.com")) })
                })
            },
            buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("url", 42)
                })
            },
        )
        cases.forEach { metadata ->
            val part = UIMessagePart.Text(text = "broken", metadata = metadata)
            assertFalse(part.hasSkillWebviewMeta())
        }
    }

    @Test
    fun `wrong iframe and source types fall back to defaults`() {
        val part = UIMessagePart.Text(
            text = "Open",
            metadata = buildJsonObject {
                put("rikkahub.webview", buildJsonObject {
                    put("url", "https://example.com/piano")
                    put("iframe", buildJsonObject { put("yes", true) })
                    put("source", buildJsonArray { add(JsonPrimitive("x")) })
                })
            },
        )
        assertTrue(part.hasSkillWebviewMeta())
    }
}
