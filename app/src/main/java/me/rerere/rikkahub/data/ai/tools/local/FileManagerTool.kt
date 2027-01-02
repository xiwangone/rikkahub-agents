package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import me.rerere.rikkahub.BuildConfig
import java.util.Base64 as JBase64
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.CREDENTIAL_WITHHELD_NOTE
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.isSensitiveCredentialPath
import me.rerere.rikkahub.data.ai.tools.redactCredentialFileText
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.workspace.deleteRecursivelyNoFollow

private const val TAG = "FileManagerTool"

// ---------- content:// support (Phase 25) ----------

/**
 * Description suffix appended to every file-manager tool's [Tool.description] so the LLM
 * knows the tools accept content:// URIs from any SAF-granted DocumentsProvider.
 */
internal const val CONTENT_URI_DESC =
    " Path supports file:// and content:// (USB / SD / Downloads / cloud / shared media via SAF grant or share intent)."

/**
 * Unified suffix for every native (device) file tool: these tools never touch the
 * bound Linux workspace Rootfs, and the app-private aliases resolve the same way
 * in all of them. Appended after [CONTENT_URI_DESC] where content:// is accepted,
 * or on its own where it is not.
 */
internal const val DEVICE_FILES_DESC =
    " Device files only (not the bound Linux workspace Rootfs; use workspace_* tools for /workspace)." +
        " Aliases: ~/..., /upload/..., /tool_outputs/..., /skills/... ."

/** [CONTENT_URI_DESC] + [DEVICE_FILES_DESC], for tools accepting both forms. */
internal const val FILE_TOOL_DESC_SUFFIX = CONTENT_URI_DESC + DEVICE_FILES_DESC

/**
 * Strip a leading `file://` URI prefix, the one way every device file tool does it:
 * `file:///sdcard/x` and `file://localhost/sdcard/x` both become `/sdcard/x`, and a
 * bare `file://sdcard/x` (host form some models emit) becomes `/sdcard/x` too.
 * Non-file:// input is returned unchanged (content:// routing happens before this).
 */
internal fun stripFileUriPrefix(raw: String): String {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("file://", ignoreCase = true)) return trimmed
    val rest = trimmed.substring("file://".length)
    return when {
        rest.startsWith("/") -> rest
        rest.startsWith("localhost/", ignoreCase = true) -> "/" + rest.substring("localhost/".length)
        rest.isEmpty() -> "/"
        else -> "/$rest"
    }
}

/** Render a DocumentFile entry into the same JSON shape as a [File] entry, plus is_content_uri. */
internal fun documentEntryJson(doc: DocumentFile) = buildJsonObject {
    put("path", doc.uri.toString())
    put("name", doc.name ?: "")
    put("size_bytes", if (doc.isDirectory) 0L else doc.length())
    put("modified_at_ms", doc.lastModified())
    put("is_directory", doc.isDirectory)
    doc.type?.let { put("mime", it) }
    put("is_content_uri", true)
}

/**
 * Resolve the app [Context] for content:// routing. The file-manager tool factories take
 * no Context (so the pure-JVM file:// unit tests need no Android context); content:// ops
 * resolve it lazily from Koin at execute time, after the DI graph has settled.
 */
internal fun resolveAgentReadPath(
    raw: String,
    filesDirProvider: () -> File = { fmContext().filesDir },
): String {
    val trimmed = stripFileUriPrefix(raw)
    val norm = trimmed.replace('\\', '/')
    if (norm.contains('\u0000') || norm.contains("%2e", ignoreCase = true)) {
        return AgentWorkspace.expand(trimmed)
    }
    val mapping = when {
        norm == "/upload" || norm.startsWith("/upload/") ->
            me.rerere.rikkahub.data.files.FileFolders.UPLOAD to norm.removePrefix("/upload").trimStart('/')
        norm == "/tool_outputs" || norm.startsWith("/tool_outputs/") ->
            me.rerere.rikkahub.data.files.FileFolders.TOOL_OUTPUTS to norm.removePrefix("/tool_outputs").trimStart('/')
        norm == "/skills" || norm.startsWith("/skills/") ->
            me.rerere.rikkahub.data.files.FileFolders.SKILLS to norm.removePrefix("/skills").trimStart('/')
        else -> null
    } ?: return AgentWorkspace.expand(trimmed)

    val (folder, relRaw) = mapping
    // "." and empty segments name the same place (/skills/./x == /skills/x,
    // /skills//x likewise); ".." still refuses to resolve inside the alias directory.
    if (relRaw.split('/').any { it == ".." }) {
        return AgentWorkspace.expand(trimmed)
    }
    val rel = relRaw.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    val baseDir = File(filesDirProvider(), folder)
    val baseCanonical = runCatching { baseDir.canonicalFile }.getOrNull() ?: return AgentWorkspace.expand(trimmed)
    val target = if (rel.isEmpty()) baseDir else File(baseDir, rel)
    val targetCanonical = runCatching { target.canonicalFile }.getOrNull() ?: return AgentWorkspace.expand(trimmed)
    val inside = targetCanonical.path == baseCanonical.path ||
        targetCanonical.path.startsWith(baseCanonical.path + File.separator)
    return if (inside) targetCanonical.path else AgentWorkspace.expand(trimmed)
}

internal fun fmContext(): Context =
    org.koin.java.KoinJavaComponent.getKoin().get(Context::class)

// ---------- Error helpers ----------

private val LINUX_WORKSPACE_PREFIXES = listOf("/workspace")

/**
 * 从错误文案里提取绝对路径 token。
 *
 * 旧实现靠 `detail.endsWith(": $root") || detail.contains(": $root/")` 判越界，绑定了
 * 「路径一定跟在冒号后面」这一文案形状 —— 错误措辞一改，指路 hint 就静默失效。
 * 改为先抽路径再比前缀，与文案格式解耦。
 */
private val ABSOLUTE_PATH_IN_MESSAGE =
    Regex("""(?<![A-Za-z0-9._-])/(?:[A-Za-z0-9._-]+/?)+""")

internal fun fmErrEnvelope(code: String, detail: String): String {
    val hitsWorkspaceMount = ABSOLUTE_PATH_IN_MESSAGE.findAll(detail).any { match ->
        val path = match.value.trimEnd('/')
        LINUX_WORKSPACE_PREFIXES.any { root -> path == root || path.startsWith("$root/") }
    }
    val hint = if (hitsWorkspaceMount) {
        "Paths under /workspace live inside the bound Linux workspace Rootfs, not the Android device filesystem. Use workspace_read_file / workspace_write_file / workspace_read_folder / workspace_shell instead (or device file tools with '~/...', '/upload/...', '/tool_outputs/...', '/skills/...' — /skills is the app skill directory and is reachable with read_file / write_text_file / list_files)."
    } else {
        null
    }
    return me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
        error = code,
        message = detail,
        hint = hint,
    ).toString()
}

