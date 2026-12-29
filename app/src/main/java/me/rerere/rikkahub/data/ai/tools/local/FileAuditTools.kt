package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.io.IOException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.isSensitiveCredentialPath
import me.rerere.rikkahub.data.ai.tools.redactCredentialFileText
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "FileAuditTools"

/** Private directories reported by storage_audit, in display order. */
internal val AUDIT_CATEGORIES = listOf(
    FileFolders.UPLOAD,
    FileFolders.AVATARS,
    FileFolders.SKILLS,
    FileFolders.FONTS,
    FileFolders.TOOL_OUTPUTS,
    FileFolders.IMAGES,
    FileFolders.MEDIA_CREATION,
    FileFolders.CHAT_DRAFTS,
    "workspace",
    "workspaces",
    "shared",
    "logs",
)

/** Internal directories never walked by the audit (databases, preferences, profiles). */
private val AUDIT_EXCLUDED = setOf(
    "databases", "datastore", "shared_prefs", "browser-profile", "vault_known_hosts",
)

internal data class AuditFileEntry(
    val file: File,
    val category: String,
    val sizeBytes: Long,
    val modifiedAtMs: Long,
)

/** Walk [root] without following symlinks; a symlink counts as one entry, never expanded. */
internal fun collectAuditEntries(root: File, category: String): List<AuditFileEntry> {
    val entries = mutableListOf<AuditFileEntry>()
    fun walk(entry: File, depth: Int) {
        if (depth > 32) return
        if (entry.isSymlinkEntry() || !entry.isDirectory) {
            entries += AuditFileEntry(entry, category, entry.length(), entry.lastModified())
            return
        }
        val children = try {
            entry.listFiles() ?: emptyArray()
        } catch (_: SecurityException) {
            emptyArray()
        }
        children.forEach { walk(it, depth + 1) }
    }
    if (root.existsNoFollow()) walk(root, 0)
    return entries
}

private fun ageBucket(modifiedAtMs: Long, nowMs: Long): String {
    val ageDays = (nowMs - modifiedAtMs).coerceAtLeast(0) / 86_400_000L
    return when {
        ageDays < 7 -> "lt_7d"
        ageDays < 30 -> "7_30d"
        ageDays < 90 -> "30_90d"
        else -> "gt_90d"
    }
}

/**
 * Pure storage audit over [filesDir]. [managedPaths] (relative paths with a managed
 * record) enables the upload orphan report; null omits it instead of guessing.
 */
internal fun buildStorageAudit(
    filesDir: File,
    topN: Int,
    nowMs: Long,
    managedPaths: Set<String>?,
): JsonObject {
    val byCategory = linkedMapOf<String, List<AuditFileEntry>>()
    AUDIT_CATEGORIES.forEach { category ->
        byCategory[category] = collectAuditEntries(File(filesDir, category), category)
    }
    val known = AUDIT_CATEGORIES.toSet() + AUDIT_EXCLUDED
    val other = (filesDir.listFiles() ?: emptyArray())
        .filter { it.name !in known }
        .flatMap { collectAuditEntries(it, "other") }
    byCategory["other"] = other

    val all = byCategory.values.flatten()
    val largest = all.sortedByDescending { it.sizeBytes }.take(topN)
    val buckets = linkedMapOf("lt_7d" to 0L, "7_30d" to 0L, "30_90d" to 0L, "gt_90d" to 0L)
    all.forEach { entry ->
        val bucket = ageBucket(entry.modifiedAtMs, nowMs)
        buckets[bucket] = (buckets[bucket] ?: 0L) + entry.sizeBytes
    }

    return buildJsonObject {
        put("total_bytes", all.sumOf { it.sizeBytes })
        put("total_files", all.size)
        put("categories", buildJsonArray {
            byCategory.forEach { (category, entries) ->
                add(buildJsonObject {
                    put("category", category)
                    put("bytes", entries.sumOf { it.sizeBytes })
                    put("files", entries.size)
                })
            }
        })
        put("age_buckets_bytes", buildJsonObject {
            buckets.forEach { (bucket, bytes) -> put(bucket, bytes) }
        })
        put("largest_files", buildJsonArray {
            largest.forEach { entry ->
                add(buildJsonObject {
                    put("path", entry.file.absolutePath)
                    put("category", entry.category)
                    put("size_bytes", entry.sizeBytes)
                    put("modified_at_ms", entry.modifiedAtMs)
                })
            }
        })
        if (managedPaths != null) {
            val orphans = byCategory[FileFolders.UPLOAD].orEmpty().filter { entry ->
                "${FileFolders.UPLOAD}/${entry.file.name}" !in managedPaths &&
                    entry.file.parentFile?.name == FileFolders.UPLOAD
            }
            put("upload_orphans", buildJsonObject {
                put("files", orphans.size)
                put("bytes", orphans.sumOf { it.sizeBytes })
                put("sample_paths", buildJsonArray {
                    orphans.sortedByDescending { it.sizeBytes }.take(topN)
                        .forEach { add("/upload/${it.file.name}") }
                })
                put(
                    "note",
                    "Files in the attachment directory with no managed record. " +
                        "Preview with batch_delete dry_run=true before deleting.",
                )
            })
        }
    }
}

