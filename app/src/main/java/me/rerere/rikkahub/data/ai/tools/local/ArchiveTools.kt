@file:Suppress("TooManyFunctions")

package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.log.AppLog

/** Like runCatching, but coroutine cancellation always remains observable. */
internal inline fun <T> runArchiveOperation(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }

private fun arcErr(code: String, vararg extra: Pair<String, Any>) =
    arcErr(code, extra.toList())

private fun arcErr(code: String, extra: List<Pair<String, Any>>) =
    listOf(
        UIMessagePart.Text(
            me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
                error = code,
                message = extra.firstOrNull { it.first == "detail" }?.second?.toString()
                    ?: me.rerere.rikkahub.data.ai.tools.ToolErrors.messageFor(code),
                extra = me.rerere.rikkahub.data.ai.tools.ToolErrors.extraOf(
                    extra.filter { it.first != "detail" },
                ),
            ).toString()
        )
    )

// ---------- extraction ceilings (zip-bomb defence) ----------

/** Abort an unzip once total extracted size crosses this. 2 GiB. */
private const val UNZIP_MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

/** Abort an unzip once entry count crosses this. */
private const val UNZIP_MAX_ENTRIES = 100_000

/** Skip any single entry whose declared (central-directory) size exceeds this. 1 GiB. */
private const val UNZIP_MAX_ENTRY_BYTES = 1L * 1024 * 1024 * 1024

/**
 * Cap on bytes the entry-name charset probe inflates while skipping entry
 * data. The probe only needs names, but a forward stream cannot reach the
 * next name without inflating the current entry, so without a cap a crafted
 * archive makes the probe inflate everything before the extraction ceilings
 * above ever run. Past the cap the probe stops and decides from the names
 * seen so far; a malformed name beyond it may decode wrong, while the real
 * pass still enforces its own ceilings. 64 MiB.
 */
private const val CHARSET_PROBE_MAX_DRAIN_BYTES = 64L * 1024 * 1024

// ---------- path-safety guard ----------

/**
 * Guard a single archive path argument the same way the file-manager tools do: content://
 * URIs go through [ContentUriSafetyGuard] (structural; SAF grant is the real gate), every
 * other path is `~`-expanded then run through [PathSafetyGuard] on its file:// -stripped
 * form. Returns null when safe, otherwise an [arcErr] envelope to return verbatim.
 */
private fun guardArchivePath(raw: String): List<UIMessagePart>? {
    if (isContent(raw)) {
        ContentUriSafetyGuard.check(raw)?.let { return arcErr(it.code, "detail" to it.detail) }
        return null
    }
    PathSafetyGuard.check(normalizeArchivePath(raw))?.let {
        return arcErr(it.code, "detail" to it.detail)
    }
    return null
}

/**
 * All-files-access gate for one archive path argument, mirroring the
 * file-manager tools: without the permission, shared-storage sources
 * enumerate as empty (an archive tool would then report success on a
 * near-empty result) and shared-storage destinations fail without guidance.
 * content:// paths skip it; the SAF grant is their gate. Returns null when
 * access is OK, otherwise the permission_denied envelope to return verbatim.
 */
private fun allFilesGuardArchivePath(raw: String): List<UIMessagePart>? {
    if (isContent(raw)) return null
    return allFilesAccessGuard(stripFileUriPrefix(raw))
        ?.let { listOf(UIMessagePart.Text(it)) }
}

/** Path-safety plus all-files-access gate for a source/destination pair. */
private fun guardArchivePair(source: String, destDir: String): List<UIMessagePart>? {
    for (p in listOf(source, destDir)) {
        guardArchivePath(p)?.let { return it }
        allFilesGuardArchivePath(p)?.let { return it }
    }
    return null
}

/**
 * The one path normalization for archive arguments: content:// passes through,
 * everything else goes through [resolveAgentReadPath] (file:// stripped, `~`
 * expanded, /upload//tool_outputs//skills aliases resolved, "/./" collapsed) —
 * the same form the file-manager tools use.
 */
internal fun normalizeArchivePath(raw: String): String =
    if (isContent(raw)) raw.trim() else resolveAgentReadPath(raw)

// ---------- URI abstraction (file:// or content://) ----------

/** True for an LLM-supplied path that points to a content:// URI. */
private fun isContent(raw: String) = raw.startsWith("content://")

/** Open an input stream for either a file:// path or a content:// URI. */
private fun openIn(context: Context, raw: String): InputStream? = if (isContent(raw)) {
    runArchiveOperation { ContentUriResolver.openInput(context, raw) }.getOrNull()
} else {
    val f = File(stripFileUriPrefix(raw))
    if (f.exists() && f.isFile) runArchiveOperation { f.inputStream() }.getOrNull() else null
}

/** Open an output stream for either a file:// path or a content:// URI. */
private fun openOut(context: Context, raw: String): OutputStream? = if (isContent(raw)) {
    runArchiveOperation { ContentUriResolver.openOutput(context, raw) }.getOrNull()
} else {
    val f = File(stripFileUriPrefix(raw))
    runArchiveOperation { f.parentFile?.mkdirs(); f.outputStream() }.getOrNull()
}

/** A single concrete file to be added to an archive: its entry name + a stream opener. */
internal data class ArchiveSource(val entryName: String, val open: () -> InputStream?)

/** Recursively collect file sources from a file:// path (file or directory), excluding [excludeCanonical]. */
private fun collectFileSources(raw: String, baseDir: String?, excludeCanonical: String? = null): List<ArchiveSource> {
    val root = File(stripFileUriPrefix(raw))
    if (!root.exists()) return emptyList()
    val base = baseDir?.let { File(stripFileUriPrefix(it)) }
    fun nameOf(f: File): String = when {
        base != null -> f.relativeToOrNull(base)?.path
            ?.takeUnless { it == ".." || it.startsWith(".." + File.separator) } ?: f.name
        root.isDirectory -> "${root.name}/${f.relativeTo(root).path}"
        else -> f.name
    }
    return if (root.isFile) {
        if (excludeCanonical != null && runArchiveOperation { root.canonicalPath }.getOrNull() == excludeCanonical) {
            emptyList()
        } else {
            listOf(ArchiveSource(nameOf(root)) { runArchiveOperation { root.inputStream() }.getOrNull() })
        }
    } else {
        root.walkTopDown().maxDepth(64)
            .onEnter { dir -> dir == root || !Files.isSymbolicLink(dir.toPath()) }
            .filter { f ->
                f.isFile && !Files.isSymbolicLink(f.toPath()) &&
                    (excludeCanonical == null || runArchiveOperation { f.canonicalPath }.getOrNull() != excludeCanonical)
            }.map { f ->
            ArchiveSource(nameOf(f)) { runArchiveOperation { f.inputStream() }.getOrNull() }
        }.toList()
    }
}

