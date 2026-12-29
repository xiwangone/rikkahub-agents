package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.normalizeWorkspacePath

/**
 * `workspace_delete_file` / `workspace_move_file` / `workspace_copy_file`。
 *
 * 语义口径 (本地 Rootfs / SSH / 云沙箱 / 自托管沙箱一致):
 * - 只接受工作区文件区 ([WorkspaceLayout.workspaceDir]) 内的绝对路径, 映射到
 *   FILES 存储区相对路径走后端 deleteFile/moveFile/copyFile。文件区外路径
 *   (本地 /skills、/upload、/sdcard 挂载, SSH 宿主其它目录, 沙箱会话根其它位置)
 *   各后端存储区映射不一致, 明确拒绝并指 workspace_shell, 不静默落到错误位置。
 * - 目标是精确目的地: 已存在目录不会把源移/复制进其内部; 父目录不存在时创建。
 * - overwrite 默认 false (与 workspace_write_file 的默认 true 相反, 与设备侧
 *   move_file/copy_file 一致); overwrite=true 时替换已有目标, 失败时旧目标保留。
 * - 目录整棵移动/复制; 删除目录须 recursive=true; 软链删除/移动只动链接本身。
 * - 审批与 workspace 写工具一致: 工作区开关 + 路径落在可写区外强制审批;
 *   删除另有默认审批 (见 WorkspaceToolDefaultApprovals)。
 */

/** 绝对路径在文件区内时返回相对文件区的路径; 是文件区根或在区外时返回 null。 */
internal fun workspaceFilesRelative(layout: WorkspaceLayout, path: String): String? {
    val normalized = normalizeWorkspacePath(path)
    val dir = layout.workspaceDir.trimEnd('/').ifEmpty { "/" }
    if (normalized == dir || !normalized.startsWith("$dir/")) return null
    return normalized.removePrefix(dir).trimStart('/').takeIf { it.isNotEmpty() }
}

private fun requireFilesRelative(layout: WorkspaceLayout, path: String, shellExample: String): String =
    workspaceFilesRelative(layout, path) ?: error(
        "Path '$path' is outside the workspace files area (${layout.workspaceDir}); " +
            "this tool only operates inside it. Use workspace_shell for paths outside, e.g. $shellExample",
    )

internal fun createDeleteFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_delete_file",
    description =
        "Delete a file or directory inside the workspace files area (${layout.workspaceDir}). " +
            "Deletion is permanent (no recycle bin) and requires approval by default. " +
            "Directories need recursive=true. A symlink is deleted itself, never its target. " +
            "Pass dry_run=true first to preview entry count and bytes without deleting. " +
            "Paths outside ${layout.workspaceDir} are rejected; use workspace_shell there " +
            "(e.g. rm -rf -- /tmp/old-build). " +
            "Example: {\"path\": \"${layout.workspaceDir}/build\", \"recursive\": true}",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                putWorkspaceProperty()
                put("recursive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Delete a directory and its contents. Required true for directories. Defaults to false.")
                })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report entry count and bytes, delete nothing. Defaults to false.")
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { args ->
        // dry_run=true only previews entry count and bytes; no prompt.
        !isDryRunPreview("workspace_delete_file", args) &&
            approval.needsApprovalForPath("workspace_delete_file", args)
    },
    execute = {
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, wsId, layout)
        val path = params.absolutePath("path")
        validateWorkspaceTargetPath(workspaceRepository, wsId, path)
        val relative = requireFilesRelative(targetLayout, path, "rm -rf -- $path")
        val recursive = params.boolean("recursive") ?: false
        if (params.boolean("dry_run") == true) {
            listOf(UIMessagePart.Text(deletePreviewJson(workspaceRepository, wsId, path).toString()))
        } else {
            val deleted = workspaceRepository.deleteFile(wsId, WorkspaceStorageArea.FILES, relative, recursive)
            if (!deleted) error("Path does not exist: $path")
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("success", true)
                        put("path", path)
                        put("recursive", recursive)
                    }.toString(),
                ),
            )
        }
    },
)

/** dry_run 预览: 目录走目录树计数 (上限截断时标 truncated), 文件报字节数。 */
private suspend fun deletePreviewJson(
    workspaceRepository: WorkspaceRepository,
    wsId: String,
    path: String,
): JsonObject {
    val tree = runCatching { workspaceRepository.readFolderTree(wsId, path) }.getOrNull()
    if (tree != null) {
        return buildJsonObject {
            put("dry_run", true)
            put("path", path)
            put("isDirectory", true)
            put("entry_count", tree.entries.size)
            put("bytes", tree.entries.sumOf { it.sizeBytes })
            if (tree.truncated) put("truncated", true)
        }
    }
    val size = runCatching { workspaceRepository.absoluteFileSize(wsId, path) }.getOrElse {
        error("Path does not exist: $path")
    }
    return buildJsonObject {
        put("dry_run", true)
        put("path", path)
        put("isDirectory", false)
        put("entry_count", 1)
        put("bytes", size)
    }
}

