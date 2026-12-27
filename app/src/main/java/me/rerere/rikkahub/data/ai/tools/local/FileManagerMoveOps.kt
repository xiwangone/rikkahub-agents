package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.workspace.deleteRecursivelyNoFollow

// Move/delete helpers for the file-manager tools, split out of
// FileManagerTool.kt to keep that file under the function-count threshold.

/**
 * All-files-access gate for one delete target, as a per-path failure object.
 * Deleting foreign files in shared storage needs the permission; without it
 * the delete partially applies or fails per item with no guidance. Dry runs
 * stay ungated: they only preview.
 */
internal fun deleteGuardViolation(rawArg: String, rawPath: String, dryRun: Boolean): JsonObject? {
    if (dryRun) return null
    val envelope = allFilesAccessGuard(rawPath) ?: return null
    return buildJsonObject {
        put("success", false)
        put("path", rawArg)
        put("error", "permission_denied")
        put("detail", envelope)
    }
}


/** Dry-run preview result for deleteOneLocalPath. */
internal fun deleteDryRunResult(
    rawArg: String,
    rawPath: String,
    preview: JsonObject,
    bytesFreed: Long,
): JsonObject = buildJsonObject {
    put("success", true)
    put("dry_run", true)
    put("path", rawArg)
    put("resolved_path", rawPath)
    put("would_delete", true)
    put(
        "file_count",
        (preview["file_count"] as? kotlinx.serialization.json.JsonPrimitive)
            ?.content?.toIntOrNull() ?: 0,
    )
    put("bytes_freed", bytesFreed)
}

/**
 * Move [src] to [dst] on the local filesystem; error parts or null on
 * success. Overwriting never deletes the old destination until the new
 * content is in place (see inline comments). Extracted from moveFileTool
 * to keep that factory under the LongMethod threshold.
 */
internal fun moveLocalFile(src: File, dst: File, rawSrc: String?): List<UIMessagePart>? {
    try {
        dst.parentFile?.mkdirs()
        if (dst.exists()) return moveLocalFileOverwrite(src, dst, rawSrc)
        // No destination to protect: rename directly, copy+delete across filesystems.
        if (src.renameTo(dst)) return null
        copyTreeNoFollow(src, dst, overwrite = false)
        if (removeMovedSource(src)) return null
        return fmTextPart(fmErrEnvelope("io_error", "Moved file copied to destination but the source could not be removed: $rawSrc"))
    } catch (e: SecurityException) {
        return fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
    } catch (e: IOException) {
        return fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
    }
}

/**
 * Overwrite move: never delete the old destination until the new content
 * is in place, so a failed move cannot lose the destination. The old dst
 * is renamed to a backup and deleted only after the new one lands.
 */
internal fun moveLocalFileOverwrite(src: File, dst: File, rawSrc: String?): List<UIMessagePart>? {
    val backup = File(dst.parentFile, "${dst.name}.rkmv-old-${System.nanoTime()}")
    if (!dst.renameTo(backup)) return moveLocalFileOverwriteCrossFs(src, dst, rawSrc)
    if (src.renameTo(dst)) {
        if (!removeMovedSource(backup)) {
            AppLog.w("FileManagerTool", "move_file: could not remove backup ${backup.absolutePath}")
        }
        return null
    }
    // Same-filesystem rename of src failed; fall back to a verified copy
    // into a temp, then swap. Restore the backup if anything fails.
    val tmp = File(dst.parentFile, "${dst.name}.rkmv-new-${System.nanoTime()}")
    try {
        copyTreeNoFollow(src, tmp, overwrite = false)
        if (!tmp.renameTo(dst)) {
            deleteRecursivelyNoFollow(tmp)
            return moveRollbackFailure(backup, dst, "Failed to place moved file at destination.")
        }
        if (!removeMovedSource(src)) {
            return fmTextPart(fmErrEnvelope("io_error", "Moved file copied to destination but the source could not be removed: $rawSrc"))
        }
        if (!removeMovedSource(backup)) {
            AppLog.w("FileManagerTool", "move_file: could not remove backup ${backup.absolutePath}")
        }
        return null
    } catch (e: IOException) {
        deleteRecursivelyNoFollow(tmp)
        return moveRollbackFailure(backup, dst, e.message ?: "IO error")
    }
}

/**
 * Overwrite move when the old destination cannot be renamed aside (e.g.
 * cross-filesystem): copy src to a temp beside dst first, only then move
 * the old dst to a backup and swap the temp into place, so a failed swap
 * leaves the original destination intact (restored from the backup).
 */
internal fun moveLocalFileOverwriteCrossFs(src: File, dst: File, rawSrc: String?): List<UIMessagePart>? {
    val tmp = File(dst.parentFile, "${dst.name}.rkmv-new-${System.nanoTime()}")
    val backup = File(dst.parentFile, "${dst.name}.rkmv-old-${System.nanoTime()}")
    try {
        copyTreeNoFollow(src, tmp, overwrite = false)
        if (!dst.renameTo(backup)) {
            deleteRecursivelyNoFollow(tmp)
            return fmTextPart(fmErrEnvelope("io_error", "Failed to place moved file at destination."))
        }
        if (!tmp.renameTo(dst)) {
            deleteRecursivelyNoFollow(tmp)
            return moveRollbackFailure(backup, dst, "Failed to place moved file at destination.")
        }
        if (!removeMovedSource(backup)) {
            AppLog.w("FileManagerTool", "move_file: could not remove backup ${backup.absolutePath}")
        }
        if (!removeMovedSource(src)) {
            return fmTextPart(fmErrEnvelope("io_error", "Moved file copied to destination but the source could not be removed: $rawSrc"))
        }
        return null
    } catch (e: IOException) {
        deleteRecursivelyNoFollow(tmp)
        if (dst.exists()) deleteRecursivelyNoFollow(backup)
        return moveRollbackFailure(backup, dst, e.message ?: "IO error")
    }
}


/** Parameter schema for read_file, split out to keep readFileTool under the LongMethod threshold. */
internal fun readFileParameters(): InputSchema.Obj =
    InputSchema.Obj(
        properties = buildJsonObject {
            put("path", buildJsonObject {
                put("type", "string")
                put("description", "File to read (absolute, or content:// URI)")
            })
            put("max_bytes", buildJsonObject {
                put("type", "integer"); put("minimum", 1); put("maximum", MAX_READ_BYTES)
                put("description", "Cap on bytes returned; larger files are truncated (response carries truncated=true)")
            })
            put("start_line", buildJsonObject {
                put("type", "integer"); put("description", "Optional 1-based first line to return (inclusive). Omit to start at line 1.")
            })
            put("end_line", buildJsonObject {
                put("type", "integer"); put("description", "Optional 1-based last line to return (inclusive). Omit to read to the end.")
            })
            put("with_line_numbers", buildJsonObject {
                put("type", "boolean"); put("description", "Prefix each returned line with its line number (e.g. \"12| ...\"). Defaults to false.")
            })
            put("encoding", buildJsonObject {
                put("type", "string")
                put("description", "Charset name (e.g. UTF-8, GBK); defaults to UTF-8")
            })
        },
        required = listOf("path"),
    )
