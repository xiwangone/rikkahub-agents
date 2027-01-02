package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.common.log.AppLogger
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.inject.BackgroundInjectedSecrets
import me.rerere.rikkahub.data.ai.tools.inject.maskInjectedValues
import me.rerere.rikkahub.data.repository.SshCredentialUnavailableException
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import org.koin.java.KoinJavaComponent.getKoin
import java.util.Base64

private const val TAG = "WorkspaceTools"

/** Note attached when write_file replaced a non-UTF-8 original (diff skipped). */
internal const val WRITE_FILE_ORIGINAL_NOT_TEXT_NOTE =
    "The previous file content was not UTF-8 text; it was replaced and no diff is shown."

val WorkspaceToolDefaultApprovals: Map<String, Boolean> = mapOf(
    "workspace_read_file" to false,
    "workspace_write_file" to false,
    "workspace_edit_file" to false,
    "workspace_apply_edits" to false,
    // 删除类操作默认审批; workspace_delete_file 进入可恢复回收区, purge 另有逐次中央审批。
    "workspace_delete_file" to true,
    "workspace_restore_deleted_file" to false,
    "workspace_purge_deleted_file" to true,
    "workspace_move_file" to false,
    "workspace_copy_file" to false,
    "workspace_shell" to true,
)

/** 绑定工作区的类型, 工具描述按它区分措辞: 沙箱不是远程 SSH 主机, 也不是手机 Rootfs。 */
internal enum class WorkspaceToolKind { LOCAL, SSH, SANDBOX }

fun resolveWorkspaceToolApproval(name: String, overrides: Map<String, Boolean>): Boolean =
    overrides[name] ?: WorkspaceToolDefaultApprovals[name] ?: false

/**
 * Workspace approval, now on the central model. The declared approval of a
 * workspace tool is the central [ToolApprovalDefaults.requiresApproval] plus
 * the per-workspace override (the workspace's own setting page / stored JSON)
 * — the override is one input to the central decision, not a parallel
 * approval system. A workspace switch can only ADD approval (turn a
 * centrally-free tool on), never remove a central gate: workspace_shell is
 * in [ToolApprovalDefaults.ALWAYS_ASK], so it stays gated even if a
 * workspace's overrides say otherwise.
 *
 * Note: persistent "Always Allow" grants never apply to `workspace_` names
 * by design ([me.rerere.rikkahub.data.preferences.ToolApprovalPreferences]
 * filters them out), so workspace_shell in a headless fire only passes with
 * YOLO; in a chat it is covered by YOLO, "Allow for this chat", or a
 * per-call tap. That filter is deliberate (grants are scoped per workspace)
 * and is NOT changed here.
 */