internal fun fmTextPart(s: String) = listOf(UIMessagePart.Text(s))

// ---------- Shared read helpers (file:// and content:// paths) ----------

/**
 * Read up to [maxBytes] from [stream], looping until the budget or EOF. A single read()
 * returns whatever is currently buffered — for pipe-backed content:// providers (Drive,
 * Dropbox, share intents) that is often one 8-64 KB chunk, which silently truncates the
 * result while reporting it as complete.
 */
internal fun readUpTo(stream: java.io.InputStream, maxBytes: Int): ByteArray {
    val buf = ByteArray(maxBytes)
    var off = 0
    while (off < maxBytes) {
        val n = stream.read(buf, off, maxBytes - off)
        if (n < 0) break
        off += n
    }
    return if (off <= 0) ByteArray(0) else buf.copyOf(off)
}

/**
 * Skip exactly [count] bytes from [stream] (streaming pagination: the skipped
 * prefix is never loaded into memory). InputStream.skip may skip fewer bytes
 * than asked, and pipe-backed providers may return 0 while data is still
 * coming, so fall back to single-byte reads. Returns bytes actually skipped
 * (< [count] only at EOF).
 */
internal fun skipFully(stream: java.io.InputStream, count: Long): Long {
    var remaining = count
    while (remaining > 0) {
        val skipped = stream.skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            if (stream.read() < 0) break
            remaining--
        }
    }
    return count - remaining
}

/**
 * Control-byte count for the binary sniff. Bytes are masked to unsigned first: Kotlin
 * Byte is signed, so an unmasked `b < 0x09` counts every byte >= 0x80 as non-printable
 * and misclassifies all UTF-8 multibyte text (CJK, Cyrillic, accented Latin) as binary.
 */
internal fun countNonPrintable(sample: List<Byte>): Int = sample.count { b ->
    val ub = b.toInt() and 0xFF
    ub < 0x09 || (ub in 0x0E..0x1F && ub != 0x1B)
}

// ---------- PathSafetyGuard ----------

/**
 * Lightweight path-safety guard for file manager tools.
 *
 * We deliberately do NOT reuse HardlineCommandGuard (which is string-matching
 * on shell commands) — this guard is path-canonical and type-safe.
 */
object PathSafetyGuard {

    /** Prefixes that are permanently blocked — system-owned, never user data. */
    private val SYSTEM_PREFIXES = listOf(
        "/system",
        "/system_ext",
        "/vendor",
        "/proc",
        "/dev",
        "/sys",
        "/apex",
    )

    /** Our own app sandbox, allowed even inside /data/data. Derived from the real
     *  applicationId (not hardcoded) so it stays correct across forks/renames and
     *  upstream merges; both canonical-path forms are covered. */
    private val OWN_APP_PREFIXES = listOf(
        "/data/data/${BuildConfig.APPLICATION_ID}",
        "/data/user/0/${BuildConfig.APPLICATION_ID}",
        "/data/user_de/0/${BuildConfig.APPLICATION_ID}",
    )

    /** Sensitive internal subdirectories inside our own app sandbox (Room DB, DataStore, SharedPreferences, WebView cookies). */
    private val OWN_APP_SENSITIVE_SUBDIRS = listOf(
        "/databases",
        "/datastore",
        "/shared_prefs",
        "/files/datastore",
        "/files/browser-profile",
        "/files/vault_known_hosts",
        "/no_backup",
    )

    data class Violation(val code: String, val detail: String)

    /**
     * Check [raw] for safety. Returns null on success, a [Violation] otherwise.
     *
     * Callers must convert to a structured error envelope via [fmErrEnvelope].
     */
    private fun checkAppDataSandbox(canonical: String): Violation? {
        val isAppDataDir = canonical.startsWith("/data/data/") ||
            canonical.startsWith("/data/user/") ||
            canonical.startsWith("/data/user_de/")
        if (!isAppDataDir) return null
        val matchedOwn = OWN_APP_PREFIXES.firstOrNull { own ->
            canonical == own || canonical.startsWith("$own/")
        } ?: return Violation(
            "path_blocked",
            "Paths inside other apps' private sandboxes (/data/data/<other>) cannot be accessed."
        )
        val relInsideOwn = canonical.removePrefix(matchedOwn)
        val hitsSensitiveInternal = OWN_APP_SENSITIVE_SUBDIRS.any { sub ->
            relInsideOwn == sub || relInsideOwn.startsWith("$sub/")
        }
        return if (hitsSensitiveInternal) {
            Violation(
                "path_blocked",
                "Internal app database, DataStore, SharedPreferences, and browser profile paths cannot be accessed by file tools."
            )
        } else {
            null
        }
    }

    /**
     * Recursive deletion must also protect ancestors of sensitive app directories:
     * checking only the requested path misses a parent whose recursive contents
     * include databases, preferences, or other protected internal state.
     */
    fun checkRecursiveDelete(raw: String?): Violation? {
        if (raw.isNullOrEmpty() || raw.contains('\u0000')) return null
        // deleteRecursive removes a top-level symlink itself and never traverses
        // the target, so a symlink to an ancestor must not be treated as recursive.
        if (File(raw).isSymlinkEntry()) return null
        val canonical = try {
            File(raw).canonicalPath
        } catch (_: IOException) {
            return null
        }
        val sensitivePaths = OWN_APP_PREFIXES.flatMap { own ->
            OWN_APP_SENSITIVE_SUBDIRS.map { sub -> own + sub }
        }
        val containsSensitivePath = sensitivePaths.any { sensitive ->
            canonical == "/" || sensitive.startsWith(canonical.trimEnd('/') + "/")
        }
        return if (containsSensitivePath) {
            Violation(
                "path_blocked",
                "Internal app database, DataStore, SharedPreferences, and browser profile paths cannot be accessed by file tools."
            )
        } else {
            null
        }
    }

    fun check(raw: String?): Violation? {
        if (raw.isNullOrEmpty()) {
            return Violation("path_blocked", "Path must not be empty.")
        }
        if (raw.contains('\u0000')) {
            return Violation("path_blocked", "Path must not contain null bytes.")
        }

        val canonical = try {
            File(raw).canonicalPath
        } catch (_: IOException) {
            return Violation("path_blocked", "Path could not be resolved.")
        }

        // System-owned prefixes
        for (prefix in SYSTEM_PREFIXES) {
            if (canonical == prefix || canonical.startsWith("$prefix/")) {
                return Violation(
                    "path_blocked",
                    "Paths under $prefix are read-only system storage and cannot be accessed by this tool."
                )
            }
        }

        checkAppDataSandbox(canonical)?.let { return it }

        // Path traversal: if the canonical form starts with a system prefix that the
        // raw path did NOT explicitly name, the caller tried to escape via ".."
        // (already caught by the prefix checks above since we work on canonical form).
        // Additionally, catch traversal that might land in a blocked prefix when the
        // raw path contained ".." that resolved to something else unexpected.
        val rawNorm = raw.replace('\\', '/')
        if (rawNorm.contains("/../") || rawNorm.endsWith("/..") ||
            rawNorm == ".." || rawNorm.startsWith("../")) {
            return Violation("path_blocked", "Path traversal sequences ('..') are not allowed.")
        }

        // A relative path would silently resolve against the process working
        // directory, which is never what the caller meant on Android. Refuse it
        // and say what shape is accepted instead of reading/writing the wrong file.
        if (!File(raw).isAbsolute) {
            return Violation(
                "invalid_path",
                "Path must be absolute, not relative: $raw. " +
                    "Use an absolute device path (/sdcard/...), ~/..., an app alias " +
                    "(/upload/..., /tool_outputs/..., /skills/... where supported), " +
                    "or a content:// URI where supported.",
            )
        }

        return null
    }
}

