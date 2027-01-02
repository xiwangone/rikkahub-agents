package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optLong
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.isSensitiveCredentialPath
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
    return deleteFailureResult(rawArg, "permission_denied", envelope)
}

/**
 * Single construction point for per-path failure objects nested inside a
 * batch result. These are per-item data (path + business code + detail),
 * not top-level tool error envelopes, so they keep their flat shape; the
 * business codes themselves are registered in ToolErrors.
 */
internal fun deleteFailureResult(rawArg: String, error: String, detail: String): JsonObject =
    buildJsonObject {
        put("success", false)
        put("path", rawArg)
        put("error", error)
        put("detail", detail)
    }

/**
 * Pre-delete checks for deleteOneLocalPath: path safety, all-files-access
 * gate, existence (no-follow, so a broken link still deletes), and the
 * non-empty-directory recursive requirement. Returns the failure object,
 * or null when the delete may proceed.
 */
internal fun deletePrecheckFailure(
    rawArg: String,
    rawPath: String,
    file: File,
    recursive: Boolean,
    dryRun: Boolean,
): JsonObject? {
    val safetyViolation = PathSafetyGuard.check(rawPath)
        ?: if (recursive) PathSafetyGuard.checkRecursiveDelete(rawPath) else null
    if (safetyViolation != null) {
        return deleteFailureResult(rawArg, safetyViolation.code, safetyViolation.detail)
    }
    deleteGuardViolation(rawArg, rawPath, dryRun)?.let { return it }
    if (!file.existsNoFollow()) {
        return deleteFailureResult(rawArg, "not_found", "Path does not exist: $rawPath")
    }
    // A symlink to a directory deletes the link itself, no recursive needed.
    if (file.isNonEmptyRealDirectory() && !recursive) {
        return deleteFailureResult(
            rawArg,
            "not_empty",
            "Directory is not empty. Pass recursive=true to delete it and its contents.",
        )
    }
    return null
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

/** Trash directory name created beside a deleted path's parent. */
internal const val TRASH_DIR_NAME = ".rikka-trash"

/** How long trashed entries are kept before opportunistic purge. */
internal const val TRASH_RETENTION_MS = 24L * 60 * 60 * 1000

/**
 * Move [file] into a `.rikka-trash` directory beside its parent instead of
 * deleting it, so a mistaken delete can be undone by moving it back.
 * Returns the trash entry, or null when the file is already inside a trash
 * directory (deleting from trash is permanent) or has no parent.
 * Throws [IOException] when the move fails; callers must report that
 * instead of silently falling back to a permanent delete.
 */
internal fun moveToTrash(file: File, nowMs: Long = System.currentTimeMillis()): File? {
    val parent = file.absoluteFile.parentFile ?: return null
    if (parent.name == TRASH_DIR_NAME) return null
    val trashDir = File(parent, TRASH_DIR_NAME)
    val trashPath = trashDir.toPath()
    if (!Files.exists(trashPath, LinkOption.NOFOLLOW_LINKS)) {
        try {
            Files.createDirectory(trashPath)
        } catch (_: FileAlreadyExistsException) {
            // Another caller created it; verify the final object without following links.
        } catch (e: IOException) {
            throw IOException("could not create trash directory: ${trashDir.absolutePath}", e)
        }
    }
    if (!Files.isDirectory(trashPath, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("trash path is not a real directory: ${trashDir.absolutePath}")
    }
    purgeOldTrash(trashDir, nowMs)
    val entry = File(trashDir, "${file.name}.$nowMs-${System.nanoTime()}")
    if (!file.renameTo(entry)) {
        throw IOException("could not move to trash: ${file.absolutePath}")
    }
    return entry
}

/**
 * Recoverable-delete result for deleteOneLocalPath: move [file] to trash and
 * report it. Returns null when the file already sits in a trash directory
 * (caller falls through to a permanent delete). A failed trash move is
 * reported, never silently upgraded to a permanent delete.
 */
internal fun trashDeleteResult(
    rawArg: String,
    rawPath: String,
    file: File,
    preview: JsonObject,
    bytesTrashed: Long,
): JsonObject? {
    val fileCount = (preview["file_count"] as? kotlinx.serialization.json.JsonPrimitive)
        ?.content?.toIntOrNull() ?: 0
    return try {
        val trashed = moveToTrash(file) ?: return null
        buildJsonObject {
            put("success", true)
            put("path", rawArg)
            put("resolved_path", rawPath)
            put("deleted_count", fileCount)
            put("bytes_freed", 0L)
            put("bytes_trashed", bytesTrashed)
            put("trashed", true)
            put("trash_path", trashed.absolutePath)
        }
    } catch (e: IOException) {
        deleteFailureResult(
            rawArg,
            "trash_failed",
            "Could not move to trash (${e.message ?: "IO error"}). " +
                "Nothing was deleted; pass permanent=true to delete permanently.",
        )
    } catch (e: SecurityException) {
        deleteFailureResult(rawArg, "permission_denied", e.message ?: "Permission denied")
    }
}

/** Best-effort removal of trash entries older than [TRASH_RETENTION_MS]. */
internal fun purgeOldTrash(trashDir: File, nowMs: Long = System.currentTimeMillis()) {
    val path = trashDir.toPath()
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        throw IOException("trash path is not a real directory: ${trashDir.absolutePath}")
    }
    val entries = trashDir.listFiles() ?: return
    for (entry in entries) {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("trash path changed while purging: ${trashDir.absolutePath}")
        }
        val stamp = entry.name.substringAfterLast('.', "").substringBefore('-').toLongOrNull()
        val aged = if (stamp != null) {
            nowMs - stamp > TRASH_RETENTION_MS
        } else {
            nowMs - entry.lastModified() > TRASH_RETENTION_MS
        }
        if (aged) deleteRecursivelyNoFollow(entry)
    }
}

