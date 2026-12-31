package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import java.io.File
import java.io.IOException
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrEmpty
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.workspace.deleteRecursivelyNoFollow

private const val TAG = "FileBatchTools"

// ============================================================
//  Batch file operations (Phase enhancement item 5.5)
//
//  batch_copy / batch_move / batch_delete operate over either an explicit list of paths
//  or a glob pattern resolved under a root. Every resolved path still goes through
//  PathSafetyGuard — no batch op may bypass the safety check. Each tool returns a
//  structured {success, failed: [{path, error}]} summary; one bad path never aborts the
//  whole batch. file:// paths only (no content:// — the single-path tools cover that).
// ============================================================

private const val BATCH_PATH_CAP = 500

/**
 * Resolve the set of source paths for a batch op. Either [paths] (explicit list, expanded
 * via AgentWorkspace) or [root] + [pattern] (glob matched against the filename of each
 * direct child of root). Returns the resolved list or an error envelope string.
 */
/** Resolved batch sources plus invalid entries, reported in failed, never dropped. */
internal data class BatchSources(
    val sources: List<String>,
    val invalid: List<Pair<String, String>> = emptyList(),
)

private fun resolveBatchSources(obj: JsonObject): Result<BatchSources> {
    val rootArg = obj.optString("root")?.takeIf { it.isNotBlank() }
    val patternArg = obj.optString("pattern")?.takeIf { it.isNotBlank() }
    if (obj["paths"] != null) {
        val entries = parsePathListEntries(obj["paths"])
            ?: return Result.failure(
                IllegalArgumentException("paths must be an array of path strings")
            )
        if (entries.isNotEmpty()) {
            if (rootArg != null || patternArg != null) {
                return Result.failure(
                    IllegalArgumentException(
                        "provide either paths or root + pattern, not both"
                    )
                )
            }
            if (entries.size > BATCH_PATH_CAP) {
                return Result.failure(
                    IllegalArgumentException(
                        "too many paths (${entries.size}); cap is $BATCH_PATH_CAP"
                    )
                )
            }
            return Result.success(
                BatchSources(
                    sources = entries.mapNotNull { it.path }.map(::resolveAgentReadPath),
                    invalid = entries.filter { it.path == null }.map {
                        (it.invalidLabel ?: "(invalid)") to
                            "invalid_path_entry: paths entries must be non-blank path strings"
                    },
                )
            )
        }
        // An empty paths array falls through to root + pattern below.
    }
    val root = rootArg?.let(::resolveAgentReadPath)
    val pattern = patternArg
    if (root == null || pattern == null) {
        return Result.failure(
            IllegalArgumentException("provide either paths (list) or root + pattern (glob)")
        )
    }
    PathSafetyGuard.check(root)?.let { v ->
        return Result.failure(IllegalArgumentException(v.detail))
    }
    // Enumerating a shared-storage root without all-files access silently
    // strips foreign files, so the glob would match an incomplete set.
    allFilesAccessGuard(root)?.let { envelope ->
        return Result.failure(IllegalArgumentException(envelope))
    }
    val rootDir = File(root)
    if (!rootDir.isDirectory) {
        return Result.failure(IllegalArgumentException("root is not a directory: $root"))
    }
    val regex = globToRegex(pattern)
    val matched = try {
        rootDir.listFiles()?.filter { regex.matches(it.name) }?.map { it.absolutePath }
            ?: emptyList()
    } catch (_: SecurityException) {
        return Result.failure(IllegalArgumentException("permission denied listing root: $root"))
    }
    if (matched.size > BATCH_PATH_CAP) {
        return Result.failure(
            IllegalArgumentException("pattern matched ${matched.size} files; cap is $BATCH_PATH_CAP")
        )
    }
    return Result.success(BatchSources(matched.sorted()))
}

/** One planned batch copy/move item: target path plus precheck error, if any. */
internal data class BatchTransferPlan(
    val path: String,
    val target: String,
    val error: String? = null,
)

