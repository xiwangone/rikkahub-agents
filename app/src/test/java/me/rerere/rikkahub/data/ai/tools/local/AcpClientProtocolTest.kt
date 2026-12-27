package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpClientProtocolTest {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun sessionListParsesAndSkipsMalformed() {
        val result = obj(
            """{"sessions":[{"sessionId":"a","cwd":"/root","title":"T","updatedAt":"2026-12-20T00:00:00Z"},{"cwd":"/x"}]}""",
        )
        val sessions = acpParseSessionList(result)
        assertEquals(1, sessions.size)
        assertEquals("a", sessions[0].sessionId)
        assertEquals("T", sessions[0].title)
    }

    @Test
    fun folderMergesChunksAndUpdatesToolCall() {
        val folder = AcpClientItemFolder()
        folder.onSessionUpdate(obj("""{"update":{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"hi "}}}"""))
        folder.onSessionUpdate(obj("""{"update":{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"there"}}}"""))
        folder.onSessionUpdate(obj("""{"update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"OK"}}}"""))
        folder.onSessionUpdate(obj("""{"update":{"sessionUpdate":"tool_call","toolCallId":"t1","title":"Run","kind":"execute","status":"pending","rawInput":{"command":"ls"}}}"""))
        folder.onSessionUpdate(obj("""{"update":{"sessionUpdate":"tool_call_update","toolCallId":"t1","status":"completed","content":[{"type":"content","content":{"type":"text","text":"done"}}]}}"""))
        val items = folder.snapshot()
        assertEquals(3, items.size)
        assertEquals("hi there", (items[0] as AcpClientItem.UserText).text)
        val tool = items[2] as AcpClientItem.ToolCall
        assertEquals("completed", tool.status)
        assertEquals("done", tool.contentText)
        assertTrue(tool.rawInput.orEmpty().contains("ls"))
    }

    @Test
    fun unknownUpdateBecomesNotice() {
        val folder = AcpClientItemFolder()
        folder.onSessionUpdate(obj("""{"update":{"sessionUpdate":"something_new"}}"""))
        assertEquals("something_new", (folder.snapshot()[0] as AcpClientItem.Notice).text)
    }

    @Test
    fun permissionOptionsPreservedAsOffered() {
        val params = obj(
            """{"options":[{"optionId":"allow-once","name":"Allow once","kind":"allow_once"},{"optionId":"reject","name":"Reject","kind":"reject_once"}]}""",
        )
        val options = acpPermissionOptions(params)
        assertEquals(listOf("allow-once", "reject"), options.map { it.optionId })
        val reply = acpPermissionReplyLine(
            kotlinx.serialization.json.JsonPrimitive(7),
            null,
        )
        assertTrue(reply.contains("cancelled"))
    }

    @Test
    fun loginUrlAndEmailParsing() {
        assertEquals(
            "https://accounts.google.com/o/oauth2/auth?x=1",
            agyExtractLoginUrl("Open https://accounts.google.com/o/oauth2/auth?x=1 to sign in"),
        )
        assertNull(agyExtractLoginUrl("no link here"))
        assertEquals(
            "chan@example.com",
            agyParseSignedInEmail("Signed in as chan@example.com (Google OAuth)."),
        )
        assertEquals("c***@example.com", agyMaskEmail("chan@example.com"))
    }

    @Test
    fun usageParsingToleratesMissingFields() {
        val buckets = parseAgyUsage(
            """{"command":{"data":{"groups":[{"name":"Gemini Models","buckets":[
                {"name":"Weekly Limit Remaining","remaining_fraction":0.5,
                 "reset_time":"2027-01-02T17:12:47Z"},
                {"name":"Five Hour Limit Remaining"}]}]}}}""",
        )
        assertEquals(2, buckets.size)
        assertEquals(0.5, buckets[0].remainingFraction ?: -1.0, 0.001)
        assertNull(buckets[1].remainingFraction)
        assertTrue(parseAgyUsage("not json").isEmpty())
        assertTrue(parseAgyUsage("{}").isEmpty())
    }

    @Test
    fun notInstalledDetection() {
        assertTrue(agyLooksNotInstalled("agy: command not found", 127))
        assertTrue(agyLooksNotInstalled("", 127))
    }

    @Test
    fun metadataUpdatesFoldIntoFolderState() {
        val folder = AcpClientItemFolder()
        folder.onSessionUpdate(obj("{\"update\":{\"sessionUpdate\":\"current_mode_update\",\"currentModeId\":\"plan\"}}"))
        folder.onSessionUpdate(obj("{\"update\":{\"sessionUpdate\":\"current_model_update\",\"currentModelId\":\"m1\"}}"))
        folder.onSessionUpdate(
            obj(
                "{\"update\":{\"sessionUpdate\":\"available_commands_update\"," +
                    "\"availableCommands\":[{\"name\":\"/usage\",\"description\":\"Quota\"},{\"name\":\"compact\"}]}}",
            ),
        )
        folder.onSessionUpdate(
            obj("{\"update\":{\"sessionUpdate\":\"usage_update\",\"used\":100,\"size\":1000,\"inputTokens\":10,\"outputTokens\":5}}"),
        )
        assertEquals("plan", folder.currentModeId)
        assertEquals("m1", folder.currentModelId)
        assertEquals(listOf("usage", "compact"), folder.availableCommands.map { it.name })
        assertTrue(folder.lastUsageLine.orEmpty().contains("context 100/1000"))
        folder.clear()
        assertNull(folder.currentModeId)
        assertTrue(folder.availableCommands.isEmpty())
        assertTrue(folder.snapshot().isEmpty())
    }

    @Test
    fun toolDiffRawOutputAndLocationsPreserved() {
        val folder = AcpClientItemFolder()
        folder.onSessionUpdate(
            obj(
                "{\"update\":{\"sessionUpdate\":\"tool_call\",\"toolCallId\":\"t1\",\"title\":\"Edit\"," +
                    "\"locations\":[{\"path\":\"/root/a.kt\"}],\"content\":[{\"type\":\"diff\",\"path\":\"a.kt\"," +
                    "\"oldText\":\"one\\ntwo\",\"newText\":\"one\\nthree\"}]}}",
            ),
        )
        folder.onSessionUpdate(
            obj("{\"update\":{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"t1\",\"status\":\"completed\",\"rawOutput\":\"ok\"}}"),
        )
        val tool = folder.snapshot()[0] as AcpClientItem.ToolCall
        assertEquals(listOf("/root/a.kt"), tool.locations)
        assertEquals("ok", tool.rawOutput)
        val diff = tool.diffText.orEmpty()
        assertTrue(diff.contains("--- a/a.kt"))
        assertTrue(diff.contains("-two"))
        assertTrue(diff.contains("+three"))
        assertNull(tool.contentText)
    }

    @Test
    fun modeModelOptionsAndCloseParams() {
        val result = obj(
            "{\"modes\":{\"currentModeId\":\"default\",\"availableModes\":[{\"id\":\"default\",\"name\":\"Default\"},{\"id\":\"plan\"}]}," +
                "\"models\":{\"currentModelId\":\"m1\",\"availableModels\":[{\"modelId\":\"m1\",\"name\":\"Model One\"}]}}",
        )
        assertEquals(listOf("Default", "plan"), acpAvailableModes(result).map { it.name })
        assertEquals("m1", acpCurrentModelId(result))
        assertEquals("Model One", acpAvailableModels(result)[0].name)
        assertTrue(acpSessionCloseParams("s1").toString().contains("s1"))
    }

    @Test
    fun loginFallbackAndSandboxLibcDetection() {
        assertTrue(agyLoginFormUnsupported("error: unknown flag: --login"))
        assertFalse(agyLoginFormUnsupported("waiting for authorization"))
        assertEquals("musl", agySandboxLibc("LIBC=musl"))
        assertEquals("glibc", agySandboxLibc("noise LIBC=glibc"))
        assertNull(agySandboxLibc("nothing"))
    }

    @Test
    fun promptUsageIncludesThinkingAndCache() {
        val line = acpPromptUsageLine(
            obj("{\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"thinkingTokens\":3,\"cacheReadTokens\":7,\"totalTokens\":18}}"),
        )
        assertTrue(line.orEmpty().contains("think 3"))
        assertTrue(line.orEmpty().contains("cache 7"))
    }
}
