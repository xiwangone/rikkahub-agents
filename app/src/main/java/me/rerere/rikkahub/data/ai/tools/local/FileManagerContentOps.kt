package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.ArrayDeque
import java.util.Base64 as JBase64
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.CREDENTIAL_WITHHELD_NOTE
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.isSensitiveCredentialPath
import me.rerere.rikkahub.data.ai.tools.redactCredentialFileText

/**
 * Phase 25 — content:// branches for the file-manager tools. Routed in from
 * [FileManagerTool.kt] when a path argument starts with `content://`. Each function
 * mirrors the file:// behaviour of its tool but operates on SAF-granted DocumentsProvider
 * trees / single-document URIs via [ContentUriResolver].
 *
 * Security: [ContentUriSafetyGuard] does structural validation; the OS-level SAF grant is
 * the access gate. An ungranted URI surfaces a clean `directory_not_granted` envelope.
 */

private const val CONTENT_DEFAULT_READ = 65536
private const val CONTENT_MAX_READ = 1048576

private fun guardOrNull(raw: String): List<UIMessagePart>? {
    ContentUriSafetyGuard.check(raw)?.let { v ->
        return fmTextPart(fmErrEnvelope(v.code, v.detail))
    }
    return null
}

// ---------- list_files ----------

internal fun listFilesContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    // MediaStore URIs aren't tree-listable.
    if (raw.startsWith("content://media/")) {
        return fmTextPart(ToolErrors.envelopeFor(error = "listing_not_supported", message = "MediaStore URIs are read-only via openInputStream; use a granted Pictures/DCIM tree to list").toString())
    }
    val doc = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    if (!doc.isDirectory) {
        return fmTextPart(fmErrEnvelope("not_a_directory", "content URI is not a directory: $raw"))
    }
    val recursive = obj.optBoolean("recursive") ?: false
    val limit = (obj.optInt("limit") ?: 50).coerceIn(1, 500)
    val collected = mutableListOf<DocumentFile>()
    var truncated = false
    fun collect(d: DocumentFile) {
        for (f in d.listFiles()) {
            if (collected.size >= limit) { truncated = true; return }
            collected.add(f)
            if (recursive && f.isDirectory) collect(f)
        }
    }
    collect(doc)
    return fmTextPart(buildJsonObject {
        put("files", buildJsonArray { collected.forEach { add(documentEntryJson(it)) } })
        put("truncated", truncated)
    }.toString())
}

// ---------- read_file ----------

internal fun readFileContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val maxBytes = (obj.optInt("max_bytes") ?: CONTENT_DEFAULT_READ)
        .coerceIn(1, CONTENT_MAX_READ)
    var overflow = false
    val bytes = try {
        val stream = ContentUriResolver.openInput(context, raw)
            ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
        stream.use { s ->
            val b = readUpTo(s, maxBytes)
            // Probe one byte past the budget so `truncated` is honest even when the
            // provider reports no SIZE column (totalSize falls back to bytes.size).
            if (b.size == maxBytes) overflow = s.read() >= 0
            b
        }
    } catch (_: SecurityException) {
        return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    } catch (e: Throwable) {
        return fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
    }
    // total size for the truncation flag
    val doc = ContentUriResolver.resolve(context, raw)
    val totalSize = doc?.length() ?: bytes.size.toLong()
    val truncated = totalSize > maxBytes || overflow
    val sample = bytes.take(minOf(512, bytes.size))
    val nonPrintable = countNonPrintable(sample)
    val isBinary = sample.isNotEmpty() && (nonPrintable.toDouble() / sample.size) > 0.15
    // A content:// URI has no filesystem path, so the credential check falls back to the
    // DocumentsProvider display name (same rule set as the file:// branch).
    val sensitive = isSensitiveCredentialPath(doc?.name ?: raw)
    return if (isBinary) {
        if (sensitive) {
            // 二进制凭据整个文件就是机密：不外带 base64，只回脱敏标记。
            fmTextPart(buildJsonObject {
                put("path", raw)
                put("binary", true)
                put("redacted", true)
                put("bytes_read", bytes.size)
                put("truncated", truncated)
                put("note", CREDENTIAL_WITHHELD_NOTE)
            }.toString())
        } else {
            fmTextPart(buildJsonObject {
                put("content_base64", JBase64.getEncoder().encodeToString(bytes))
                put("binary", true)
                put("bytes_read", bytes.size)
                put("truncated", truncated)
            }.toString())
        }
    } else {
        val text = String(bytes, Charsets.UTF_8)
        val safeText = if (sensitive) redactCredentialFileText(text) else text
        fmTextPart(buildJsonObject {
            put("content", safeText)
            put("truncated", truncated)
            put("bytes_read", bytes.size)
            put("encoding", "UTF-8")
            if (sensitive) put("redacted", true)
        }.toString())
    }
}