fun resolveWorkspaceToolApprovalWithCentral(name: String, overrides: Map<String, Boolean>): Boolean =
    ToolApprovalDefaults.requiresApproval(name) || resolveWorkspaceToolApproval(name, overrides)

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    extraWorkspaceIds: Set<String> = emptySet(),
    excludedWorkspaceIds: Set<String> = emptySet(),
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    val workspace = workspaceRepository.getById(workspaceId) ?: return emptyList()
    val layout = workspaceRepository.layout(workspaceId) ?: return emptyList()
    val approvalOverrides = workspace.toolApprovalOverrides()
    // 预载全部工作区的 layout/overrides：审批判定按调用参数里的目标工作区走，
    // 不能只看绑定区——否则切到另一个工作区写入时，目标区的开关与可写区
    // 都不生效，等于绕过审批。
    val allWorkspaces = workspaceRepository.getAll().filter { it.id !in excludedWorkspaceIds }
    val approval = WorkspaceApprovalContext(
        boundId = workspaceId,
        targets = allWorkspaces.associate { ws ->
            ws.id to WorkspaceApprovalTarget(
                layout = if (ws.id == workspaceId) layout else workspaceRepository.layout(ws.id),
                overrides = ws.toolApprovalOverrides(),
            )
        } + (workspaceId to WorkspaceApprovalTarget(layout, approvalOverrides)),
        labelToIds = allWorkspaces.groupBy({ it.label().lowercase() }, { it.id }),
        excludedIds = excludedWorkspaceIds,
    )

    // 绑定集 label（主区 + 额外绑定中仍存在的）：多区时 workspace 参数必填化。
    // 不收紧可达范围，执行期仍接受全部已建工作区的 label/id。
    val boundLabels = (listOf(workspaceId) + extraWorkspaceIds.filter { it !in excludedWorkspaceIds })
        .distinct()
        .mapNotNull { id -> allWorkspaces.firstOrNull { it.id == id }?.label() }
    val shellCwd = cwd?.let(layout::relativeToWorkspace)
    // 后台工具按绑定集任一支持即下发（主区沙箱不支持、额外绑本地/SSH 时仍可用）；
    // 目标区不支持时执行期仓库层报错明示。
    val supportsBackground = allWorkspaces
        .filter { it.id == workspaceId || it.id in extraWorkspaceIds }
        .any { it.capabilities().backgroundShell }
    // 沙箱主区的类型与公网状态写进 shell 工具描述，模型不用猜链接拼法。
    val sandboxNote = if (workspace.isSandbox()) {
        val sandboxConfig = runCatching { workspace.sandboxSettings() }.getOrNull()
        val provider = sandboxConfig?.providerType?.name ?: "unknown"
        if (sandboxConfig?.allowPublicTraffic == true) {
            "This workspace is a sandbox ($provider) with public port access ON: commands get " +
                "SANDBOX_HOST in their environment and a service on port <port> is reachable at " +
                "https://<port>-\$SANDBOX_HOST. Anyone with the link can open it; links die when " +
                "the session pauses (idle) or is reset."
        } else {
            "This workspace is a sandbox ($provider) with public port access OFF: there is no " +
                "public address and SANDBOX_HOST is not set. Do not invent a public URL."
        }
    } else {
        null
    }
    val kind = when {
        workspace.isSandbox() -> WorkspaceToolKind.SANDBOX
        workspace.isSsh() -> WorkspaceToolKind.SSH
        else -> WorkspaceToolKind.LOCAL
    }

    val workspaceTools = buildList {
        add(createListTool(workspaceRepository, excludedWorkspaceIds))
        add(createReadFileTool(workspaceId, layout, approval, workspaceRepository, kind))
        add(createWriteFileTool(workspaceId, layout, approval, workspaceRepository, kind))
        add(createEditFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createApplyEditsTool(workspaceId, approval, workspaceRepository))
        add(createDeleteFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createRestoreDeletedFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createPurgeDeletedFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createMoveFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createCopyFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createDiffFileTool(workspaceId, layout, approval, workspaceRepository))
        add(createShellTool(workspaceId, layout, approval, workspaceRepository, shellCwd, supportsBackground, sandboxNote, kind))
        add(createCreateFolderTool(workspaceId, layout, approval, workspaceRepository))
        add(createReadFolderTool(workspaceId, layout, approval, workspaceRepository))
        // 后台任务：本地跑在本机进程里，远程走 SSH detached 进程（见 RemoteBackgroundTasks）；
        // 两边都由 backgroundShell 位开关，仓库层按类型分流，工具不用分本地/远程两套。
        if (supportsBackground) {
            add(createRunBackgroundTool(workspaceId, layout, approval, workspaceRepository, shellCwd))
            add(createBackgroundStatusTool(workspaceId, approval, workspaceRepository))
            add(createBackgroundKillTool(workspaceId, approval, workspaceRepository))
        }
        add(createSearchCodeTool(workspaceId, layout, approval, workspaceRepository, shellCwd))
    }.map { tool ->
        if (boundLabels.size < 2) {
            tool
        } else {
            tool.copy(parameters = { requireWorkspaceParam(tool.parameters(), boundLabels) })
        }
    }
    return workspaceTools + me.rerere.agenttools.createAgentTools(
        AppAgentWorkspaceIO(workspaceId, workspaceRepository),
        approvalOverrides,
    ).map { t ->
        // agent-tools 在模块边界外、没有 workspace 参数：多区绑定时明示只打主工作区。
        val noted = if (boundLabels.size < 2) {
            t
        } else {
            t.copy(
                description = t.description +
                    " Note: this tool always operates on the main bound workspace " +
                    "(${boundLabels.first()}); use the workspace_* tools with an explicit " +
                    "'workspace' label for the other bound workspaces.",
            )
        }
        // Central opt-in, same as LocalTools: the agent-tools module can't see
        // ToolApprovalDefaults (module boundary), so the central gate is
        // applied here. Today none of the 5 names is in ALWAYS_ASK, so this
        // is a no-op — it exists so the central set stays the input.
        if (ToolApprovalDefaults.requiresApproval(noted.name)) noted.copy(needsApproval = { true }) else noted
    }
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