private fun relocateParameters(layout: WorkspaceLayout, verb: String): InputSchema.Obj =
    InputSchema.Obj(
        properties = buildJsonObject {
            putWorkspaceProperty()
            put("from", buildJsonObject {
                put("type", "string")
                put("description", "Absolute source path inside the workspace files area (${layout.workspaceDir}/...).")
            })
            put("to", buildJsonObject {
                put("type", "string")
                put(
                    "description",
                    "Absolute destination path inside the workspace files area (${layout.workspaceDir}/...). " +
                        "This is the exact new location, not a directory to $verb into; missing parents are created.",
                )
            })
            put("overwrite", buildJsonObject {
                put("type", "boolean")
                put(
                    "description",
                    "Replace an existing destination. Defaults to FALSE (unlike workspace_write_file): " +
                        "an existing destination is an error unless overwrite=true.",
                )
            })
        },
        required = listOf("from", "to"),
    )

private suspend fun runRelocate(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
    params: JsonObject,
    copy: Boolean,
): List<UIMessagePart> {
    val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
    val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, wsId, layout)
    val from = params.absolutePath("from")
    val to = params.absolutePath("to")
    validateWorkspaceTargetPath(workspaceRepository, wsId, from)
    validateWorkspaceTargetPath(workspaceRepository, wsId, to)
    val verb = if (copy) "cp -a" else "mv"
    val relativeFrom = requireFilesRelative(targetLayout, from, "$verb -- $from $to")
    val relativeTo = requireFilesRelative(targetLayout, to, "$verb -- $from $to")
    val overwrite = params.boolean("overwrite") ?: false
    val entry = if (copy) {
        workspaceRepository.copyFile(wsId, relativeFrom, relativeTo, overwrite, WorkspaceStorageArea.FILES)
    } else {
        workspaceRepository.moveFile(wsId, relativeFrom, relativeTo, overwrite, WorkspaceStorageArea.FILES)
    }
    return listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("success", true)
                put("from", from)
                put("to", to)
                put("isDirectory", entry.isDirectory)
                put("sizeBytes", entry.sizeBytes)
                put("overwrite", overwrite)
            }.toString(),
        ),
    )
}

internal fun createMoveFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_move_file",
    description =
        "Move or rename a file or directory inside the workspace files area (${layout.workspaceDir}). " +
            "The destination 'to' is the exact new path (an existing directory is not moved into); " +
            "missing parents are created. overwrite defaults to false. Moving a symlink moves the link itself. " +
            "Paths outside ${layout.workspaceDir} are rejected; use workspace_shell there (e.g. mv -- /tmp/a /tmp/b). " +
            "Example: {\"from\": \"${layout.workspaceDir}/old.txt\", \"to\": \"${layout.workspaceDir}/docs/new.txt\"}",
    parameters = { relocateParameters(layout, "move") },
    needsApproval = { approval.needsApprovalForPaths("workspace_move_file", it, "from", "to") },
    execute = {
        runRelocate(
            workspaceId, layout, approval, workspaceRepository,
            it.jsonObjectOrNull ?: JsonObject(emptyMap()), copy = false,
        )
    },
)

internal fun createCopyFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_copy_file",
    description =
        "Copy a file or directory tree inside the workspace files area (${layout.workspaceDir}). " +
            "The destination 'to' is the exact new path (an existing directory is not copied into); " +
            "missing parents are created. overwrite defaults to false. " +
            "Copying a symlink itself is refused in a local workspace and copies the link on SSH/sandbox; " +
            "copy the target path when you want the content. " +
            "Paths outside ${layout.workspaceDir} are rejected; use workspace_shell there (e.g. cp -a -- /tmp/a /tmp/b). " +
            "Example: {\"from\": \"${layout.workspaceDir}/template\", \"to\": \"${layout.workspaceDir}/template-copy\"}",
    parameters = { relocateParameters(layout, "copy") },
    needsApproval = { approval.needsApprovalForPaths("workspace_copy_file", it, "from", "to") },
    execute = {
        runRelocate(
            workspaceId, layout, approval, workspaceRepository,
            it.jsonObjectOrNull ?: JsonObject(emptyMap()), copy = true,
        )
    },
)
