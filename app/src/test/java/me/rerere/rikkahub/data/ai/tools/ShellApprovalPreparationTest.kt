package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShellApprovalPreparationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private var harness: TestWorkspaceRepository? = null

    @After
    fun tearDown() {
        harness?.close()
    }

    @Test
    fun `expanded preset shown to approval and same command reaches execute`() = runBlocking {
        val baseDir = tempFolder.newFolder("workspace-base")
        val workspaceId = "synthetic-workspace"
        harness = newTestWorkspaceRepository(
            baseDir = baseDir,
            dao = listBackedWorkspaceDao(
                listOf(WorkspaceEntity(id = workspaceId, name = "Synthetic", root = "default", createdAt = 1, updatedAt = 1)),
            ),
            context = RuntimeEnvironment.getApplication(),
        )
        val repository = requireNotNull(harness).repository
        val layout = requireNotNull(repository.layout(workspaceId))
        val presetsPath = shellPresetsPath(layout)
        val presetsFile = File(harness!!.filesDir, SHELL_PRESETS_RELATIVE_PATH)
        presetsFile.parentFile?.mkdirs()
        presetsFile.writeText("""{"show-value":"printf '%s' ${'$'}{VALUE}"}""")
        val sourceTool = createWorkspaceTools(workspaceId, repository).single { it.name == "workspace_shell" }
        var executedInput: JsonElement? = null
        val tool: Tool = sourceTool.copy(
            execute = { input ->
                executedInput = input
                listOf(UIMessagePart.Text("synthetic shell execution"))
            },
        )
        val model = Model(modelId = "shell-approval-preparation-test")
        val setting = ProviderSetting.OpenAI()
        val rawInput = buildJsonObject {
            put("workspace", "Synthetic#syntheti")
            put("preset", "show-value")
            put("command", "printf '%s' this-command-is-ignored")
            put("preset_args", buildJsonObject { put("VALUE", "shown-after-expansion") })
        }
        val expected = "printf '%s' shown-after-expansion"
        val directPreparation = sourceTool.prepareForApproval(rawInput)
        assertTrue("the preset must prepare successfully", directPreparation is ToolApprovalPreparation.Prepared)
        val directPreparedInput = (directPreparation as ToolApprovalPreparation.Prepared).input.jsonObject
        assertEquals(expected, directPreparedInput["command"]?.jsonPrimitive?.content)
        // The approved input is prepared a second time before execute, when the
        // preset is already expanded away; the ignored-command marker must
        // survive that pass so the result can report the dropped command.
        val secondPreparation = sourceTool.prepareForApproval(directPreparedInput)
        assertTrue(secondPreparation is ToolApprovalPreparation.Prepared)
        val secondPreparedInput = (secondPreparation as ToolApprovalPreparation.Prepared).input.jsonObject
        assertTrue(
            "ignored-command marker must survive the second prepare",
            shellIgnoredCommandFromPreparedArgs(secondPreparedInput),
        )
        var providerCalls = 0
        val provider = TestProvider { _, _, _ ->
            providerCalls++
            if (providerCalls == 1) {
                TextGenerationResult(
                    id = "shell-call",
                    model = model.modelId,
                    message = UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Tool("shell-call-id", tool.name, rawInput.toString())),
                    ),
                    finishReason = "tool_calls",
                )
            } else {
                TextGenerationResult(
                    id = "shell-finished",
                    model = model.modelId,
                    message = UIMessage.assistant("done"),
                    finishReason = "stop",
                )
            }
        }
        var approvalInput: JsonElement? = null
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model))

            override suspend fun decideApproval(
                tool: UIMessagePart.Tool,
                declaredApproval: Boolean,
            ): ToolApprovalState {
                assertTrue("workspace_shell must remain approval-gated", declaredApproval)
                approvalInput = tool.inputAsJson()
                presetsFile.writeText("""{"show-value":"printf '%s' changed-after-approval"}""")
                return ToolApprovalState.Approved(me.rerere.ai.ui.APPROVAL_SCOPE_ONCE)
            }
        }
        val events = mutableListOf<AgentEvent>()
        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = setting,
                messages = listOf(UIMessage.user("start")),
                tools = listOf(tool),
                stream = false,
                maxSteps = 3,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)

        val approved = checkNotNull(approvalInput)
        assertEquals(expected, approved.jsonObject["command"]?.jsonPrimitive?.content)
        assertEquals(workspaceId, approved.jsonObject["workspace"]?.jsonPrimitive?.content)
        assertFalse("preset data must not be re-read during execute", "preset" in approved.jsonObject)
        assertTrue("the ignored explicit command remains visible in the result metadata", shellIgnoredCommandFromPreparedArgs(approved.jsonObject))
        val executed = checkNotNull(executedInput)
        assertEquals(approved, executed)
        val (executionCommand, presetError) = resolveShellCommandOrError(
            repository,
            workspaceId,
            presetsPath,
            executed.jsonObject,
        )
        assertEquals(null, presetError)
        assertEquals("execution must use the command the user approved", expected, executionCommand)
        val visiblePart = events.filterIsInstance<AgentEvent.MessageUpdated>()
            .flatMap { it.message.getTools() }
            .last { it.toolCallId == "shell-call-id" }
        assertEquals(expected, visiblePart.inputAsJson().jsonObject["command"]?.jsonPrimitive?.content)
    }

    @Test
    fun `missing preset arguments become a visible preparation failure`() = runBlocking {
        val workspaceId = "synthetic-workspace-missing-arg"
        harness = newTestWorkspaceRepository(
            baseDir = tempFolder.newFolder("workspace-missing-arg"),
            dao = listBackedWorkspaceDao(
                listOf(WorkspaceEntity(id = workspaceId, name = "Synthetic", root = "default", createdAt = 1, updatedAt = 1)),
            ),
            context = RuntimeEnvironment.getApplication(),
        )
        val repository = harness!!.repository
        val presetsFile = File(harness!!.filesDir, SHELL_PRESETS_RELATIVE_PATH)
        presetsFile.parentFile?.mkdirs()
        presetsFile.writeText("""{"needs-value":"printf '%s' ${'$'}{VALUE}"}""")
        val tool = createWorkspaceTools(workspaceId, repository).single { it.name == "workspace_shell" }
        val result = tool.prepareForApproval(
            buildJsonObject {
                put("workspace", "Synthetic#syntheti")
                put("preset", "needs-value")
            },
        )

        assertTrue(result is ToolApprovalPreparation.Failed)
        assertTrue((result as ToolApprovalPreparation.Failed).output.isNotEmpty())
    }


    @Test
    fun `non utf8 presets file reports corrupted and non utf8 overwrite skips diff`() = runBlocking {
        val baseDir = tempFolder.newFolder("workspace-base-nontext")
        val workspaceId = "synthetic-workspace"
        harness = newTestWorkspaceRepository(
            baseDir = baseDir,
            dao = listBackedWorkspaceDao(
                listOf(WorkspaceEntity(id = workspaceId, name = "Synthetic", root = "default", createdAt = 1, updatedAt = 1)),
            ),
            context = RuntimeEnvironment.getApplication(),
        )
        val repository = requireNotNull(harness).repository
        val layout = requireNotNull(repository.layout(workspaceId))
        val presetsPath = shellPresetsPath(layout)
        val presetsFile = File(requireNotNull(harness).filesDir, SHELL_PRESETS_RELATIVE_PATH)
        presetsFile.parentFile?.mkdirs()
        presetsFile.writeBytes(byteArrayOf(0x7B, 0xFF.toByte(), 0xFE.toByte(), 0x7D))

        val (command, presetError) = resolveShellCommandOrError(
            repository,
            workspaceId,
            presetsPath,
            buildJsonObject { put("preset", "anything") },
        )
        assertEquals(null, command)
        assertTrue("expected preset_file_corrupted, got $presetError", requireNotNull(presetError).contains("preset_file_corrupted"))

        val noteFile = File(requireNotNull(harness).filesDir, "note.txt")
        noteFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01))
        // 写入走 rootfs shell 里的绝对路径（/workspace 为挂载点）：普通 JVM 跑单测时没有该挂载，
        // 非 root 环境也建不了 /workspace → 只在宿主确实可写该路径时验证这一段。
        org.junit.Assume.assumeTrue(
            "host cannot write ${layout.workspaceDir} (no rootfs mount)",
            File(layout.workspaceDir).let { it.isDirectory && it.canWrite() },
        )
        val writeTool = createWorkspaceTools(workspaceId, repository).single { it.name == "workspace_write_file" }
        val parts = writeTool.execute(
            buildJsonObject {
                put("workspace", "Synthetic#syntheti")
                put("path", layout.workspaceDir + "/note.txt")
                put("text", "replacement")
            },
        )
        val text = (parts.single() as UIMessagePart.Text).text
        assertTrue("expected diff_skipped note, got $text", text.contains("diff_skipped"))
    }

    private class TestProvider(
        private val generate: suspend (ProviderSetting, List<UIMessage>, TextGenerationParams) -> TextGenerationResult,
    ) : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()
        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = generate(providerSetting, messages, params)
        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<me.rerere.ai.ui.StreamChunk> = flow { error("streaming is not used in this synthetic test") }
        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = flow { error("image generation is not used in this synthetic test") }
    }
}