/**
 * Move [src] to [dst] on the local filesystem; error parts or null on
 * success. Overwriting never deletes the old destination until the new
 * content is in place (see inline comments). Extracted from moveFileTool
 * to keep that factory under the LongMethod threshold.
 */
internal fun moveLocalFile(src: File, dst: File, rawSrc: String?): List<UIMessagePart>? {
    // Same-file guard: when src is a symlink to dst (or vice versa) the
    // canonical paths match, and the overwrite swap would rename the real
    // file aside as a backup and then delete it, leaving a dangling link.
    val srcCanonical = runCatching { src.canonicalPath }.getOrNull()
    val dstCanonical = runCatching { dst.canonicalPath }.getOrNull()
    if (srcCanonical != null && srcCanonical == dstCanonical) {
        return fmTextPart(
            fmErrEnvelope("source_equals_destination", "Source and destination are the same file: $rawSrc"),
        )
    }
    // A directory cannot move into itself or its own subtree: the copy
    // fallback would walk a tree that grows as it copies.
    val dstInsideSrc = srcCanonical != null && dstCanonical != null &&
        dstCanonical.startsWith(srcCanonical.trimEnd('/') + "/")
    if (!src.isSymlinkEntry() && src.isDirectory && dstInsideSrc) {
        return fmTextPart(
            fmErrEnvelope("invalid_destination", "Cannot move a directory into itself: $rawSrc"),
        )
    }
    try {
        dst.parentFile?.mkdirs()
        if (dst.existsNoFollow()) return moveLocalFileOverwrite(src, dst, rawSrc)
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
        // Keep the original backup even if the destination now exists: it may be a
        // concurrent object, and deleting the backup here could destroy the only original.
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
                put("description", "Cap on bytes returned; larger files are truncated (response carries truncated=true and next_offset_bytes)")
            })
            put("offset_bytes", buildJsonObject {
                put("type", "integer"); put("minimum", 0)
                put("description", "Byte offset to start reading from (streaming skip, prefix is not loaded); page large files by following next_offset_bytes. Defaults to 0.")
            })
            put("start_line", buildJsonObject {
                put("type", "integer"); put("description", "Optional 1-based first line to return (inclusive), streamed so it can reach past max_bytes. Omit to start at line 1. Past EOF returns empty content with out_of_range=true.")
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

// ---------- read_file window helpers (split out of FileManagerTool.kt) ----------

/** Parsed read_file window arguments (byte paging + optional line window). */
internal data class ReadWindowRequest(
    val maxBytes: Int,
    val offsetBytes: Long,
    val startLine: Int?,
    val endLine: Int?,
    val withLineNumbers: Boolean,
    val encodingHint: String?,
) {
    val hasLineWindow: Boolean get() = startLine != null || endLine != null || withLineNumbers
}

/** Parse + validate read window args; error envelope parts on invalid input. */
internal fun parseReadWindow(obj: JsonObject): Pair<ReadWindowRequest?, List<UIMessagePart>?> {
    val offset = obj.optLong("offset_bytes") ?: obj.optString("offset_bytes")?.toLongOrNull() ?: 0L
    if (offset < 0) {
        return null to fmTextPart(
            fmErrEnvelope("invalid_argument", "offset_bytes must be >= 0, got $offset"),
        )
    }
    val startLine = obj.optInt("start_line") ?: obj.optString("start_line")?.toIntOrNull()
    val endLine = obj.optInt("end_line") ?: obj.optString("end_line")?.toIntOrNull()
    if (startLine != null && startLine < 1) {
        return null to fmTextPart(
            fmErrEnvelope("invalid_argument", "start_line must be >= 1, got $startLine"),
        )
    }
    if (endLine != null && endLine < 1) {
        return null to fmTextPart(
            fmErrEnvelope("invalid_argument", "end_line must be >= 1, got $endLine"),
        )
    }
    if (startLine != null && endLine != null && endLine < startLine) {
        return null to fmTextPart(
            fmErrEnvelope(
                "invalid_argument",
                "end_line ($endLine) must be >= start_line ($startLine)",
            ),
        )
    }
    val withLineNumbers = obj.optBoolean("with_line_numbers")
        ?: obj.optString("with_line_numbers")?.toBooleanStrictOrNull() ?: false
    return ReadWindowRequest(
        maxBytes = (obj.optInt("max_bytes") ?: DEFAULT_READ_BYTES).coerceIn(1, MAX_READ_BYTES),
        offsetBytes = offset,
        startLine = startLine,
        endLine = endLine,
        withLineNumbers = withLineNumbers,
        encodingHint = obj.optString("encoding")?.ifBlank { null },
    ) to null
}

/** Heuristic binary sniff shared by the file:// and content:// read branches. */
internal fun isBinaryReadSample(bytes: ByteArray): Boolean {
    val sample = bytes.take(minOf(512, bytes.size))
    return sample.isNotEmpty() && (countNonPrintable(sample).toDouble() / sample.size) > 0.15
}

/**
 * Split decoded text into lines. A trailing newline terminates the last line
 * instead of starting a phantom empty one, and empty text has zero lines —
 * so total_lines means the same thing in chunk and line-window reads.
 */
internal fun splitReadLines(text: String): List<String> = when {
    text.isEmpty() -> emptyList()
    text.endsWith("\n") -> text.dropLast(1).split("\n")
    else -> text.split("\n")
}

/**
 * Text chunk payload (no line window). total_lines is reported only when it is
 * actually known — the whole file was read from offset 0. A byte-capped chunk
 * reports truncated + next_offset_bytes instead of passing its partial line
 * count off as the file total.
 */
internal fun readTextChunkPayload(
    rawPath: String,
    text: String,
    bytesRead: Int,
    offsetBytes: Long,
    truncated: Boolean,
    totalBytes: Long?,
    charsetName: String,
): List<UIMessagePart> = fmTextPart(buildJsonObject {
    put("content", redactSensitiveIfNeeded(rawPath, text))
    if (isSensitiveCredentialPath(rawPath)) put("redacted", true)
    put("truncated", truncated)
    put("bytes_read", bytesRead)
    put("offset_bytes", offsetBytes)
    totalBytes?.let { put("total_bytes", it) }
    put("encoding", charsetName)
    if (!truncated && offsetBytes == 0L) {
        put("total_lines", splitReadLines(text).size)
    } else {
        put("lines_read", splitReadLines(text).size)
    }
    if (truncated) {
        put("next_offset_bytes", offsetBytes + bytesRead)
        put(
            "next_action",
            "byte_capped: continue with offset_bytes=${offsetBytes + bytesRead} " +
                "(and the same max_bytes), or pass start_line/end_line for a line window",
        )
    }
}.toString())

/**
 * Line-window payload over an already-read chunk (content:// branch, where a
 * second streaming pass is not available). The window applies to lines inside
 * this chunk: a start_line past the chunk never clamps onto the last line —
 * it returns empty content, flagged out_of_range when the chunk is the whole
 * file, or truncated + next_offset_bytes when more bytes remain to page.
 */
internal fun readLineChunkPayload(
    rawPath: String,
    text: String,
    bytesRead: Int,
    offsetBytes: Long,
    byteTruncated: Boolean,
    totalBytes: Long?,
    charsetName: String,
    req: ReadWindowRequest,
): List<UIMessagePart> {
    val lines = splitReadLines(text)
    val from = req.startLine ?: 1
    val toLimit = req.endLine ?: if (req.startLine == null) DEFAULT_READ_LINES else Int.MAX_VALUE
    val outOfRange = from > lines.size
    val slice = if (outOfRange) {
        emptyList()
    } else {
        lines.subList(from - 1, minOf(toLimit, lines.size))
    }
    val endLine = if (slice.isEmpty()) from - 1 else from + slice.size - 1
    val moreLinesInChunk = endLine < lines.size
    val truncated = byteTruncated || moreLinesInChunk || from > 1
    val body = if (req.withLineNumbers) {
        slice.mapIndexed { i, line -> "${from + i}| $line" }.joinToString("\n")
    } else {
        slice.joinToString("\n")
    }
    return fmTextPart(buildJsonObject {
        put("content", redactSensitiveIfNeeded(rawPath, body))
        if (isSensitiveCredentialPath(rawPath)) put("redacted", true)
        put("start_line", from)
        put("end_line", endLine)
        if (!byteTruncated && offsetBytes == 0L) put("total_lines", lines.size)
        put("lines_read", slice.size)
        put("truncated", truncated)
        put("bytes_read", bytesRead)
        put("offset_bytes", offsetBytes)
        totalBytes?.let { put("total_bytes", it) }
        put("encoding", charsetName)
        if (outOfRange && !byteTruncated) put("out_of_range", true)
        if (moreLinesInChunk) put("next_start_line", endLine + 1)
        if (byteTruncated) {
            put("next_offset_bytes", offsetBytes + bytesRead)
            put(
                "next_action",
                "byte_capped: this chunk ends at byte ${offsetBytes + bytesRead}; " +
                    "continue with offset_bytes=${offsetBytes + bytesRead} or a start_line " +
                    "window on a file:// path",
            )
        }
    }.toString())
}

private const val DEFAULT_READ_LINES = 500

/** Cap on bytes scanned to reach a start_line, so a huge line number cannot scan forever. */
internal const val MAX_LINE_SCAN_BYTES = 256L * 1024 * 1024

/** Mutable state for [readLineWindowLocal]'s streaming scan. */
private class LineWindowScan(
    val from: Int,
    val toLimit: Int,
    val maxBytes: Int,
) {
    val collected = mutableListOf<String>()
    var collectedBytes = 0
    var lineNo = 0
    var pos = 0L
    var nextOffset: Long? = null
    var nextStartLine: Int? = null
    var truncated = false
    var reachedEof = false
    var scanLimitHit = false
}

/**
 * Read one raw line (bytes up to and including '\n') from [stream], or null at
 * EOF with no bytes. Only the first [keepBytes] bytes are retained; the rest
 * of an over-long line is still consumed and counted in the returned length.
 */
private fun readRawLine(
    stream: java.io.InputStream,
    keepBytes: Int,
): Pair<ByteArray, Long>? {
    val kept = java.io.ByteArrayOutputStream()
    var total = 0L
    while (true) {
        val b = stream.read()
        if (b < 0) break
        total++
        if (kept.size() < keepBytes) kept.write(b)
        if (b == '\n'.code) break
    }
    return if (total == 0L) null else kept.toByteArray() to total
}

/**
 * Streaming line window over a local file: skips to offset_bytes, then scans
 * line by line (discarding lines before start_line, never loading the prefix)
 * and collects up to end_line / [DEFAULT_READ_LINES] lines / max_bytes.
 * total_lines is reported only when the scan reached EOF from offset 0;
 * otherwise truncated + next_start_line / next_offset_bytes say how to
 * continue. A start_line past EOF returns empty content with out_of_range
 * instead of silently clamping onto the last line.
 */
internal fun readLineWindowLocal(
    file: File,
    rawPath: String,
    req: ReadWindowRequest,
    charset: java.nio.charset.Charset,
    maxScanBytes: Long = MAX_LINE_SCAN_BYTES,
): List<UIMessagePart> {
    val scan = LineWindowScan(
        from = req.startLine ?: 1,
        toLimit = req.endLine ?: if (req.startLine == null) DEFAULT_READ_LINES else Int.MAX_VALUE,
        maxBytes = req.maxBytes,
    )
    try {
        java.io.BufferedInputStream(file.inputStream()).use { stream ->
            scan.pos = skipFully(stream, req.offsetBytes)
            scanLineWindow(stream, scan, req, charset, maxScanBytes)
        }
    } catch (e: SecurityException) {
        return fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
    } catch (e: IOException) {
        return fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
    }
    if (scan.scanLimitHit) {
        return fmTextPart(
            fmErrEnvelope(
                "file_too_large",
                "start_line ${scan.from} was not reached within $maxScanBytes scanned bytes. " +
                    "Page by bytes instead: read_file with offset_bytes (start at 0, then " +
                    "follow next_offset_bytes, max_bytes up to $MAX_READ_BYTES), or locate " +
                    "the line with grep_files first.",
            ),
        )
    }
    return lineWindowPayload(file, rawPath, req, charset, scan)
}

private fun scanLineWindow(
    stream: java.io.InputStream,
    scan: LineWindowScan,
    req: ReadWindowRequest,
    charset: java.nio.charset.Charset,
    maxScanBytes: Long,
) {
    while (true) {
        val lineStartPos = scan.pos
        val inWindow = scan.lineNo + 1 in scan.from..scan.toLimit
        val keep = if (inWindow) scan.maxBytes - scan.collectedBytes else 0
        val raw = readRawLine(stream, keep.coerceAtLeast(0))
        if (raw == null) {
            scan.reachedEof = true
            return
        }
        val (keptBytes, lineBytes) = raw
        scan.lineNo++
        scan.pos += lineBytes
        if (scan.lineNo < scan.from) {
            if (scan.pos - req.offsetBytes > maxScanBytes) {
                scan.scanLimitHit = true
                return
            }
            continue
        }
        if (scan.lineNo > scan.toLimit) {
            // One line past the window exists: there is more to read.
            scan.truncated = true
            scan.nextStartLine = scan.lineNo
            scan.nextOffset = lineStartPos
            return
        }
        val decoded = String(keptBytes, charset).removeSuffix("\n")
        val lineText = if (scan.lineNo == 1 && req.offsetBytes == 0L) {
            decoded.removePrefix("\uFEFF")
        } else {
            decoded
        }
        scan.collected += lineText
        scan.collectedBytes += keptBytes.size
        if (keptBytes.size.toLong() < lineBytes) {
            // max_bytes cut this line in the middle: resume mid-line by bytes.
            scan.truncated = true
            scan.nextOffset = lineStartPos + keptBytes.size
            return
        }
        if (scan.collectedBytes >= scan.maxBytes) {
            if (stream.read() < 0) {
                scan.reachedEof = true
            } else {
                scan.truncated = true
                scan.nextStartLine = scan.lineNo + 1
                scan.nextOffset = scan.pos
            }
            return
        }
    }
}

private fun lineWindowPayload(
    file: File,
    rawPath: String,
    req: ReadWindowRequest,
    charset: java.nio.charset.Charset,
    scan: LineWindowScan,
): List<UIMessagePart> {
    val from = scan.from
    val endLine = if (scan.collected.isEmpty()) from - 1 else from + scan.collected.size - 1
    val outOfRange = scan.reachedEof && scan.collected.isEmpty() && from > scan.lineNo
    val body = if (req.withLineNumbers) {
        scan.collected.mapIndexed { i, line -> "${from + i}| $line" }.joinToString("\n")
    } else {
        scan.collected.joinToString("\n")
    }
    val truncated = scan.truncated || from > 1
    return fmTextPart(buildJsonObject {
        put("content", redactSensitiveIfNeeded(rawPath, body))
        if (isSensitiveCredentialPath(rawPath)) put("redacted", true)
        put("start_line", from)
        put("end_line", endLine)
        if (scan.reachedEof && req.offsetBytes == 0L) put("total_lines", scan.lineNo)
        put("lines_read", scan.collected.size)
        put("truncated", truncated)
        put("bytes_read", scan.collectedBytes)
        put("offset_bytes", req.offsetBytes)
        put("total_bytes", file.length())
        put("encoding", charset.name())
        if (outOfRange) put("out_of_range", true)
        scan.nextStartLine?.let { put("next_start_line", it) }
        scan.nextOffset?.let { put("next_offset_bytes", it) }
        if (req.startLine == null && req.endLine == null && scan.truncated) {
            put(
                "hint",
                "Showing the first ${scan.collected.size} lines to prevent context blowout. " +
                    "Continue with start_line=${scan.nextStartLine ?: (endLine + 1)} or " +
                    "offset_bytes=${scan.nextOffset ?: scan.pos}.",
            )
        }
    }.toString())
}

/** Local-file read: byte chunk, binary payload, or streaming line window. */
internal fun readFileLocal(
    file: File,
    rawPath: String,
    req: ReadWindowRequest,
): List<UIMessagePart> {
    val charset = req.encodingHint?.let { runCatching { charset(it) }.getOrNull() }
        ?: Charsets.UTF_8
    val bytes = try {
        file.inputStream().use { stream ->
            skipFully(stream, req.offsetBytes)
            readUpTo(stream, req.maxBytes)
        }
    } catch (e: SecurityException) {
        return fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
    } catch (e: IOException) {
        return fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
    }
    if (req.offsetBytes > file.length()) {
        return fmTextPart(
            fmErrEnvelope(
                "offset_out_of_range",
                "offset_bytes ${req.offsetBytes} is past the end of the file " +
                    "(${file.length()} bytes). Start at offset_bytes=0 and follow " +
                    "next_offset_bytes.",
            ),
        )
    }
    val truncated = req.offsetBytes + bytes.size < file.length()
    if (isBinaryReadSample(bytes)) {
        return readFileBinaryPayload(rawPath, bytes, truncated, req.offsetBytes, file.length())
    }
    if (req.hasLineWindow) {
        val wideCharset = charset.name().startsWith("UTF-16") ||
            charset.name().startsWith("UTF-32")
        if (!wideCharset) return readLineWindowLocal(file, rawPath, req, charset)
        val chunkText = String(bytes, charset)
        return readLineChunkPayload(
            rawPath, chunkText, bytes.size, req.offsetBytes, truncated,
            file.length(), charset.name(), req,
        )
    }
    val isBom = req.offsetBytes == 0L && bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
    val startOffset = if (isBom) 3 else 0
    val text = String(bytes, startOffset, bytes.size - startOffset, charset)
    if (splitReadLines(text).size > DEFAULT_READ_LINES) {
        // Too many lines for one response: serve the first window by streaming,
        // which also yields an honest next_start_line / next_offset_bytes.
        return readLineWindowLocal(file, rawPath, req, charset)
    }
    return readTextChunkPayload(
        rawPath, text, bytes.size, req.offsetBytes, truncated, file.length(), charset.name(),
    )
}

// ---------- paths-array parsing (batch tools) ----------

/**
 * One entry of a model-supplied paths array: either a usable [path], or an
 * [invalidLabel] describing the entry as given. Batch tools report invalid
 * entries in their failed list instead of silently dropping them, so the
 * summary counts always add up to what was asked for.
 */
internal data class PathListEntry(val path: String?, val invalidLabel: String?)

/** Parse a paths array keeping invalid entries; null when [element] is not an array. */
internal fun parsePathListEntries(
    element: kotlinx.serialization.json.JsonElement?,
): List<PathListEntry>? {
    val array = element as? kotlinx.serialization.json.JsonArray ?: return null
    return array.map { item ->
        val primitive = item as? kotlinx.serialization.json.JsonPrimitive
        val content = primitive?.takeIf { it.isString }?.content
        when {
            content == null -> PathListEntry(null, item.toString().take(80))
            content.isBlank() -> PathListEntry(null, "(blank)")
            else -> PathListEntry(content, null)
        }
    }
}

/** Per-path failure object for an invalid paths entry. */
internal fun invalidPathEntryResult(label: String): JsonObject =
    deleteFailureResult(label, "invalid_path_entry", "paths entries must be non-blank path strings")