/**
 * Precheck a batch copy/move without touching the filesystem: guards,
 * existence, destination-exists, source==destination, and same-name
 * collisions (two sources landing on one target name — the later one is
 * reported as name_collision instead of silently winning/losing by order).
 * The same plan drives dry_run previews and the real run.
 */
internal fun planBatchTransfer(
    sources: List<String>,
    destination: File,
    overwrite: Boolean,
): List<BatchTransferPlan> {
    val seenTargets = mutableMapOf<String, String>()
    return sources.map { path ->
        val src = File(path)
        val target = File(destination, src.name)
        val srcCanonical = runCatching { src.canonicalPath }.getOrNull()
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull()
        val collision = seenTargets[target.absolutePath]?.let { first ->
            "name_collision: $first also maps to ${target.absolutePath}"
        }
        // Guards are pure path checks; evaluate each once up front so the
        // when below reads the violation instead of re-checking for it.
        val srcViolation = PathSafetyGuard.check(path)
        val srcAccessError = allFilesAccessGuard(path)
        val targetViolation = PathSafetyGuard.check(target.absolutePath)
        val targetAccessError = allFilesAccessGuard(target.absolutePath)
        val error = when {
            srcViolation != null -> srcViolation.detail
            srcAccessError != null -> srcAccessError
            !src.exists() -> "not_found"
            targetViolation != null -> targetViolation.detail
            targetAccessError != null -> targetAccessError
            srcCanonical != null && srcCanonical == targetCanonical ->
                "source_equals_destination"
            collision != null -> collision
            target.exists() && !overwrite -> "destination_exists"
            else -> null
        }
        if (error == null || error == "destination_exists") {
            seenTargets.putIfAbsent(target.absolutePath, path)
        }
        BatchTransferPlan(path, target.absolutePath, error)
    }
}

/** Dry-run preview array for a batch transfer plan. */
private fun batchTransferPreview(
    plan: List<BatchTransferPlan>,
    verb: String,
): kotlinx.serialization.json.JsonArray = buildJsonArray {
    plan.forEach { item ->
        addJsonObject {
            put("path", item.path)
            put("target", item.target)
            put(verb, item.error == null)
            item.error?.let { put("error", it) }
        }
    }
}

private fun batchSourcesSchema() = buildJsonObject {
    put("paths", buildJsonObject {
        put("type", "array")
        put("items", buildJsonObject { put("type", "string") })
        put("description", "Explicit list of file:// paths. Mutually exclusive with root+pattern.")
    })
    put("root", buildJsonObject {
        put("type", "string")
        put("description", "Directory to glob under (used with pattern)")
    })
    put("pattern", buildJsonObject {
        put("type", "string")
        put("description", "Glob matched against the filename of each direct child of root, e.g. *.log")
    })
}

private fun batchErr(detail: String) =
    fmTextPart(fmErrEnvelope("bad_request", detail))

// ---------- batch_copy ----------

/** Copy one batch source into [destination]; error detail or null on success. */
private fun batchCopyOne(path: String, destination: File, overwrite: Boolean): String? {
    PathSafetyGuard.check(path)?.let { return it.detail }
    allFilesAccessGuard(path)?.let { return it }
    val src = File(path)
    if (!src.exists()) return "not_found"
    val target = File(destination, src.name)
    PathSafetyGuard.check(target.absolutePath)?.let { return it.detail }
    allFilesAccessGuard(target.absolutePath)?.let { return it }
    if (target.exists() && !overwrite) return "destination_exists"
    return try {
        destination.mkdirs()
        copyTreeNoFollow(src, target, overwrite = overwrite)
        null
    } catch (e: SecurityException) {
        e.message ?: "permission_denied"
    } catch (e: IOException) {
        e.message ?: "io_error"
    }
}

