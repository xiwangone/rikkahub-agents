package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.pages.setting.withAcpSubagentConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ACP wire layer: request encoding, line decoding, chunk aggregation,
 * permission replies, error mapping and the settings enable gate.
 */
class AcpProtocolTest {

    private fun parse(line: String) = Json.parseToJsonElement(line).jsonObject

    @Test
    fun `initialize declares protocol version and no fs or terminal`() {
        val params = acpInitializeParams("client", "1")
        assertEquals(1, params["protocolVersion"]?.let { (it as JsonPrimitive).content }?.toInt())
        val caps = params["clientCapabilities"]?.jsonObject
        val fs = caps?.get("fs")?.jsonObject
        assertEquals("false", (fs?.get("readTextFile") as? JsonPrimitive)?.content)
        assertEquals("false", (fs?.get("writeTextFile") as? JsonPrimitive)?.content)
        assertEquals("false", (caps?.get("terminal") as? JsonPrimitive)?.content)
    }

    @Test
    fun `request lines are json-rpc with id method params`() {
        val obj = parse(acpRequestLine(2, "session/new", acpSessionNewParams("/tmp")))
        assertEquals("2.0", (obj["jsonrpc"] as JsonPrimitive).content)
        assertEquals("2", (obj["id"] as JsonPrimitive).content)
        assertEquals("session/new", (obj["method"] as JsonPrimitive).content)
        assertEquals("/tmp", (obj["params"]?.jsonObject?.get("cwd") as JsonPrimitive).content)
    }

    @Test
    fun `prompt params carry one text block`() {
        val params = acpSessionPromptParams("s1", "do it")
        assertEquals("s1", (params["sessionId"] as JsonPrimitive).content)
        val prompt = params["prompt"]?.toString().orEmpty()
        assertTrue(prompt.contains("\"type\":\"text\""))
        assertTrue(prompt.contains("do it"))
    }

    @Test
    fun `decode classifies response error request notification garbage`() {
        val ok = acpDecodeLine("""{"jsonrpc":"2.0","id":1,"result":{"a":1}}""")
        assertTrue(ok is AcpIncoming.Response && ok.id == 1 && ok.error == null)

        val err = acpDecodeLine("""{"jsonrpc":"2.0","id":2,"error":{"code":-32000,"message":"nope"}}""")
        assertTrue(err is AcpIncoming.Response && err.error?.code == -32000)

        val req = acpDecodeLine("""{"jsonrpc":"2.0","id":9,"method":"session/request_permission","params":{}}""")
        assertTrue(req is AcpIncoming.ClientRequest && req.method == "session/request_permission")

        val note = acpDecodeLine("""{"jsonrpc":"2.0","method":"session/update","params":{}}""")
        assertTrue(note is AcpIncoming.Notification)

        assertTrue(acpDecodeLine("banner text") is AcpIncoming.Garbage)
        assertTrue(acpDecodeLine("   ") is AcpIncoming.Garbage)
        assertTrue(acpDecodeLine("""{"jsonrpc":"2.0","result":{}}""") is AcpIncoming.Garbage)
    }

    @Test
    fun `aggregator joins message chunks and keeps usage`() {
        val agg = AcpTurnAggregator()
        fun update(json: String) = agg.onSessionUpdate(parse(json))
        assertEquals("Hel", update("""{"sessionId":"s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Hel"}}}"""))
        assertEquals("lo", update("""{"sessionId":"s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"lo"}}}"""))
        assertNull(update("""{"sessionId":"s","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"secret"}}}"""))
        assertNull(update("""{"sessionId":"s","update":{"sessionUpdate":"usage_update","used":10,"size":100}}"""))
        assertEquals("Hello", agg.resultText())
        assertEquals(2, agg.chunkCount)
        assertFalse(agg.truncated)
        assertTrue(agg.usage != null)
    }

    @Test
    fun `aggregator caps text and flags truncation`() {
        val agg = AcpTurnAggregator(maxChars = 5)
        agg.onSessionUpdate(parse("""{"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"123456789"}}}"""))
        assertEquals("12345", agg.resultText())
        assertTrue(agg.truncated)
    }

    @Test
    fun `permission reply selects allow_once option`() {
        val request = AcpIncoming.ClientRequest(
            id = JsonPrimitive(7),
            method = "session/request_permission",
            params = parse(
                """{"sessionId":"s","options":[
                    {"optionId":"always","kind":"allow_always","name":"Always"},
                    {"optionId":"once","kind":"allow_once","name":"Once"},
                    {"optionId":"no","kind":"reject_once","name":"No"}]}""",
            ),
        )
        val (line, granted) = acpClientRequestReply(request)
        assertTrue(granted)
        val result = parse(line)["result"]?.jsonObject
        val outcome = result?.get("outcome")?.jsonObject
        assertEquals("selected", (outcome?.get("outcome") as JsonPrimitive).content)
        assertEquals("once", (outcome?.get("optionId") as JsonPrimitive).content)
    }