fun storageAuditTool(): Tool = Tool(
    name = "storage_audit",
    description = """
        Audit app-private storage usage: per-category bytes and file counts (upload
        attachments, avatars, skills, tool outputs, workspace, ...), age buckets,
        the largest files, and attachment files with no managed record (orphans).
        Read-only. Use before cleaning up, then preview deletions with
        batch_delete dry_run=true. top_n caps the largest/orphan lists (default 20, max 100).
    """.trimIndent().replace("\n", " ") + DEVICE_FILES_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("top_n", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", 100)
                    put("description", "Max largest files / orphan samples returned; defaults to 20")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrNull ?: JsonObject(emptyMap())
        val topN = (obj.optInt("top_n") ?: 20).coerceIn(1, 100)
        val filesDir = fmContext().filesDir
        val managed = runCatching {
            org.koin.java.KoinJavaComponent.getKoin().get<FilesManager>()
                .managedRelativePaths(listOf(FileFolders.UPLOAD, FileFolders.AVATARS))
        }.onFailure {
            AppLog.w(TAG, "storage_audit: managed record lookup failed: ${it.message}")
        }.getOrNull()
        fmTextPart(
            buildStorageAudit(filesDir, topN, System.currentTimeMillis(), managed).toString()
        )
    },
)

// ---------- batch_read ----------

internal const val MAX_BATCH_READ_PATHS = 20
internal const val MAX_BATCH_READ_TOTAL_BYTES = 262_144
internal const val MAX_BATCH_READ_PER_FILE = 65_536

/** Read one file for batch_read; failures are per-item objects, never abort the batch. */
internal fun readOneForBatch(rawArg: String, maxBytes: Int): JsonObject {
    val rawPath = resolveAgentReadPath(rawArg)
    PathSafetyGuard.check(rawPath)?.let { v ->
        return buildJsonObject {
            put("path", rawArg); put("success", false)
            put("error", v.code); put("detail", v.detail)
        }
    }
    val file = File(rawPath)
    if (!file.isFile) {
        return buildJsonObject {
            put("path", rawArg); put("success", false)
            put("error", if (file.exists()) "is_directory" else "not_found")
        }
    }
    val bytes = try {
        file.inputStream().use { readUpTo(it, maxBytes) }
    } catch (e: SecurityException) {
        return buildJsonObject {
            put("path", rawArg); put("success", false)
            put("error", "permission_denied"); put("detail", e.message ?: "Permission denied")
        }
    } catch (e: IOException) {
        return buildJsonObject {
            put("path", rawArg); put("success", false)
            put("error", "io_error"); put("detail", e.message ?: "IO error")
        }
    }
    val sample = bytes.take(minOf(512, bytes.size))
    val isBinary = sample.isNotEmpty() &&
        (countNonPrintable(sample).toDouble() / sample.size) > 0.15
    if (isBinary) {
        return buildJsonObject {
            put("path", rawArg); put("success", true)
            put("binary", true); put("bytes_read", bytes.size)
            put("truncated", file.length() > maxBytes)
            put("note", "Binary content omitted; use read_file for base64.")
        }
    }
    val text = String(bytes, Charsets.UTF_8)
    return buildJsonObject {
        put("path", rawArg); put("success", true)
        put(
            "content",
            if (isSensitiveCredentialPath(rawPath)) redactCredentialFileText(text) else text,
        )
        put("bytes_read", bytes.size)
        put("truncated", file.length() > maxBytes)
    }
}