fun batchCopyTool(): Tool = Tool(
    name = "batch_copy",
    description = """
        Copy many files to a destination directory in one call. Provide either paths (an
        explicit list) or root + pattern (a glob), not both. dst_dir is the destination
        directory; each source is copied into it under its own filename. overwrite
        defaults false; dry_run=true previews targets, collisions and failures without
        copying. Every path is checked by the path-safety guard. Returns {success: N,
        total, failed: [{path, error}]}. Prefer batch_copy over repeated copy_file calls
        when copying many files into one directory. Example:
        batch_copy(paths=["/sdcard/Download/a.txt"], dst_dir="/sdcard/Documents").
    """.trimIndent().replace("\n", " ") + DEVICE_FILES_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("dst_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination directory; each source is copied into it")
                })
                put("overwrite", buildJsonObject { put("type", "boolean") })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report targets, collisions and failures, copy nothing")
                })
            },
            required = listOf("dst_dir"),
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrEmpty
        val dstDir = obj.optString("dst_dir")?.takeIf { it.isNotBlank() }
            ?.let(::resolveAgentReadPath)
            ?: return@Tool batchErr("dst_dir is required")
        PathSafetyGuard.check(dstDir)?.let { v -> return@Tool batchErr(v.detail) }
        allFilesAccessGuard(dstDir)?.let { return@Tool fmTextPart(it) }
        val overwrite = obj.optBoolean("overwrite") ?: false
        val dryRun = obj.optBoolean("dry_run") ?: false
        val resolved = resolveBatchSources(obj)
            .getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        val destination = File(dstDir)
        val plan = planBatchTransfer(resolved.sources, destination, overwrite)
        var success = 0
        val failed = resolved.invalid.toMutableList()
        if (dryRun) {
            plan.forEach { item ->
                if (item.error == null) success++ else failed += item.path to item.error
            }
            return@Tool fmTextPart(
                batchSummary(
                    success, failed, dryRun = true,
                    preview = batchTransferPreview(plan, "would_copy"),
                )
            )
        }
        for (item in plan) {
            val error = item.error ?: batchCopyOne(item.path, destination, overwrite)
            if (error == null) success++ else failed += item.path to error
        }
        fmTextPart(batchSummary(success, failed))
    },
)

// ---------- batch_move ----------

/**
 * Move one batch source into [destination]; error detail or null on success.
 * [copyTree] and [rename] are injectable so the overwrite recovery branches
 * are unit-testable: a real cross-filesystem rename failure or a mid-copy
 * failure cannot be staged reliably on a local filesystem.
 *
 * Overwrite never deletes the old target until the new content is in place.
 * When the copy step throws, the partial temp copy is removed and, in the
 * branch where the old target was already moved aside, the original target
 * is restored from its backup before the error is reported.
 */
/**
 * Outcome of one batch_move item: [error] is null on success;
 * [residuals] lists staging paths (temp copy / old-target backup)
 * whose cleanup failed, so leftovers are reported to the caller
 * instead of only reaching the log. A successful move can still
 * carry residuals.
 */
internal data class BatchMoveOutcome(
    val error: String? = null,
    val residuals: List<String> = emptyList(),
)

internal fun batchMoveOne(
    path: String,
    destination: File,
    overwrite: Boolean,
    copyTree: (File, File) -> Unit = { src, dst -> copyTreeNoFollow(src, dst, overwrite = false) },
    rename: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
    deleteTree: (File) -> Boolean = { deleteRecursivelyNoFollow(it) },
): BatchMoveOutcome {
    PathSafetyGuard.check(path)?.let { return BatchMoveOutcome(it.detail) }
    allFilesAccessGuard(path)?.let { return BatchMoveOutcome(it) }
    val src = File(path)
    if (!src.exists()) return BatchMoveOutcome("not_found")
    val target = File(destination, src.name)
    allFilesAccessGuard(target.absolutePath)?.let { return BatchMoveOutcome(it) }
    if (target.exists() && !overwrite) return BatchMoveOutcome("destination_exists")
    return try {
        destination.mkdirs()
        if (!target.exists()) {
            moveToNewTarget(src, target, copyTree, rename, deleteTree)
        } else {
            moveOverwriting(src, target, destination, copyTree, rename, deleteTree)
        }
    } catch (e: SecurityException) {
        BatchMoveOutcome(
            error = e.message ?: "permission_denied",
            residuals = cleanupResidualsFromSuppressed(e),
        )
    } catch (e: IOException) {
        BatchMoveOutcome(
            error = e.message ?: "io_error",
            residuals = cleanupResidualsFromSuppressed(e),
        )
    }
}