/** Recursively collect file sources from a content:// tree (or single file). */
private fun collectContentSources(context: Context, raw: String): List<ArchiveSource> {
    val doc = ContentUriResolver.resolve(context, raw) ?: return emptyList()
    val out = mutableListOf<ArchiveSource>()
    fun walk(d: DocumentFile, prefix: String) {
        if (d.isFile) {
            val name = if (prefix.isEmpty()) (d.name ?: "file") else "$prefix/${d.name}"
            val uri = d.uri.toString()
            out.add(ArchiveSource(name) {
                runArchiveOperation { ContentUriResolver.openInput(context, uri) }.getOrNull()
            })
        } else if (d.isDirectory) {
            val childPrefix = if (prefix.isEmpty()) (d.name ?: "") else "$prefix/${d.name}"
            d.listFiles().forEach { walk(it, childPrefix) }
        }
    }
    walk(doc, "")
    return out
}

// ---------- zip_files ----------

/** Counts bytes actually written to the archive stream (compressed size). */
private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
    var count = 0L
        private set

    override fun write(b: Int) {
        delegate.write(b)
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        delegate.write(b, off, len)
        count += len
    }

    override fun flush() = delegate.flush()
    override fun close() = delegate.close()
}

/** A zip source that could not be opened mid-write; carries its entry name. */
internal class ZipSourceException(val entryName: String) :
    java.io.IOException("source unreadable: $entryName")

/** Write one already-opened source stream as the [uniqueName] entry of [zos]. */
private fun writeSingleZipEntry(zos: ZipOutputStream, uniqueName: String, ins: InputStream) {
    zos.putNextEntry(ZipEntry(uniqueName))
    ins.use { input ->
        val buf = ByteArray(8192)
        var read: Int
        while (input.read(buf).also { read = it } >= 0) {
            zos.write(buf, 0, read)
        }
    }
    zos.closeEntry()
}

/**
 * Stream [sources] into [out] as a zip. Returns (entryCount, archiveBytes).
 * Throws [ZipSourceException] when a source cannot be opened; the caller owns
 * [out] and decides what a partial archive means for its destination.
 */
internal fun writeZipEntries(
    sources: List<ArchiveSource>,
    out: OutputStream,
    level: Int,
): Pair<Int, Long> {
    val counting = CountingOutputStream(out)
    var entryCount = 0
    ZipOutputStream(counting).use { zos ->
        zos.setLevel(level)
        // Zip64 by default so the 65535-entry zip32 ceiling lifts to ~4 billion.
        runArchiveOperation { zos.setMethod(ZipOutputStream.DEFLATED) }
        val seen = HashSet<String>()
        for (s in sources) {
            var name = s.entryName.replace('\\', '/').trimStart('/')
            if (name.isEmpty()) name = "entry_$entryCount"
            // De-dupe collisions so the archive stays valid.
            var unique = name
            var n = 1
            while (!seen.add(unique)) {
                unique = "$name.$n"; n++
            }
            val ins = s.open() ?: throw ZipSourceException(name)
            writeSingleZipEntry(zos, unique, ins)
            entryCount++
        }
    }
    return entryCount to counting.count
}

/** Outcome of writing a zip to a file destination. */
internal data class ZipWriteResult(
    val entryCount: Int = 0,
    val bytesWritten: Long = 0,
    val errorCode: String? = null,
    val detail: String? = null,
    val residual: String? = null,
)

/**
 * Swap [temp] into [dest]'s place. An existing destination is first renamed
 * to a backup and only dropped once the new archive lands; a failed swap
 * restores it. Returns an error detail, or null on success. [rename] is
 * injectable so the failure branches are unit-testable.
 */
internal fun replaceFileAtomically(
    temp: File,
    dest: File,
    rename: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
): String? {
    if (!dest.exists()) {
        return if (rename(temp, dest)) null else "could not place archive at ${dest.absolutePath}"
    }
    val parent = dest.parentFile ?: return "destination has no parent directory"
    val backup = File(parent, ".${dest.name}.rkzip-old-${java.util.UUID.randomUUID()}")
    if (!rename(dest, backup)) {
        return "could not move the existing destination aside: ${dest.absolutePath}"
    }
    if (rename(temp, dest)) {
        if (!backup.delete()) {
            return "archive written, but the old destination backup could not be removed: " +
                backup.absolutePath
        }
        return null
    }
    val restored = rename(backup, dest)
    return if (restored) {
        "could not place archive at ${dest.absolutePath}; original restored"
    } else {
        "could not place archive at ${dest.absolutePath} and the original could not be " +
            "restored; it is kept at ${backup.absolutePath}"
    }
}

/**
 * Write a zip to a file [dest] via a temp sibling + atomic rename: a failed
 * write never truncates or destroys an existing archive and leaves no
 * half-written file under the destination name. A temp file that cannot be
 * cleaned up is reported as [ZipWriteResult.residual], never silent.
 */
internal fun zipToFileDestination(
    sources: List<ArchiveSource>,
    dest: File,
    overwrite: Boolean,
    level: Int,
    rename: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
): ZipWriteResult {
    if (dest.exists() && !overwrite) {
        return ZipWriteResult(
            errorCode = "destination_exists",
            detail = "Destination already exists. Pass overwrite=true to replace it.",
        )
    }
    val parent = dest.parentFile
        ?: return ZipWriteResult(errorCode = "destination_unwritable", detail = "no parent directory")
    parent.mkdirs()
    val temp = File(parent, ".${dest.name}.rkzip-${java.util.UUID.randomUUID()}")
    val written = try {
        val out = Files.newOutputStream(
            temp.toPath(),
            java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE,
        )
        out.use { writeZipEntries(sources, it, level) }
    } catch (e: ZipSourceException) {
        return ZipWriteResult(
            errorCode = "source_unreadable",
            detail = e.entryName,
            residual = temp.takeIf { !it.delete() && it.exists() }?.absolutePath,
        )
    } catch (e: CancellationException) {
        temp.delete()
        throw e
    } catch (e: Throwable) {
        return ZipWriteResult(
            errorCode = "zip_failed",
            detail = e.message ?: e::class.simpleName ?: "unknown",
            residual = temp.takeIf { !it.delete() && it.exists() }?.absolutePath,
        )
    }
    val swapError = replaceFileAtomically(temp, dest, rename)
    if (swapError != null) {
        val tempLeft = temp.exists() && !temp.delete()
        return ZipWriteResult(
            entryCount = written.first,
            bytesWritten = written.second,
            errorCode = "zip_failed",
            detail = swapError,
            residual = if (tempLeft) temp.absolutePath else null,
        )
    }
    return ZipWriteResult(entryCount = written.first, bytesWritten = written.second)
}

/**
 * Stream a zip straight to a content:// [destination]: no temp+rename through a
 * generic provider, so a mid-write failure may leave a partial archive and
 * says so instead of pretending the destination is untouched.
 */