// ---------- Scoped-storage gate ----------

/**
 * True when [canonicalPath] is inside this app's own app-specific external
 * directory (Android/data/<package>, Android/media/<package> or
 * Android/obb/<package>). Scoped storage lets the app read/write those
 * without MANAGE_EXTERNAL_STORAGE, so the gate below must not block them.
 * Other apps' directories do not match: the package segment must be exact.
 */
internal fun isOwnAppExternalDir(
    canonicalPath: String,
    packageName: String = BuildConfig.APPLICATION_ID,
): Boolean {
    val segments = canonicalPath.split('/')
    val androidIdx = segments.indexOf("Android")
    if (androidIdx < 0 || androidIdx + 2 >= segments.size) return false
    val kind = segments[androidIdx + 1]
    if (kind != "data" && kind != "media" && kind != "obb") return false
    return segments[androidIdx + 2] == packageName
}

/**
 * Tools touching shared storage (/storage/emulated/...) need
 * MANAGE_EXTERNAL_STORAGE to see and modify files the app didn't create
 * itself. Without it, File.listFiles() silently strips foreign files and
 * writes/deletes fail or partially apply instead of explaining themselves.
 *
 * Returns null when access is OK; otherwise an envelope string the caller can
 * return verbatim. Paths outside shared storage (app-private dirs) and this
 * app's own app-specific external directories bypass the gate so they keep
 * working without the special permission.
 *
 * [sdkInt], [packageName] and [isManager] are injectable for JVM unit tests,
 * where Build/Environment are stub-jar values.
 */
internal fun allFilesAccessGuard(
    rawPath: String,
    sdkInt: Int = Build.VERSION.SDK_INT,
    packageName: String = BuildConfig.APPLICATION_ID,
    isManager: () -> Boolean = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else false
    },
): String? {
    if (sdkInt < Build.VERSION_CODES.R) return null
    // Path-shape check first so JVM unit tests on /tmp paths never call
    // Environment.isExternalStorageManager() (which is a stub-jar method that
    // throws on standard `:app:testDebugUnitTest`).
    val canonical = try { File(rawPath).canonicalPath } catch (_: IOException) { rawPath }
    val isSharedStorage = canonical.startsWith("/storage/emulated/") ||
        canonical.startsWith("/sdcard/") ||
        canonical.startsWith("/storage/self/")
    if (!isSharedStorage) return null
    if (isOwnAppExternalDir(canonical, packageName)) return null
    val granted = try { isManager() } catch (_: Throwable) { false }
    if (granted) return null
    return ToolErrors.envelopeFor(error = "permission_denied", message = "All files access is required to enumerate or modify files in shared storage. Open Settings → Apps → Yao → Permissions → All files access, or have the user re-toggle the Files tool on the assistant Local Tools page to be prompted.", hint = "Grant the required permission or choose a different target.", extra = ToolErrors.extraOf("settings_action" to "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION")).toString()
}

// ---------- MIME helper ----------

private fun mimeFromExtension(name: String): String? {
    val ext = name.substringAfterLast('.', "").lowercase().ifEmpty { return null }
    return try {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    } catch (_: Exception) {
        null
    }
}

// ---------- Glob matching ----------

/**
 * Minimal glob → regex conversion supporting '*', '**', and '?'.
 * '**' matches any path segment chain (including '/').
 * '*' matches any character except '/'.
 * '?' matches any single character except '/'.
 */
internal fun globToRegex(pattern: String): Regex {
    val sb = StringBuilder("^")
    var i = 0
    while (i < pattern.length) {
        when {
            pattern[i] == '*' && i + 1 < pattern.length && pattern[i + 1] == '*' -> {
                sb.append(".*")
                i += 2
                if (i < pattern.length && pattern[i] == '/') i++ // skip trailing slash after **
            }
            pattern[i] == '*' -> {
                sb.append("[^/]*")
                i++
            }
            pattern[i] == '?' -> {
                sb.append("[^/]")
                i++
            }
            else -> {
                sb.append(Regex.escape(pattern[i].toString()))
                i++
            }
        }
    }
    sb.append("$")
    return Regex(sb.toString())
}

// ---------- File entry builder ----------

private fun fileEntryJson(f: File) = buildJsonObject {
    put("path", f.absolutePath)
    put("name", f.name)
    put("size_bytes", if (f.isDirectory) 0L else f.length())
    put("modified_at_ms", f.lastModified())
    put("is_directory", f.isDirectory)
    mimeFromExtension(f.name)?.let { put("mime", it) }
}

// ============================================================
//  TOOL FACTORIES
// ============================================================

// ---------- list_files ----------