// ---------- write_binary_file ----------

internal fun writeBinaryFileContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val b64 = obj.optString("base64_content")
        ?: return fmTextPart(fmErrEnvelope("missing_content", "base64_content is required"))
    // Same 16 MiB pre-check (and allow_large escape hatch) as the file://
    // branch, before decoding allocates the byte array.
    val allowLarge = obj.optBoolean("allow_large") ?: false
    writeBinarySizeGuard(b64.length, allowLarge)?.let { return fmTextPart(it) }
    val bytes = try {
        JBase64.getDecoder().decode(b64)
    } catch (_: IllegalArgumentException) {
        return fmTextPart(fmErrEnvelope("bad_base64", "base64_content is not valid base64"))
    }
    return try {
        val os = ContentUriResolver.openOutput(context, raw)
            ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
        os.use { it.write(bytes) }
        fmTextPart(buildJsonObject {
            put("success", true)
            put("path", raw)
            put("bytes_written", bytes.size)
        }.toString())
    } catch (_: SecurityException) {
        fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    } catch (e: Throwable) {
        fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error writing content URI"))
    }
}

// ---------- delete_file ----------

internal fun deleteFileContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val doc = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    val recursive = obj.optBoolean("recursive") ?: false
    if (doc.isDirectory && doc.listFiles().isNotEmpty() && !recursive) {
        return fmTextPart(fmErrEnvelope("not_empty", "Directory is not empty. Pass recursive=true."))
    }
    val ok = try {
        doc.delete()
    } catch (e: Throwable) {
        return fmTextPart(fmErrEnvelope("io_error", e.message ?: "delete failed"))
    }
    return if (ok) {
        fmTextPart(buildJsonObject {
            put("success", true)
            put("path", raw)
            put("deleted_count", 1)
        }.toString())
    } else {
        fmTextPart(fmErrEnvelope("delete_failed", "DocumentsProvider refused the delete"))
    }
}

// ---------- create_directory ----------

internal fun createDirectoryContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val name = obj.optString("name")
        ?: return fmTextPart(fmErrEnvelope(
            "missing_name",
            "For a content:// parent tree, pass the new directory name in the 'name' argument.",
        ))
    val parent = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    if (!parent.isDirectory) {
        return fmTextPart(fmErrEnvelope("not_a_directory", "content URI parent is not a directory."))
    }
    val existing = parent.findFile(name)
    if (existing != null && existing.isDirectory) {
        return fmTextPart(buildJsonObject {
            put("success", true)
            put("path", existing.uri.toString())
            put("created", false)
        }.toString())
    }
    val created = parent.createDirectory(name)
        ?: return fmTextPart(fmErrEnvelope("create_failed", "DocumentsProvider refused createDirectory"))
    return fmTextPart(buildJsonObject {
        put("success", true)
        put("path", created.uri.toString())
        put("created", true)
    }.toString())
}

// ---------- file_info ----------

internal fun fileInfoContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val doc = ContentUriResolver.resolve(context, raw)
    if (doc == null || !doc.exists()) {
        return fmTextPart(buildJsonObject {
            put("path", raw)
            put("exists", false)
        }.toString())
    }
    return fmTextPart(buildJsonObject {
        put("path", doc.uri.toString())
        put("exists", true)
        put("size_bytes", if (doc.isDirectory) 0L else doc.length())
        put("modified_at_ms", doc.lastModified())
        put("is_directory", doc.isDirectory)
        doc.type?.let { put("mime", it) }
        put("is_content_uri", true)
    }.toString())
}