fun batchReadTool(): Tool = Tool(
    name = "batch_read",
    description = """
        Read many text files in one call (max 20 paths, /upload/<name> alias supported).
        max_bytes_per_file defaults to 16384, max 65536; the whole response is capped
        at 262144 bytes and later files report total_cap_reached instead of content.
        Binary files report binary=true without content. Returns {results:[per-path
        objects], total, total_bytes_read}. Prefer batch_read over repeated read_file
        calls when reading many small text files. Example:
        batch_read(paths=["/sdcard/Download/a.txt", "/upload/note.txt"]).
    """.trimIndent().replace("\n", " ") + DEVICE_FILES_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("paths", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Files to read, max 20")
                })
                put("max_bytes_per_file", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", MAX_BATCH_READ_PER_FILE)
                    put("description", "Per-file byte cap; defaults to 16384")
                })
            },
            required = listOf("paths"),
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrNull ?: JsonObject(emptyMap())
        val entries = parsePathListEntries(obj["paths"]).orEmpty()
        if (entries.isEmpty()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_paths", "paths is required"))
        }
        if (entries.size > MAX_BATCH_READ_PATHS) {
            return@Tool fmTextPart(
                fmErrEnvelope(
                    "too_many_paths",
                    "paths has ${entries.size} entries; max $MAX_BATCH_READ_PATHS per call. Split the batch.",
                )
            )
        }
        val perFile = (obj.optInt("max_bytes_per_file") ?: 16_384)
            .coerceIn(1, MAX_BATCH_READ_PER_FILE)
        var totalRead = 0
        val results = entries.map { entry ->
            val raw = entry.path
            if (raw == null) {
                return@map invalidPathEntryResult(entry.invalidLabel ?: "(invalid)")
            }
            val remaining = MAX_BATCH_READ_TOTAL_BYTES - totalRead
            if (remaining <= 0) {
                buildJsonObject {
                    put("path", raw); put("success", false)
                    put("error", "total_cap_reached")
                    put("detail", "Response cap $MAX_BATCH_READ_TOTAL_BYTES bytes reached; read remaining files in another call.")
                }
            } else {
                val result = readOneForBatch(raw, minOf(perFile, remaining))
                totalRead += (result["bytes_read"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
                result
            }
        }
        fmTextPart(buildJsonObject {
            put("results", buildJsonArray { results.forEach { add(it) } })
            put("total", results.size)
            put(
                "success",
                results.count {
                    (it["success"] as? JsonPrimitive)?.contentOrNull == "true"
                },
            )
            put("total_bytes_read", totalRead)
        }.toString())
    },
)

// ---------- grep_files ----------

internal const val MAX_GREP_RESULTS = 500
internal const val MAX_GREP_SCANNED_FILES = 2_000
internal const val MAX_GREP_FILE_BYTES = 1_048_576

internal data class GrepOutcome(
    val matches: List<JsonObject>,
    val scannedFiles: Int,
    val truncated: Boolean,
)

/** Bounded content search under [root]; binary and oversized files are skipped, counted as scanned. */
internal fun grepFiles(
    root: File,
    query: String,
    useRegex: Boolean,
    glob: String?,
    recursive: Boolean,
    maxResults: Int,
): GrepOutcome = GrepScanner(query, useRegex, glob, recursive, maxResults).run(root)

