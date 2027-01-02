package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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
import java.io.IOException
import java.util.UUID

/**
 * Workspace file deletion is recoverable: items move under a private, UUID-keyed
 * directory in the same workspace. Restore takes the returned ID and destination;
 * permanent removal is deliberately a separate per-call approved tool.
 */
private const val WORKSPACE_TRASH_DIR = ".rikkahub-trash"
private val RESTORE_ID_PATTERN = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/** 绝对路径在文件区内时返回相对文件区的路径; 是文件区根或在区外时返回 null。 */
internal fun workspaceFilesRelative(layout: WorkspaceLayout, path: String): String? {
    val normalized = normalizeWorkspacePath(path)
    val dir = layout.workspaceDir.trimEnd('/').ifEmpty { "/" }
    if (normalized == dir || !normalized.startsWith("$dir/")) return null
    return normalized.removePrefix(dir).trimStart('/').takeIf { it.isNotEmpty() }
}

internal fun workspaceTrashRelativePath(restoreId: String): String {
    require(RESTORE_ID_PATTERN.matches(restoreId)) {
        "Invalid restore_id; use the UUID returned by workspace_delete_file."
    }
    return "$WORKSPACE_TRASH_DIR/${restoreId.lowercase()}"
}

internal fun isWorkspaceTrashPath(relativePath: String): Boolean =
    relativePath == WORKSPACE_TRASH_DIR || relativePath.startsWith("$WORKSPACE_TRASH_DIR/")

private fun workspaceTrashAbsolutePath(layout: WorkspaceLayout, restoreId: String): String =
    normalizeWorkspacePath("${layout.workspaceDir.trimEnd('/')}/$WORKSPACE_TRASH_DIR/${restoreId.lowercase()}")

private fun requireFilesRelative(layout: WorkspaceLayout, path: String, shellExample: String): String =
    workspaceFilesRelative(layout, path) ?: error(
        "Path '$path' is outside the workspace files area (${layout.workspaceDir}); " +
            "this tool only operates inside it. Use workspace_shell for paths outside, e.g. $shellExample",
    )

private const val WORKSPACE_ENTRY_LOOKUP_LIMIT = 1_000

private suspend fun findWorkspaceEntry(
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    relativePath: String,
) = run {
    val parent = relativePath.substringBeforeLast('/', "")
    val name = relativePath.substringAfterLast('/')
    val listing = workspaceRepository.listFilesDetailed(
        workspaceId,
        WorkspaceStorageArea.FILES,
        parent,
        limit = WORKSPACE_ENTRY_LOOKUP_LIMIT,
    )
    listing.entries.firstOrNull { it.name == name }
        ?: if (listing.truncated) {
            error(
                "Cannot safely inspect '$relativePath': its parent directory has more than " +
                    "$WORKSPACE_ENTRY_LOOKUP_LIMIT entries and the target was not in the inspected portion.",
            )
        } else {
            error("Path does not exist: $relativePath")
        }
}

internal fun createDeleteFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_delete_file",
    description =
        "Move a file or directory inside the workspace files area (${layout.workspaceDir}) to a recoverable recycle area. " +
            "The result returns restore_id and the original path; use workspace_restore_deleted_file to restore it. " +
            "Directories need recursive=true. A symlink is moved itself, never its target. " +
            "Pass dry_run=true first to preview entry count and bytes without moving anything. " +
            "Permanent removal is only available through workspace_purge_deleted_file, which requires a separate approval every time. " +
            "Paths outside ${layout.workspaceDir} are rejected.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putPathProperty(layout, required = true)
                putWorkspaceProperty()
                put("recursive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Move a directory and its contents to the recycle area. Required true for directories. Defaults to false.")
                })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report entry count and bytes, move nothing. Defaults to false.")
                })
            },
            required = listOf("path"),
        )
    },
    needsApproval = { args ->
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
        require(!isWorkspaceTrashPath(relative)) {
            "The recycle area is reserved; use workspace_restore_deleted_file or workspace_purge_deleted_file."
        }
        val recursive = params.boolean("recursive") ?: false
        if (params.boolean("dry_run") == true) {
            listOf(UIMessagePart.Text(deletePreviewJson(workspaceRepository, wsId, relative, path).toString()))
        } else {
            val entry = findWorkspaceEntry(workspaceRepository, wsId, relative)
            val isDirectory = entry.isDirectory && !entry.isSymlink
            require(!isDirectory || recursive) {
                "Directory deletion requires recursive=true; the directory has not been moved."
            }
            val restoreId = UUID.randomUUID().toString()
            val trashRelative = workspaceTrashRelativePath(restoreId)
            workspaceRepository.moveFile(
                wsId,
                relative,
                trashRelative,
                overwrite = false,
                area = WorkspaceStorageArea.FILES,
            )
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("success", true)
                        put("recoverable", true)
                        put("permanent", false)
                        put("restore_id", restoreId)
                        put("path", path)
                        put("restore_path", path)
                        put("trash_path", workspaceTrashAbsolutePath(targetLayout, restoreId))
                        put("recursive", recursive)
                    }.toString(),
                ),
            )
        }
    },
)