// ---------- find_files ----------

private const val CONTENT_FIND_VISIT_CAP = 10_000
private const val CONTENT_FIND_MAX_DEPTH = 64

internal data class BoundedContentSearchResult<T>(
    val matches: List<T>,
    val visited: Int,
    val truncated: Boolean,
)

private class ContentTreeSearchState<T>(
    val maxResults: Int,
    val maxVisits: Int,
    val maxDepth: Int,
    val recursive: Boolean,
) {
    val seen = hashSetOf<String>()
    val found = mutableListOf<T>()
    val pending = ArrayDeque<Pair<T, Int>>()
    var visited = 0
    var truncated = false
}

internal fun <T : Any> boundedContentTreeSearch(
    root: T,
    maxResults: Int,
    maxVisits: Int,
    maxDepth: Int,
    recursive: Boolean,
    identity: (T) -> String,
    isDirectory: (T) -> Boolean,
    matches: (T) -> Boolean,
    children: (T) -> Iterable<T>,
): BoundedContentSearchResult<T> {
    require(maxResults > 0 && maxVisits >= 0 && maxDepth >= 0)
    val state = ContentTreeSearchState<T>(maxResults, maxVisits, maxDepth, recursive)
    state.seen += identity(root)
    state.pending.addLast(root to 0)

    while (state.pending.isNotEmpty() && !state.truncated) {
        val (directory, depth) = state.pending.removeFirst()
        for (child in children(directory)) {
            if (processContentSearchChild(child, depth, state, identity, isDirectory, matches, children)) {
                break
            }
        }
    }

    return BoundedContentSearchResult(state.found, state.visited, state.truncated)
}

private fun <T : Any> processContentSearchChild(
    child: T,
    depth: Int,
    state: ContentTreeSearchState<T>,
    identity: (T) -> String,
    isDirectory: (T) -> Boolean,
    matches: (T) -> Boolean,
    children: (T) -> Iterable<T>,
): Boolean {
    if (!state.seen.add(identity(child))) return false
    if (state.visited >= state.maxVisits) {
        state.truncated = true
        return true
    }
    state.visited++
    if (matches(child)) {
        if (state.found.size >= state.maxResults) {
            state.truncated = true
            return true
        }
        state.found += child
    }
    if (!state.recursive || !isDirectory(child)) return false

    val childDepth = depth + 1
    if (childDepth >= state.maxDepth) {
        if (hasUnvisitedPossibleMatch(child, state.seen, identity, isDirectory, matches, children)) {
            state.truncated = true
            return true
        }
        return false
    }
    state.pending.addLast(child to childDepth)
    return false
}

private fun <T : Any> hasUnvisitedPossibleMatch(
    directory: T,
    seen: Set<String>,
    identity: (T) -> String,
    isDirectory: (T) -> Boolean,
    matches: (T) -> Boolean,
    children: (T) -> Iterable<T>,
): Boolean =
    children(directory).any { child ->
        if (seen.contains(identity(child))) {
            false
        } else {
            matches(child) || isDirectory(child)
        }
    }

internal fun findFilesContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val root = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    if (!root.isDirectory) {
        return fmTextPart(fmErrEnvelope("not_a_directory", "content URI root is not a directory."))
    }
    val query = obj.optString("query")
        ?: return fmTextPart(fmErrEnvelope("missing_query", "query is required"))
    val recursive = obj.optBoolean("recursive") ?: true
    val limit = (obj.optInt("limit") ?: 50).coerceIn(1, 500)
    val search = boundedContentTreeSearch(
        root = root,
        maxResults = limit,
        maxVisits = CONTENT_FIND_VISIT_CAP,
        maxDepth = CONTENT_FIND_MAX_DEPTH,
        recursive = recursive,
        identity = { it.uri.normalizeScheme().toString() },
        isDirectory = { it.isDirectory },
        matches = { (it.name ?: "").contains(query, ignoreCase = true) },
        children = { it.listFiles().asList() },
    )
    return fmTextPart(buildJsonObject {
        put("files", buildJsonArray { search.matches.forEach { add(documentEntryJson(it)) } })
        put("truncated", search.truncated)
    }.toString())
}