private fun zipToContentDestination(
    context: Context,
    destination: String,
    archiveSources: List<ArchiveSource>,
    level: Int,
): List<UIMessagePart> {
    val out = openOut(context, destination)
        ?: return arcErr("destination_unwritable")
    return try {
        val (entryCount, bytesWritten) = out.use { writeZipEntries(archiveSources, it, level) }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("bytes_written", bytesWritten)
            put("entry_count", entryCount)
        }.toString()))
    } catch (e: ZipSourceException) {
        arcErr(
            "source_unreadable",
            "path" to e.entryName,
            "residual" to "destination may contain a partially written archive: $destination",
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        arcErr(
            "zip_failed",
            "detail" to (e.message ?: e::class.simpleName ?: "unknown"),
            "residual" to "destination may contain a partially written archive: $destination",
        )
    }
}

fun zipFilesTool(context: Context): Tool = Tool(
    name = "zip_files",
    description = """
        Create a .zip archive from a list of files and/or directories. sources and
        destination accept file:// and content:// (USB / SD / Downloads / cloud via SAF
        grant) URIs. overwrite defaults false (an existing destination is refused);
        file destinations are written via a temp file and atomically renamed, so a
        failed zip never destroys the previous archive. compression_level 0-9
        (default 6). Returns {success, bytes_written, entry_count}.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("sources", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Files and/or directories to archive (absolute paths or content:// URIs); directories are included recursively")
                })
                put("destination", buildJsonObject {
                    put("type", "string")
                    put("description", "Target .zip path (created; parent dir must exist)")
                })
                put("base_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional: entries are stored relative to this prefix; omit to store names as given")
                })
                put("compression_level", buildJsonObject {
                    put("type", "integer"); put("minimum", 0); put("maximum", 9)
                    put("description", "Deflate level 0 (store) to 9 (best); defaults to 6")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace an existing destination archive; defaults to false")
                })
            },
            required = listOf("sources", "destination"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val sourceEntries = parsePathListEntries(obj["sources"])
            ?: return@Tool arcErr("invalid_argument", "detail" to "sources must be an array of path strings")
        sourceEntries.firstOrNull { it.path == null }?.let {
            return@Tool arcErr(
                "invalid_argument",
                "detail" to "sources entries must be non-blank path strings, got: ${it.invalidLabel}",
            )
        }
        val sources = sourceEntries.mapNotNull { it.path }.map(::normalizeArchivePath)
        if (sources.isEmpty()) return@Tool arcErr("invalid_argument", "detail" to "sources is required")
        val destination = (obj.optString("destination")
            ?: return@Tool arcErr("invalid_argument", "detail" to "destination is required")).let(::normalizeArchivePath)
        val baseDir = obj.optString("base_dir")?.let(::normalizeArchivePath)
        val level = (obj.optInt("compression_level") ?: 6).coerceIn(0, 9)
        val overwrite = obj.optBoolean("overwrite") ?: false

        // Path-safety: every source and the destination must clear the guard before any
        // stream is opened (file:// → PathSafetyGuard, content:// → ContentUriSafetyGuard).
        for (src in sources) guardArchivePath(src)?.let { return@Tool it }
        guardArchivePath(destination)?.let { return@Tool it }
        baseDir?.let { guardArchivePath(it)?.let { err -> return@Tool err } }

        // All-files-access gate before collecting anything: without it a
        // shared-storage source enumerates as empty and the zip would
        // report success on a near-empty archive. base_dir only shapes
        // entry names, so it is not gated here.
        for (src in sources) allFilesGuardArchivePath(src)?.let { return@Tool it }
        allFilesGuardArchivePath(destination)?.let { return@Tool it }

        // Refuse an existing destination up front (overwrite=false) instead of
        // truncating it and discovering the problem halfway through the write.
        if (!overwrite) {
            val destExists = if (isContent(destination)) {
                ContentUriResolver.resolve(context, destination)?.exists() == true
            } else {
                File(stripFileUriPrefix(destination)).exists()
            }
            if (destExists) {
                return@Tool arcErr(
                    "destination_exists",
                    "detail" to "Destination already exists. Pass overwrite=true to replace it.",
                )
            }
        }

        val destCanonical = if (isContent(destination)) {
            null
        } else {
            runArchiveOperation { File(stripFileUriPrefix(destination)).canonicalPath }.getOrNull()
        }
        val archiveSources = mutableListOf<ArchiveSource>()
        for (src in sources) {
            val collected = if (isContent(src)) {
                collectContentSources(context, src)
            } else {
                collectFileSources(src, baseDir, destCanonical)
            }
            if (collected.isEmpty()) return@Tool arcErr("source_unreadable", "path" to src)
            archiveSources.addAll(collected)
        }

        if (!isContent(destination)) {
            val result = zipToFileDestination(
                archiveSources, File(stripFileUriPrefix(destination)), overwrite, level,
            )
            return@Tool if (result.errorCode == null) {
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("success", true)
                    put("bytes_written", result.bytesWritten)
                    put("entry_count", result.entryCount)
                }.toString()))
            } else {
                arcErr(result.errorCode, listOfNotNull(
                    "detail" to (result.detail ?: result.errorCode),
                    result.residual?.let { "residual" to it },
                ))
            }
        }

        return@Tool zipToContentDestination(context, destination, archiveSources, level)
    },
)
// ---------- unzip_file ----------

/**
 * Path-traversal check for a zip entry name against a canonical destination root. Shared
 * with the unit test. Returns true when the entry would escape the destination.
 */
internal fun isUnsafeZipEntry(entryName: String): Boolean {
    val normalized = entryName.replace('\\', '/')
    return normalized.startsWith("/") ||
        normalized == ".." ||
        normalized.startsWith("../") ||
        normalized.contains("/../") ||
        normalized.endsWith("/..") ||
        normalized.matches(Regex("^[A-Za-z]:.*"))
}

/**
 * True when [target] stays inside [root] by path components and no existing
 * component of the entry path below the root is a symbolic link. A string
 * prefix test is not enough: a sibling such as `dest-escape` starts with the
 * text `dest` without being inside it, and a pre-existing link inside the
 * destination would redirect the write outside it.
 */
internal fun isZipTargetConfined(root: File, target: File, entryName: String): Boolean {
    val canonicalRoot = root.canonicalFile.toPath()
    val canonicalTarget = target.canonicalFile.toPath()
    if (canonicalTarget == canonicalRoot || !canonicalTarget.startsWith(canonicalRoot)) {
        return false
    }
    var component = canonicalRoot
    for (part in entryName.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }) {
        component = component.resolve(part)
        if (Files.isSymbolicLink(component)) return false
    }
    return true
}

// ---------- entry-name charset detection (#66: Chinese Windows zips mojibake) ----------

/** What zip tools on Chinese Windows write raw entry-name bytes as, without setting the
 *  UTF-8 general-purpose flag (bit 11). See [detectZipStreamEntryNameCharset]. */
private val GBK_CHARSET: Charset = Charset.forName("GBK")

/**
 * True when [name] shows the JDK zip coder's "substituted" failure mode for a malformed
 * (non-UTF-8) entry name: U+FFFD in place of the undecodable bytes, rather than throwing. See
 * [detectZipStreamEntryNameCharset] / [detectZipFileEntryNameCharset] for the other failure
 * modes those callers catch instead.
 */
internal fun isMalformedZipEntryName(name: String): Boolean = name.contains('\uFFFD')

/**
 * Decide which charset to decode a zip's entry names with, for the streaming
 * ([ZipInputStream]) read path used by [unzipFileTool] and [listZipContentsTool]'s content://
 * branch. Reads names with UTF-8 first -- correct both for ordinary UTF-8 archives and for
 * any entry with the UTF-8 general-purpose flag set, which the JDK zip coder honours per
 * entry regardless of the charset argument here. If a name comes back malformed, retries with
 * GBK: zip tools on Chinese Windows write raw GBK bytes without setting that flag. GBK is not
 * used unconditionally, because Info-ZIP on Linux commonly writes real UTF-8 names *without*
 * setting the flag either, and those would become mojibake if decoded as GBK instead.
 *
 * "Malformed" is checked three ways, because the JDK zip coder's behavior for an invalid name
 * has varied across versions and code paths: it may substitute U+FFFD (see
 * [isMalformedZipEntryName]), throw [IllegalArgumentException], or -- confirmed empirically by
 * the GBK fixture test on the JDK this project builds with -- throw [java.util.zip.ZipException]
 * ("invalid LOC header (bad entry name)"). A [java.util.zip.ZipException] here is not
 * necessarily a charset problem (it also covers genuine corruption), but that is harmless:
 * mis-guessing GBK for a truly corrupt archive just means the real pass below hits the same
 * exception again and reports `invalid_zip` exactly as it did before this change.
 *
 * [openStream] must return a fresh, unconsumed stream on every call: this reads entry
 * names until one is malformed or a probe ceiling is hit, and never attempts to reset or
 * reuse the stream afterwards. Skipping an entry's data means inflating it, so the skip
 * is bounded instead of an unbounded [ZipInputStream.closeEntry]: a declared size past
 * the remaining probe budget stops the probe before any of that entry is inflated, the
 * actual drain is counted against [CHARSET_PROBE_MAX_DRAIN_BYTES] in case the declared
 * size lies, and the entry count is capped at [UNZIP_MAX_ENTRIES]. A malformed name
 * decides the answer at once; the rest of the archive is not read.
 */
private fun detectZipStreamEntryNameCharset(openStream: () -> InputStream?): Charset {
    val ins = openStream() ?: return Charsets.UTF_8
    val malformed = try {
        ZipInputStream(BufferedInputStream(ins), Charsets.UTF_8).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            var scanned = 0
            var budget = CHARSET_PROBE_MAX_DRAIN_BYTES
            val drain = ByteArray(8192)
            while (entry != null) {
                if (isMalformedZipEntryName(entry.name)) return GBK_CHARSET
                scanned++
                if (scanned > UNZIP_MAX_ENTRIES) break
                // Declared size first: -1 means unknown and falls through to
                // the counted drain below.
                if (entry.size > budget) break
                var exhausted = false
                while (true) {
                    val read = zis.read(drain)
                    if (read < 0) break
                    budget -= read
                    if (budget < 0) {
                        exhausted = true
                        break
                    }
                }
                if (exhausted) break
                zis.closeEntry()
                entry = zis.nextEntry
            }
            false
        }
    } catch (e: IllegalArgumentException) {
        true
    } catch (e: java.util.zip.ZipException) {
        true
    }
    return if (malformed) GBK_CHARSET else Charsets.UTF_8
}

/** Same decision as [detectZipStreamEntryNameCharset], for the central-directory
 *  ([java.util.zip.ZipFile]) read path used by [listZipContentsTool]'s file:// branch. */
private fun detectZipFileEntryNameCharset(file: File): Charset {
    val malformed = try {
        java.util.zip.ZipFile(file, Charsets.UTF_8).use { zf ->
            zf.entries().asSequence().any { isMalformedZipEntryName(it.name) }
        }
    } catch (e: IllegalArgumentException) {
        true
    } catch (e: java.util.zip.ZipException) {
        true
    }
    return if (malformed) GBK_CHARSET else Charsets.UTF_8
}

fun unzipFileTool(context: Context): Tool = unzipFileTool(context, UNZIP_MAX_ENTRIES)

/** Mutable extraction report: what landed, what was skipped, what failed. */
private class UnzipState {
    var extracted = 0
    var entryCount = 0
    val skipped = mutableListOf<String>()
    val failed = mutableListOf<Pair<String, String>>()
    val budget = longArrayOf(UNZIP_MAX_TOTAL_BYTES)
    // Separate ceiling for inflating entry data that is not written out
    // (skipped conflicts, directory entries carrying data), so bytesWritten
    // stays a written-bytes figure while total inflation stays bounded.
    val drainBudget = longArrayOf(UNZIP_MAX_TOTAL_BYTES)
    val bytesWritten: Long get() = UNZIP_MAX_TOTAL_BYTES - budget[0]
}

/** Abort envelope that still reports how much was extracted before stopping. */
private fun unzipAbort(
    code: String,
    state: UnzipState,
    vararg extra: Pair<String, Any>,
): List<UIMessagePart> = arcErr(
    code,
    extra.toList() + listOf(
        "entries_extracted" to state.extracted,
        "bytes_written" to state.bytesWritten,
        "skipped_count" to state.skipped.size,
        "failed_count" to state.failed.size,
    ),
)

@Suppress("CyclomaticComplexMethod") // 原工具逻辑已有此复杂度；测试用成员上限参数改变了 Detekt baseline 的函数签名。
internal fun unzipFileTool(context: Context, maxEntries: Int): Tool = Tool(
    name = "unzip_file",
    description = """
        Extract a .zip archive into a directory. source and destination_dir accept file://
        and content:// URIs. Path-traversal entries (../) are rejected. overwrite defaults
        false: conflicting entries are skipped and reported in skipped, the rest still
        extract. Returns {success, entries_extracted, bytes_written, skipped_count,
        skipped, failed_count, failed}; success is false when any entry failed.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject {
                    put("type", "string")
                    put("description", ".zip path to extract (file or content:// URI)")
                })
                put("destination_dir", buildJsonObject {
                    put("type", "string")
                    put("description", "Directory to extract into (created if missing)")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace existing files; defaults to false (conflicting entries are skipped and reported)")
                })
            },
            required = listOf("source", "destination_dir"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val source = (obj.optString("source")
            ?: return@Tool arcErr("invalid_argument", "detail" to "source is required"))
            .let(::normalizeArchivePath)
        val destDir = (obj.optString("destination_dir")
            ?: return@Tool arcErr("invalid_argument", "detail" to "destination_dir is required"))
            .let(::normalizeArchivePath)
        val overwrite = obj.optBoolean("overwrite") ?: false
        guardArchivePair(source, destDir)?.let { return@Tool it }
        // Validate destination before opening the archive stream so early
        // destination errors never leak an open InputStream/FD.
        val contentDestTree: DocumentFile? = if (isContent(destDir)) {
            ContentUriResolver.resolve(context, destDir)
                ?: return@Tool listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(destDir)))
        } else null
        val fileDestRoot: File? = if (!isContent(destDir)) {
            File(stripFileUriPrefix(destDir)).also {
                if (!it.exists()) it.mkdirs()
                if (!it.isDirectory) return@Tool arcErr("destination_unwritable")
            }
        } else null

        // Cheap probing pass (entry names only) before opening the real extraction stream.
        val entryNameCharset = runArchiveOperation { detectZipStreamEntryNameCharset { openIn(context, source) } }
            .onFailure { if (it is CancellationException) throw it }.getOrDefault(Charsets.UTF_8)
        val ins = openIn(context, source) ?: return@Tool arcErr("invalid_zip")

        val state = UnzipState()
        return@Tool try {
            ZipInputStream(BufferedInputStream(ins), entryNameCharset).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                if (entry == null) return@Tool arcErr("invalid_zip")
                while (entry != null) {
                    val name = entry.name
                    if (isUnsafeZipEntry(name)) {
                        return@Tool unzipAbort("unsafe_zip_entry", state, "entry" to name)
                    }
                    // 目录条目同样计入条目上限：只数文件时，一份只含大量空目录条目的 zip
                    // 能绕过 UNZIP_MAX_ENTRIES（每个目录都会落一个 mkdir）。
                    if (state.entryCount >= maxEntries) {
                        return@Tool unzipAbort(
                            "zip_bomb", state,
                            "detail" to "archive has more than $maxEntries entries",
                        )
                    }
                    state.entryCount++
                    // Declared (central-directory) size sanity check; -1 means unknown
                    // (streamed) and is enforced by the running budget below instead.
                    if (entry.size > UNZIP_MAX_ENTRY_BYTES) {
                        return@Tool unzipAbort(
                            "zip_bomb", state,
                            "entry" to name,
                            "detail" to "declared entry size exceeds $UNZIP_MAX_ENTRY_BYTES bytes",
                        )
                    }
                    extractOneEntry(
                        context, entry, zis, overwrite, fileDestRoot, contentDestTree, state,
                    )?.let { abort -> return@Tool abort }
                    // Drain whatever extraction left unread (skipped conflict,
                    // directory entry carrying data, partial failure) against
                    // the drain ceiling: a bare closeEntry would inflate it
                    // without limit and without debiting any ceiling.
                    copyStreamCapped(zis, null, state.drainBudget)
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("success", state.failed.isEmpty())
                put("entries_extracted", state.extracted)
                put("bytes_written", state.bytesWritten)
                put("skipped_count", state.skipped.size)
                put("skipped", buildJsonArray { state.skipped.take(100).forEach { add(it) } })
                if (state.skipped.size > 100) put("skipped_truncated", true)
                put("failed_count", state.failed.size)
                put("failed", buildJsonArray {
                    state.failed.take(100).forEach { (entryName, error) ->
                        addJsonObject {
                            put("entry", entryName)
                            put("error", error)
                        }
                    }
                })
                if (state.failed.size > 100) put("failed_truncated", true)
            }.toString()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ZipBombException) {
            unzipAbort(
                "zip_bomb", state,
                "detail" to "total extracted size exceeds $UNZIP_MAX_TOTAL_BYTES bytes",
            )
        } catch (e: java.util.zip.ZipException) {
            unzipAbort("invalid_zip", state)
        } catch (e: Throwable) {
            unzipAbort(
                "unzip_failed", state,
                "detail" to (e.message ?: e::class.simpleName ?: "unknown"),
            )
        }
    },
)