/** dry_run 预览；目录统计遵循 folderTree 的软链不展开语义。 */
private suspend fun deletePreviewJson(
    workspaceRepository: WorkspaceRepository,
    wsId: String,
    relativePath: String,
    path: String,
): JsonObject {
    val entry = findWorkspaceEntry(workspaceRepository, wsId, relativePath)
    val isDirectory = entry.isDirectory && !entry.isSymlink
    if (isDirectory) {
        val tree = try {
            workspaceRepository.readFolderTree(wsId, path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            throw IllegalStateException("Could not safely inspect directory for preview: $path", error)
        } catch (error: SecurityException) {
            throw IllegalStateException("Could not safely inspect directory for preview: $path", error)
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException("Could not safely inspect directory for preview: $path", error)
        } catch (error: IllegalStateException) {
            throw IllegalStateException("Could not safely inspect directory for preview: $path", error)
        }
        return buildJsonObject {
            put("dry_run", true)
            put("path", path)
            put("isDirectory", true)
            put("entry_count", tree.entries.size)
            put("bytes", tree.entries.sumOf { it.sizeBytes })
            if (tree.truncated) put("truncated", true)
        }
    }
    return buildJsonObject {
        put("dry_run", true)
        put("path", path)
        put("isDirectory", false)
        if (entry.isSymlink) put("isSymlink", true)
        put("entry_count", 1)
        put("bytes", entry.sizeBytes)
    }
}

internal fun createRestoreDeletedFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_restore_deleted_file",
    description =
        "Restore a recoverable workspace item using the restore_id returned by workspace_delete_file. " +
            "Set path to its original absolute workspace path or another destination inside the workspace files area. " +
            "Existing destinations are never overwritten; on a conflict the recoverable item stays in the recycle area. " +
            "The restore ID is scoped to the selected workspace.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putWorkspaceProperty()
                put("restore_id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID returned by workspace_delete_file.")
                })
                putPathProperty(layout, required = true)
            },
            required = listOf("restore_id", "path"),
        )
    },
    needsApproval = { approval.needsApprovalForPath("workspace_restore_deleted_file", it) },
    execute = {
        val params = it.jsonObjectOrNull ?: JsonObject(emptyMap())
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, wsId, layout)
        val restoreId = (params["restore_id"] as? JsonPrimitive)?.contentOrNull
            ?: error("restore_id is required and must be a string.")
        val trashRelative = workspaceTrashRelativePath(restoreId)
        val path = params.absolutePath("path")
        validateWorkspaceTargetPath(workspaceRepository, wsId, path)
        val destinationRelative = requireFilesRelative(targetLayout, path, "mv -- <recycle-item> $path")
        require(!isWorkspaceTrashPath(destinationRelative)) {
            "Restore destination must be outside the reserved recycle area."
        }
        val entry = workspaceRepository.moveFile(
            wsId,
            trashRelative,
            destinationRelative,
            overwrite = false,
            area = WorkspaceStorageArea.FILES,
        )
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("success", true)
                    put("restored", true)
                    put("recoverable", false)
                    put("permanent", false)
                    put("restore_id", restoreId.lowercase())
                    put("path", path)
                    put("isDirectory", entry.isDirectory)
                    put("sizeBytes", entry.sizeBytes)
                }.toString(),
            ),
        )
    },
)

internal fun createPurgeDeletedFileTool(
    workspaceId: String,
    layout: WorkspaceLayout,
    approval: WorkspaceApprovalContext,
    workspaceRepository: WorkspaceRepository,
) = Tool(
    name = "workspace_purge_deleted_file",
    description =
        "Permanently delete one item from the workspace recycle area. This action cannot be undone and is never covered by YOLO, " +
            "a chat grant, or Always Allow: every call requires a separate user approval. The approval shows restore_id and " +
            "original_path so the user can review the exact item. Set confirm_permanent=true only after the user has explicitly " +
            "chosen this exact item for permanent removal.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putWorkspaceProperty()
                put("restore_id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID returned by workspace_delete_file; only that item will be removed permanently.")
                })
                put("original_path", buildJsonObject {
                    put("type", "string")
                    put("description", "Original absolute workspace path returned by workspace_delete_file; displayed for approval review.")
                })
                put("confirm_permanent", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Explicitly confirm permanent, unrecoverable removal of this exact restore_id.")
                })
            },
            required = listOf("restore_id", "original_path", "confirm_permanent"),
        )
    },
    needsApproval = { true },
    execute = {
        val params = it.jsonObjectOrNull ?: JsonObject(emptyMap())
        require(params.boolean("confirm_permanent") == true) {
            "Permanent removal requires confirm_permanent=true. No item was removed."
        }
        val wsId = resolveTargetWorkspaceId(workspaceRepository, params, workspaceId, approval.excludedIds)
        val targetLayout = resolveEffectiveLayout(workspaceRepository, workspaceId, wsId, layout)
        val restoreId = (params["restore_id"] as? JsonPrimitive)?.contentOrNull
            ?: error("restore_id is required and must be a string.")
        val trashRelative = workspaceTrashRelativePath(restoreId)
        val trashPath = workspaceTrashAbsolutePath(targetLayout, restoreId)
        val originalPath = params.absolutePath("original_path")
        val originalRelative = requireFilesRelative(targetLayout, originalPath, "rm -- <original-item>")
        require(!isWorkspaceTrashPath(originalRelative)) {
            "original_path must identify the item's original location outside the recycle area."
        }
        validateWorkspaceTargetPath(workspaceRepository, wsId, trashPath)
        requireFilesRelative(targetLayout, trashPath, "rm -- <recycle-item>")
        val deleted = workspaceRepository.deleteFile(
            wsId,
            WorkspaceStorageArea.FILES,
            trashRelative,
            recursive = true,
        )
        if (!deleted) error("Recoverable item not found for restore_id: ${restoreId.lowercase()}")
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("success", true)
                    put("recoverable", false)
                    put("permanent", true)
                    put("restore_id", restoreId.lowercase())
                    put("path", trashPath)
                    put("original_path", originalPath)
                }.toString(),
            ),
        )
    },
)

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
    require(!isWorkspaceTrashPath(relativeFrom) && !isWorkspaceTrashPath(relativeTo)) {
        "The recycle area is reserved; use workspace_restore_deleted_file or workspace_purge_deleted_file."
    }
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