private fun createReadFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
    kind: WorkspaceToolKind = WorkspaceToolKind.LOCAL,
) = Tool(
    name = "workspace_read_file",
    description = buildString {
        when (kind) {
            WorkspaceToolKind.SSH -> {
                append("Read a file on the assistant's bound remote SSH workspace host. ")
                append("Paths must be absolute on the remote machine; use ${layout.workspaceDir} for the workspace files area ")
                append("(local Rootfs mounts like /workspace, /upload, /skills, /tool_outputs, and Android /sdcard do not exist on the remote host — use read_file / write_text_file / list_files for local device files, including the app skill directory at /skills/...). ")
            }
            WorkspaceToolKind.SANDBOX -> {
                append("Read a file inside the assistant's bound sandbox workspace (an isolated sandbox session, not a remote SSH host and not the phone). ")
                append("Paths must be absolute inside the sandbox; use ${layout.workspaceDir} for the workspace files area ")
                append("(phone paths like /sdcard and the app skill directory /skills/... are not inside the sandbox — use read_file / write_text_file / list_files for local device files). ")
            }
            WorkspaceToolKind.LOCAL -> {
                append("Read a file using the assistant's bound workspace Rootfs. Paths must be absolute inside Rootfs. ")
                append("Use ${layout.workspaceDir} for the workspace files area. NOTE: use read_file instead for files ")
                append("on the device outside the workspace Rootfs. ")
            }
        }
        append("Supports UTF-8 text files and image files (png, jpg, jpeg, gif, webp, bmp, svg, heic, heif, avif, ico). ")
        append("Non-text (binary) files are returned as base64 with \"binary\": true, \"size\" and \"base64\" fields. ")
        append("The whole file is read into memory first and must be at most 8MB; larger files are rejected even with start_line / end_line — inspect those with workspace_shell (head/tail/grep) or workspace_search_code instead. ")
        append("Large text files can be read in slices: pass start_line / end_line (1-based, inclusive). ")
        append("Set with_line_numbers=true to prefix each returned line with its line number.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                putWorkspaceProperty()
                put("start_line", buildJsonObject {
                    put("type", "integer")
                    put("description", "Optional 1-based first line to return (inclusive). Omit to start at line 1.")
                })
                put("end_line", buildJsonObject {
                    put("type", "integer")
                    put("description", "Optional 1-based last line to return (inclusive). Omit to read to the end.")
                })
                put("with_line_numbers", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Prefix each returned line with its line number (e.g. '12| ...'). Defaults to false.")
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { approval.needsApproval("workspace_read_file", it) },
    execute = {
        val args = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val path = args.absolutePath("path")
        val targetWorkspaceId = resolveTargetWorkspaceId(workspaceRepository, args, workspaceId, approval.excludedIds)
        if (path.isImagePath()) {
            workspaceRepository.readImageInRootfs(targetWorkspaceId, path)
        } else {
            val bytes = workspaceRepository.readRootfsBuffer(targetWorkspaceId, path).toByteArray()
            // 二进制内容不按 UTF-8 文本返回：乱码会被 AI 当成文本误判，改走 base64；
            // 本地 Rootfs 与远程 SSH 共用 readRootfsBuffer，两条路径一次覆盖
            if (bytes.isBinaryContent()) {
                // 二进制凭据（.p12/.jks/.key 等）整个文件就是机密，无法按行掩值：
                // 不外带 base64，只回脱敏标记（先于尺寸检查，避免大文件报错盖过脱敏语义）。
                if (isSensitiveCredentialPath(path)) {
                    return@Tool listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("path", path)
                                put("binary", true)
                                put("redacted", true)
                                put("size", bytes.size)
                                put("note", CREDENTIAL_WITHHELD_NOTE)
                            }.toString()
                        )
                    )
                }
                requireInlineBase64Size(bytes.size, path)
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path)
                            put("binary", true)
                            put("size", bytes.size)
                            put("base64", Base64.getEncoder().encodeToString(bytes))
                        }.toString()
                    )
                )
            }
            val rawText = bytes.toString(Charsets.UTF_8)
            // 凭证类文件（.env / 私钥 / .ssh 下等）只掩「值」，见 isSensitiveCredentialPath。
            val sensitive = isSensitiveCredentialPath(path)
            var text = if (sensitive) redactCredentialFileText(rawText) else rawText
            // 后台任务日志（.rikkahub-bg/<id>/log）是命令 stdout 的回显，可能含 `$$` 注入值：
            // 非敏感分支也要按本 workspace 的注入值掩一遍，堵住绕过 background_status 掩码的口子。
            if (!sensitive && isBackgroundTaskPath(path)) {
                text = maskInjectedValues(
                    text,
                    BackgroundInjectedSecrets.allForWorkspace(targetWorkspaceId),
                    BackgroundInjectedSecrets.retainedRules(),
                )
            }
            val result = formatReadFileTextResult(
                path = path,
                text = text,
                startLine = args.int("start_line"),
                endLine = args.int("end_line"),
                withLineNumbers = args.boolean("with_line_numbers") ?: false,
            )
            listOf(
                UIMessagePart.Text(
                    if (sensitive) {
                        JsonObject(result + mapOf("redacted" to JsonPrimitive(true))).toString()
                    } else {
                        result.toString()
                    },
                ),
            )
        }
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
    kind: WorkspaceToolKind = WorkspaceToolKind.LOCAL,
) = Tool(
    name = "workspace_write_file",
    description = buildString {
        append("Write a UTF-8 text file in the assistant's bound workspace. Paths must be absolute inside the workspace environment. ")
        append("Use ${layout.workspaceDir} for the workspace files area. ")
        append("overwrite defaults to TRUE here (unlike the device-side write_text_file, which defaults to false): an existing file is replaced unless you pass overwrite=false. ")
        when (kind) {
            WorkspaceToolKind.SSH ->
                append("This is a remote SSH workspace; use write_text_file for local Android device files.")
            WorkspaceToolKind.SANDBOX ->
                append("This is a sandbox workspace (not a remote SSH host); use write_text_file for local Android device files.")
            WorkspaceToolKind.LOCAL ->
                append("NOTE: use write_text_file instead for files on the Android device outside the workspace Rootfs.")
        }
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                    putWorkspaceProperty()
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "UTF-8 text content to write")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to overwrite an existing file. Defaults to TRUE (opposite of device-side write_text_file): pass false to fail instead of replacing an existing file.")
                })
                put("mode", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional octal file mode, e.g. 755 for scripts and binaries or 644 for plain text. Files written without it keep the environment's default permissions (usually not executable); pass 755 when the file must run.")
                })
            },
            required = listOf("path", "text"),
        )
    },
    needsApproval = { approval.needsApprovalForPath("workspace_write_file", it) },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val path = params.absolutePath("path")
        validateWorkspaceTargetPath(workspaceRepository, wsId, path)
        val text = params.string("text") ?: error("text is required")
        val overwrite = params.boolean("overwrite") ?: true
        val mode = sanitizeFileMode(params.string("mode"))
        // 执行前读旧内容（文件不存在 → 视为空）：新建文件 diff 全绿、覆盖写显示红绿改动。
        // 与 edit_file 保持一致：diff 存 metadata，不随工具结果发给模型、不占上下文。
        // Original exists but is not UTF-8 text: do not present it as a new file;
        // annotate the result and skip the diff.
        val originalRead = runCatching { workspaceRepository.readAbsoluteText(wsId, path) }
        val originalNotText = originalRead.exceptionOrNull() is WorkspaceFileNotTextException
        val originalText = originalRead.getOrNull()
        val entry = workspaceRepository.writeAbsoluteText(wsId, path, text, overwrite, mode)
        val diff = if (originalNotText) {
            null
        } else {
            me.rerere.rikkahub.data.vault.SecretMasker.mask(generateUnifiedDiff(originalText.orEmpty(), text, entry.path).orEmpty())
        }
        val resultJson = entry.toJson().let { json ->
            if (!originalNotText) json else JsonObject(json + ("diff_skipped" to JsonPrimitive(WRITE_FILE_ORIGINAL_NOT_TEXT_NOTE)))
        }
        listOf(
            UIMessagePart.Text(
                text = resultJson.toString(),
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

private fun createEditFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_edit_file",
    description = """
        Edit a UTF-8 file in the bound workspace (paths absolute, use ${layout.workspaceDir}).
        Single mode: replace old_text (must occur once; replace_all=true for every occurrence).
        Batch mode: pass `edits` — a list of {old_text, new_text} applied in order to the same file;
        a failing item aborts the whole batch without writing, so you never get a half-applied file.
        Whitespace-tolerant match is attempted when there is no exact hit.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                    putWorkspaceProperty()
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact text to replace (single mode)")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Replacement text (single mode)")
                })
                put("edits", buildJsonObject {
                    put("type", "array")
                    put(
                        "description",
                        "Batch mode: ordered list of {old_text, new_text} for the same file. " +
                            "When present, top-level old_text/new_text are ignored.",
                    )
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("old_text", buildJsonObject { put("type", "string") })
                            put("new_text", buildJsonObject { put("type", "string") })
                        })
                        put("required", buildJsonArray {
                            add(JsonPrimitive("old_text")); add(JsonPrimitive("new_text"))
                        })
                    })
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether to replace every occurrence. Defaults to false.")
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { approval.needsApprovalForPath("workspace_edit_file", it) },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val path = params.absolutePath("path")
        validateWorkspaceTargetPath(workspaceRepository, wsId, path)
        val replaceAll = params.boolean("replace_all") ?: false

        val original = workspaceRepository.readAbsoluteText(wsId, path)

        // 批量模式：一次提交多处替换（顺序应用）。任一处失败即整体失败且**不写盘** ——
        // 避免留下「改了一半」的文件（半成品比直接失败更难排查）。
        val batch = (params["edits"] as? JsonArray)?.takeIf { it.isNotEmpty() }
        val updatedText: String
        val replacementCount: Int
        // 「匹配策略」只有单条替换才有意义（批量由多条组成，策略可能不同，故不报）。
        var matchStrategy: String? = null
        if (batch != null) {
            var working = original
            var count = 0
            batch.forEachIndexed { index, element ->
                val item = element.jsonObjectOrNull ?: error("edits[$index] must be an object")
                val oldText = item.string("old_text") ?: error("edits[$index].old_text is required")
                val newText = item.string("new_text") ?: error("edits[$index].new_text is required")
                require(oldText.isNotEmpty()) { "edits[$index].old_text must not be empty" }
                // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
                val r =
                    try {
                        replaceText(working, oldText, newText, replaceAll)
                    } catch (e: IllegalArgumentException) {
                        error("edits[$index] failed: ${e.message} (path: $path)")
                    }
                working = r.updated
                count += r.replacements
            }
            updatedText = working
            replacementCount = count
        } else {
            val oldText = params.string("old_text") ?: error("old_text is required (or provide `edits`)")
            val newText = params.string("new_text") ?: error("new_text is required (or provide `edits`)")
            require(oldText.isNotEmpty()) { "old_text must not be empty" }
            // 逐级尝试 exact -> line_trimmed -> block_anchor 替换器, 见 TextReplacers.kt
            val r =
                try {
                    replaceText(original, oldText, newText, replaceAll)
                } catch (e: IllegalArgumentException) {
                    error("${e.message} (path: $path)")
                }
            updatedText = r.updated
            replacementCount = r.replacements
            matchStrategy = r.strategy
        }
        val entry = workspaceRepository.writeAbsoluteText(wsId, path, updatedText, overwrite = true)
        val diff = me.rerere.rikkahub.data.vault.SecretMasker.mask(generateUnifiedDiff(original, updatedText, entry.path).orEmpty())
        listOf(
            UIMessagePart.Text(
                text = buildJsonObject {
                    put("path", entry.path)
                    put("replacements", replacementCount)
                    matchStrategy?.let { if (it != ExactReplacer.name) put("matchStrategy", it) }
                    put("sizeBytes", entry.sizeBytes)
                    put("updatedAt", entry.updatedAt)
                }.toString(),
                // diff 存入 metadata 供 UI 渲染 diff view, 不会随工具结果发送给 API
                metadata = diff?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)


/**
 * shell 预设库在工作区内的固定位置（rootfs 绝对路径）。
 * 故意放在 `.agents/` 下：属**本地用户数据**，不应随任何仓库提交（模板可通用，实例只留在本地）。
 */
// —— diff_files：轻量文件对比（复用 generateUnifiedDiff, 超长行/输出截断防撑爆）——
internal const val MAX_DIFF_LINE_CHARS = 400
// 仅作 fallback（与设置上限 32K 一致）；正常走 settings.toolOutputMaxChars（默认 8K）。
// 旧值 40_000 > 全局 32K，属互相矛盾的冗余值（已统一）。
internal const val MAX_DIFF_TOTAL_CHARS = 32 * 1024

private fun createDiffFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "diff_files",
    description = """
        Compare two files inside the workspace (absolute paths). Returns a unified diff of a vs b.
        Reports explicitly when the two files are identical. Long diff lines are truncated and the
        total output is capped so it never overflows the context. Use for cross-repo porting,
        code review, or version comparison.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putWorkspaceProperty()
                put("a", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path of the first file inside the workspace (${layout.workspaceDir}/...).")
                })
                put("b", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path of the second file inside the workspace (${layout.workspaceDir}/...).")
                })
            },
            required = listOf("a", "b"),
        )
    },
    needsApproval = { approval.needsApproval("diff_files", it) },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val a = params.absolutePath("a")
        val b = params.absolutePath("b")
        val aText = workspaceRepository.readAbsoluteText(wsId, a)
        val bText = workspaceRepository.readAbsoluteText(wsId, b)
        val diff =
            me.rerere.rikkahub.data.vault.SecretMasker.mask(
                // 两个不同文件对比：头部分别用各自路径（否则 a/b 两侧显示同一个路径，看起来像方向反了）
                generateUnifiedDiff(aText, bText, a, newPath = b).orEmpty(),
            )
        val isSame = diff.isEmpty()
        // 增量摘要：只给数字，不占上下文（正文仍走 diff 字段与落盘机制）
        val (added, removed) = me.rerere.rikkahub.utils.diffLineCounts(diff)
        val hunks = diff.lineSequence().count { it.startsWith("@@") }
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("a", a)
                    put("b", b)
                    put("same", isSame)
                    put("added", added)
                    put("removed", removed)
                    put("hunks", hunks)
                    val diffLimit =
                        runCatching {
                            getKoin().get<me.rerere.rikkahub.data.datastore.SettingsStore>()
                                .settingsFlow.value.toolOutputMaxChars
                        }.getOrDefault(MAX_DIFF_TOTAL_CHARS)
                    put("diff", if (isSame) "" else limitDiffOutput(diff, diffLimit))
                }.toString(),
            ),
        )
    },
)