/**
 * Extract one entry, recording skipped/failed in [state]. Returns an abort
 * envelope only for confinement violations; conflicts and per-entry write
 * failures never abort the rest of the archive.
 */
private fun extractOneEntry(
    context: Context,
    entry: ZipEntry,
    zis: ZipInputStream,
    overwrite: Boolean,
    fileDestRoot: File?,
    contentDestTree: DocumentFile?,
    state: UnzipState,
): List<UIMessagePart>? {
    val name = entry.name
    if (entry.isDirectory) {
        return extractDirectoryEntry(name, fileDestRoot, contentDestTree, state)
    }
    if (fileDestRoot != null) {
        val target = File(fileDestRoot, name)
        if (!isZipTargetConfined(fileDestRoot, target, name)) {
            return unzipAbort("unsafe_zip_entry", state, "entry" to name)
        }
        if (target.exists() && !overwrite) {
            state.skipped += name
            return null
        }
        val error = extractEntryToFile(target, zis, state.budget)
        if (error == null) state.extracted++ else state.failed += name to error
        return null
    }
    if (contentDestTree != null) {
        val result = writeEntryToTree(context, contentDestTree, name, overwrite, zis, state.budget)
        when {
            result.skipped -> state.skipped += name
            result.error != null -> state.failed += name to result.error
            else -> state.extracted++
        }
    }
    return null
}