fun listFilesTool(): Tool = Tool(
    name = "list_files",
    description = """
        List files and directories at the given path. Optionally filter by glob pattern
        (e.g. *.mp3, **/*.pdf). recursive defaults false. limit caps results (default 50,
        max 500). Returns {files: [{path, name, size_bytes, modified_at_ms, is_directory,
        mime?}], truncated}.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Directory to list/search (absolute, or content:// URI)")
                })
                put("pattern", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional glob filter (e.g. *.mp3, **/*.pdf); omit to list everything")
                })
                put("recursive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Recurse into subdirectories; defaults to false")
                })
                put("limit", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", 500)
                    put("description", "Max entries returned; defaults to 50")
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawArg = obj.optString("path")
        if (rawArg != null && ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool listFilesContent(fmContext(), rawArg, obj)
        }
        val rawPath = rawArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val safePath = rawPath ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "path is required"))
        allFilesAccessGuard(safePath)?.let { return@Tool fmTextPart(it) }
        val dir = File(safePath)
        if (!dir.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Path does not exist: $rawPath"))
        if (!dir.isDirectory) return@Tool fmTextPart(fmErrEnvelope("not_a_directory", "Path is not a directory: $rawPath"))

        val pattern = obj.optString("pattern")
        val patternRegex = pattern?.let { globToRegex(it) }
        val recursive = obj.optBoolean("recursive") ?: false
        val limit = (obj.optInt("limit") ?: 50).coerceIn(1, 500)

        val maxDepth = (obj.optInt("max_depth") ?: 32).coerceIn(1, 64)
        val (collected, truncated) = collectFilesForList(dir, limit, maxDepth, patternRegex, recursive)

        fmTextPart(buildJsonObject {
            put("files", buildJsonArray { collected.forEach { add(fileEntryJson(it)) } })
            put("truncated", truncated)
        }.toString())
    },
)

/**
 * 按 pattern / recursive / limit 收集条目，返回（命中列表, 是否被截断）。
 * 从 listFilesTool 的 execute 里提出来：那边分支过多，会超过
 * CyclomaticComplexMethod 的复杂度阈值（20）—— 行为不变，只是换位置。
 */
private fun collectFilesForList(
    root: File,
    limit: Int,
    maxDepth: Int,
    patternRegex: Regex?,
    recursive: Boolean,
): Pair<List<File>, Boolean> {
    val collected = mutableListOf<File>()
    var truncated = false

    fun collect(d: File, depth: Int) {
        if (depth > maxDepth) { truncated = true; return }
        val entries = try { d.listFiles() ?: emptyArray() } catch (_: SecurityException) { emptyArray() }
        for (f in entries) {
            if (collected.size >= limit) { truncated = true; return }
            val matches = patternRegex == null || patternRegex.matches(f.name)
            if (matches) collected.add(f)
            // isDirectory follows symlinks — the depth cap is what bounds symlink cycles.
            if (recursive && f.isDirectory) collect(f, depth + 1)
        }
    }
    collect(root, 1)
    return collected to truncated
}

// ---------- read_file ----------

internal const val DEFAULT_READ_BYTES = 65536
internal const val MAX_READ_BYTES = 1048576
internal const val MAX_WRITE_BINARY_BYTES = 16L * 1024 * 1024
internal const val MAX_WRITE_BINARY_BASE64_CHARS = ((MAX_WRITE_BINARY_BYTES + 2L) / 3L) * 4L

/**
 * Shared 16 MiB pre-check for write_binary_file, applied identically to the
 * file:// and content:// branches before any base64 decoding happens.
 * Returns a payload_too_large envelope, or null when the write may proceed.
 * allow_large=true is the explicit escape hatch and is logged, not silent.
 */
internal fun writeBinarySizeGuard(base64Chars: Int, allowLarge: Boolean): String? {
    if (base64Chars <= MAX_WRITE_BINARY_BASE64_CHARS) return null
    if (!allowLarge) {
        return ToolErrors.envelopeFor(
            error = "payload_too_large",
            message = "base64_content exceeds the ${MAX_WRITE_BINARY_BYTES / (1024 * 1024)} MiB safety cap ($base64Chars base64 chars)",
            hint = "Prefer streaming via download/workspace tools, or pass allow_large=true to override the memory guard.",
        ).toString()
    }
    AppLog.w("FileManagerTool", "write_binary_file: allow_large=true bypassing 16 MiB cap ($base64Chars base64 chars)")
    return null
}

/**
 * Create a fresh temp file next to [target] and write [bytes] into it.
 * The name carries a random UUID and the file is opened with CREATE_NEW, so
 * a pre-planted symlink at a guessed name is never followed: creation fails
 * with FileAlreadyExistsException and a new name is tried instead.
 */
private fun writeTempSibling(target: File, bytes: ByteArray): File {
    val parent = target.parentFile ?: throw IOException("no parent directory: ${target.absolutePath}")
    repeat(16) {
        val tmp = File(parent, ".${target.name}.rkwr-${java.util.UUID.randomUUID()}")
        try {
            java.nio.file.Files.newOutputStream(
                tmp.toPath(),
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE,
            ).use { it.write(bytes) }
            return tmp
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            // Name collision (or a planted entry): retry with a fresh name.
        } catch (e: IOException) {
            tmp.delete()
            throw e
        } catch (e: SecurityException) {
            tmp.delete()
            throw e
        }
    }
    throw IOException("could not create a temp file next to ${target.absolutePath}")
}

/**
 * Atomically replace [file] with [bytes]: write a random-named temp sibling,
 * then rename it over the target so an interrupted write never leaves a
 * half-written file.
 *
 * Semantics kept from the plain writeBytes behaviour this replaced:
 * - A symlink target is followed: the real file behind the link is replaced
 *   and the link itself stays in place (rename alone would silently swap
 *   the link for a regular file).
 * - A directory target (or a symlink to one) is refused with IOException
 *   instead of being silently replaced when empty.
 *
 * Filesystems that refuse rename-over-existing fall back to moving the old
 * target aside to a backup name first; the backup is restored if the swap
 * then fails, so a failed write never loses the original file. Returns
 * false when the target could not be replaced (original left intact).
 * [rename] is injectable so the fallback branches are unit-testable.
 */
internal fun atomicWriteBinaryFile(
    file: File,
    bytes: ByteArray,
    rename: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
): Boolean {
    val target = if (Files.isSymbolicLink(file.toPath())) file.canonicalFile else file
    if (target.isDirectory) {
        throw IOException("target is a directory: ${file.absolutePath}")
    }
    val parent = target.parentFile ?: return false
    val tmp = writeTempSibling(target, bytes)
    try {
        if (rename(tmp, target)) return true
        if (!target.exists()) return false
        // Rename-over-existing refused: move the original aside, swap, and
        // only drop the backup once the new content is in place.
        val backup = File(parent, ".${target.name}.rkwr-old-${java.util.UUID.randomUUID()}")
        if (!rename(target, backup)) return false
        if (rename(tmp, target)) {
            backup.delete()
            return true
        }
        // Swap failed after the original was moved aside: put it back.
        if (!rename(backup, target)) {
            AppLog.w(
                "FileManagerTool",
                "atomic write failed and the original could not be restored; kept at ${backup.absolutePath}",
            )
            return false
        }
        return false
    } finally {
        tmp.delete()
    }
}

/** 设备侧读凭证类文件同样要掩，与 workspace_read_file 同口径（抽成函数也避开 LongMethod）。 */
internal fun redactSensitiveIfNeeded(path: String, text: String): String =
    if (isSensitiveCredentialPath(path)) redactCredentialFileText(text) else text

/**
 * read_file 的二进制分支返回体：凭据类文件（.p12/.jks 等）整个文件就是机密，
 * 只回脱敏标记，其余按 base64 内联。抽成独立函数同时压住 readFileTool 的 LongMethod。
 * [offsetBytes] / [totalBytes] 让大文件能按 offset_bytes 真分页续读。
 */
internal fun readFileBinaryPayload(
    rawPath: String,
    bytes: ByteArray,
    truncated: Boolean,
    offsetBytes: Long = 0,
    totalBytes: Long? = null,
    displayPath: String = rawPath,
): List<UIMessagePart> {
    if (isSensitiveCredentialPath(rawPath)) {
        return fmTextPart(buildJsonObject {
            put("path", displayPath)
            put("binary", true)
            put("redacted", true)
            put("bytes_read", bytes.size)
            put("offset_bytes", offsetBytes)
            totalBytes?.let { put("total_bytes", it) }
            put("truncated", truncated)
            if (truncated) put("next_offset_bytes", offsetBytes + bytes.size)
            put("note", CREDENTIAL_WITHHELD_NOTE)
        }.toString())
    }
    return fmTextPart(buildJsonObject {
        put("content_base64", JBase64.getEncoder().encodeToString(bytes))
        put("binary", true)
        put("bytes_read", bytes.size)
        put("offset_bytes", offsetBytes)
        totalBytes?.let { put("total_bytes", it) }
        put("truncated", truncated)
        if (truncated) put("next_offset_bytes", offsetBytes + bytes.size)
    }.toString())
}

fun readFileTool(): Tool = Tool(
    name = "read_file",
    description = """
        Read the content of a file on the device. max_bytes defaults to 65536, max 1048576 (1 MB).
        offset_bytes pages through large files: start at 0, then follow next_offset_bytes
        while truncated is true. start_line/end_line select a line window (streamed, so it
        reaches past max_bytes); total_lines is reported only when the whole file was seen.
        encoding defaults UTF-8 with BOM detection. For binary files returns base64 with
        "binary": true. Returns {content, truncated, bytes_read, offset_bytes, encoding} or
        {content_base64, binary: true, bytes_read, offset_bytes, truncated}.
        NOTE: use workspace_read_file instead when reading files inside the assistant's
        bound workspace Rootfs (paths under /workspace).
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = { readFileParameters() },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawArg = obj.optString("path")
        if (rawArg != null && ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool readFileContent(fmContext(), rawArg, obj)
        }
        val rawPath = rawArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val safePath = rawPath ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "path is required"))
        allFilesAccessGuard(safePath)?.let { return@Tool fmTextPart(it) }
        val file = File(safePath)
        if (!file.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "File not found: $rawPath"))
        if (file.isDirectory) return@Tool fmTextPart(fmErrEnvelope("is_directory", "Path is a directory, not a file."))
        val (req, parseError) = parseReadWindow(obj)
        if (parseError != null) return@Tool parseError
        // parseReadWindow returns exactly one of request/error.
        val window = requireNotNull(req) { "parseReadWindow returned neither a request nor an error" }
        readFileLocal(file, rawPath, window)
    },
)