internal const val SHELL_APPROVAL_IGNORED_COMMAND_ARG = "_approval_ignored_command"
private val SHELL_APPROVAL_EXCLUDED_ARGUMENTS =
    setOf("preset", "preset_args", "workspace", SHELL_APPROVAL_IGNORED_COMMAND_ARG)

internal fun shellIgnoredCommandFromPreparedArgs(params: JsonObject): Boolean =
    params.boolean(SHELL_APPROVAL_IGNORED_COMMAND_ARG)
        ?: (!params.string("preset").isNullOrBlank() && !params.string("command").isNullOrBlank())

@Suppress("TooGenericExceptionCaught") // Convert resolver failures into visible tool output; cancellation is rethrown.
private suspend fun prepareShellApprovalInput(
    input: JsonElement,
    workspaceId: String,
    layout: WorkspaceLayout,
    workspaceRepository: WorkspaceRepository,
    excludedIds: Set<String> = emptySet(),
): ToolApprovalPreparation {
    val params = input.jsonObjectOrNull ?: JsonObject(emptyMap())
    if (params.string("preset").isNullOrBlank()) {
        // 参数原样返回：已批准的预设调用在执行前会再 prepare 一次，此时 preset
        // 已被展开移除，_approval_ignored_command 标记必须保留，执行结果才能
        // 告知模型它同时传入的 command 被忽略了。
        return ToolApprovalPreparation.Prepared(params)
    }

    return try {
        val targetWorkspaceId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, excludedIds)
        val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, targetWorkspaceId, layout)
        val presetsPath = shellPresetsPath(targetLayout)
        val (resolvedCommand, presetError) =
            resolveShellCommandOrError(workspaceRepository, targetWorkspaceId, presetsPath, params)
        when {
            presetError != null -> ToolApprovalPreparation.Failed(listOf(UIMessagePart.Text(presetError)))
            resolvedCommand == null -> {
                val error = ToolErrors.envelopeFor(
                    error = "invalid_argument",
                    message = "command is required (or provide `preset`)",
                ).toString()
                ToolApprovalPreparation.Failed(listOf(UIMessagePart.Text(error)))
            }
            else -> {
                val prepared = buildJsonObject {
                    params.forEach { (key, value) ->
                        if (key !in SHELL_APPROVAL_EXCLUDED_ARGUMENTS) put(key, value)
                    }
                    // Freeze the target resolved while reading the preset; a name can be reassigned
                    // while approval is pending, so execution must not resolve it a second time.
                    put("workspace", JsonPrimitive(targetWorkspaceId))
                    put("command", JsonPrimitive(resolvedCommand))
                    put(SHELL_APPROVAL_IGNORED_COMMAND_ARG, JsonPrimitive(!params.string("command").isNullOrBlank()))
                }
                ToolApprovalPreparation.Prepared(prepared)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        val message = e.message?.takeIf { it.isNotBlank() }
        val error = ToolErrors.classifyMessage(message.orEmpty())
        ToolApprovalPreparation.Failed(
            ToolErrors.partsFor(error, message ?: ToolErrors.messageFor(error)),
        )
    }
}

