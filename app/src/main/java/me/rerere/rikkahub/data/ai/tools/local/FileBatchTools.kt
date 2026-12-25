package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import java.io.File
import java.io.IOException
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrEmpty
import me.rerere.common.http.jsonArrayOrNull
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
private fun resolveBatchSources(obj: JsonObject): Result<List<String>> {
    val explicit = obj["paths"]?.jsonArrayOrNull
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
    if (!explicit.isNullOrEmpty()) {
        if (explicit.size > BATCH_PATH_CAP) {
            return Result.failure(
                IllegalArgumentException("too many paths (${explicit.size}); cap is $BATCH_PATH_CAP")
            )
        }
        return Result.success(explicit.map(::resolveAgentReadPath))
    }
    val root = obj.optString("root")?.takeIf { it.isNotBlank() }
        ?.let(::resolveAgentReadPath)
    val pattern = obj.optString("pattern")?.takeIf { it.isNotBlank() }
    if (root == null || pattern == null) {
        return Result.failure(
            IllegalArgumentException("provide either paths (list) or root + pattern (glob)")
        )
    }
    PathSafetyGuard.check(root)?.let { v ->
        return Result.failure(IllegalArgumentException(v.detail))
    }
    val rootDir = File(root)
    if (!rootDir.isDirectory) {
        return Result.failure(IllegalArgumentException("root is not a directory: $root"))
    }
    val regex = globToRegex(pattern)
    val matched = try {
        rootDir.listFiles()?.filter { regex.matches(it.name) }?.map { it.absolutePath } ?: emptyList()
    } catch (_: SecurityException) {
        return Result.failure(IllegalArgumentException("permission denied listing root: $root"))
    }
    if (matched.size > BATCH_PATH_CAP) {
        return Result.failure(
            IllegalArgumentException("pattern matched ${matched.size} files; cap is $BATCH_PATH_CAP")
        )
    }
    return Result.success(matched)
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
    val src = File(path)
    if (!src.exists()) return "not_found"
    val target = File(destination, src.name)
    PathSafetyGuard.check(target.absolutePath)?.let { return it.detail }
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
        explicit list) or root + pattern (a glob). dst_dir is the destination directory;
        each source is copied into it under its own filename. overwrite defaults false.
        Every path is checked by the path-safety guard. Returns {success: N, failed:
        [{path, error}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("dst_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination directory; each source is copied into it")
                })
                put("overwrite", buildJsonObject { put("type", "boolean") })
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
        val overwrite = obj.optBoolean("overwrite") ?: false
        val sources = resolveBatchSources(obj).getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        val destination = File(dstDir)
        var success = 0
        val failed = mutableListOf<Pair<String, String>>()
        for (path in sources) {
            val error = batchCopyOne(path, destination, overwrite)
            if (error == null) success++ else failed += path to error
        }
        fmTextPart(batchSummary(success, failed))
    },
)

// ---------- batch_move ----------