// ---------- write_binary_file ----------

fun writeBinaryFileTool(): Tool = Tool(
    name = "write_binary_file",
    description = """
        Write a binary blob (base64-encoded) to a file path. overwrite defaults false
        (returns error if file already exists). Decoded payload is capped at 16 MiB
        unless allow_large=true. Returns {success, path, bytes_written}.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("base64_content", buildJsonObject {
                    put("type", "string")
                    put("description", "Raw file bytes, base64-encoded")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace the target if it exists; defaults to false (refuses on existing file)")
                })
                put("allow_large", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Bypass the 16 MiB decoded size guard when explicitly intended; may increase memory usage")
                })
            },
            required = listOf("path", "base64_content"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawArg = obj.optString("path")
        if (rawArg != null && ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool writeBinaryFileContent(fmContext(), rawArg, obj)
        }
        val rawPath = rawArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val safePath = rawPath ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "path is required"))
        allFilesAccessGuard(safePath)?.let { return@Tool fmTextPart(it) }
        val file = File(safePath)
        val overwrite = obj.optBoolean("overwrite") ?: false
        if (file.exists() && !overwrite) {
            return@Tool fmTextPart(fmErrEnvelope("file_exists", "File already exists. Pass overwrite=true to replace it."))
        }
        val b64 = obj.optString("base64_content")
            ?: return@Tool fmTextPart(fmErrEnvelope("missing_content", "base64_content is required"))
        val allowLarge = obj.optBoolean("allow_large") ?: false
        writeBinarySizeGuard(b64.length, allowLarge)?.let { return@Tool fmTextPart(it) }
        val bytes = try {
            JBase64.getDecoder().decode(b64)
        } catch (_: IllegalArgumentException) {
            return@Tool fmTextPart(fmErrEnvelope("bad_base64", "base64_content is not valid base64"))
        }
        try {
            file.parentFile?.mkdirs()
            if (!atomicWriteBinaryFile(file, bytes)) {
                return@Tool fmTextPart(fmErrEnvelope("io_error", "Failed to atomically replace ${file.absolutePath}"))
            }
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error writing file"))
        }
        fmTextPart(buildJsonObject {
            put("success", true)
            put("path", file.absolutePath)
            put("bytes_written", bytes.size)
        }.toString())
    },
)

// ---------- delete_file ----------

/** 存在性按条目本身判定（不跟随软链）：断链也算存在、可删。 */
internal fun File.existsNoFollow(): Boolean =
    Files.exists(toPath(), LinkOption.NOFOLLOW_LINKS)

/** 条目本身是否为软链（不看目标类型）。 */
internal fun File.isSymlinkEntry(): Boolean = Files.isSymbolicLink(toPath())

/** 非空真实目录（软链指向目录不算，只删链接本身）。 */
internal fun File.isNonEmptyRealDirectory(): Boolean =
    !isSymlinkEntry() && isDirectory && !listFiles().isNullOrEmpty()

/** Upper bound for one batch delete call; larger cleanups split into calls. */
internal const val MAX_BATCH_DELETE_PATHS = 50

/**
 * Delete one local path (the /upload/<name> alias resolves to the app-private
 * upload directory, same as read_file/list_files). Returns a per-path result
 * object; failures are reported per item, never folded into a batch success.
 */
internal fun deleteOneLocalPath(
    rawArg: String,
    recursive: Boolean,
    dryRun: Boolean = false,
    permanent: Boolean = false,
): JsonObject {
    val rawPath = resolveAgentReadPath(rawArg)
    val file = File(rawPath)
    deletePrecheckFailure(rawArg, rawPath, file, recursive, dryRun)?.let { return it }
    val preview = previewDelete(file, recursive)
    val bytesFreed = (preview["bytes"] as? kotlinx.serialization.json.JsonPrimitive)
        ?.content?.toLongOrNull() ?: 0L
    if (dryRun) return deleteDryRunResult(rawArg, rawPath, preview, bytesFreed)
    if (!permanent) {
        // Default delete is recoverable via .rikka-trash (see trashDeleteResult);
        // null means already in trash, so fall through to permanent below.
        trashDeleteResult(rawArg, rawPath, file, preview, bytesFreed)?.let { return it }
    }
    var count = 0
    fun deleteRecursive(f: File) {
        // 软链（顶层或嵌套）只删链接本身，绝不进入目标目录。
        if (!f.isSymlinkEntry() && f.isDirectory) f.listFiles()?.forEach { deleteRecursive(it) }
        if (f.delete()) count++
    }
    try {
        deleteRecursive(file)
    } catch (e: SecurityException) {
        return buildJsonObject {
            put("success", false)
            put("path", rawArg)
            put("error", "permission_denied")
            put("detail", e.message ?: "Permission denied")
        }
    }
    // If the top-level path still exists, the delete failed (or only partially removed
    // a directory's contents) — don't report success. Existence is checked without
    // following links so a leftover broken link is not reported as deleted.
    if (file.existsNoFollow()) {
        return buildJsonObject {
            put("success", false)
            put("path", rawArg)
            put("error", if (count > 0) "partial_delete" else "delete_failed")
            put("detail", "Path could not be fully deleted: $rawPath")
            put("deleted_count", count)
        }
    }
    return buildJsonObject {
        put("success", true)
        put("path", rawArg)
        put("resolved_path", rawPath)
        put("deleted_count", count)
        put("bytes_freed", bytesFreed)
    }
}


fun deleteFileTool(): Tool = Tool(
    name = "delete_file",
    description = """
        Delete a file or directory, or a batch of them via paths (max 50 per call).
        The /upload/<name> alias deletes from the app-private attachment directory.
        For non-empty directories, recursive must be true. By default the path is
        moved to a .rikka-trash directory beside its parent (kept 24h, result
        carries trashed=true and trash_path; move it back to undo); pass
        permanent=true to delete immediately and free the space. Pass
        dry_run=true first to preview file_count and bytes_freed without
        deleting. Managed attachment records are removed with
        the files. Single path returns {success, path, deleted_count, bytes_freed};
        batch returns {success, deleted, failed, bytes_freed, results:[per-path
        objects]} where success is true only when every path was deleted.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Single path to delete (or use paths for a batch)")
                })
                put("paths", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Batch of paths to delete in one call, max 50")
                })
                put("recursive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Delete directories recursively; required true for non-empty directories")
                })
                put("dry_run", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Preview only: report file_count and bytes_freed, delete nothing")
                })
                put("permanent", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Delete immediately instead of moving to .rikka-trash; use to free space now")
                })
            },
            required = emptyList(),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val recursive = obj.optBoolean("recursive") ?: false
        val dryRun = obj.optBoolean("dry_run") ?: false
        val permanent = obj.optBoolean("permanent") ?: false
        val batchEntries = parsePathListEntries(obj["paths"])
        if (!batchEntries.isNullOrEmpty()) {
            val batchPaths = batchEntries
            if (batchPaths.size > MAX_BATCH_DELETE_PATHS) {
                return@Tool fmTextPart(
                    fmErrEnvelope(
                        "too_many_paths",
                        "paths has ${batchPaths.size} entries; max $MAX_BATCH_DELETE_PATHS per call. Split the batch.",
                    )
                )
            }
            val results = batchPaths.map { entry ->
                val raw = entry.path
                if (raw == null) {
                    invalidPathEntryResult(entry.invalidLabel ?: "(invalid)")
                } else if (ContentUriSafetyGuard.isContentUri(raw)) {
                    buildJsonObject {
                        put("success", false)
                        put("path", raw)
                        put("error", "content_uri_in_batch")
                        put("detail", "content:// paths are deleted one at a time via path, not in a batch")
                    }
                } else {
                    deleteOneLocalPath(raw, recursive, dryRun, permanent)
                }
            }
            return@Tool fmTextPart(deleteBatchSummary(results, dryRun).toString())
        }
        val rawArg = obj.optString("path")
        if (rawArg.isNullOrBlank()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_path", "Pass path for one deletion or paths for a batch."))
        }
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool deleteFileContent(fmContext(), rawArg, obj)
        }
        val result = deleteOneLocalPath(rawArg, recursive, dryRun, permanent)
        val ok = (result["success"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
        if (!ok) {
            val error = (result["error"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "delete_failed"
            val detail = (result["detail"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: error
            return@Tool fmTextPart(fmErrEnvelope(error, detail))
        }
        if (dryRun) return@Tool fmTextPart(result.toString())
        val resolved = (result["resolved_path"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        val (managedRemoved, syncError) = syncManagedAfterDelete(listOfNotNull(resolved))
        fmTextPart(buildJsonObject {
            result.forEach { (k, v) -> put(k, v) }
            put("managed_records_removed", managedRemoved)
            syncError?.let { put("managed_sync_error", it) }
        }.toString())
    },
)

// ---------- move_file ----------

/**
 * Removes [src] after its bytes were copied to the destination. Returns true when
 * nothing of the source remains. A false return means the move did not complete:
 * the copy is left in place and the caller must report failure instead of success.
 * [delete] is injectable so the failure branch is unit-testable — a real delete
 * failure cannot be staged reliably on a local filesystem.
 */
internal fun removeMovedSource(
    src: File,
    delete: (File) -> Boolean = ::deleteRecursivelyNoFollow,
): Boolean = (!Files.exists(src.toPath(), LinkOption.NOFOLLOW_LINKS) &&
    !Files.isSymbolicLink(src.toPath())) || delete(src)

/**
 * Copy a file or directory tree without following symbolic links: any link
 * in the source tree, or an existing link at a destination component,
 * refuses the copy instead of reading or writing through it. Returns bytes
 * copied.
 */
internal fun copyTreeNoFollow(src: File, dst: File, overwrite: Boolean): Long {
    // Same-file and into-itself copies destroy or grow the source tree:
    // canonical equality catches symlink aliases of the same file.
    val srcCanonical = runCatching { src.canonicalPath }.getOrNull()
    val dstCanonical = runCatching { dst.canonicalPath }.getOrNull()
    if (srcCanonical != null && srcCanonical == dstCanonical) {
        throw IOException("source and destination are the same file: ${src.absolutePath}")
    }
    val dstInsideSrc = srcCanonical != null && dstCanonical != null &&
        dstCanonical.startsWith(srcCanonical.trimEnd('/') + "/")
    if (!Files.isSymbolicLink(src.toPath()) && src.isDirectory && dstInsideSrc) {
        throw IOException("cannot copy a directory into itself: ${src.absolutePath}")
    }
    if (Files.isSymbolicLink(src.toPath())) {
        throw IOException("refusing to copy symbolic link: ${src.absolutePath}")
    }
    if (!src.isDirectory) {
        if (Files.isSymbolicLink(dst.toPath())) {
            throw IOException("refusing to write through symbolic link: ${dst.absolutePath}")
        }
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = overwrite)
        return src.length()
    }
    var bytes = 0L
    src.walkTopDown().maxDepth(64)
        .onEnter { dir ->
            if (dir != src && Files.isSymbolicLink(dir.toPath())) {
                throw IOException("refusing to copy symbolic link: ${dir.absolutePath}")
            }
            true
        }
        .forEach { f ->
            val rel = f.relativeTo(src)
            val target = File(dst, rel.path)
            if (Files.isSymbolicLink(f.toPath())) {
                throw IOException("refusing to copy symbolic link: ${f.absolutePath}")
            }
            if (Files.isSymbolicLink(target.toPath())) {
                throw IOException("refusing to write through symbolic link: ${target.absolutePath}")
            }
            if (f.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                f.copyTo(target, overwrite = overwrite)
                bytes += f.length()
            }
        }
    return bytes
}

/**
 * Restore the pre-overwrite backup after a failed move swap. Returns null
 * when the original is back in place; otherwise a message naming where the
 * original is kept, so the failure is never folded into a generic IO error
 * while the destination path is missing.
 */
internal fun restoreMoveBackup(backup: File, dst: File): String? {
    if (dst.existsNoFollow()) {
        return "destination is occupied; the original is kept at ${backup.absolutePath}"
    }
    if (!backup.existsNoFollow()) return "rollback backup is missing: ${backup.absolutePath}"
    return if (backup.renameTo(dst) && dst.existsNoFollow()) {
        null
    } else {
        "the original could not be restored and is kept at ${backup.absolutePath}"
    }
}

internal fun moveRollbackFailure(backup: File, dst: File, baseMessage: String) =
    fmTextPart(
        fmErrEnvelope(
            "io_error",
            baseMessage + (restoreMoveBackup(backup, dst)?.let { " Rollback failed: $it" } ?: ""),
        ),
    )

fun moveFileTool(): Tool = Tool(
    name = "move_file",
    description = """
        Move or rename a file or directory. overwrite defaults false.
        Returns {success, from, to}.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("src", buildJsonObject {
                    put("type", "string")
                    put("description", "Source path (file or directory)")
                })
                put("dst", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination path; must not exist unless overwrite=true")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace an existing destination; defaults to false")
                })
            },
            required = listOf("src", "dst"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawSrcArg = obj.optString("src")
        val rawDstArg = obj.optString("dst")
        if (ContentUriSafetyGuard.isContentUri(rawSrcArg) || ContentUriSafetyGuard.isContentUri(rawDstArg)) {
            return@Tool moveOrCopyContent(fmContext(), rawSrcArg, rawDstArg, obj, deleteSrc = true)
        }
        val rawSrc = rawSrcArg?.let(::resolveAgentReadPath)
        val rawDst = rawDstArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawSrc)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        PathSafetyGuard.check(rawDst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        val safeSrc = rawSrc ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "source is required"))
        val safeDst = rawDst ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "destination is required"))
        allFilesAccessGuard(safeSrc)?.let { return@Tool fmTextPart(it) }
        allFilesAccessGuard(safeDst)?.let { return@Tool fmTextPart(it) }
        val src = File(safeSrc)
        val dst = File(safeDst)
        if (!src.existsNoFollow()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Source does not exist: $safeSrc"))
        val overwrite = obj.optBoolean("overwrite") ?: false
        if (dst.existsNoFollow() && !overwrite) {
            return@Tool fmTextPart(fmErrEnvelope("destination_exists", "Destination already exists. Pass overwrite=true to replace it."))
        }
        moveLocalFile(src, dst, rawSrc)?.let { return@Tool it }
        fmTextPart(buildJsonObject {
            put("success", true)
            put("from", src.absolutePath)
            put("to", dst.absolutePath)
        }.toString())
    },
)

// ---------- copy_file ----------

fun copyFileTool(): Tool = Tool(
    name = "copy_file",
    description = """
        Copy a file or directory to a new location. overwrite defaults false.
        Returns {success, from, to, bytes_copied}.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("src", buildJsonObject {
                    put("type", "string")
                    put("description", "Source path (file or directory)")
                })
                put("dst", buildJsonObject {
                    put("type", "string")
                    put("description", "Destination path; must not exist unless overwrite=true")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace an existing destination; defaults to false")
                })
            },
            required = listOf("src", "dst"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawSrcArg = obj.optString("src")
        val rawDstArg = obj.optString("dst")
        if (ContentUriSafetyGuard.isContentUri(rawSrcArg) || ContentUriSafetyGuard.isContentUri(rawDstArg)) {
            return@Tool moveOrCopyContent(fmContext(), rawSrcArg, rawDstArg, obj, deleteSrc = false)
        }
        val rawSrc = rawSrcArg?.let(::resolveAgentReadPath)
        val rawDst = rawDstArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawSrc)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        PathSafetyGuard.check(rawDst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        val safeSrc = rawSrc ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "source is required"))
        val safeDst = rawDst ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "destination is required"))
        allFilesAccessGuard(safeSrc)?.let { return@Tool fmTextPart(it) }
        allFilesAccessGuard(safeDst)?.let { return@Tool fmTextPart(it) }
        val src = File(safeSrc)
        val dst = File(safeDst)
        if (!src.existsNoFollow()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Source does not exist: $safeSrc"))
        val overwrite = obj.optBoolean("overwrite") ?: false
        if (dst.existsNoFollow() && !overwrite) {
            return@Tool fmTextPart(fmErrEnvelope("destination_exists", "Destination already exists. Pass overwrite=true to replace it."))
        }
        var bytesCopied = 0L
        try {
            dst.parentFile?.mkdirs()
            bytesCopied = copyTreeNoFollow(src, dst, overwrite = overwrite)
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
        }
        fmTextPart(buildJsonObject {
            put("success", true)
            put("from", src.absolutePath)
            put("to", dst.absolutePath)
            put("bytes_copied", bytesCopied)
        }.toString())
    },
)

// ---------- create_directory ----------

fun createDirectoryTool(): Tool = Tool(
    name = "create_directory",
    description = """
        Create a directory (and any intermediate directories, like mkdir -p).
        Returns {success, path, created} where created=false if it already existed.
        For a content:// parent tree, pass the parent tree URI as path and the new
        directory name as name.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "New directory name to create under a content:// parent tree")
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val rawArg = input.jsonObjectOrNull?.optString("path")
        if (rawArg != null && ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool createDirectoryContent(fmContext(), rawArg, (input.jsonObjectOrNull ?: JsonObject(emptyMap())))
        }
        val rawPath = rawArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val safePath = rawPath ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "path is required"))
        allFilesAccessGuard(safePath)?.let { return@Tool fmTextPart(it) }
        val dir = File(safePath)
        val alreadyExisted = dir.exists()
        try {
            val ok = dir.mkdirs()
            // mkdirs() returns false both when the dir already existed and when creation
            // failed; only the latter (path still isn't a directory) is an error.
            if (!ok && !dir.isDirectory) {
                return@Tool fmTextPart(fmErrEnvelope("mkdir_failed", "Failed to create directory: $rawPath"))
            }
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        }
        fmTextPart(buildJsonObject {
            put("success", true)
            put("path", dir.absolutePath)
            put("created", !alreadyExisted)
        }.toString())
    },
)

// ---------- file_info ----------

/** file_info 的文本嗅探/行数统计上限（与 write_text_file 编辑模式上限一致）。 */
private const val FILE_INFO_SNIFF_MAX_BYTES = 2L * 1024 * 1024

/** [sniffTextFile] 的结果：是否文本、行数（仅文本）、能否用 write_text_file 编辑模式。 */
private data class TextSniff(val isText: Boolean, val lineCount: Int?, val editable: Boolean)

/**
 * 文本嗅探 + 行数 + 编辑模式可用性，有界到 [FILE_INFO_SNIFF_MAX_BYTES]，
 * 大二进制 stat 不因此变慢。抽成独立函数是为了把 fileInfoTool 的圈复杂度压回阈值内。
 * 不可嗅探（目录 / 空 / 过大 / 读失败）返回 null。
 */
private fun sniffTextFile(file: File): TextSniff? {
    if (file.isDirectory || file.length() <= 0 || file.length() > FILE_INFO_SNIFF_MAX_BYTES) return null
    val bytes = try {
        file.inputStream().use { readUpTo(it, FILE_INFO_SNIFF_MAX_BYTES.toInt()) }
    } catch (_: Exception) {
        return null
    }
    if (bytes.isEmpty()) return null
    val sample = bytes.take(minOf(512, bytes.size))
    val isText = countNonPrintable(sample).toDouble() / sample.size <= 0.15
    return TextSniff(
        isText = isText,
        lineCount = if (isText) bytes.count { it == '\n'.code.toByte() } + 1 else null,
        editable = isText && file.length() <= FILE_INFO_SNIFF_MAX_BYTES,
    )
}


fun fileInfoTool(): Tool = Tool(
    name = "file_info",
    description = """
        Stat a single path. include_hash=true computes SHA-256 (slow for large files).
        Returns {path, exists, size_bytes?, modified_at_ms?, is_directory?, mime?, sha256?};
        for regular files up to 2 MiB it also reports is_text / line_count / editable
        (editable = write_text_file edit mode can target it: text + <=2 MiB).
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("include_hash", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Compute SHA-256 of the file (slow for large files); defaults to false")
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawArg = obj.optString("path")
        if (rawArg != null && ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool fileInfoContent(fmContext(), rawArg, obj)
        }
        val rawPath = rawArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val safePath = rawPath ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "path is required"))
        allFilesAccessGuard(safePath)?.let { return@Tool fmTextPart(it) }
        val file = File(safePath)
        if (!file.exists()) {
            return@Tool fmTextPart(buildJsonObject {
                put("path", rawPath)
                put("exists", false)
            }.toString())
        }
        val includeHash = obj.optBoolean("include_hash") ?: false
        fmTextPart(buildJsonObject {
            put("path", file.absolutePath)
            put("exists", true)
            put("size_bytes", file.length())
            put("modified_at_ms", file.lastModified())
            put("is_directory", file.isDirectory)
            mimeFromExtension(file.name)?.let { put("mime", it) }
            sniffTextFile(file)?.let { sniff ->
                put("is_text", sniff.isText)
                sniff.lineCount?.let { put("line_count", it) }
                put("editable", sniff.editable)
            }
            if (includeHash && !file.isDirectory) {
                val sha256 = try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { s ->
                        val buf = ByteArray(8192)
                        var n: Int
                        while (s.read(buf).also { n = it } >= 0) digest.update(buf, 0, n)
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                } catch (_: Exception) { null }
                sha256?.let { put("sha256", it) }
            }
        }.toString())
    },
)