private val STAGING_RESIDUAL_PATTERN = Regex("^staging residual left at (.*)$")

/** Extract staging paths recorded by [copyCleaningOnFailure] on suppressed exceptions. */
private fun cleanupResidualsFromSuppressed(e: Throwable): List<String> =
    e.suppressed.mapNotNull { suppressed ->
        suppressed.message?.let { message ->
            STAGING_RESIDUAL_PATTERN.matchEntire(message)?.groupValues?.get(1)
        }
    }

/** Delete a staging path; its absolute path when cleanup fails, else null. */
private fun cleanupResidual(file: File, deleteTree: (File) -> Boolean): String? =
    if (deleteTree(file)) {
        null
    } else {
        AppLog.w(TAG, "batch_move: could not remove staging ${file.absolutePath}")
        file.absolutePath
    }

/**
 * No destination to protect: rename, copy+delete across filesystems.
 * A failed copy removes its partial target so no truncated file is
 * left behind under the destination name.
 */
private fun moveToNewTarget(
    src: File,
    target: File,
    copyTree: (File, File) -> Unit,
    rename: (File, File) -> Boolean,
    deleteTree: (File) -> Boolean,
): BatchMoveOutcome {
    if (rename(src, target)) return BatchMoveOutcome()
    copyCleaningOnFailure(src, target, copyTree, deleteTree)
    return if (removeMovedSource(src)) BatchMoveOutcome() else BatchMoveOutcome("io_error")
}

/** Copy [src] to [dst]; on failure remove the partial copy and rethrow. */
private fun copyCleaningOnFailure(
    src: File,
    dst: File,
    copyTree: (File, File) -> Unit,
    deleteTree: (File) -> Boolean,
) {
    try {
        copyTree(src, dst)
    } catch (e: IOException) {
        cleanupResidual(dst, deleteTree)?.let {
            e.addSuppressed(IOException("staging residual left at $it"))
        }
        throw e
    } catch (e: SecurityException) {
        cleanupResidual(dst, deleteTree)?.let {
            e.addSuppressed(IOException("staging residual left at $it"))
        }
        throw e
    }
}

/** Copy [src] to [dst]; error detail or null on success (no cleanup). */
private fun copyErrorOrNull(src: File, dst: File, copyTree: (File, File) -> Unit): String? =
    try {
        copyTree(src, dst)
        null
    } catch (e: IOException) {
        e.message ?: "io_error"
    } catch (e: SecurityException) {
        e.message ?: "permission_denied"
    }

private fun moveTempSibling(destination: File, target: File, kind: String): File =
    File(destination, "${target.name}.rkmv-$kind-${System.nanoTime()}")

private fun removeBackupOrResidual(backup: File, deleteTree: (File) -> Boolean): String? =
    cleanupResidual(backup, deleteTree)

/** [base] error detail, annotated when restoring [backup] also fails. */
private fun rollbackError(base: String, backup: File, target: File): String =
    base + (restoreMoveBackup(backup, target)?.let { ": rollback failed, $it" } ?: "")

/**
 * Swap the copied [tmp] into [target]'s place (the old target already sits
 * in [backup]): on success drop the source and the backup; on failure
 * remove [tmp] and restore the original target from [backup].
 */