private fun extractDirectoryEntry(
    name: String,
    fileDestRoot: File?,
    contentDestTree: DocumentFile?,
    state: UnzipState,
): List<UIMessagePart>? {
    if (fileDestRoot != null) {
        val target = File(fileDestRoot, name)
        if (!isZipTargetConfined(fileDestRoot, target, name)) {
            return unzipAbort("unsafe_zip_entry", state, "entry" to name)
        }
        if (target.exists() && !target.isDirectory) {
            state.failed += name to "destination exists and is not a directory"
        } else if (!target.exists() && !target.mkdirs() && !target.isDirectory) {
            state.failed += name to "could not create directory"
        }
        return null
    }
    if (contentDestTree != null) {
        val parts = name.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        val (_, error) = resolveTreeDirectory(
            contentDestTree, parts,
            findChild = { dir, child -> dir.findFile(child) },
            createDirectory = { dir, child -> dir.createDirectory(child) },
            isDirectory = { it.isDirectory },
        )
        if (error != null) state.failed += name to error
    }
    return null
}

/**
 * Write one entry to a local [target] via a temp sibling + atomic rename, so a
 * failed or interrupted entry never leaves a half-written file (and an
 * overwritten original survives a failed replacement). Error detail or null.
 * [ZipBombException] propagates: the budget abort must stop the whole unzip.
 */
