package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.replaceText
import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Writes text content to an arbitrary path on shared storage. Uses the same direct
 * java.io.File path machinery as the rest of the file-manager surface (and the same
 * [PathSafetyGuard] system-path / traversal blocks), so the `path` argument is the
 * authoritative target.
 *
 * Three explicit modes via two booleans:
 *  - `append=false`, `overwrite=false` (DEFAULT): refuses if the file already exists,
 *    so a model-driven save can't silently clobber a user's work.
 *  - `append=false`, `overwrite=true`: truncate-and-write.
 *  - `append=true`: append (creates the file if missing; `overwrite` is ignored).
 *
 * Two modes:
 *  - **Full write** (`content`): existing behaviour — `overwrite=true` truncates, `append=true`
 *    appends, default refuses to clobber an existing file.
 *  - **Edit** (`old_text` + `new_text`): replaces an exact anchor inside an existing file without
 *    re-sending the whole content. Uses the same tiered matcher as `workspace_edit_file`
 *    (exact → line-trimmed → block-anchor) and refuses when the anchor matches more than once
 *    unless `replace_all=true`. Pass an empty `new_text` to delete the anchor. This is the cheap
 *    path for editing large files (e.g. the private `files/AGENTS.md`: ~24KB ≈ 16K tokens to
 *    rewrite wholesale vs a few hundred for an anchored edit).
 *
 * Replaces the prior MediaStore-only implementation that auto-renamed on collision
 * (`note (1).txt`) and ignored sub-paths inside the filename. That behavior surfaced
 * as a bug during file-manager E2E testing — the model wrote to the right NAME but
 * the wrong PATH, breaking every subsequent read/copy/move.
 */