private fun finishMoveSwap(
    src: File,
    tmp: File,
    target: File,
    backup: File,
    rename: (File, File) -> Boolean,
    deleteTree: (File) -> Boolean,
): BatchMoveOutcome {
    if (rename(tmp, target)) {
        val moved = removeMovedSource(src)
        val residual = removeBackupOrResidual(backup, deleteTree)
        return BatchMoveOutcome(
            error = if (moved) null else "io_error",
            residuals = listOfNotNull(residual),
        )
    }
    val residual = cleanupResidual(tmp, deleteTree)
    return BatchMoveOutcome(
        error = rollbackError("io_error", backup, target),
        residuals = listOfNotNull(residual),
    )
}

/**
 * Overwriting an existing [target]: move the old target aside, swap, and
 * only then drop the backup. Restore it if the swap or the copy fails.
 */
private fun moveOverwriting(
    src: File,
    target: File,
    destination: File,
    copyTree: (File, File) -> Unit,
    rename: (File, File) -> Boolean,
    deleteTree: (File) -> Boolean,
): BatchMoveOutcome {
    val backup = moveTempSibling(destination, target, "old")
    return if (rename(target, backup)) {
        moveOverwritingWithBackup(src, target, destination, backup, copyTree, rename, deleteTree)
    } else {
        moveOverwritingLateBackup(src, target, destination, copyTree, rename, deleteTree)
    }
}

/** Old target already moved aside to [backup]; swap [src] into place. */
private fun moveOverwritingWithBackup(
    src: File,
    target: File,
    destination: File,
    backup: File,
    copyTree: (File, File) -> Unit,
    rename: (File, File) -> Boolean,
    deleteTree: (File) -> Boolean,
): BatchMoveOutcome {
    if (rename(src, target)) {
        return BatchMoveOutcome(
            residuals = listOfNotNull(removeBackupOrResidual(backup, deleteTree)),
        )
    }
    val tmp = moveTempSibling(destination, target, "new")
    val copyError = copyErrorOrNull(src, tmp, copyTree)
    if (copyError != null) {
        val residual = cleanupResidual(tmp, deleteTree)
        return BatchMoveOutcome(
            error = rollbackError(copyError, backup, target),
            residuals = listOfNotNull(residual),
        )
    }
    return finishMoveSwap(src, tmp, target, backup, rename, deleteTree)
}

/**
 * Couldn't move the old target aside (e.g. cross-fs): copy src to a
 * temp beside target first. The old target is dropped only AFTER the
 * copy lands and is moved to a backup, so a failed copy or swap
 * leaves or restores the original target instead of losing it.
 */
private fun moveOverwritingLateBackup(
    src: File,
    target: File,
    destination: File,
    copyTree: (File, File) -> Unit,
    rename: (File, File) -> Boolean,
    deleteTree: (File) -> Boolean,
): BatchMoveOutcome {
    val tmp = moveTempSibling(destination, target, "new")
    val lateBackup = moveTempSibling(destination, target, "old")
    copyCleaningOnFailure(src, tmp, copyTree, deleteTree)
    if (!rename(target, lateBackup)) {
        val residual = cleanupResidual(tmp, deleteTree)
        return BatchMoveOutcome(error = "io_error", residuals = listOfNotNull(residual))
    }
    return finishMoveSwap(src, tmp, target, lateBackup, rename, deleteTree)
}