private fun extractEntryToFile(target: File, zis: InputStream, budget: LongArray): String? {
    if (target.isDirectory) return "destination is a directory"
    val parent = target.parentFile ?: return "destination has no parent directory"
    parent.mkdirs()
    val temp = File(parent, ".${target.name}.rkunzip-${java.util.UUID.randomUUID()}")
    try {
        Files.newOutputStream(
            temp.toPath(),
            java.nio.file.StandardOpenOption.CREATE_NEW,
            java.nio.file.StandardOpenOption.WRITE,
        ).use { os -> copyStreamCapped(zis, os, budget) }
    } catch (e: ZipBombException) {
        temp.delete()
        throw e
    } catch (e: CancellationException) {
        temp.delete()
        throw e
    } catch (e: Throwable) {
        val residual = if (temp.exists() && !temp.delete()) {
            "; partial temp file left at ${temp.absolutePath}"
        } else {
            ""
        }
        return (e.message ?: e::class.simpleName ?: "write failed") + residual
    }
    val swapError = replaceFileAtomically(temp, target)
    if (swapError != null) {
        val residual = if (temp.exists() && !temp.delete()) {
            "; temp file left at ${temp.absolutePath}"
        } else {
            ""
        }
        return swapError + residual
    }
    return null
}

/** Thrown when an unzip exceeds [UNZIP_MAX_TOTAL_BYTES] mid-stream (lying declared size). */
private class ZipBombException : Exception()

/**
 * Copy [ins] into [os] (or drain and discard it when [os] is null), debiting
 * [budget]\[0] (remaining total bytes) as it goes. Throws [ZipBombException]
 * the moment the running total would exceed the ceiling, so a deflate bomb
 * with a forged declared size is stopped before it fills storage or burns
 * unbounded inflation time on data nobody writes out.
 */
private fun copyStreamCapped(ins: InputStream, os: OutputStream?, budget: LongArray): Long {
    val buf = ByteArray(8192)
    var total = 0L
    var read: Int
    while (ins.read(buf).also { read = it } >= 0) {
        if (read > budget[0]) throw ZipBombException()
        os?.write(buf, 0, read)
        budget[0] -= read
        total += read
    }
    return total
}

/** Outcome of writing one entry into a content:// tree. */
internal data class TreeEntryResult(
    val bytes: Long? = null,
    val skipped: Boolean = false,
    val error: String? = null,
)

/**
 * Walk/create [parts] as directories under [root]. Returns (directory, null)
 * or (null, error): a component that exists as a file, or a directory the
 * provider refuses to create, is a failure — never a silent success.
 */
internal fun <T> resolveTreeDirectory(
    root: T,
    parts: List<String>,
    findChild: (T, String) -> T?,
    createDirectory: (T, String) -> T?,
    isDirectory: (T) -> Boolean,
): Pair<T?, String?> {
    var dir = root
    for (part in parts) {
        val existing = findChild(dir, part)
        dir = when {
            existing == null -> createDirectory(dir, part)
                ?: return null to "could not create directory: $part"
            isDirectory(existing) -> existing
            else -> return null to "path component is not a directory: $part"
        }
    }
    return dir to null
}

/** Provider operations for [writeEntryToTreeGeneric], injected for testability. */
internal data class TreeOps<T>(
    val findChild: (T, String) -> T?,
    val createDirectory: (T, String) -> T?,
    val isDirectory: (T) -> Boolean,
    val delete: (T) -> Boolean,
    val createFile: (T, String) -> T?,
    val openOutput: (T) -> OutputStream?,
    /** Rename a child within [parent]; required for rollback-safe overwrite. */
    val rename: (parent: T, child: T, newName: String) -> Boolean = { _, _, _ -> false },
)
/** Create a collision-resistant sibling name for a staged or backup document. */
private fun <T> uniqueTreeSiblingName(
    dir: T,
    fileName: String,
    kind: String,
    ops: TreeOps<T>,
): String? {
    repeat(8) {
        val candidate = "$fileName.rikka-$kind-${java.util.UUID.randomUUID()}"
        if (ops.findChild(dir, candidate) == null) return candidate
    }
    return null
}
/**
 * Run a provider/stream operation, cleaning up on the failures it can
 * actually raise (I/O, provider refusal, cancellation via
 * [IllegalStateException], zip-bomb cap) and rethrowing the original.
 * Programming errors are not caught: they propagate without cleanup
 * masking them.
 */
private inline fun <T> treeOpOrCleanup(cleanup: (Throwable) -> Unit, block: () -> T): T =
    try {
        block()
    } catch (failure: java.io.IOException) {
        cleanup(failure)
        throw failure
    } catch (failure: SecurityException) {
        cleanup(failure)
        throw failure
    } catch (failure: IllegalArgumentException) {
        cleanup(failure)
        throw failure
    } catch (failure: IllegalStateException) {
        cleanup(failure)
        throw failure
    } catch (failure: UnsupportedOperationException) {
        cleanup(failure)
        throw failure
    } catch (failure: ZipBombException) {
        cleanup(failure)
        throw failure
    }

/** Best-effort delete during failure cleanup; a refused/failed delete is suppressed onto [failure]. */
private fun <T> deleteTreeNodeOrSuppress(
    failure: Throwable,
    node: T,
    ops: TreeOps<T>,
    message: String,
) {
    var threw = false
    val removed = runCatching { ops.delete(node) }
        .onFailure { cleanupFailure ->
            threw = true
            if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
        }
        .getOrDefault(false)
    // A thrown cleanup failure is already suppressed above; only a plain
    // refusal (false without throwing) needs its own suppressed note.
    if (!removed && !threw) failure.addSuppressed(java.io.IOException(message))
}

/** Best-effort rename during rollback; a refused/failed rename is suppressed onto [failure]. */
private fun <T> renameTreeNodeOrSuppress(
    failure: Throwable,
    dir: T,
    node: T,
    newName: String,
    ops: TreeOps<T>,
    message: String,
) {
    var threw = false
    val renamed = runCatching { ops.rename(dir, node, newName) }
        .onFailure { rollbackFailure ->
            threw = true
            if (rollbackFailure !== failure) failure.addSuppressed(rollbackFailure)
        }
        .getOrDefault(false)
    if (!renamed && !threw) failure.addSuppressed(java.io.IOException(message))
}

/** Open [node] for writing, deleting the partial document if the provider fails. */
private fun <T> openTreeOutputOrDelete(
    node: T,
    ops: TreeOps<T>,
    partialMessage: String,
): OutputStream? = treeOpOrCleanup(
    cleanup = { failure -> deleteTreeNodeOrSuppress(failure, node, ops, partialMessage) },
) { ops.openOutput(node) }

/** Stream [zis] into [node], deleting the partial document on failure. */
private fun <T> copyToTreeNodeOrDelete(
    os: OutputStream,
    zis: InputStream,
    budget: LongArray,
    node: T,
    ops: TreeOps<T>,
    partialMessage: String,
): Long = treeOpOrCleanup(
    cleanup = { failure -> deleteTreeNodeOrSuppress(failure, node, ops, partialMessage) },
) { os.use { copyStreamCapped(zis, it, budget) } }