// ---------- move / copy (mixed file:// + content://) ----------

internal fun moveOrCopyContent(
    context: Context,
    rawSrc: String?,
    rawDst: String?,
    obj: JsonObject,
    deleteSrc: Boolean,
): List<UIMessagePart> {
    if (rawSrc.isNullOrBlank()) return fmTextPart(fmErrEnvelope("missing_src", "src is required"))
    if (rawDst.isNullOrBlank()) return fmTextPart(fmErrEnvelope("missing_dst", "dst is required"))
    val overwrite = obj.optBoolean("overwrite") ?: false

    // Open the source stream (file:// or content://).
    val srcStream = when {
        rawSrc.startsWith("content://") -> {
            ContentUriSafetyGuard.check(rawSrc)?.let {
                return fmTextPart(fmErrEnvelope(it.code, it.detail))
            }
            try {
                ContentUriResolver.openInput(context, rawSrc)
                    ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(rawSrc))
            } catch (_: SecurityException) {
                return fmTextPart(ContentUriResolver.notGrantedEnvelope(rawSrc))
            }
        }
        else -> {
            val expanded = AgentWorkspace.expand(rawSrc)
            PathSafetyGuard.check(expanded)?.let {
                return fmTextPart(fmErrEnvelope(it.code, it.detail))
            }
            val f = java.io.File(expanded)
            if (!f.exists() || !f.isFile) {
                return fmTextPart(fmErrEnvelope("not_found", "Source does not exist or is not a file: $rawSrc"))
            }
            f.inputStream()
        }
    }

    // Open the destination stream (file:// or content://). Do this, and the copy itself,
    // inside srcStream.use so every early return here still closes the source stream.
    return srcStream.use { ins ->
        val dstStream = when {
            rawDst.startsWith("content://") -> {
                ContentUriSafetyGuard.check(rawDst)?.let {
                    return@use fmTextPart(fmErrEnvelope(it.code, it.detail))
                }
                try {
                    ContentUriResolver.openOutput(context, rawDst)
                        ?: return@use fmTextPart(ContentUriResolver.notGrantedEnvelope(rawDst))
                } catch (_: SecurityException) {
                    return@use fmTextPart(ContentUriResolver.notGrantedEnvelope(rawDst))
                }
            }
            else -> {
                val expanded = AgentWorkspace.expand(rawDst)
                PathSafetyGuard.check(expanded)?.let {
                    return@use fmTextPart(fmErrEnvelope(it.code, it.detail))
                }
                val f = java.io.File(expanded)
                if (f.exists() && !overwrite) {
                    return@use fmTextPart(fmErrEnvelope("destination_exists", "Destination exists. Pass overwrite=true."))
                }
                f.parentFile?.mkdirs()
                f.outputStream()
            }
        }

        var bytesCopied = 0L
        try {
            dstStream.use { os ->
                val buf = ByteArray(8192)
                var read: Int
                while (ins.read(buf).also { read = it } >= 0) {
                    os.write(buf, 0, read)
                    bytesCopied += read
                }
            }
        } catch (e: Throwable) {
            return@use fmTextPart(fmErrEnvelope("io_error", e.message ?: "stream copy failed"))
        }

        if (deleteSrc) {
            val removed = if (rawSrc.startsWith("content://")) {
                ContentUriResolver.resolve(context, rawSrc)?.delete() == true
            } else {
                removeMovedSource(java.io.File(AgentWorkspace.expand(rawSrc)))
            }
            if (!removed) {
                return@use fmTextPart(fmErrEnvelope("io_error", "Moved file copied to destination but the source could not be removed: $rawSrc"))
            }
        }

        fmTextPart(buildJsonObject {
            put("success", true)
            put("from", rawSrc)
            put("to", rawDst)
            put("bytes_copied", bytesCopied)
        }.toString())
    }
}