private class GrepScanner(
    private val query: String,
    useRegex: Boolean,
    glob: String?,
    private val recursive: Boolean,
    private val maxResults: Int,
) {
    private val regex = if (useRegex) Regex(query) else null
    private val globRegex = glob?.let { globToRegex(it) }
    private val matches = mutableListOf<JsonObject>()
    private var scanned = 0
    private var truncated = false

    fun run(root: File): GrepOutcome {
        walk(root, 0)
        return GrepOutcome(matches, scanned, truncated)
    }

    private fun scanFile(file: File) {
        if (matches.size >= maxResults || scanned >= MAX_GREP_SCANNED_FILES) {
            truncated = true
            return
        }
        scanned++
        if (file.length() > MAX_GREP_FILE_BYTES) return
        val bytes = readGrepBytes(file) ?: return
        if (isBinarySample(bytes)) return
        val sensitive = isSensitiveCredentialPath(file.absolutePath)
        String(bytes, Charsets.UTF_8).lineSequence().forEachIndexed { index, line ->
            collectLine(file, index, line, sensitive)
        }
    }

    private fun collectLine(file: File, index: Int, line: String, sensitive: Boolean) {
        if (matches.size >= maxResults) {
            truncated = true
            return
        }
        val hit = regex?.containsMatchIn(line) ?: line.contains(query)
        if (!hit) return
        val shown = if (sensitive) redactCredentialFileText(line) else line
        matches += buildJsonObject {
            put("path", file.absolutePath)
            put("line_number", index + 1)
            put("line", shown.take(300))
        }
    }

    private fun walk(entry: File, depth: Int) {
        if (depth > 32 || truncated && matches.size >= maxResults) return
        if (entry.isSymlinkEntry()) return
        if (entry.isDirectory) {
            if (!recursive && depth > 0) return
            val children = try {
                entry.listFiles() ?: emptyArray()
            } catch (_: SecurityException) {
                emptyArray()
            }
            children.sortedBy { it.name }.forEach { walk(it, depth + 1) }
        } else if (entry.isFile && (globRegex == null || globRegex.matches(entry.name))) {
            scanFile(entry)
        }
    }
}

private fun readGrepBytes(file: File): ByteArray? = try {
    file.inputStream().use { readUpTo(it, MAX_GREP_FILE_BYTES) }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

private fun isBinarySample(bytes: ByteArray): Boolean {
    val sample = bytes.take(minOf(512, bytes.size))
    return sample.isNotEmpty() && (countNonPrintable(sample).toDouble() / sample.size) > 0.15
}

fun grepFilesTool(): Tool = Tool(
    name = "grep_files",
    description = """
        Search file contents under a device directory (the /upload alias works as root).
        query is a literal substring unless regex=true. Optional glob filters filenames
        (e.g. *.md). recursive defaults true. Bounds: at most 2000 files scanned, files
        over 1 MiB and binary files skipped, max_results defaults to 100 (max 500).
        Returns {matches:[{path, line_number, line}], scanned_files, truncated}.
        For files inside the bound workspace Rootfs use workspace_shell instead.
    """.trimIndent().replace("\n", " ") + DEVICE_FILES_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("root", buildJsonObject {
                    put("type", "string")
                    put("description", "Directory (or single file) to search; /upload alias supported")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Literal substring, or regex when regex=true")
                })
                put("regex", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Treat query as a regular expression; defaults to false")
                })
                put("glob", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional filename glob, e.g. *.kt")
                })
                put("recursive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Recurse into subdirectories; defaults to true")
                })
                put("max_results", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", MAX_GREP_RESULTS)
                    put("description", "Max matching lines returned; defaults to 100")
                })
            },
            required = listOf("root", "query"),
        )
    },
    execute = { input ->
        val obj = input.jsonObjectOrNull ?: JsonObject(emptyMap())
        val rawRoot = obj.optString("root")?.takeIf { it.isNotBlank() }
            ?: return@Tool fmTextPart(fmErrEnvelope("missing_root", "root is required"))
        val query = obj.optString("query")?.takeIf { it.isNotEmpty() }
            ?: return@Tool fmTextPart(fmErrEnvelope("missing_query", "query is required"))
        val rootPath = resolveAgentReadPath(rawRoot)
        PathSafetyGuard.check(rootPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        allFilesAccessGuard(rootPath)?.let { return@Tool fmTextPart(it) }
        val root = File(rootPath)
        if (!root.exists()) {
            return@Tool fmTextPart(fmErrEnvelope("not_found", "Path does not exist: $rootPath"))
        }
        val useRegex = obj.optBoolean("regex") ?: false
        if (useRegex) {
            try {
                Regex(query)
            } catch (e: java.util.regex.PatternSyntaxException) {
                return@Tool fmTextPart(fmErrEnvelope("bad_regex", e.message ?: "Invalid regex"))
            }
        }
        val outcome = grepFiles(
            root = root,
            query = query,
            useRegex = useRegex,
            glob = obj.optString("glob")?.takeIf { it.isNotBlank() },
            recursive = obj.optBoolean("recursive") ?: true,
            maxResults = (obj.optInt("max_results") ?: 100).coerceIn(1, MAX_GREP_RESULTS),
        )
        fmTextPart(buildJsonObject {
            put("matches", buildJsonArray { outcome.matches.forEach { add(it) } })
            put("scanned_files", outcome.scannedFiles)
            put("truncated", outcome.truncated)
        }.toString())
    },
)