/** Delete the staged document if it is still present, suppressing cleanup failures. */
private fun <T> deleteStagedIfPresent(
    failure: Throwable,
    dir: T,
    staged: T,
    stagedName: String,
    ops: TreeOps<T>,
) {
    if (runArchiveOperation { ops.findChild(dir, stagedName) }.getOrNull() != null) {
        deleteTreeNodeOrSuppress(
            failure, staged, ops, "could not remove staging file: $stagedName",
        )
    }
}

/** Roll back after moving the existing document aside failed mid-rename. */
private fun <T> rollbackBackupMoveFailure(
    failure: Throwable,
    dir: T,
    fileName: String,
    backupName: String,
    existing: T,
    staged: T,
    stagedName: String,
    ops: TreeOps<T>,
) {
    val originalStillAtName =
        runArchiveOperation { ops.findChild(dir, fileName) }.getOrNull() != null
    if (!originalStillAtName) {
        renameTreeNodeOrSuppress(
            failure, dir, existing, fileName, ops,
            "could not restore previous file from $backupName",
        )
    }
    deleteStagedIfPresent(failure, dir, staged, stagedName, ops)
}

/** Roll back after installing the staged document failed mid-rename. */
private fun <T> rollbackInstallFailure(
    failure: Throwable,
    dir: T,
    fileName: String,
    backupName: String,
    existing: T,
    staged: T,
    stagedName: String,
    ops: TreeOps<T>,
) {
    renameTreeNodeOrSuppress(
        failure, dir, existing, fileName, ops,
        "previous file may remain at $backupName",
    )
    deleteStagedIfPresent(failure, dir, staged, stagedName, ops)
}

/** Write one new document and remove any partial file if the provider fails. */
private fun <T> writeNewTreeEntry(
    dir: T,
    fileName: String,
    created: T,
    zis: InputStream,
    budget: LongArray,
    ops: TreeOps<T>,
): TreeEntryResult {
    val os = openTreeOutputOrDelete(created, ops, "could not remove partial file: $fileName")
    if (os == null) {
        val removed = runArchiveOperation { ops.delete(created) }.getOrDefault(false)
        return TreeEntryResult(
            error = "created $fileName but could not open it for writing" +
                if (removed) "" else "; a partial file may remain",
        )
    }
    return TreeEntryResult(
        bytes = copyToTreeNodeOrDelete(
            os, zis, budget, created, ops, "could not remove partial file: $fileName",
        ),
    )
}
/** Write replacement data beside the old SAF document, then swap with rollback. */
private fun <T> writeStagedTreeEntry(
    dir: T,
    fileName: String,
    existing: T,
    zis: InputStream,
    budget: LongArray,
    ops: TreeOps<T>,
): TreeEntryResult {
    val stagedName = uniqueTreeSiblingName(dir, fileName, "tmp", ops)
        ?: return TreeEntryResult(error = "could not allocate a staging name for $fileName")
    val staged = ops.createFile(dir, stagedName)
        ?: return TreeEntryResult(error = "could not create staging file for $fileName")
    fun discardStaged(message: String): TreeEntryResult {
        val removed = runArchiveOperation { ops.delete(staged) }.getOrDefault(false)
        return TreeEntryResult(
            error = if (removed) message else "$message; temporary file may remain: $stagedName",
        )
    }
    val os = openTreeOutputOrDelete(staged, ops, "could not remove staging file: $stagedName")
        ?: return discardStaged("could not open staging file for $fileName; original preserved")
    val bytes = copyToTreeNodeOrDelete(
        os, zis, budget, staged, ops, "could not remove staging file: $stagedName",
    )
    val backupName = uniqueTreeSiblingName(dir, fileName, "backup", ops)
        ?: return discardStaged("could not allocate a rollback name; original preserved")
    val backupMoved = treeOpOrCleanup(
        cleanup = { failure ->
            rollbackBackupMoveFailure(
                failure, dir, fileName, backupName, existing, staged, stagedName, ops,
            )
        },
    ) { ops.rename(dir, existing, backupName) }
    if (!backupMoved) {
        val originalStillAtName =
            runArchiveOperation { ops.findChild(dir, fileName) }.getOrNull() != null
        val restored = originalStillAtName ||
            runArchiveOperation { ops.rename(dir, existing, fileName) }.getOrDefault(false)
        return discardStaged(
            if (restored) "could not stage the existing file; original preserved"
            else "could not stage the existing file; original remains at $backupName",
        )
    }
    val replacementMoved = treeOpOrCleanup(
        cleanup = { failure ->
            rollbackInstallFailure(
                failure, dir, fileName, backupName, existing, staged, stagedName, ops,
            )
        },
    ) { ops.rename(dir, staged, fileName) }
    if (!replacementMoved) {
        val restored = runArchiveOperation { ops.rename(dir, existing, fileName) }.getOrDefault(false)
        return discardStaged(
            if (restored) "could not install replacement; original restored"
            else "could not install replacement; original remains at $backupName",
        )
    }
    val backupRemoved = runArchiveOperation { ops.delete(existing) }.getOrDefault(false)
    if (!backupRemoved) {
        return TreeEntryResult(error = "replacement installed; previous file remains at $backupName")
    }
    return TreeEntryResult(bytes = bytes)
}
/**
 * Create the nested path [entryName] under a tree and stream [zis] into it.
 * Every provider failure branch (create refused, delete refused, stream
 * unopenable) is reported as [TreeEntryResult.error] instead of being folded
 * into a fake success. A conflict with overwrite=false is
 * [TreeEntryResult.skipped] and [zis] is left for the caller to drain
 * against its drain ceiling before closing the entry.
 */
internal fun <T> writeEntryToTreeGeneric(
    root: T,
    entryName: String,
    overwrite: Boolean,
    zis: InputStream,
    budget: LongArray,
    ops: TreeOps<T>,
): TreeEntryResult {
    val parts = entryName.replace('\\', '/').split('/')
        .filter { it.isNotEmpty() && it != "." }
    if (parts.isEmpty()) return TreeEntryResult(error = "empty entry name")
    val (dir, dirError) = resolveTreeDirectory(
        root, parts.dropLast(1), ops.findChild, ops.createDirectory, ops.isDirectory,
    )
    if (dir == null) return TreeEntryResult(error = dirError ?: "could not create directory")
    val fileName = parts.last()
    val existing = ops.findChild(dir, fileName)
    if (existing != null) {
        if (!overwrite) return TreeEntryResult(skipped = true)
        if (ops.isDirectory(existing)) return TreeEntryResult(error = "destination is a directory")
        return writeStagedTreeEntry(dir, fileName, existing, zis, budget, ops)
    }
    val created = ops.createFile(dir, fileName)
        ?: return TreeEntryResult(error = "could not create file: $fileName")
    return writeNewTreeEntry(dir, fileName, created, zis, budget, ops)
}
/** [writeEntryToTreeGeneric] bound to a real SAF tree. */
private fun writeEntryToTree(
    context: Context,
    tree: DocumentFile,
    entryName: String,
    overwrite: Boolean,
    zis: InputStream,
    budget: LongArray,
): TreeEntryResult = writeEntryToTreeGeneric(
    root = tree,
    entryName = entryName,
    overwrite = overwrite,
    zis = zis,
    budget = budget,
    ops = TreeOps(
        findChild = { dir, name -> dir.findFile(name) },
        createDirectory = { dir, name -> dir.createDirectory(name) },
        isDirectory = { it.isDirectory },
        delete = { it.delete() },
        createFile = { dir, name -> dir.createFile("application/octet-stream", name) },
        openOutput = { doc -> context.contentResolver.openOutputStream(doc.uri) },
        rename = { _, doc, name -> doc.renameTo(name) },
    ),
)
// ---------- list_zip_contents ----------