private fun createShellTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
    supportsBackground: Boolean = true,
    sandboxNote: String? = null,
    kind: WorkspaceToolKind = WorkspaceToolKind.LOCAL,
) = Tool(
    name = "workspace_shell",
    description = buildShellToolDescription(layout, defaultCwd, supportsBackground, sandboxNote, kind),
    parameters = {
        InputSchema.Obj(
            properties = shellToolSchema(defaultCwd, shellPresetsPath(layout)),
            required = emptyList(),
        )
    },
    needsApproval = { approval.needsApproval("workspace_shell", it) },
    prepareForApproval = { input ->
        prepareShellApprovalInput(input, workspaceId, layout, workspaceRepository, approval.excludedIds)
    },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val targetWorkspaceId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, targetWorkspaceId, layout)
        val presetsPath = shellPresetsPath(targetLayout)
        // 预设模式：`preset` 指向工作区内的预设库条目（模板 + ${占位符}），由 preset_args 填值。
        val (resolvedCommand, presetError) =
            resolveShellCommandOrError(workspaceRepository, targetWorkspaceId, presetsPath, params)
        if (presetError != null) return@Tool listOf(UIMessagePart.Text(presetError))
        val command = resolvedCommand ?: error("command is required (or provide `preset`)")
        val ignoredCommand = shellIgnoredCommandFromPreparedArgs(params)
        HardlineCommandGuard.checkCommand(command)?.let { blockedReason ->
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = ToolErrors.HARDLINE_BLOCKED, message = blockedReason).toString(),
                ),
            )
        }
        val cwdParam = params.string("cwd")
        val rawCwd = cwdParam ?: if (targetWorkspaceId == workspaceId) defaultCwd.orEmpty() else ""
        // 显式传入的绝对 cwd 也要过路径边界校验：远程工作区误传 /workspace、/sdcard 时
        // 直接给指路提示，而不是被 relativeToWorkspace 拼成 <remoteDir>/workspace 后报 cd 失败。
        if (cwdParam != null && cwdParam.startsWith("/")) {
            validateWorkspaceTargetPath(workspaceRepository, targetWorkspaceId, cwdParam)
        }
        val cwd = targetLayout.relativeToWorkspace(rawCwd)
        val timeoutRaw = params.string("timeout")
        val timeoutSeconds = timeoutRaw?.toLongOrNull()
        if (timeoutRaw != null && timeoutSeconds == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = workspaceToolMessage(R.string.workspace_tool_timeout_invalid, timeoutRaw, SHELL_TIMEOUT_MAX_SECONDS.toString()), extra = ToolErrors.extraOf("timeout" to timeoutRaw, "maxTimeoutSeconds" to SHELL_TIMEOUT_MAX_SECONDS)).toString(),
                ),
            )
        }
        // 超上限时夹取到上限，并在结果里注明实际生效值；未传时沿用原默认 30 秒。
        val effectiveTimeoutSeconds = timeoutSeconds?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
            ?: (WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS / 1_000L)
        val timeoutMillis = effectiveTimeoutSeconds * 1_000L
        // env: { 环境变量名: 值 } —— 值以 `$$` 开头时按凭证名解析，其余按字面值；进程内注入，不落盘、AI 不见明文。
        // SSH 远程工作区按目标主机校验 endpoint 绑定（本地工作区不校验）。
        val resolvedEnv = resolveInjectedEnvDetailed(
            params, workspaceEnvDestination(workspaceRepository, targetWorkspaceId),
        )
        resolvedEnv.error?.let { return@Tool listOf(UIMessagePart.Text(it)) }
        val injectedEnv = envWithSecretKeyNames(resolvedEnv.env, resolvedEnv.secrets)

        val beforeSnapshot = takeWorkspaceChangeSnapshot(workspaceRepository, targetWorkspaceId, cwd)
        // 一次性凭据随进程失效：直接给模型一句能转告用户的指引，而不是英文异常原文；
        // 用户在终端重输后可重试，盲目立即重试只会再报一次。
        val result = try {
            workspaceRepository.executeCommand(
                workspaceId, command, cwd, timeoutMillis,
                targetId = targetWorkspaceId, env = injectedEnv,
            )
        } catch (e: SshCredentialUnavailableException) {
            // 凭据缺失不是静默跳过：记一条日志再给模型可转告的指引，
            // 否则调用方在日志里看不到这次失败的原因。
            AppLogger.w(TAG, "workspace command skipped: credential unavailable", e)
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "credential_missing",
                        message = workspaceToolMessage(R.string.workspace_tool_credential_missing),
                        recovery = ToolErrors.RECOVERY_ABORT,
                    ).toString(),
                ),
            )
        }
        val afterSnapshot = takeWorkspaceChangeSnapshot(workspaceRepository, targetWorkspaceId, cwd)
        val diffSkipped = beforeSnapshot.skipped || afterSnapshot.skipped
        val changes = if (diffSkipped) emptyList() else WorkspaceChangeDiff.compare(beforeSnapshot, afterSnapshot)
        val changeDiff =
            if (changes.isNotEmpty()) WorkspaceChangeDiff.buildDiff(changes, beforeSnapshot, afterSnapshot) else ""

        listOf(
            UIMessagePart.Text(
                text = buildShellOutputJson(
                    result = result,
                    effectiveTimeoutSeconds = effectiveTimeoutSeconds,
                    requestedTimeoutSeconds = timeoutSeconds,
                    supportsBackground = supportsBackground,
                    ignoredCommand = ignoredCommand,
                    diffSkipped = diffSkipped,
                    changes = changes,
                    injectedSecrets = resolvedEnv.secrets,
                ).toString(),
                metadata = changeDiff.takeIf { it.isNotBlank() }
                    ?.let { d -> DiffMetadata(diff = d).toMetadata() },
            )
        )
    },
)

