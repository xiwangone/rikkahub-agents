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
        empty new_text deletes it. Refuses system/other-app sandbox paths (path-safety guard);
        edit mode caps at 2 MiB and does not support content:// URIs.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path to write. e.g. /sdcard/Download/notes.txt")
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
            if (ContentUriSafetyGuard.isContentUri(rawPath)) {
                return@Tool errEnvelope(
                    "edit_unsupported",
                    "edit mode does not support content:// URIs; use content=… for a full write"
                )
            }
            val editPath = AgentWorkspace.expand(rawPath)
            PathSafetyGuard.check(editPath)?.let { v -> return@Tool errEnvelope(v.code, v.detail) }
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
                    "file is ${editFile.length()} bytes; edit mode caps at $MAX_EDIT_BYTES — use read_file + write_text_file(content=…) for large files"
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
                if (!atomicWriteText(editFile, editBytes)) {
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

        // content:// path — route through the SAF resolver. append is unsupported on
        // content:// (no universal seek-to-end), so append on a content:// URI is an error.
        if (ContentUriSafetyGuard.isContentUri(rawPath)) {
            ContentUriSafetyGuard.check(rawPath)?.let { v ->
                return@Tool errEnvelope(v.code, v.detail)
            }
            if (params.optBoolean("append") == true) {
                return@Tool errEnvelope("append_unsupported", "append is not supported on content:// URIs")
            }
            return@Tool try {
                val os = ContentUriResolver.openOutput(context, rawPath)
                    ?: return@Tool listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(rawPath)))
                val bytes = content.toByteArray(Charsets.UTF_8)
                os.use { it.write(bytes) }
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("success", true)
                    put("path", rawPath)
                    put("bytes_written", bytes.size)
                    put("appended", false)
                }.toString()))
            } catch (e: SecurityException) {
                listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(rawPath)))
            } catch (e: Throwable) {
                errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
            }
        }

        val path = AgentWorkspace.expand(rawPath)

        val append = params.optBoolean("append") == true
        val overwrite = params.optBoolean("overwrite") == true

        PathSafetyGuard.check(path)?.let { v ->
            return@Tool errEnvelope(v.code, v.detail)
        }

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

        val bytes = content.toByteArray(Charsets.UTF_8)
        val priorSize = if (file.exists()) file.length() else 0L

        return@Tool try {
            if (append) {
                file.appendBytes(bytes)
            } else if (!atomicWriteText(file, bytes)) {
                return@Tool errEnvelope("write_failed", "could not place written file at '$path'")
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("path", file.absolutePath)
                put("bytes_written", bytes.size)
                put("appended", append)
                put("prior_size", priorSize)
                put("new_size", file.length())
            }.toString()))
        } catch (e: Throwable) {
            errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
        }
    }
)

private fun errEnvelope(code: String, detail: String): List<UIMessagePart> =
    ToolErrors.partsFor(code, detail)

/** Edit-mode size cap: above this, a full read+replace risks OOM on a phone. */
private const val MAX_EDIT_BYTES = 2L * 1024 * 1024

/**
 * Atomic replace: write to a temp file in the SAME directory, then rename over the target, so an
 * interrupted write can't leave the file half written (or empty). Same-dir keeps the rename on one
 * filesystem. The temp file must never outlive this call — it is deleted on every failure path.
 * Returns false when the target could not be replaced.
 */
private fun atomicWriteText(file: File, bytes: ByteArray): Boolean {
    val tmp = File(file.parentFile, "${file.name}.rkwr-${System.nanoTime()}")
    return try {
        tmp.writeBytes(bytes)
        if (tmp.renameTo(file)) return true
        // Some filesystems won't rename onto an existing target; delete + retry.
        file.delete()
        if (tmp.renameTo(file)) return true
        tmp.delete()
        false
    } catch (e: Throwable) {
        tmp.delete()
        throw e
    }
}

internal fun shouldAutoCreateParent(rawPath: String, expandedPath: String): Boolean =
    rawPath.startsWith("~/") ||
        expandedPath.startsWith("/sdcard/Documents/RikkaHub Agents/") ||
        expandedPath.startsWith("/sdcard/Download/RikkaHub Agents/") ||
        expandedPath.startsWith("/sdcard/Pictures/RikkaHub Agents/") ||
        expandedPath.startsWith("/storage/emulated/0/Documents/RikkaHub Agents/") ||
        expandedPath.startsWith("/storage/emulated/0/Download/RikkaHub Agents/") ||
        expandedPath.startsWith("/storage/emulated/0/Pictures/RikkaHub Agents/")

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