fun writeTextFileTool(context: Context): Tool = Tool(
    name = "write_text_file",
    description = """
        Save text content to a file at an absolute path, or edit an existing file by anchor.
        Full write: pass `content` (overwrite=true truncates; append=true appends; default refuses
        to clobber). Edit: pass `old_text` + `new_text` instead of `content` — replaces one exact
        anchor (tiered whitespace-tolerant matching), refuses when ambiguous unless replace_all=true,
        empty new_text deletes it. Full write caps at 1 MiB of encoded bytes per call: split larger
        text into chunks (first overwrite=true, rest append=true) or use edit mode for small changes
        to a large file. encoding selects the written charset: UTF-8 (default), GBK, UTF-16 (with BOM),
        UTF-16LE or UTF-16BE; characters the charset cannot represent are refused, never replaced.
        Edit mode is UTF-8 only. App-private aliases /skills/... (skill directory), /upload/... and /tool_outputs/... resolve to the app files directory, so skills can be created without a workspace. Refuses system/other-app sandbox paths (path-safety guard);
        edit mode caps at 2 MiB and does not support content:// URIs.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path to write. e.g. /sdcard/Download/notes.txt, or /skills/my-skill/SKILL.md for the app skill directory")
                })
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Full text content to write to the file")
                })
                put("append", buildJsonObject {
                    put("type", "boolean")
                    put("description", "When true, append to an existing file rather than truncating. Creates the file if missing. Default false.")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "When true and append=false, allow truncating an existing file. Default false (refuses if file exists). Ignored when append=true.")
                })
                put("old_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Edit mode: exact text to replace. Mutually exclusive with content. Matching is whitespace-tolerant (exact → line-trimmed → block-anchor).")
                })
                put("new_text", buildJsonObject {
                    put("type", "string")
                    put("description", "Edit mode: replacement text. Required with old_text; an empty string deletes the anchor.")
                })
                put("encoding", buildJsonObject {
                    put("type", "string")
                    put("description", "Full-write charset: UTF-8 (default), GBK, UTF-16 (writes a BOM), UTF-16LE or UTF-16BE. Example: encoding=GBK writes legacy Chinese text files read_file can read back with encoding=GBK. Not supported in edit mode (UTF-8 only); append=true refuses UTF-16 because its BOM would land mid-file.")
                })
                put("replace_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Edit mode: replace every occurrence instead of refusing when old_text matches more than once. Default false.")
                })
            },
            required = listOf("path")
        )
    },
    execute = { input ->
        val params: JsonObject = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))

        val rawPath = params.optString("path")
        if (rawPath.isNullOrBlank()) {
            return@Tool errEnvelope("missing_path", "path is required (absolute path or ~/...)")
        }

        val encodingName = params.optString("encoding")?.trim()?.takeIf { it.isNotEmpty() }
        val writeCharset = resolveWriteCharset(encodingName)
            ?: return@Tool errEnvelope(
                "invalid_encoding",
                "unsupported encoding '$encodingName'; supported: UTF-8, GBK, UTF-16, UTF-16LE, UTF-16BE",
                hint = "Re-call with one of the supported encoding names, or omit encoding for UTF-8.",
            )

        // ---- Edit mode: old_text + new_text, no full content needed ----
        val oldText = params.optString("old_text")
        if (!oldText.isNullOrEmpty()) {
            if (params.optString("content") != null) {
                return@Tool errEnvelope(
                    "conflicting_args",
                    "pass either content (full write) or old_text+new_text (edit), not both"
                )
            }
            val newText = params.optString("new_text")
                ?: return@Tool errEnvelope(
                    "missing_new_text",
                    "new_text is required in edit mode (pass an empty string to delete the anchor)"
                )
            if (writeCharset != Charsets.UTF_8) {
                return@Tool errEnvelope(
                    "invalid_encoding",
                    "edit mode is UTF-8 only; encoding=${writeCharset.name()} is not supported there",
                    hint = "Use a full write with content=... and encoding=${writeCharset.name()}, " +
                        "or convert the file to UTF-8 and edit it without encoding.",
                )
            }
            if (ContentUriSafetyGuard.isContentUri(rawPath)) {
                return@Tool errEnvelope(
                    "edit_unsupported",
                    "edit mode does not support content:// URIs; use content=… for a full write"
                )
            }
            val editPath = resolveAgentReadPath(rawPath) { context.filesDir }
            PathSafetyGuard.check(editPath)?.let { v -> return@Tool errEnvelope(v.code, v.detail) }
            allFilesAccessGuard(editPath)?.let { return@Tool listOf(UIMessagePart.Text(it)) }
            val editFile = File(editPath)
            if (!editFile.exists()) {
                return@Tool errEnvelope(
                    "file_not_found",
                    "file '$editPath' does not exist; create it with content=… first"
                )
            }
            if (editFile.isDirectory) {
                return@Tool errEnvelope("is_directory", "path '$editPath' is a directory, not a file")
            }
            if (editFile.length() > MAX_EDIT_BYTES) {
                return@Tool errEnvelope(
                    "file_too_large",
                    "file is ${editFile.length()} bytes; edit mode caps at $MAX_EDIT_BYTES",
                    hint = "Page through it with read_file(offset_bytes=0, max_bytes=1048576), " +
                        "then follow next_offset_bytes while truncated is true. To change it, " +
                        "rewrite in chunks with write_text_file: first chunk with " +
                        "overwrite=true, remaining chunks with append=true — or use a " +
                        "shell/workspace tool for an in-place edit.",
                )
            }
            val priorBytes = try {
                editFile.readBytes()
            } catch (e: Throwable) {
                return@Tool errEnvelope("read_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
            }
            // Strict decode: a lenient UTF-8 read replaces invalid bytes
            // with U+FFFD, and writing the edit back would silently
            // corrupt every non-UTF-8 byte in the file. Refuse instead
            // and leave the file untouched.
            val priorText = decodeUtf8Strict(priorBytes)
                ?: return@Tool errEnvelope(
                    "not_utf8",
                    "file '$editPath' is not valid UTF-8; edit mode would corrupt it. " +
                        "Convert it to UTF-8 first, or rewrite it with content=\u2026",
                )
            val replaced = try {
                replaceText(
                    content = priorText,
                    oldText = oldText,
                    newText = newText,
                    replaceAll = params.optBoolean("replace_all") == true,
                )
            } catch (e: IllegalArgumentException) {
                // The message already carries "matched N locations / line hints" or the closest snippet.
                return@Tool errEnvelope("edit_anchor_problem", e.message ?: "old_text did not match")
            }
            val editBytes = replaced.updated.toByteArray(Charsets.UTF_8)
            return@Tool try {
                if (!atomicWriteBinaryFile(editFile, editBytes)) {
                    return@Tool errEnvelope("write_failed", "could not place edited file at '$editPath'")
                }
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("success", true)
                    put("path", editFile.absolutePath)
                    put("mode", "edit")
                    put("replacements", replaced.replacements)
                    put("occurrences", replaced.occurrences)
                    put("strategy", replaced.strategy)
                    put("prior_size", priorText.toByteArray(Charsets.UTF_8).size.toLong())
                    put("new_size", editFile.length())
                }.toString()))
            } catch (e: Throwable) {
                errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
            }
        }

        val content = params.optString("content")
            ?: return@Tool errEnvelope("missing_content", "content is required (or pass old_text + new_text for an anchored edit)")

        if (params.optBoolean("append") == true && writeCharset.name() == "UTF-16") {
            return@Tool errEnvelope(
                "invalid_encoding",
                "append=true with encoding=UTF-16 would write a BOM mid-file",
                hint = "Append with encoding=UTF-16LE (or UTF-16BE) matching the existing file, " +
                    "or rewrite the whole file with encoding=UTF-16.",
            )
        }
        val encoded = encodeTextStrict(content, writeCharset)
            ?: return@Tool errEnvelope(
                "encoding_unmappable",
                "content contains characters that ${writeCharset.name()} cannot represent; nothing was written",
                hint = "Write with encoding=UTF-8 instead, or remove/replace the unrepresentable characters.",
            )
        if (encoded.size > MAX_FULL_WRITE_BYTES) {
            return@Tool errEnvelope(
                "content_too_large",
                "content is ${encoded.size} bytes in ${writeCharset.name()}; full write caps at " +
                    "$MAX_FULL_WRITE_BYTES bytes (1 MiB) per call; nothing was written",
                hint = "Split the text into chunks of at most 1 MiB: first chunk with " +
                    "overwrite=true, remaining chunks with append=true (same encoding). " +
                    "For a small change to an existing file, use edit mode (old_text + new_text) instead.",
            )
        }

        // content:// path — route through the SAF resolver. append is unsupported on
        // content:// (no universal seek-to-end), so append on a content:// URI is an error.
        if (ContentUriSafetyGuard.isContentUri(rawPath)) {
            ContentUriSafetyGuard.check(rawPath)?.let { v ->
                return@Tool errEnvelope(v.code, v.detail)
            }
            if (params.optBoolean("append") == true) {
                return@Tool errEnvelope("append_unsupported", "append is not supported on content:// URIs")
            }
            val contentOverwrite = params.optBoolean("overwrite") == true
            val existingDoc = ContentUriResolver.resolve(context, rawPath)
            contentOverwriteError(existingDoc?.exists() == true, contentOverwrite, "file_exists")
                ?.let { return@Tool listOf(UIMessagePart.Text(it)) }
            return@Tool try {
                val os = ContentUriResolver.openOutput(context, rawPath)
                    ?: return@Tool listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(rawPath)))
                val bytes = encoded
                os.use { it.write(bytes) }
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("success", true)
                    put("path", rawPath)
                    put("bytes_written", bytes.size)
                    put("encoding", writeCharset.name())
                    put("appended", false)
                }.toString()))
            } catch (e: SecurityException) {
                listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(rawPath)))
            } catch (e: Throwable) {
                errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
            }
        }

        val path = resolveAgentReadPath(rawPath) { context.filesDir }

        val append = params.optBoolean("append") == true
        val overwrite = params.optBoolean("overwrite") == true

        PathSafetyGuard.check(path)?.let { v ->
            return@Tool errEnvelope(v.code, v.detail)
        }
        allFilesAccessGuard(path)?.let { return@Tool listOf(UIMessagePart.Text(it)) }

        val file = File(path)
        // Auto-mkdir parent for app workspace writes and normal shared-storage user data
        // folders. Keep unexpected absolute paths explicit so mistakes surface clearly.
        if (shouldAutoCreateParent(rawPath, path)) file.parentFile?.mkdirs()

        if (file.exists() && !append && !overwrite) {
            return@Tool errEnvelope(
                "file_exists",
                "file '$path' already exists. Pass overwrite=true to truncate, or append=true to append."
            )
        }
        if (file.exists() && file.isDirectory) {
            return@Tool errEnvelope(
                "is_directory",
                "path '$path' is a directory, not a file"
            )
        }

        // Don't auto-create deep dir trees the user didn't ask for. If the immediate
        // parent doesn't exist, return a structured error pointing at create_directory.
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            return@Tool errEnvelope(
                "parent_missing",
                "parent directory '${parent.path}' does not exist. Call create_directory first."
            )
        }

        val bytes = encoded
        val priorSize = if (file.exists()) file.length() else 0L

        return@Tool try {
            if (append) {
                file.appendBytes(bytes)
            } else if (!atomicWriteBinaryFile(file, bytes)) {
                return@Tool errEnvelope("write_failed", "could not place written file at '$path'")
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("path", file.absolutePath)
                put("bytes_written", bytes.size)
                put("encoding", writeCharset.name())
                put("appended", append)
                put("prior_size", priorSize)
                put("new_size", file.length())
            }.toString()))
        } catch (e: Throwable) {
            errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
        }
    }
)

private fun errEnvelope(
    code: String,
    detail: String,
    hint: String? = null,
): List<UIMessagePart> =
    ToolErrors.partsFor(code, detail, hint = hint)

/** Edit-mode size cap: above this, a full read+replace risks OOM on a phone. */
private const val MAX_EDIT_BYTES = 2L * 1024 * 1024

/**
 * Full-write cap per call, in encoded bytes. Matches the read side's 1 MiB
 * page (read_file max_bytes), so anything written in one call can be read
 * back in one call; larger text goes through append chunks or edit mode.
 */
internal const val MAX_FULL_WRITE_BYTES = 1024 * 1024

/**
 * Charset for a full write, or null for an unsupported [name]. The write
 * side deliberately accepts the same family the read side can decode
 * (UTF-8 with BOM detection, GBK / UTF-16 via the encoding hint) instead
 * of every JVM charset, so a typo fails loudly instead of producing a
 * file nothing else in the tool surface expects.
 */
internal fun resolveWriteCharset(name: String?): Charset? = when (
    name?.trim()?.uppercase()?.replace('_', '-')
) {
    null, "", "UTF-8", "UTF8" -> Charsets.UTF_8
    "GBK" -> Charset.forName("GBK")
    "UTF-16", "UTF16" -> Charsets.UTF_16
    "UTF-16LE" -> Charsets.UTF_16LE
    "UTF-16BE" -> Charsets.UTF_16BE
    else -> null
}

/**
 * Strict encode; null when [content] holds characters [charset] cannot
 * represent. A lenient encode would silently write '?' replacements and
 * corrupt the text, so the caller refuses the whole write instead.
 */
internal fun encodeTextStrict(content: String, charset: Charset): ByteArray? = try {
    val buffer = charset.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .encode(java.nio.CharBuffer.wrap(content))
    ByteArray(buffer.remaining()).also { buffer.get(it) }
} catch (_: CharacterCodingException) {
    null
}

internal fun shouldAutoCreateParent(rawPath: String, expandedPath: String): Boolean {
    // file:// prefix and "/./" segments name the same alias target.
    var normalized = stripFileUriPrefix(rawPath)
    while (normalized.contains("/./")) normalized = normalized.replace("/./", "/")
    if (normalized.endsWith("/.")) normalized = normalized.dropLast(2)
    return normalized.startsWith("~/") ||
        normalized == "/skills" || normalized.startsWith("/skills/") ||
        normalized == "/upload" || normalized.startsWith("/upload/") ||
        normalized == "/tool_outputs" || normalized.startsWith("/tool_outputs/") ||
        expandedPath.startsWith("/storage/emulated/0/Documents/Yao/") ||
        expandedPath.startsWith("/storage/emulated/0/Download/Yao/") ||
        expandedPath.startsWith("/storage/emulated/0/Pictures/Yao/")
}

/** Strict UTF-8 decode; null when [bytes] is not valid UTF-8. */
internal fun decodeUtf8Strict(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
} catch (_: CharacterCodingException) {
    null
}