fun batchMoveTool(): Tool = Tool(
    name = "batch_move",
    description = """
        Move many files into a destination directory in one call. Provide either paths (an
        explicit list) or root + pattern (a glob), not both. dst_dir is the destination
        directory. overwrite defaults false; dry_run=true previews targets, collisions
        and failures without moving. Every path is checked by the path-safety guard.
        Returns {success: N, total, failed: [{path, error}]}. Prefer batch_move over
        repeated move_file calls when moving many files into one directory. Example:
        batch_move(root="/sdcard/Download", pattern="*.log", dst_dir="/sdcard/Documents/logs").
    """.trimIndent().replace("\n", " ") + DEVICE_FILES_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("dst_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination directory; each source is moved into it")
                })
                put("overwrite", buildJsonObject { put("type", "boolean") })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report targets, collisions and failures, move nothing")
                })
            },
            required = listOf("dst_dir"),
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrEmpty
        val dstDir = obj.optString("dst_dir")?.takeIf { it.isNotBlank() }
            ?.let(::resolveAgentReadPath)
            ?: return@Tool batchErr("dst_dir is required")
        PathSafetyGuard.check(dstDir)?.let { v -> return@Tool batchErr(v.detail) }
        allFilesAccessGuard(dstDir)?.let { return@Tool fmTextPart(it) }
        val overwrite = obj.optBoolean("overwrite") ?: false
        val dryRun = obj.optBoolean("dry_run") ?: false
        val resolved = resolveBatchSources(obj)
            .getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        val destination = File(dstDir)
        val plan = planBatchTransfer(resolved.sources, destination, overwrite)
        var success = 0
        val failed = resolved.invalid.toMutableList()
        if (dryRun) {
            plan.forEach { item ->
                if (item.error == null) success++ else failed += item.path to item.error
            }
            return@Tool fmTextPart(
                batchSummary(
                    success, failed, dryRun = true,
                    preview = batchTransferPreview(plan, "would_move"),
                )
            )
        }
        val residuals = mutableListOf<String>()
        for (item in plan) {
            if (item.error != null) {
                failed += item.path to item.error
                continue
            }
            val outcome = batchMoveOne(item.path, destination, overwrite)
            residuals += outcome.residuals
            if (outcome.error == null) success++ else failed += item.path to outcome.error
        }
        fmTextPart(batchSummary(success, failed, residuals))
    },
)

// ---------- batch_delete ----------

fun batchDeleteTool(): Tool = Tool(
    name = "batch_delete",
    description = """
        Delete many files or directories in one call. Provide either paths (an explicit list,
        /upload/<name> alias supported) or root + pattern (a glob), not both. recursive
        defaults false (a non-empty directory fails unless recursive=true). By default
        paths move to a .rikka-trash directory beside each parent (kept 24h);
        permanent=true deletes immediately. Always call with dry_run=true first to preview the
        resolved list, file_count and bytes_freed without deleting, then repeat without
        dry_run to delete. Managed attachment records are removed with the files. Every
        path is checked by the path-safety guard. Returns {success: N, total, bytes_freed,
        failed: [{path, error}]}. Prefer batch_delete over repeated delete_file calls when
        deleting many files. Example:
        batch_delete(paths=["/sdcard/Download/old.log"], dry_run=true).
    """.trimIndent().replace("\n", " ") + DEVICE_FILES_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("recursive", buildJsonObject { put("type", "boolean") })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report resolved paths, file_count and bytes_freed, delete nothing")
                })
                put("permanent", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Delete immediately instead of moving to .rikka-trash; use to free space now")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrEmpty
        val recursive = obj.optBoolean("recursive") ?: false
        val dryRun = obj.optBoolean("dry_run") ?: false
        val permanent = obj.optBoolean("permanent") ?: false
        val resolved = resolveBatchSources(obj)
            .getOrElse { return@Tool batchErr(it.message ?: "bad input") }
        fmTextPart(
            runBatchDelete(resolved.sources, resolved.invalid, recursive, dryRun, permanent).toString()
        )
    },
)