fun batchMoveTool(): Tool = Tool(
    name = "batch_move",
    description = """
        Move many files into a destination directory in one call. Provide either paths (an
        explicit list) or root + pattern (a glob). dst_dir is the destination directory.
        overwrite defaults false. Every path is checked by the path-safety guard. Returns
        {success: N, failed: [{path, error}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("dst_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination directory; each source is moved into it")
                })
                put("overwrite", buildJsonObject { put("type", "boolean") })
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
        val overwrite = obj.optBoolean("overwrite") ?: false
        val sources = resolveBatchSources(obj).getOrElse { return@Tool batchErr(it.message ?: "bad input") }

        val destination = File(dstDir)
        var success = 0
        val failed = mutableListOf<Pair<String, String>>()
        for (path in sources) {
            val v = PathSafetyGuard.check(path)
            if (v != null) { failed += path to v.detail; continue }
            val src = File(path)
            if (!src.exists()) { failed += path to "not_found"; continue }
            val target = File(destination, src.name)
            if (target.exists() && !overwrite) { failed += path to "destination_exists"; continue }
            try {
                destination.mkdirs()
                if (!target.exists()) {
                    // No destination to protect: rename, copy+delete across filesystems.
                    if (!src.renameTo(target)) {
                        copyTreeNoFollow(src, target, overwrite = false)
                        if (!removeMovedSource(src)) {
                            failed += path to "io_error"
                            continue
                        }
                    }
                    success++
                } else {
                    // Overwriting: never delete the old target until the new content is in
                    // place, so a failed move can't lose it. Move the old target aside, swap,
                    // and only then drop the backup. Restore it if the swap fails.
                    val backup = File(destination, "${target.name}.rkmv-old-${System.nanoTime()}")
                    if (target.renameTo(backup)) {
                        if (src.renameTo(target)) {
                            if (!removeMovedSource(backup)) {
                                AppLog.w(TAG, "batch_move: could not remove backup ${backup.absolutePath}")
                            }
                            success++
                        } else {
                            val tmp = File(destination, "${target.name}.rkmv-new-${System.nanoTime()}")
                            copyTreeNoFollow(src, tmp, overwrite = false)
                            if (tmp.renameTo(target)) {
                                if (!removeMovedSource(src)) {
                                    failed += path to "io_error"
                                } else {
                                    success++
                                }
                                if (!removeMovedSource(backup)) {
                                    AppLog.w(TAG, "batch_move: could not remove backup ${backup.absolutePath}")
                                }
                            } else {
                                deleteRecursivelyNoFollow(tmp)
                                val rollback = restoreMoveBackup(backup, target)
                                failed += path to (
                                    "io_error" + (rollback?.let { ": rollback failed, $it" } ?: "")
                                    )
                            }
                        }
                    } else {
                        // Couldn't move the old target aside (e.g. cross-fs): copy src to a
                        // temp beside target first. The old target is dropped only AFTER the
                        // copy lands and is moved to a backup, so a failed swap restores the
                        // original target instead of losing it.
                        val tmp = File(destination, "${target.name}.rkmv-new-${System.nanoTime()}")
                        val backup = File(destination, "${target.name}.rkmv-old-${System.nanoTime()}")
                        copyTreeNoFollow(src, tmp, overwrite = false)
                        if (!target.renameTo(backup)) {
                            deleteRecursivelyNoFollow(tmp)
                            failed += path to "io_error"
                        } else if (tmp.renameTo(target)) {
                            if (!removeMovedSource(src)) {
                                failed += path to "io_error"
                            } else {
                                success++
                            }
                            if (!removeMovedSource(backup)) {
                                AppLog.w(TAG, "batch_move: could not remove backup ${backup.absolutePath}")
                            }
                        } else {
                            deleteRecursivelyNoFollow(tmp)
                            val rollback = restoreMoveBackup(backup, target)
                            failed += path to (
                                "io_error" + (rollback?.let { ": rollback failed, $it" } ?: "")
                                )
                        }
                    }
                }
            } catch (e: SecurityException) {
                failed += path to (e.message ?: "permission_denied")
            } catch (e: IOException) {
                failed += path to (e.message ?: "io_error")
            }
        }
        fmTextPart(batchSummary(success, failed))
    },
)

// ---------- batch_delete ----------

fun batchDeleteTool(): Tool = Tool(
    name = "batch_delete",
    description = """
        Delete many files or directories in one call. Provide either paths (an explicit list,
        /upload/<name> alias supported) or root + pattern (a glob). recursive defaults false
        (a non-empty directory fails unless recursive=true). Deletion is permanent (no
        recycle bin); pass dry_run=true first to preview the resolved list, file_count and
        bytes_freed without deleting. Managed attachment records are removed with the
        files. Every path is checked by the path-safety guard. Returns {success: N,
        bytes_freed, failed: [{path, error}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                batchSourcesSchema().forEach { (k, v) -> put(k, v) }
                put("recursive", buildJsonObject { put("type", "boolean") })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report resolved paths, file_count and bytes_freed, delete nothing")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrEmpty
        val recursive = obj.optBoolean("recursive") ?: false
        val dryRun = obj.optBoolean("dry_run") ?: false
        val sources = resolveBatchSources(obj).getOrElse { return@Tool batchErr(it.message ?: "bad input") }
        fmTextPart(runBatchDelete(sources, recursive, dryRun).toString())
    },
)

private class BatchDeleteRun(private val recursive: Boolean, private val dryRun: Boolean) {
    var success = 0
    var bytesFreed = 0L
    val deletedPaths = mutableListOf<String>()
    val previewed = mutableListOf<JsonObject>()
    val failed = mutableListOf<Pair<String, String>>()

    fun runOne(path: String) {
        val violation = PathSafetyGuard.check(path)
        if (violation != null) { failed += path to violation.detail; return }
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
            if (deleteRecursivelyNoFollow(file)) {
                success++
                bytesFreed += bytes
                deletedPaths += path
            } else {
                failed += path to "delete_failed"
            }
        } catch (e: SecurityException) {
            failed += path to (e.message ?: "permission_denied")
        }
    }
}

private suspend fun runBatchDelete(sources: List<String>, recursive: Boolean, dryRun: Boolean): JsonObject {
    val run = BatchDeleteRun(recursive, dryRun)
    sources.forEach { run.runOne(it) }
    val (managedRemoved, syncError) =
        if (dryRun) 0 to null else syncManagedAfterDelete(run.deletedPaths)
    return buildJsonObject {
        put("success", run.success)
        if (dryRun) put("dry_run", true)
        put("bytes_freed", run.bytesFreed)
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

private fun batchSummary(success: Int, failed: List<Pair<String, String>>): String =
    buildJsonObject {
        put("success", success)
        put("failed", buildJsonArray {
            failed.forEach { (path, error) ->
                addJsonObject {
                    put("path", path)
                    put("error", error)
                }
            }
        })
    }.toString()