private fun createCreateFolderTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_create_folder",
    description = "Create a directory (and any missing parents) in the workspace. No-op if it already exists.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                    putWorkspaceProperty()
            },
            required = listOf("path"),
        )
    },
    needsApproval = { approval.needsApprovalForPath("workspace_create_folder", it) },
    execute = {
        val wsId = resolveTargetWorkspaceId(workspaceRepository, (it.jsonObjectOrNull ?: JsonObject(emptyMap())), workspaceId, approval.excludedIds)
        val path = (it.jsonObjectOrNull ?: JsonObject(emptyMap())).absolutePath("path")
        validateWorkspaceTargetPath(workspaceRepository, wsId, path)
        val entry = workspaceRepository.createAbsoluteFolder(wsId, path)
        listOf(UIMessagePart.Text(entry.toJson().toString()))
    },
)

private fun createReadFolderTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_read_folder",
    description = "Recursively list a directory as an indented tree (entry count and depth capped).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                    putWorkspaceProperty()
            },
            required = listOf("path"),
        )
    },
    needsApproval = { approval.needsApproval("workspace_read_folder", it) },
    execute = {
        val wsId = resolveTargetWorkspaceId(workspaceRepository, (it.jsonObjectOrNull ?: JsonObject(emptyMap())), workspaceId, approval.excludedIds)
        val path = (it.jsonObjectOrNull ?: JsonObject(emptyMap())).absolutePath("path")
        validateWorkspaceTargetPath(workspaceRepository, wsId, path)
        val result = workspaceRepository.readFolderTree(wsId, path)
        listOf(UIMessagePart.Text(formatWorkspaceTree(path, result)))
    },
)

