package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpClientProtocolTest {
    @Test
    fun tokenCountFormatsCompactly() {
        assertEquals("0", acpFormatTokenCount(0))
        assertEquals("999", acpFormatTokenCount(999))
        assertEquals("1K", acpFormatTokenCount(1000))
        assertEquals("12.5K", acpFormatTokenCount(12500))
        assertEquals("1M", acpFormatTokenCount(1048576))
        assertEquals("1.5M", acpFormatTokenCount(1500000))
    }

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
        assertEquals(100L, folder.lastUsage?.contextUsed)
        assertEquals(1000L, folder.lastUsage?.contextSize)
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

    @Test
    fun sessionListDeduplicatesIds() {
        val result = obj(
            "{\"sessions\":[{\"sessionId\":\"a\"},{\"sessionId\":\"a\",\"title\":\"dup\"}]}",
        )
        assertEquals(1, acpParseSessionList(result).size)
    }

    private fun sessionOver(input: String): AgyClientSession = AgyClientSession(
        AgyProcessHandle(
            reader = java.io.BufferedReader(java.io.StringReader(input)),
            writer = java.io.BufferedWriter(java.io.StringWriter()),
            exitCodeProvider = { 0 },
            closeAction = {},
        ),
    )

    @Test
    fun deadSessionRequestThrowsRemoteException() = kotlinx.coroutines.runBlocking {
        val session = sessionOver("")
        kotlinx.coroutines.withTimeout(5_000) { session.alive.first { !it } }
        val error = runCatching {
            session.request("session/new", obj("{}"))
        }.exceptionOrNull()
        assertTrue(error is AgyRemoteException)
        session.close()
    }

    @Test
    fun overlongAgentLineEndsSessionInsteadOfCrashing() = kotlinx.coroutines.runBlocking {
        val session = sessionOver("x".repeat(1_000_001))
        val event = kotlinx.coroutines.withTimeout(10_000) {
session.events.first { it is AgyClientEvent.AgentExited }
        }
        assertTrue(event is AgyClientEvent.AgentExited)
        session.close()
    }

    @Test
    fun rawOutputObjectFlattensWithoutLiteralEscapes() {
        val folder = AcpClientItemFolder()
        folder.onSessionUpdate(
            obj(
                "{\"update\":{\"sessionUpdate\":\"tool_call_update\"," +
                    "\"toolCallId\":\"t1\",\"title\":\"execute\",\"kind\":\"execute\"," +
                    "\"rawOutput\":{\"output\":\"line1\\r\\nline2\",\"exitCode\":0}}}",
            ),
        )
        val tool = folder.snapshot().filterIsInstance<AcpClientItem.ToolCall>().single()
        assertEquals("line1\r\nline2", tool.rawOutput)
    }

    @Test
    fun unescapeRestoresDoubleEncodedSequencesOnly() {
        assertEquals("a\nb\tc", acpUnescapeDisplayText("a\\r\\nb\\tc"))
        assertEquals("path\\name", acpUnescapeDisplayText("path\\name"))
    }

    @Test
    fun knownOptionLabelsMapAndUnknownPassesThrough() {
        assertEquals("mode_default", acpKnownOptionLabelKey("default", "Default"))
        assertEquals(
            "mode_accept_edits",
            acpKnownOptionLabelKey("acceptEdits", "Accept edits"),
        )
        assertEquals("mode_plan", acpKnownOptionLabelKey(null, "Plan"))
        assertEquals("allow", acpKnownOptionLabelKey("allow", "Allow", "allow_once"))
        assertEquals("deny", acpKnownOptionLabelKey("deny", "Deny"))
        assertNull(acpKnownOptionLabelKey("custom_mode", "Custom Mode"))
    }

    @Test
    fun knownSlashCommandsMapAndUnknownPassesThrough() {
        assertEquals("goal", acpKnownSlashCommandKey("goal"))
        assertEquals("compact", acpKnownSlashCommandKey("/compact"))
        assertEquals("schedule", acpKnownSlashCommandKey("Schedule"))
        assertEquals("teamwork", acpKnownSlashCommandKey("teamwork"))
        assertEquals("learn", acpKnownSlashCommandKey("/learn"))
        assertEquals("agycustomizations", acpKnownSlashCommandKey("agy-customizations"))
        assertEquals("antigravityguide", acpKnownSlashCommandKey("antigravity-guide"))
        assertEquals("runworkflow", acpKnownSlashCommandKey("run-workflow"))
        assertEquals("swarm", acpKnownSlashCommandKey("swarm"))
        assertNull(acpKnownSlashCommandKey("custom-command"))
        assertNull(acpKnownSlashCommandKey(""))
    }

    @Test
    fun renderMessagesGroupsAgentPartsAndCapsOutput() {
        val items = listOf(
            AcpClientItem.UserText("u1", "hi"),
            AcpClientItem.ThoughtText("t1", "thinking"),
            AcpClientItem.ToolCall(
                key = "k1",
                toolCallId = "c1",
                title = "execute",
                kind = "execute",
                status = "completed",
                rawInput = "{\"command\":\"ls\"}",
                contentText = null,
                rawOutput = "x".repeat(20_050),
            ),
            AcpClientItem.AgentText("a1", "done"),
        )
        val messages = acpRenderMessages(items, "TRUNCATED")
        assertEquals(2, messages.size)
        assertEquals(me.rerere.ai.core.MessageRole.USER, messages[0].role)
        assertEquals(3, messages[1].parts.size)
        val tool = messages[1].parts[1] as me.rerere.ai.ui.UIMessagePart.Tool
        val output = (tool.output.single() as me.rerere.ai.ui.UIMessagePart.Text).text
        assertTrue(output.endsWith("TRUNCATED"))
        assertTrue(output.length < 20_100)
    }

    @Test
    fun groupModelsByBaseWithTiers() {
        val models = listOf(
            AcpSessionOption("a", "Gemini Neon (High)"),
            AcpSessionOption("b", "Gemini Neon (Low)"),
            AcpSessionOption("c", "Claude Opus 5.5 (High)"),
            AcpSessionOption("d", "Orchestrator (Neon)"),
        )
        val groups = acpGroupModels(models)
        assertEquals(listOf("Gemini Neon", "Claude Opus 5.5", "Orchestrator"), groups.map { it.first })
        assertEquals(2, groups[0].second.size)
        assertEquals("High", acpModelTier("Gemini Neon (High)"))
        assertNull(acpModelTier("Plain"))
    }

    @Test
    fun localizeUsageTextCompactsCounts() {
        val labels = AcpUsageLabels(
            session = "S", quota = "Q", context = "C", totalTokens = "T",
            geminiModels = "G", claudeGptModels = "CG",
            weeklyRemaining = "W", fiveHourRemaining = "F", resets = "R",
        )
        val text = "Session\n- Context: 0 / 1048576 tokens (0%)\n" +
            "- Total tokens: 41762\nQuota\n- Gemini Models\n" +
            "  - Weekly Limit Remaining: 86% (resets 2027-01-03 01:12 CST)\n" +
            "  - Five Hour Limit Remaining: 99%\n- Claude and GPT models"
        val out = acpLocalizeUsageText(text, labels)
        assertTrue(out.contains("C: 0 / 1M (0%)"))
        assertTrue(out.contains("T: 41.8K"))
        assertTrue(out.contains("W: 86% (R 2027-01-03 01:12 CST)"))
        assertTrue(out.contains("F: 99%"))
        assertTrue(!out.contains("1048576"))
        assertEquals("hello Quota", acpLocalizeUsageText("hello Quota", labels))
    }

    @Test
    fun reconnectBackoffIsBounded() {
        assertEquals(2_000L, acpReconnectDelayMillis(1))
        assertEquals(5_000L, acpReconnectDelayMillis(2))
        assertEquals(10_000L, acpReconnectDelayMillis(3))
        assertNull(acpReconnectDelayMillis(4))
        assertNull(acpReconnectDelayMillis(0))
    }

    @Test
    fun reconnectBackoffHonoursSettings() {
        assertNull(acpReconnectDelayMillis(1, maxAttempts = 0, baseDelaySeconds = 2))
        assertEquals(5_000L, acpReconnectDelayMillis(1, maxAttempts = 5, baseDelaySeconds = 5))
        assertEquals(12_500L, acpReconnectDelayMillis(2, maxAttempts = 5, baseDelaySeconds = 5))
        assertEquals(25_000L, acpReconnectDelayMillis(5, maxAttempts = 5, baseDelaySeconds = 5))
        assertNull(acpReconnectDelayMillis(6, maxAttempts = 5, baseDelaySeconds = 5))
    }

    @Test
    fun channelKeyAndTurboMigration() {
        val ssh = agyChannelKey("ssh", "flld", "", "", 8765)
        val direct = agyChannelKey("direct", "flld", "", "Host.Local", 8765)
        assertEquals("ssh:flld", ssh)
        assertEquals("direct:host.local:8765", direct)
        // No per-channel entry yet: the legacy global value is the initial.
        assertEquals(true, agyTurboFor(emptyMap(), legacyGlobal = true, ssh))
        assertEquals(false, agyTurboFor(emptyMap(), legacyGlobal = false, ssh))
        // An explicit entry wins for its channel only.
        val byChannel = mapOf(ssh to false)
        assertEquals(false, agyTurboFor(byChannel, legacyGlobal = true, ssh))
        assertEquals(true, agyTurboFor(byChannel, legacyGlobal = true, direct))
    }

    @Test
    fun cwdPresetValidation() {
        assertEquals(true, agyCwdLooksValid(""))
        assertEquals(true, agyCwdLooksValid("/home/user/project"))
        assertEquals(true, agyCwdLooksValid("~/project"))
        assertEquals(true, agyCwdLooksValid("C:\\work"))
        assertEquals(false, agyCwdLooksValid("relative/path"))
        assertEquals(false, agyCwdLooksValid("/home/user/\nproject"))
    }

    @Test
    fun defaultModeResolution() {
        val available = listOf("default", "acceptEdits", "plan")
        assertEquals("acceptEdits", agyResolveDefaultModeId(available, "accept-edits"))
        assertEquals("plan", agyResolveDefaultModeId(available, "plan"))
        assertNull(agyResolveDefaultModeId(available, "yolo"))
        assertNull(agyResolveDefaultModeId(available, ""))
    }
}
