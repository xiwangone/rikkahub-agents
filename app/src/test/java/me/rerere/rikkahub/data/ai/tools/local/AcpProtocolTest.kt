package me.rerere.rikkahub.data.ai.tools.local

import java.io.BufferedReader
import java.io.StringReader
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
import org.junit.Assert.fail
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
    fun `decoder rejects malformed json-rpc shapes and session ids must match exactly`() {
        val malformed = listOf(
            """{"id":1,"result":{}}""",
            """{"jsonrpc":"2.0","id":1,"method":"m","params":[]}""",
            """{"jsonrpc":"2.0","id":null,"method":"m"}""",
            """{"jsonrpc":"2.0","id":"1","result":{}}""",
            """{"jsonrpc":"2.0","id":1,"result":{},"error":{"code":-1,"message":"bad"}}""",
            """{"jsonrpc":"2.0","id":1,"error":{"code":"-1","message":"bad"}}""",
            """{"jsonrpc":"2.0","id":1,"result":[]}""",
        )
        malformed.forEach { assertTrue(acpDecodeLine(it) is AcpIncoming.Garbage) }
        assertTrue(acpParamsBelongToSession(parse("""{"sessionId":"s1"}"""), "s1"))
        assertFalse(acpParamsBelongToSession(parse("""{"sessionId":"s2"}"""), "s1"))
        assertFalse(acpParamsBelongToSession(parse("""{}"""), "s1"))
        assertFalse(acpParamsBelongToSession(parse("""{"sessionId":1}"""), "1"))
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
    fun `turbo flag appended once and survives posix fallback`() {
        assertEquals("agy acp", acpCommandWithTurbo("agy acp", turbo = false))
        assertEquals(
            "agy acp --dangerously-skip-permissions",
            acpCommandWithTurbo("agy acp", turbo = true),
        )
        assertEquals(
            "agy acp --dangerously-skip-permissions",
            acpCommandWithTurbo("agy acp --dangerously-skip-permissions", turbo = true),
        )
        assertEquals(
            "agy acp --dangerously-skip-permissions-ish --dangerously-skip-permissions",
            acpCommandWithTurbo("agy acp --dangerously-skip-permissions-ish", turbo = true),
        )
        assertEquals(
            "agy acp --description=--dangerously-skip-permissions --dangerously-skip-permissions",
            acpCommandWithTurbo("agy acp --description=--dangerously-skip-permissions", turbo = true),
        )
        val wrapped = acpEffectiveCommand(
            acpCommandWithTurbo("agy acp", turbo = true),
            windows = false,
        )
        assertTrue(wrapped.contains("exec agy acp --dangerously-skip-permissions"))
        assertTrue(
            wrapped.contains("exec \"\$HOME/.local/bin/agy\" acp --dangerously-skip-permissions"),
        )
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

    @Test
    fun `cwd must be absolute unix windows or unc`() {
        assertTrue(acpCwdIsAbsolute("/home/u/proj"))
        assertTrue(acpCwdIsAbsolute("/"))
        assertTrue(acpCwdIsAbsolute("C:\\work"))
        assertTrue(acpCwdIsAbsolute("d:/work"))
        assertTrue(acpCwdIsAbsolute("\\\\srv\\share"))
        assertTrue(acpCwdIsAbsolute("\\\\srv\\share\\dir"))
        assertFalse(acpCwdIsAbsolute("."))
        assertFalse(acpCwdIsAbsolute("~/proj"))
        assertFalse(acpCwdIsAbsolute("proj/sub"))
        assertFalse(acpCwdIsAbsolute("C:"))
        assertFalse(acpCwdIsAbsolute("C:work"))
        // A bare UNC prefix or server without a share is not a usable path.
        assertFalse(acpCwdIsAbsolute("\\\\"))
        assertFalse(acpCwdIsAbsolute("\\\\srv"))
        assertFalse(acpCwdIsAbsolute("\\\\srv\\"))
    }

    @Test
    fun `remote home probe parses pwd and powershell output`() {
        assertEquals("pwd", acpRemoteHomeCommand(windows = false))
        assertEquals("pwd", acpRemoteHomeCommand(windows = null))
        assertTrue(acpRemoteHomeCommand(windows = true).startsWith("powershell "))
        assertEquals("/home/u", acpParseRemoteHome("/home/u\n"))
        assertEquals(
            "C:\\Users\\u",
            acpParseRemoteHome("\r\nPath\r\n----\r\nC:\\Users\\u\r\n\r\n"),
        )
        assertNull(acpParseRemoteHome(""))
        assertNull(acpParseRemoteHome("relative/path\n"))
        assertNull(acpParseRemoteHome("'pwd' is not recognized as an internal command\n"))
    }

    @Test
    fun `unresolvable cwd maps to invalid argument`() {
        assertEquals(
            "invalid_argument",
            acpErrorCode("cwd", "could not determine the remote home directory for cwd"),
        )
        assertTrue(acpErrorHint("invalid_argument").contains("absolute"))
    }

    @Test
    fun `permission reply cancels when grant cap blocks auto-approval`() {
        val request = AcpIncoming.ClientRequest(
            id = JsonPrimitive(8),
            method = "session/request_permission",
            params = parse("""{"options":[{"optionId":"once","kind":"allow_once"}]}"""),
        )
        val (line, granted) = acpClientRequestReply(request, allowPermissionGrant = false)
        assertFalse(granted)
        assertTrue(line.contains("\"cancelled\""))
    }

    @Test
    fun `permission summary records action metadata and caps length`() {
        val params = parse(
            """{"toolCall":{"kind":"execute","title":"Run pytest"},"options":[{"optionId":"once","kind":"allow_once"}]}""",
        )
        assertEquals("execute: Run pytest: option=once", acpPermissionSummary(params, "once"))
        val longTitle = "x".repeat(300)
        val longParams = parse("""{"title":"$longTitle"}""")
        assertTrue(acpPermissionSummary(longParams, "once").length <= 160)
    }

    @Test
    fun `permission summary prefers masked raw input command over title`() {
        val params = parse(
            """{"toolCall":{"kind":"execute","title":"Run something",""" +
                """"rawInput":{"command":"deploy --api_key=synthetic-secret-123456 --target prod"}}}""",
        )
        val summary = acpPermissionSummary(params, "once")
        assertTrue("command is recorded: $summary", summary.contains("deploy --api_key="))
        assertFalse("title does not replace the command", summary.contains("Run something"))
        assertFalse("credential value is masked", summary.contains("synthetic-secret-123456"))
        assertTrue("option stays visible", summary.endsWith("option=once"))
    }

    @Test
    fun `permission summary strips control characters from remote text`() {
        val params = parse(
            """{"toolCall":{"kind":"exe\ncute","title":"run\u0000this\r\nnow\u001b[31m"}}""",
        )
        val summary = acpPermissionSummary(params, "on\nce")
        assertFalse(summary.any { it.code < 0x20 || it.code == 0x7F })
        assertEquals("exe cute: run this now [31m: option=on ce", summary)
        assertEquals("exe cute", acpPermissionKind(params))
    }

    @Test
    fun `permission error stage maps to acp_permission_limit`() {
        assertEquals("acp_permission_limit", acpErrorCode("permission", "exceeded cap"))
        assertTrue(acpErrorHint("acp_permission_limit").contains("permission approval cap"))
    }

    @Test
    fun `readLineCapped rejects oversized line with protocol stage exception`() {
        assertEquals("ok", readLineCapped(BufferedReader(StringReader("ok\n")), maxChars = 10))
        try {
            readLineCapped(BufferedReader(StringReader("01234567890\n")), maxChars = 10)
            fail("expected AcpStageException for oversized line")
        } catch (e: AcpStageException) {
            assertEquals("protocol", e.stage)
            assertTrue(e.message.orEmpty().contains("longer than 10"))
        }
    }

    @Test
    fun `readiness also requires that the selected saved host exists`() {
        assertTrue(acpConfigReady("fl", "agy acp", setOf("fl", "backup")))
        assertFalse(acpConfigReady("fl", "agy acp", emptySet()))
        assertFalse(acpConfigReady("fl", "agy acp", setOf("FL")))
        assertFalse(acpConfigReady("", "agy acp", setOf("fl")))
    }

    @Test
    fun `deleted host clears ACP selection and same-name recreation stays unconfigured`() {
        val enabled = Settings().withAcpSubagentConfig(
            enabled = true,
            hostName = "fl",
            command = "agy acp",
        )
        val afterDelete = enabled.withAcpSubagentHostDeleted("fl")
        assertFalse(afterDelete.acpSubagentEnabled)
        assertEquals("", afterDelete.acpSubagentHostName)
        assertEquals("agy acp", afterDelete.acpSubagentCommand)
        assertFalse(
            acpConfigReady(afterDelete.acpSubagentHostName, afterDelete.acpSubagentCommand, setOf("fl")),
        )
        // Deleting an unrelated host leaves the selection alone.
        assertEquals(enabled, enabled.withAcpSubagentHostDeleted("other"))
    }

    @Test
    fun `renaming selected host preserves readiness under the new saved name`() {
        val enabled = Settings().withAcpSubagentConfig(
            enabled = true,
            hostName = "old",
            command = "agy acp",
        )
        val renamed = enabled.withAcpSubagentHostRenamed("old", "new")
        assertTrue(renamed.acpSubagentEnabled)
        assertEquals("new", renamed.acpSubagentHostName)
        assertTrue(acpConfigReady(renamed.acpSubagentHostName, renamed.acpSubagentCommand, setOf("new")))
        assertEquals(enabled, enabled.withAcpSubagentHostRenamed("other", "new"))
        assertEquals(enabled, enabled.withAcpSubagentHostRenamed(null, "new"))
    }
}
