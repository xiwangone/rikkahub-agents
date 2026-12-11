package me.rerere.rikkahub.browser

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.NULL_CONTEXT
import me.rerere.rikkahub.data.ai.tools.local.browserClickTool
import me.rerere.rikkahub.data.ai.tools.local.browserDoneTool
import me.rerere.rikkahub.data.ai.tools.local.browserOpenTool
import me.rerere.rikkahub.data.ai.tools.local.browserWaitForTool
import org.junit.Assert.assertTrue
import org.junit.Test

/** 顶层非对象入参（模型偶发）应走 missing-arg 信封，而不是抛裸转型异常。 */
class BrowserToolInputFollowupTest {

    private fun execText(tool: me.rerere.ai.core.Tool, argsJson: String): String = runBlocking {
        val parts = tool.execute(Json.parseToJsonElement(argsJson))
        (parts.first { it is UIMessagePart.Text } as UIMessagePart.Text).text
    }

    @Test
    fun `array input reaches missing url envelope`() {
        val out = execText(browserOpenTool(NULL_CONTEXT), "[]")
        assertTrue("expected missing_url envelope, got: $out", out.contains("missing_url"))
    }

    @Test
    fun `string input reaches missing selector envelope`() {
        val out = execText(browserClickTool(), "\"x\"")
        assertTrue("expected missing_selector envelope, got: $out", out.contains("missing_selector"))
    }

    @Test
    fun `null input does not throw for wait tool`() {
        val out = execText(browserWaitForTool(), "null")
        assertTrue("expected error envelope, got: $out", out.contains("error"))
    }

    @Test
    fun `number input does not throw for done tool`() {
        val out = execText(browserDoneTool(), "123")
        assertTrue("expected envelope text, got: $out", out.isNotBlank())
    }
}