private class BatchDeleteRun(
    private val recursive: Boolean,
    private val dryRun: Boolean,
    private val permanent: Boolean = false,
) {
    var success = 0
    var bytesFreed = 0L
    var bytesTrashed = 0L
    val trashPaths = mutableListOf<String>()
    val deletedPaths = mutableListOf<String>()
    val previewed = mutableListOf<JsonObject>()
    val failed = mutableListOf<Pair<String, String>>()

    fun runOne(path: String) {
        // Recursive deletion also refuses ancestors of protected internal
        // directories, checked before any preview walks the tree.
        val violation = PathSafetyGuard.check(path)
            ?: if (recursive) PathSafetyGuard.checkRecursiveDelete(path) else null
        if (violation != null) { failed += path to violation.detail; return }
        if (!dryRun) {
            allFilesAccessGuard(path)?.let { envelope ->
                failed += path to envelope
                return
            }
        }
        val file = File(path)
        // 存在性与目录判定不跟随软链：断链可删，指向目录的链接只删链接
        // 本身（不要求 recursive、不展开目标内容）。
        if (!file.existsNoFollow()) { failed += path to "not_found"; return }
        if (file.isNonEmptyRealDirectory() && !recursive) {
            failed += path to "not_empty"; return
        }
        val preview = previewDelete(file, recursive)
        val bytes = (preview["bytes"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
        if (dryRun) {
            success++
            bytesFreed += bytes
            previewed += buildJsonObject {
                put("path", path)
                put("file_count", (preview["file_count"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0)
                put("bytes", bytes)
            }
            return
        }
        deleteOne(path, file, bytes)
    }

    private fun deleteOne(path: String, file: File, bytes: Long) {
        try {
            if (!permanent) {
                val trashed = moveToTrash(file)
                if (trashed != null) {
                    success++
                    bytesTrashed += bytes
                    trashPaths += trashed.absolutePath
                    deletedPaths += path
                    return
                }
                // Already inside a trash directory: permanent delete below.
            }
            if (deleteRecursivelyNoFollow(file)) {
                success++
                bytesFreed += bytes
                deletedPaths += path
            } else {
                failed += path to "delete_failed"
            }
        } catch (e: SecurityException) {
            failed += path to (e.message ?: "permission_denied")
        } catch (e: IOException) {
            // Trash move failed: report it, never silently delete permanently.
            failed += path to "trash_failed: ${e.message ?: "IO error"}"
        }
    }
}

private suspend fun runBatchDelete(
    sources: List<String>,
    invalid: List<Pair<String, String>>,
    recursive: Boolean,
    dryRun: Boolean,
    permanent: Boolean = false,
): JsonObject {
    val run = BatchDeleteRun(recursive, dryRun, permanent)
    run.failed += invalid
    sources.forEach { run.runOne(it) }
    val (managedRemoved, syncError) =
        if (dryRun) 0 to null else syncManagedAfterDelete(run.deletedPaths)
    return buildJsonObject {
        put("success", run.success)
        put("total", run.success + run.failed.size)
        if (dryRun) put("dry_run", true)
        put("bytes_freed", run.bytesFreed)
        if (run.bytesTrashed > 0) put("bytes_trashed", run.bytesTrashed)
        if (run.trashPaths.isNotEmpty()) {
            put("trash_paths", buildJsonArray { run.trashPaths.forEach { add(it) } })
        }
        put("managed_records_removed", managedRemoved)
        syncError?.let { put("managed_sync_error", it) }
        if (dryRun) put("preview", buildJsonArray { run.previewed.forEach { add(it) } })
        put("failed", buildJsonArray {
            run.failed.forEach { (path, error) ->
                addJsonObject {
                    put("path", path)
                    put("error", error)
                }
            }
        })
    }
}

private fun batchSummary(
    success: Int,
    failed: List<Pair<String, String>>,
    residuals: List<String> = emptyList(),
    dryRun: Boolean = false,
    preview: kotlinx.serialization.json.JsonArray? = null,
): String =
    buildJsonObject {
        put("success", success)
        put("total", success + failed.size)
        if (dryRun) put("dry_run", true)
        preview?.let { put("preview", it) }
        if (residuals.isNotEmpty()) {
            put("residuals", buildJsonArray { residuals.forEach { add(it) } })
        }
        put("failed", buildJsonArray {
            failed.forEach { (path, error) ->
                addJsonObject {
                    put("path", path)
                    put("error", error)
                }
            }
        })
    }.toString()