// ---------- delete preview + managed-record sync (shared by delete tools) ----------

/** What deleting [file] would remove, without deleting anything. */
internal fun previewDelete(file: File, recursive: Boolean): JsonObject {
    if (!file.existsNoFollow()) {
        return buildJsonObject {
            put("exists", false); put("would_delete", false); put("error", "not_found")
        }
    }
    if (file.isNonEmptyRealDirectory() && !recursive) {
        return buildJsonObject {
            put("exists", true); put("would_delete", false); put("error", "not_empty")
            put("detail", "Directory is not empty. Pass recursive=true to delete it and its contents.")
        }
    }
    val entries = collectAuditEntries(file, "")
    return buildJsonObject {
        put("exists", true)
        put("would_delete", true)
        put("is_directory", !file.isSymlinkEntry() && file.isDirectory)
        put("file_count", entries.size)
        put("bytes", entries.sumOf { it.sizeBytes })
    }
}

/**
 * Remove managed records for already-deleted [resolvedPaths]. Returns
 * (recordsRemoved, errorNote); a sync failure is reported, never silent.
 */
internal suspend fun syncManagedAfterDelete(
    resolvedPaths: List<String>,
): Pair<Int, String?> {
    if (resolvedPaths.isEmpty()) return 0 to null
    return runCatching {
        org.koin.java.KoinJavaComponent.getKoin().get<FilesManager>()
            .removeManagedRecordsForDeletedPaths(resolvedPaths)
    }.fold(
        onSuccess = { it to null },
        onFailure = {
            AppLog.w(TAG, "managed record sync after delete failed: ${it.message}")
            0 to "managed record sync failed: ${it.message}"
        },
    )
}

/** Aggregate per-path delete results and sync managed records for the deleted ones. */
internal suspend fun deleteBatchSummary(results: List<JsonObject>, dryRun: Boolean): JsonObject {
    fun JsonObject.isSuccess() =
        (this["success"] as? JsonPrimitive)?.contentOrNull == "true"
    val deleted = results.count { it.isSuccess() }
    val bytesFreed = results.sumOf {
        (it["bytes_freed"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
    }
    val (managedRemoved, syncError) = if (dryRun) {
        0 to null
    } else {
        syncManagedAfterDelete(
            results.filter { it.isSuccess() }
                .mapNotNull { (it["resolved_path"] as? JsonPrimitive)?.contentOrNull }
        )
    }
    return buildJsonObject {
        put("success", deleted == results.size)
        put("total", results.size)
        if (dryRun) put("dry_run", true)
        put("deleted", deleted)
        put("failed", results.size - deleted)
        put("bytes_freed", bytesFreed)
        put("managed_records_removed", managedRemoved)
        syncError?.let { put("managed_sync_error", it) }
        put("results", buildJsonArray { results.forEach { add(it) } })
    }
}