private fun createRunBackgroundTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String? = null,
) = Tool(
    name = "workspace_run_background",
    description = "Run a command persistently in the background (survives across tool calls). Use for dev servers, long installs, watchers. Do NOT append '&'. Returns a task id; poll with workspace_background_status, stop with workspace_background_kill.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putWorkspaceProperty()
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Shell command to run in the background")
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put("description", "Working directory relative to the workspace files root" +
                        if (!defaultCwd.isNullOrBlank()) ". Defaults to '$defaultCwd'." else ". Defaults to root.")
                })
                put("env", buildJsonObject {
                    put("type", "object")
                    put(
                        "description",
                        "Optional environment variables for the background command, mapping envVarName -> value. " +
                            "A value starting with `\$\$` is resolved from the credential vault (`\$\$NAME` = that credential's value, " +
                            "`\$\$NAME.field` = one plaintext metadata field, e.g. `\$\$MY_S3.access_key_id`); " +
                            "every other value is injected literally as-is. " +
                            "Vault values are decrypted in-process and injected ONLY into this command's process environment — " +
                            "never written to disk, never shown to the AI; `\$\$` references require an active vault authorization. " +
                            "Variable names must match [A-Za-z_][A-Za-z0-9_]*. " +
                            "Example: {\"GITHUB_TOKEN\": \"\$\$GITHUB_TOKEN\", \"NODE_ENV\": \"production\"}.",
                    )
                })
            },
            required = listOf("command"),
        )
    },
    needsApproval = { approval.needsApproval("workspace_run_background", it) },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val rawCommand = params.string("command") ?: error("command is required")
        val trimmedCmd = rawCommand.trimEnd()
        val strippedAmpersand = trimmedCmd.endsWith("&") && !trimmedCmd.endsWith("&&")
        val command = if (strippedAmpersand) trimmedCmd.dropLast(1).trimEnd() else rawCommand
        val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, wsId, layout)
        val cwdParam = params.string("cwd")
        val rawCwd = cwdParam ?: if (wsId == workspaceId) defaultCwd.orEmpty() else ""
        // 同 workspace_shell：显式绝对 cwd 先过路径边界校验，避免拼成 <remoteDir>/workspace 后 cd 失败。
        if (cwdParam != null && cwdParam.startsWith("/")) {
            validateWorkspaceTargetPath(workspaceRepository, wsId, cwdParam)
        }
        val cwd = targetLayout.relativeToWorkspace(rawCwd)

        // env: { 环境变量名: 值 } —— 同 workspace_shell：`$$` 前缀走凭证库，其余字面值；不落盘、AI 不见明文。
        // SSH 远程工作区按目标主机校验 endpoint 绑定（本地工作区不校验）。
        val resolvedEnv = resolveInjectedEnvDetailed(
            params, workspaceEnvDestination(workspaceRepository, wsId),
        )
        resolvedEnv.error?.let { return@Tool listOf(UIMessagePart.Text(it)) }

        val status = workspaceRepository.startBackground(
            wsId,
            command,
            cwd,
            envWithSecretKeyNames(resolvedEnv.env, resolvedEnv.secrets),
        )
        // 登记本任务的注入值，后续 workspace_background_status 返回日志尾部前据此脱敏
        BackgroundInjectedSecrets.register(wsId, status.id, resolvedEnv.secrets)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("id", status.id)
                    // start() 返回的真实状态：命令秒退时这里就是 exited，不用再轮询一轮才知道。
                    put("status", if (status.running) "running" else "exited")
                    if (!status.running) status.exitCode?.let { put("exitCode", it) }
                    if (strippedAmpersand) {
                        put("warning", "Stripped trailing '&': workspace_run_background already runs the command in its own persistent background process.")
                    }
                }.toString()
            )
        )
    },
)

private fun createBackgroundStatusTool(
    workspaceId: String,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_background_status",
    description = "Check status and recent output of background tasks started with workspace_run_background. Omit id to list all.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putWorkspaceProperty()
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id from workspace_run_background. Omit to list all.")
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = { approval.needsApproval("workspace_background_status", it) },
    execute = {
        val wsId = resolveTargetWorkspaceId(workspaceRepository, (it.jsonObjectOrNull ?: JsonObject(emptyMap())), workspaceId, approval.excludedIds)
        val taskId = (it.jsonObjectOrNull ?: JsonObject(emptyMap())).string("id")
        val statuses = if (taskId != null) {
            listOfNotNull(workspaceRepository.backgroundStatus(wsId, taskId))
        } else {
            workspaceRepository.listBackground(wsId)
        }
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    // 查指定 id 时明确 found：未知 id 返回 found:false，不再与“没有任务”混在一起。
                    if (taskId != null) {
                        put("found", statuses.isNotEmpty())
                        put("id", taskId)
                    }
                    put("processes", buildJsonArray {
                        statuses.forEach { status ->
                            add(status.toJson(BackgroundInjectedSecrets.get(wsId, status.id), BackgroundInjectedSecrets.retainedRules()))
                        }
                    })
                }.toString()
            )
        )
    },
)