// ---------- find_files ----------

private const val FIND_VISIT_CAP = 10_000

/** 递归深度上限：防止深目录树或循环软链把递归推上万层而栈溢出。 */
private const val FIND_MAX_DEPTH = 64

fun findFilesTool(): Tool = Tool(
    name = "find_files",
    description = """
        Search for files by name substring or glob under a root directory.
        query is matched against the filename (not the full path). recursive defaults true.
        limit caps results (default 50, max 500). Visits at most 10,000 entries to avoid OOM.
        Returns same shape as list_files.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("root", buildJsonObject {
                    put("type", "string")
                    put("description", "Directory to search under")
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Filename substring or glob; matched against the file name only, not the full path")
                })
                put("recursive", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Search subdirectories too; defaults to true")
                })
                put("limit", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", 500)
                })
            },
            required = listOf("root", "query"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val rawRootArg = obj.optString("root")
        if (rawRootArg != null && ContentUriSafetyGuard.isContentUri(rawRootArg)) {
            return@Tool findFilesContent(fmContext(), rawRootArg, obj)
        }
        val rawRoot = rawRootArg?.let(::resolveAgentReadPath)
        PathSafetyGuard.check(rawRoot)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val safeRoot = rawRoot ?: return@Tool fmTextPart(fmErrEnvelope("invalid_path", "root is required"))
        allFilesAccessGuard(safeRoot)?.let { return@Tool fmTextPart(it) }
        val rootDir = File(safeRoot)
        if (!rootDir.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Root does not exist: $rawRoot"))
        if (!rootDir.isDirectory) return@Tool fmTextPart(fmErrEnvelope("not_a_directory", "Root is not a directory."))

        val query = obj.optString("query")
            ?: return@Tool fmTextPart(fmErrEnvelope("missing_query", "query is required"))
        val recursive = obj.optBoolean("recursive") ?: true
        val limit = (obj.optInt("limit") ?: 50).coerceIn(1, 500)

        // Determine match mode: if query contains glob chars, use glob; otherwise substring
        val isGlob = query.contains('*') || query.contains('?')
        val patternRegex = if (isGlob) globToRegex(query) else null

        val collected = mutableListOf<File>()
        var visited = 0
        var truncated = false

        val seenDirs = HashSet<String>()
        fun walk(d: File, depth: Int) {
            // 深度上限防深目录树；软链照旧跟进（用户会把 /sdcard/… 软链进工作区让 AI 处理），
            // 环和重复用 canonical 路径去重，不靠“不跟软链”这种会砍功能的手段。
            if (depth > FIND_MAX_DEPTH) {
                truncated = true
                return
            }
            val canonical = try { d.canonicalPath } catch (_: Exception) { null }
            if (canonical != null && !seenDirs.add(canonical)) return
            val entries = try { d.listFiles() ?: emptyArray() } catch (_: SecurityException) { emptyArray() }
            for (f in entries) {
                if (visited >= FIND_VISIT_CAP || collected.size >= limit) {
                    truncated = true
                    return
                }
                visited++
                val matches = if (patternRegex != null) patternRegex.matches(f.name)
                              else f.name.contains(query, ignoreCase = true)
                if (matches) collected.add(f)
                if (recursive && f.isDirectory) walk(f, depth + 1)
            }
        }
        walk(rootDir, 0)

        fmTextPart(buildJsonObject {
            put("files", buildJsonArray { collected.forEach { add(fileEntryJson(it)) } })
            put("truncated", truncated)
        }.toString())
    },
)