/** Entry cap for one list_zip_contents response; larger archives report truncated. */
internal const val MAX_LIST_ZIP_ENTRIES = 10_000

/**
 * List a file:// archive via ZipFile, which reads the central directory, so
 * size / compressed_size / crc are exact. Every entry is counted even past
 * [maxEntries], so total_entries stays exact when truncated.
 */
private fun listZipContentsFromFile(source: String, maxEntries: Int): List<UIMessagePart> {
    val f = File(stripFileUriPrefix(source))
    if (!f.exists() || !f.isFile) return arcErr("invalid_zip")
    // Cheap probing pass, see detectZipFileEntryNameCharset. Any failure here
    // (corrupt archive) is deliberately swallowed in favor of UTF-8 — the real
    // read below hits the same error and already reports it correctly.
    val entryNameCharset = runArchiveOperation { detectZipFileEntryNameCharset(f) }
        .onFailure { if (it is CancellationException) throw it }
        .getOrDefault(Charsets.UTF_8)
    var total = 0
    val entries = buildJsonArray {
        java.util.zip.ZipFile(f, entryNameCharset).use { zf ->
            for (e in zf.entries()) {
                total++
                if (total > maxEntries) continue
                addJsonObject {
                    put("name", e.name)
                    put("size", e.size)
                    put("compressed_size", e.compressedSize)
                    put("is_dir", e.isDirectory)
                    put("modified_at_unix_ms", e.time)
                    put("crc32", e.crc)
                }
            }
        }
    }
    return listOf(UIMessagePart.Text(buildJsonObject {
        put("entries", entries)
        put("entry_count", minOf(total, maxEntries))
        put("total_entries", total)
        put("truncated", total > maxEntries)
    }.toString()))
}

/**
 * List a content:// archive from a forward stream: size / crc populate only
 * after an entry's data has been consumed, so each entry is drained first.
 * Past [maxEntries], or once the drained total crosses the extraction
 * ceiling [UNZIP_MAX_TOTAL_BYTES], the scan stops instead of inflating the
 * whole archive just to list it; truncated is set and total_entries is a
 * lower bound in that case.
 */
private fun listZipContentsFromStream(
    context: Context,
    source: String,
    maxEntries: Int,
): List<UIMessagePart> {
    val ins = openIn(context, source) ?: return arcErr("invalid_zip")
    // Cheap probing pass (entry names only, `ins` above is left untouched for the
    // real listing below), see detectZipStreamEntryNameCharset.
    val entryNameCharset = runArchiveOperation {
        detectZipStreamEntryNameCharset { openIn(context, source) }
    }.onFailure { if (it is CancellationException) throw it }
        .getOrDefault(Charsets.UTF_8)
    var total = 0
    var listed = 0
    var truncated = false
    val drainBudget = longArrayOf(UNZIP_MAX_TOTAL_BYTES)
    val entries = buildJsonArray {
        ZipInputStream(BufferedInputStream(ins), entryNameCharset).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            if (entry == null) return arcErr("invalid_zip")
            while (entry != null) {
                val e = entry
                total++
                if (total > maxEntries) {
                    truncated = true
                    break
                }
                try {
                    // Consume to populate metadata, counted against the
                    // extraction ceiling so listing cannot inflate without
                    // limit. An entry cut off by the ceiling is not listed:
                    // its size / crc never populated.
                    copyStreamCapped(zis, null, drainBudget)
                } catch (ex: ZipBombException) {
                    AppLog.w("ArchiveTools", "list_zip_contents drain ceiling hit: $source", ex)
                    truncated = true
                    break
                }
                addJsonObject {
                    put("name", e.name)
                    put("size", e.size)
                    put("compressed_size", e.compressedSize)
                    put("is_dir", e.isDirectory)
                    put("modified_at_unix_ms", e.time)
                    put("crc32", e.crc)
                }
                listed++
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }
    return listOf(UIMessagePart.Text(buildJsonObject {
        put("entries", entries)
        put("entry_count", listed)
        put("total_entries", total)
        put("truncated", truncated)
    }.toString()))
}

fun listZipContentsTool(context: Context): Tool =
    listZipContentsTool(context, MAX_LIST_ZIP_ENTRIES)

internal fun listZipContentsTool(context: Context, maxEntries: Int): Tool = Tool(
    name = "list_zip_contents",
    description = """
        List the entries of a .zip archive without extracting. source accepts file:// and
        content:// URIs. At most $MAX_LIST_ZIP_ENTRIES entries are returned; larger
        archives report truncated=true with total_entries. Returns {entries: [{name,
        size, compressed_size, is_dir, modified_at_unix_ms, crc32}], entry_count,
        total_entries, truncated}.
    """.trimIndent().replace("\n", " ") + FILE_TOOL_DESC_SUFFIX,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject {
                    put("type", "string")
                    put("description", ".zip path to inspect (file or content:// URI)")
                })
            },
            required = listOf("source"),
        )
    },
    execute = { input ->
        val rawSource = input.jsonObjectOrNull?.optString("source")
            ?: return@Tool arcErr("invalid_argument", "detail" to "source is required")
        // Same normalization + guard as zip/unzip: file:// stripped, ~ expanded,
        // aliases resolved, system/other-app paths refused, relative refused.
        val source = normalizeArchivePath(rawSource)
        guardArchivePath(source)?.let { return@Tool it }
        allFilesGuardArchivePath(source)?.let { return@Tool it }
        return@Tool try {
            if (isContent(source)) {
                listZipContentsFromStream(context, source, maxEntries)
            } else {
                listZipContentsFromFile(source, maxEntries)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.util.zip.ZipException) {
            arcErr("invalid_zip")
        } catch (e: Throwable) {
            arcErr("list_failed", "detail" to (e.message ?: e::class.simpleName ?: "unknown"))
        }
    },
)