    @Test
    fun `permission without allow_once cancels instead of standing grant`() {
        val request = AcpIncoming.ClientRequest(
            id = JsonPrimitive(7),
            method = "session/request_permission",
            params = parse("""{"options":[{"optionId":"always","kind":"allow_always"}]}"""),
        )
        val (line, granted) = acpClientRequestReply(request)
        assertFalse(granted)
        assertTrue(line.contains("\"cancelled\""))
    }

    @Test
    fun `unknown client request gets method not found error`() {
        val request = AcpIncoming.ClientRequest(
            id = JsonPrimitive(3),
            method = "fs/read_text_file",
            params = buildJsonObject { put("path", "/etc/passwd") },
        )
        val (line, granted) = acpClientRequestReply(request)
        assertFalse(granted)
        val error = parse(line)["error"]?.jsonObject
        assertEquals(ACP_ERROR_METHOD_NOT_FOUND.toString(), (error?.get("code") as JsonPrimitive).content)
    }

    @Test
    fun `model ids read from session new result`() {
        val result = parse(
            """{"sessionId":"s","models":{"currentModelId":"m1","availableModels":[
                {"modelId":"m1","name":"One"},{"modelId":"m2","name":"Two"}]}}""",
        )
        assertEquals(listOf("m1", "m2"), acpAvailableModelIds(result))
        assertEquals("m1", acpCurrentModelId(result))
        assertEquals(emptyList<String>(), acpAvailableModelIds(Json.parseToJsonElement("{}").jsonObject))
    }

    @Test
    fun `config completeness requires host and command`() {
        assertTrue(acpConfigComplete("fl", "agy acp"))
        assertFalse(acpConfigComplete("", "agy acp"))
        assertFalse(acpConfigComplete("fl", "  "))
        assertFalse(acpConfigComplete(" ", ""))
    }

    @Test
    fun `default command falls back to per-user install on posix only`() {
        val wrapped = acpEffectiveCommand("agy acp", windows = false)
        assertTrue(wrapped.contains("command -v agy"))
        assertTrue(wrapped.contains("exec agy acp"))
        assertTrue(wrapped.contains("exec \"\$HOME/.local/bin/agy\" acp"))
        assertEquals(wrapped, acpEffectiveCommand("  agy   acp ", windows = false))
        assertEquals("agy acp", acpEffectiveCommand("agy acp", windows = true))
        assertEquals("agy acp", acpEffectiveCommand("agy acp", windows = null))
        assertEquals(
            "/opt/agy/bin/agy acp",
            acpEffectiveCommand("/opt/agy/bin/agy acp", windows = false),
        )
        assertEquals("agy acp --flag", acpEffectiveCommand("agy acp --flag", windows = false))
    }

    @Test
    fun `error mapping separates auth timeout connect protocol`() {
        assertEquals("acp_not_authenticated", acpErrorCode("initialize", "authentication required"))
        assertEquals("acp_timeout", acpErrorCode("timeout", "timed out"))
        assertEquals("acp_connect_failed", acpErrorCode("connect", "connection refused"))
        assertEquals("acp_protocol_error", acpErrorCode("session/prompt", "boom"))
    }

    @Test
    fun `settings gate cannot enable before configured and clearing disables`() {
        val base = Settings()
        assertFalse(base.acpSubagentEnabled)
        assertFalse(base.withAcpSubagentConfig(enabled = true).acpSubagentEnabled)
        val ready = base.withAcpSubagentConfig(enabled = true, hostName = "fl", command = "agy acp")
        assertTrue(ready.acpSubagentEnabled)
        assertFalse(ready.withAcpSubagentConfig(hostName = "").acpSubagentEnabled)
        assertFalse(ready.withAcpSubagentConfig(command = "").acpSubagentEnabled)
        assertFalse(ready.withAcpSubagentConfig(enabled = false).acpSubagentEnabled)
    }

    @Test
    fun `approval is per call with no standing grant`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow(ACP_SUBAGENT_TOOL_NAME))
        assertFalse(ToolApprovalDefaults.isAutoApprovable(ACP_SUBAGENT_TOOL_NAME))
        assertTrue(ToolApprovalDefaults.requiresHeadlessAuthorization(ACP_SUBAGENT_TOOL_NAME))
    }
}