private fun createBackgroundKillTool(
    workspaceId: String,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_background_kill",
    description = "Stop a background task by id.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putWorkspaceProperty()
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Task id from workspace_run_background")
                })
            },
            required = listOf("id"),
        )
    },
    needsApproval = { approval.needsApproval("workspace_background_kill", it) },
    execute = {
        val wsId = resolveTargetWorkspaceId(workspaceRepository, (it.jsonObjectOrNull ?: JsonObject(emptyMap())), workspaceId, approval.excludedIds)
        val taskId = (it.jsonObjectOrNull ?: JsonObject(emptyMap())).string("id") ?: error("id is required")
        val killed = workspaceRepository.killBackground(wsId, taskId)
        // 任务已从进程表移除：其注入值登记一并丢弃
        if (killed) BackgroundInjectedSecrets.remove(wsId, taskId)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("id", taskId)
                    // kill 成功当且仅当该 id 的任务存在（已移除）：killed:false 即无此任务。
                    put("found", killed)
                    put("killed", killed)
                }.toString()
            )
        )
    },
)


internal fun createWorkspaceListTool(
    workspaceRepository: WorkspaceRepository,
    excludedWorkspaceIds: Set<String> = emptySet(),
): Tool = createListTool(workspaceRepository, excludedWorkspaceIds)

private fun createListTool(
    workspaceRepository: WorkspaceRepository,
    excludedWorkspaceIds: Set<String> = emptySet(),
): Tool = Tool(
    name = "workspace_list",
    description = buildString {
        append("List all available workspaces with their label, id, name, type (local, ssh or sandbox), workspaceDir, backgroundShell support, and shell status. ")
        append("Use a workspace label (name#id-prefix, or the full id) as the 'workspace' parameter of workspace_shell / workspace_read_file / workspace_write_file / workspace_edit_file / workspace_delete_file / workspace_move_file / workspace_copy_file ")
        append("to run commands or access files in that workspace instead of the current one. A plain name is not accepted. ")
        append("Set include_orphans to also list directories under the workspace root that have no database record ")
        append("(left over by a failed create or a restored database; invisible in the UI). ")
        append("Sandbox workspaces also report sandboxProvider, allowPublicTraffic, declaredPorts and whether a session exists; ")
        append("when allowPublicTraffic is true, shell commands in that sandbox get SANDBOX_HOST and a service on port <port> is reachable at https://<port>-\$SANDBOX_HOST (anyone with the link can open it; links die when the session pauses). ")
        append("When it is false there is no public address; do not invent one. ")
        append("Pass delete_orphans with names reported by include_orphans to remove them.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("include_orphans", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Also report orphan directories (no database record), as root + bytes.")
                })
                put("delete_orphans", buildJsonObject {
                    put("type", "array")
                    put("description", "Orphan root names to delete. Names that are not currently orphans are refused, so a real workspace cannot be removed this way.")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = emptyList(),
        )
    },
    // 删除是破坏性动作：只有带 delete_orphans 时才要审批，纯列举仍免审批
    needsApproval = { params ->
        (params.jsonObjectOrNull?.get("delete_orphans") as? JsonArray)?.isNotEmpty() == true
    },
    execute = { params ->
        val json = (params.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val workspaces = workspaceRepository.getAll().filter { it.id !in excludedWorkspaceIds }
        val includeOrphans = (json["include_orphans"] as? JsonPrimitive)?.content?.toBoolean() == true
        val wanted =
            (json["delete_orphans"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
                ?.filter { it.isNotBlank() }
                .orEmpty()

        val deleted = mutableListOf<String>()
        val refused = mutableListOf<String>()
        if (wanted.isNotEmpty()) {
            val current = workspaceRepository.listOrphanWorkspaces().map { it.first }.toSet()
            wanted.forEach { root ->
                if (root in current && workspaceRepository.deleteOrphanWorkspace(root)) {
                    deleted += root
                } else {
                    refused += root
                }
            }
        }
        val orphans =
            if (includeOrphans || wanted.isNotEmpty()) workspaceRepository.listOrphanWorkspaces() else emptyList()

        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("workspaces", buildJsonArray {
                        workspaces.forEach { w ->
                            add(
                                buildJsonObject {
                                    put("label", w.label())
                                    put("id", w.id)
                                    put("name", w.name)
                                    put("type", w.typeLabel())
                                    put("workspaceDir", w.workspaceDir() ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR)
                                    put("backgroundShell", w.capabilities().backgroundShell)
                                    put("shellStatus", w.shellStatus)
                                    putSshListFields(w)
                                    putSandboxListFields(w)
                                }
                            )
                        }
                    })
                    if (includeOrphans || wanted.isNotEmpty()) {
                        put("orphans", buildJsonArray {
                            orphans.forEach { (root, bytes) ->
                                add(buildJsonObject {
                                    put("root", root)
                                    put("bytes", bytes)
                                })
                            }
                        })
                    }
                    if (deleted.isNotEmpty()) {
                        put("deleted", buildJsonArray { deleted.forEach { add(JsonPrimitive(it)) } })
                    }
                    if (refused.isNotEmpty()) {
                        put("refused", buildJsonArray { refused.forEach { add(JsonPrimitive(it)) } })
                    }
                }.toString()
            )
        )
    },
)
