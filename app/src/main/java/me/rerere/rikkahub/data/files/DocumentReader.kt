package me.rerere.rikkahub.data.files

import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.log.AppLog
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.net.URI
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** MIME types whose text is extracted by a document parser instead of read directly. */
internal val DOCUMENT_PARSER_MIMES: Set<String> = setOf(
    "application/pdf",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/epub+zip",
)

internal fun normalizeMimeType(mime: String): String =
    mime.substringBefore(';').trim().lowercase()

/**
 * Stable short identifier for an attachment, derived from its stored file name.
 * It does not change when messages are added or removed around the attachment.
 */
internal val UIMessagePart.Document.documentShortId: String
    get() {
        val storedName = documentFileFromUrl(url)?.name
            ?: url.substringAfterLast('/').substringBefore('?').ifBlank { fileName }
        return sha256Hex(storedName).take(8)
    }

internal data class DocumentTextSnapshot(
    val totalChars: Long,
    val retainedText: String,
    val fullText: String?,
    val excerpt: String,
    val pageCount: Int?,
)

internal sealed interface DocumentSnapshotResult {
    data class Text(val snapshot: DocumentTextSnapshot) : DocumentSnapshotResult
    data object Binary : DocumentSnapshotResult
    data class Unreadable(val reason: String) : DocumentSnapshotResult
}

internal data class DocumentRange(
    val text: String,
    val startOffset: Long,
    val endOffset: Long,
    val totalChars: Long,
)

internal data class DocumentSearchMatch(
    val offset: Long,
    val section: String?,
    val snippet: String,
)

internal data class DocumentSearchResult(
    val totalMatches: Long,
    val matches: List<DocumentSearchMatch>,
    val nextOffset: Long?,
    val totalChars: Long,
)

internal sealed interface DocumentTextResult<out T> {
    data class Success<T>(val value: T) : DocumentTextResult<T>
    data object Binary : DocumentTextResult<Nothing>
    data class Unreadable(val reason: String) : DocumentTextResult<Nothing>
}

/**
 * Reads attachment text without loading a whole plain-text file into memory.
 *
 * Parser-backed formats (PDF, DOCX, PPTX, EPUB) are extracted once and cached
 * under [cacheDir]; later prompt transforms and `read_document` calls stream
 * from that cache. Plain text is sniffed by content, so a text file keeps
 * working whatever its extension or declared MIME type says, while binary
 * content is never decoded as text.
 */
internal class DocumentReader(
    private val cacheDir: File,
    // Injectable so unit tests can exercise the cache without native parsers.
    private val parser: (File, String) -> String = ::parseDocumentByMime,
) {
    fun snapshot(document: UIMessagePart.Document, retainChars: Int): DocumentSnapshotResult =
        when (val source = openTextSource(document)) {
            is TextSource.Ready -> source.reader.use { reader ->
                DocumentSnapshotResult.Text(scanTextReader(reader, retainChars))
            }
            TextSource.Binary -> DocumentSnapshotResult.Binary
            is TextSource.Unreadable -> DocumentSnapshotResult.Unreadable(source.reason)
        }

    fun hasLongText(document: UIMessagePart.Document, inlineLimitChars: Int): Boolean {
        val limit = inlineLimitChars.coerceAtLeast(1)
        return when (val source = openTextSource(document)) {
            is TextSource.Ready -> source.reader.use { reader ->
                // Every supported charset uses at least one byte per char, so a
                // short enough byte stream cannot cross the character limit.
                if (source.byteLength != null && source.byteLength <= limit) {
                    false
                } else {
                    countCharsUpTo(reader, limit.toLong()) > limit
                }
            }
            TextSource.Binary, is TextSource.Unreadable -> false
        }
    }

    fun readRange(
        document: UIMessagePart.Document,
        offset: Long,
        maxChars: Int,
    ): DocumentTextResult<DocumentRange> =
        when (val source = openTextSource(document)) {
            is TextSource.Ready -> source.reader.use { reader ->
                DocumentTextResult.Success(readTextRange(reader, offset, maxChars))
            }
            TextSource.Binary -> DocumentTextResult.Binary
            is TextSource.Unreadable -> DocumentTextResult.Unreadable(source.reason)
        }

    fun search(
        document: UIMessagePart.Document,
        query: String,
        offset: Long,
        maxResults: Int,
    ): DocumentTextResult<DocumentSearchResult> =
        when (val source = openTextSource(document)) {
            is TextSource.Ready -> source.reader.use { reader ->
                DocumentTextResult.Success(searchText(reader, query, offset, maxResults))
            }
            TextSource.Binary -> DocumentTextResult.Binary
            is TextSource.Unreadable -> DocumentTextResult.Unreadable(source.reason)
        }

    /** Drop cached extractions for [files]; other attachments keep their cache. */
    fun forget(files: Collection<File>) {
        if (files.isEmpty()) return
        val prefixes = files.map { cachePrefix(it) }.toSet()
        val dir = documentCacheDir()
        dir.listFiles().orEmpty()
            .filter { file -> prefixes.any { prefix -> file.name.startsWith("$prefix-") } }
            .forEach { file -> runCatching { file.delete() } }
    }

    private sealed interface TextSource {
        data class Ready(val reader: Reader, val byteLength: Long?) : TextSource
        data object Binary : TextSource
        data class Unreadable(val reason: String) : TextSource
    }

    private fun openTextSource(document: UIMessagePart.Document): TextSource {
        val file = documentFileFromUrl(document.url)
            ?: return TextSource.Unreadable("[ERROR, invalid file uri: ${document.fileName}]")
        if (!file.exists() || !file.isFile) {
            return TextSource.Unreadable("[ERROR, file not found: ${document.fileName}]")
        }
        val mime = normalizeMimeType(document.mime)
        return if (mime in DOCUMENT_PARSER_MIMES) {
            parserTextSource(file, mime, document.fileName)
        } else {
            plainTextSource(file)
        }
    }

    private fun plainTextSource(file: File): TextSource {
        val charset = runCatching {
            file.inputStream().use { input -> detectTextCharset(input) }
        }.getOrElse { error ->
            return TextSource.Unreadable("[ERROR, failed to read file: ${file.name}: ${error.message}]")
        } ?: return TextSource.Binary
        val reader = BomSkippingReader(InputStreamReader(file.inputStream(), charset))
        return TextSource.Ready(reader, file.length())
    }

    private fun parserTextSource(file: File, mime: String, displayName: String): TextSource {
        val target = cacheFileFor(file, mime)
        val lock = CACHE_LOCKS[(target.name.hashCode() and Int.MAX_VALUE) % CACHE_LOCKS.size]
        return lock.withLock {
            if (target.isFile) {
                touchIfStale(target)
                return@withLock TextSource.Ready(
                    BomSkippingReader(target.bufferedReader(Charsets.UTF_8)),
                    target.length(),
                )
            }
            val parsed = runCatching { parser(file, mime) }
                .getOrElse { error -> "Error parsing document: ${error.message}" }
            if (isParserError(parsed)) {
                // A text file renamed to a parser extension still reads as text;
                // a genuinely broken document reports the parser failure.
                val plain = plainTextSource(file)
                return@withLock if (plain is TextSource.Binary) {
                    TextSource.Unreadable("[ERROR, failed to read file: $displayName: $parsed]")
                } else {
                    plain
                }
            }
            if (parsed.length > MAX_CACHE_CHARS) {
                return@withLock TextSource.Ready(StringReader(parsed), null)
            }
            val cached = runCatching { writeCacheAtomically(target, parsed) }.getOrDefault(false)
            if (cached) {
                trimCache(keep = target)
                TextSource.Ready(
                    BomSkippingReader(target.bufferedReader(Charsets.UTF_8)),
                    target.length(),
                )
            } else {
                TextSource.Ready(StringReader(parsed), null)
            }
        }
    }

    private fun isParserError(text: String): Boolean =
        text.startsWith("Error parsing ") || text.startsWith("Error opening ")

    private fun documentCacheDir(): File = File(cacheDir, "document_text")

    private fun cachePrefix(file: File): String = sha256Hex(file.name).take(16)

    private fun cacheFileFor(file: File, mime: String): File {
        val key = sha256Hex(
            "$CACHE_VERSION|$mime|${file.absolutePath}|${file.lastModified()}|${file.length()}",
        ).take(32)
        return File(documentCacheDir(), "${cachePrefix(file)}-$key.txt")
    }

    private fun writeCacheAtomically(target: File, text: String): Boolean {
        val dir = target.parentFile ?: return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val temp = File.createTempFile("document-", ".tmp", dir)
        return try {
            temp.writeText(text, Charsets.UTF_8)
            if (temp.renameTo(target)) {
                true
            } else if (target.isFile) {
                temp.delete()
                true
            } else {
                temp.delete()
                false
            }
        } catch (error: IOException) {
            AppLog.w("DocumentReader", "document cache write failed: ${target.name}", error)
            temp.delete()
            false
        }
    }

    private fun touchIfStale(file: File) {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > CACHE_TOUCH_INTERVAL_MS) {
            runCatching { file.setLastModified(now) }
        }
    }

    private fun trimCache(keep: File) {
        val files = documentCacheDir().listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".txt") }
            .sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= MAX_CACHE_BYTES) break
            if (file.absolutePath == keep.absolutePath) continue
            val length = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                total -= length
            }
        }
    }

    private companion object {
        const val CACHE_VERSION = 1
        const val MAX_CACHE_BYTES = 64L * 1024 * 1024
        const val MAX_CACHE_CHARS = 32 * 1024 * 1024
        const val CACHE_TOUCH_INTERVAL_MS = 60L * 60 * 1000
        val CACHE_LOCKS: Array<ReentrantLock> = Array(32) { ReentrantLock() }
    }
}

private fun parseDocumentByMime(file: File, mime: String): String = when (mime) {
    "application/pdf" -> PdfParser.parserPdf(file)
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
        DocxParser.parse(file)
    "application/vnd.openxmlformats-officedocument.presentationml.presentation" ->
        PptxParser.parse(file)
    "application/epub+zip" -> EpubParser.parse(file)
    else -> error("No parser for $mime")
}

/** Resolve a stored attachment URL to a local file without Android Uri parsing. */
internal fun documentFileFromUrl(url: String): File? {
    val trimmed = url.trim()
    return when {
        trimmed.startsWith("file:") -> runCatching {
            val path = URI(trimmed).path
            if (path.isNullOrBlank()) null else File(path)
        }.getOrNull()
        trimmed.startsWith("/") -> File(trimmed)
        else -> null
    }
}

internal fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

/** Reader that drops one leading byte-order-mark character when present. */
private class BomSkippingReader(
    private val delegate: Reader,
) : Reader() {
    private var checkedFirstChar = false

    override fun read(cbuf: CharArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        var read = delegate.read(cbuf, off, len)
        if (!checkedFirstChar && read > 0) {
            checkedFirstChar = true
            if (cbuf[off] == '\uFEFF') {
                if (read == 1) {
                    read = delegate.read(cbuf, off, len)
                } else {
                    System.arraycopy(cbuf, off + 1, cbuf, off, read - 1)
                    read -= 1
                }
            }
        }
        return read
    }

    override fun close() {
        delegate.close()
    }
}

private const val SNIFF_BYTES = 8 * 1024
private const val MAX_CONTROL_RATIO = 0.02

/**
 * Sniff whether a stream head is text and which charset decodes it.
 *
 * Returns null for binary content. UTF-16 is recognised by byte-order mark and
 * by the alternating-NUL shape of BOM-less UTF-16; GBK is recognised only when
 * strict UTF-8 fails but strict GBK succeeds with ideographs present, so
 * Latin-1 and random binary are not misread as Chinese text.
 */
internal fun detectTextCharset(input: InputStream): Charset? {
    val head = readHead(input, SNIFF_BYTES)
    if (head.isEmpty()) return Charsets.UTF_8
    bomCharset(head)?.let { return it }
    alternatingNulCharset(head)?.let { return it }
    if (head.any { it == 0.toByte() }) return null
    if (controlRatio(head) > MAX_CONTROL_RATIO) return null
    if (decodesStrictly(head, Charsets.UTF_8)) return Charsets.UTF_8
    val gbk = Charset.forName("GBK")
    val decoded = decodeStrictly(head, gbk)
    if (decoded != null && decoded.count { Character.isIdeographic(it.code) } >= 2) {
        return gbk
    }
    return null
}

private fun readHead(input: InputStream, maxBytes: Int): ByteArray {
    val buffer = ByteArray(maxBytes)
    var total = 0
    while (total < maxBytes) {
        val read = input.read(buffer, total, maxBytes - total)
        if (read < 0) break
        if (read == 0) {
            val single = input.read()
            if (single < 0) break
            buffer[total] = single.toByte()
            total += 1
            continue
        }
        total += read
    }
    return buffer.copyOf(total)
}

private fun bomCharset(head: ByteArray): Charset? = when {
    head.size >= 3 &&
        head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte() ->
        Charsets.UTF_8
    head.size >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte() ->
        Charset.forName("UTF-16LE")
    head.size >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte() ->
        Charset.forName("UTF-16BE")
    else -> null
}

private fun alternatingNulCharset(head: ByteArray): Charset? {
    if (head.size < 8) return null
    val pairs = head.size / 2
    var nulEven = 0
    var nulOdd = 0
    var printable = 0
    var nonNul = 0
    head.forEachIndexed { index, byte ->
        if (byte == 0.toByte()) {
            if (index % 2 == 0) nulEven += 1 else nulOdd += 1
        } else {
            nonNul += 1
            val value = byte.toInt() and 0xFF
            if (value in 0x09..0x0D || value >= 0x20) printable += 1
        }
    }
    if (nonNul == 0 || printable.toDouble() / nonNul < 0.9) return null
    return when {
        nulOdd > pairs * 0.4 && nulEven < pairs * 0.02 -> Charset.forName("UTF-16LE")
        nulEven > pairs * 0.4 && nulOdd < pairs * 0.02 -> Charset.forName("UTF-16BE")
        else -> null
    }
}

private fun controlRatio(head: ByteArray): Double {
    var controls = 0
    for (byte in head) {
        val value = byte.toInt() and 0xFF
        val allowed = value == 0x08 || value in 0x09..0x0D || value == 0x1B || value >= 0x20
        if (!allowed) controls += 1
    }
    return controls.toDouble() / head.size
}

private fun decodesStrictly(bytes: ByteArray, charset: Charset): Boolean =
    decodeStrictly(bytes, charset) != null

private fun decodeStrictly(bytes: ByteArray, charset: Charset): String? {
    val decoder = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val input = ByteBuffer.wrap(bytes)
    val output = CharBuffer.allocate(bytes.size + 1)
    // endOfInput=false: a multi-byte sequence cut by the sniff window stays
    // unconsumed instead of counting as malformed.
    val result = decoder.decode(input, output, false)
    if (result.isError) return null
    output.flip()
    return output.toString()
}

private const val EXCERPT_SIDE_CHARS = 1_000
private val PAGE_MARKER_REGEX = Regex("""---Page (\d+):""")
private val SLIDE_MARKER_REGEX = Regex("""## Slide (\d+)""")

/** Stream a full text scan keeping only a bounded prefix plus head/tail excerpts. */
internal fun scanTextReader(reader: Reader, retainChars: Int): DocumentTextSnapshot {
    val retainLimit = maxOf(retainChars.coerceAtLeast(0), EXCERPT_SIDE_CHARS * 2)
    val retained = StringBuilder(minOf(retainLimit, 8192))
    val head = StringBuilder(EXCERPT_SIDE_CHARS)
    val tail = StringBuilder(EXCERPT_SIDE_CHARS)
    var total = 0L
    var pageCount = 0
    var markerCarry = ""
    val buffer = CharArray(8192)
    while (true) {
        val read = reader.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (retained.length < retainLimit) {
            retained.append(buffer, 0, minOf(read, retainLimit - retained.length))
        }
        if (head.length < EXCERPT_SIDE_CHARS) {
            head.append(buffer, 0, minOf(read, EXCERPT_SIDE_CHARS - head.length))
        }
        tail.append(buffer, 0, read)
        if (tail.length > EXCERPT_SIDE_CHARS) {
            tail.delete(0, tail.length - EXCERPT_SIDE_CHARS)
        }
        val chunk = String(buffer, 0, read)
        val combined = markerCarry + chunk
        pageCount += PAGE_MARKER_REGEX.findAll(combined)
            .count { match -> match.range.last + 1 > markerCarry.length }
        markerCarry = combined.takeLast(64)
    }
    val retainedText = retained.toString()
    return DocumentTextSnapshot(
        totalChars = total,
        retainedText = retainedText,
        fullText = if (total <= retainChars.coerceAtLeast(0)) retainedText else null,
        excerpt = if (total <= EXCERPT_SIDE_CHARS * 2L) {
            retainedText
        } else {
            "${head}\n...\n${tail}"
        },
        pageCount = pageCount.takeIf { it > 0 },
    )
}

private fun countCharsUpTo(reader: Reader, limit: Long): Long {
    var total = 0L
    val buffer = CharArray(8192)
    while (total <= limit) {
        val read = reader.read(buffer)
        if (read < 0) break
        total += read
    }
    return total
}

/**
 * Stream one character range. The whole text is counted so the caller can
 * report the total and the next offset, but only the requested window is kept.
 * Surrogate pairs are never split; a late newline inside the window is used
 * as the cut point when it keeps at least half the window.
 */
internal fun readTextRange(reader: Reader, offset: Long, maxChars: Int): DocumentRange {
    val collector = RangeCollector(offset.coerceAtLeast(0), maxChars.coerceAtLeast(1))
    val buffer = CharArray(8192)
    while (true) {
        val read = reader.read(buffer)
        if (read < 0) break
        for (i in 0 until read) collector.accept(buffer[i])
    }
    return collector.finish()
}

private class RangeCollector(
    private val requestedStart: Long,
    private val window: Int,
) {
    private val collected = StringBuilder(minOf(window, 8192))
    private var index = 0L
    private var start = requestedStart
    private var previous = '\u0000'
    private var charAtEnd: Char? = null

    fun accept(char: Char) {
        when {
            index < requestedStart -> Unit
            index == requestedStart -> acceptFirst(char)
            collected.length < window -> collected.append(char)
            charAtEnd == null -> charAtEnd = char
        }
        previous = char
        index += 1
    }

    private fun acceptFirst(char: Char) {
        if (char.isLowSurrogate() && previous.isHighSurrogate()) {
            start = requestedStart - 1
            collected.append(previous)
        }
        collected.append(char)
    }

    fun finish(): DocumentRange {
        val total = index
        if (requestedStart >= total) return DocumentRange("", requestedStart, requestedStart, total)
        var end = start + collected.length
        end = fixSurrogateEnd(end, total)
        if (end < total) {
            val newline = collected.lastIndexOf('\n')
            if (newline >= window / 2) {
                collected.setLength(newline + 1)
                end = start + collected.length
            }
        }
        return DocumentRange(collected.toString(), start, end, total)
    }

    private fun fixSurrogateEnd(end: Long, total: Long): Long {
        if (end >= total || collected.isEmpty()) return end
        if (!collected[collected.length - 1].isHighSurrogate()) return end
        val next = charAtEnd
        return if (collected.length == 1 && next != null && next.isLowSurrogate()) {
            collected.append(next)
            end + 1
        } else {
            collected.setLength(collected.length - 1)
            end - 1
        }
    }
}

private const val SEARCH_SNIPPET_CONTEXT = 80
private const val SEARCH_MAX_WHITESPACE_GAP = 32

private data class SectionMarker(val offset: Long, val label: String)

/**
 * Stream a loose literal search: case-insensitive, never a regular expression,
 * whitespace in the query matches any whitespace run (including newlines), and
 * whitespace between ideographs is optional. Only the first [maxResults]
 * snippets are kept; the total match count and the offset of the first
 * unshown match are still reported.
 */
internal fun searchText(
    reader: Reader,
    query: String,
    offset: Long,
    maxResults: Int,
): DocumentSearchResult {
    val searcher = TextSearcher(query, offset, maxResults)
    val buffer = CharArray(8192)
    while (true) {
        val read = reader.read(buffer)
        if (read < 0) break
        if (read > 0) searcher.accept(String(buffer, 0, read))
    }
    return searcher.finish()
}

private class TextSearcher(
    query: String,
    offset: Long,
    private val maxResults: Int,
) {
    private val pattern = looseQueryRegex(query)
    private val retainTail = looseQueryMaxMatchChars(query) + SEARCH_SNIPPET_CONTEXT + 64
    private val buffer = StringBuilder()
    private var bufferStart = 0L
    private var totalRead = 0L
    private var cursor = offset.coerceAtLeast(0)
    private var totalMatches = 0L
    private val matches = mutableListOf<DocumentSearchMatch>()
    private var nextOffset: Long? = null
    private val markers = mutableListOf<SectionMarker>()
    private var markerCarry = ""

    fun accept(chunk: String) {
        recordMarkers(chunk, totalRead)
        buffer.append(chunk)
        totalRead += chunk.length
        finalizeMatches(final = false)
    }

    fun finish(): DocumentSearchResult {
        finalizeMatches(final = true)
        return DocumentSearchResult(totalMatches, matches, nextOffset, totalRead)
    }

    private fun recordMarkers(chunk: String, chunkStart: Long) {
        val combined = markerCarry + chunk
        val combinedStart = chunkStart - markerCarry.length
        addMarkers(PAGE_MARKER_REGEX, combined, combinedStart) { "page ${it.groupValues[1]}" }
        addMarkers(SLIDE_MARKER_REGEX, combined, combinedStart) { "slide ${it.groupValues[1]}" }
        if (markers.size > 10_000 && matches.isEmpty()) {
            val latest = markers.maxByOrNull { it.offset }
            markers.clear()
            if (latest != null) markers += latest
        }
        markerCarry = combined.takeLast(64)
    }

    private fun addMarkers(
        regex: Regex,
        combined: String,
        combinedStart: Long,
        label: (MatchResult) -> String,
    ) {
        regex.findAll(combined).forEach { match ->
            if (match.range.last + 1 > markerCarry.length) {
                markers += SectionMarker(combinedStart + match.range.first, label(match))
            }
        }
    }

    private fun sectionFor(matchStart: Long): String? =
        markers.filter { it.offset <= matchStart }.maxByOrNull { it.offset }?.label

    private fun finalizeMatches(final: Boolean) {
        val bufferEnd = bufferStart + buffer.length
        val safeEnd = if (final) bufferEnd else bufferEnd - retainTail
        if (!final && safeEnd <= cursor) return
        val searchFrom = (cursor - bufferStart).toInt().coerceIn(0, buffer.length)
        var advancedCursor = cursor
        for (match in pattern.findAll(buffer, searchFrom)) {
            val matchStart = bufferStart + match.range.first
            val matchEnd = bufferStart + match.range.last + 1
            if (!final && (matchStart >= safeEnd || matchEnd + SEARCH_SNIPPET_CONTEXT > bufferEnd)) {
                break
            }
            recordMatch(matchStart, matchEnd, bufferEnd)
            advancedCursor = matchEnd
        }
        cursor = maxOf(advancedCursor, if (final) cursor else safeEnd)
        if (!final) trimBuffer(safeEnd)
    }

    private fun recordMatch(matchStart: Long, matchEnd: Long, bufferEnd: Long) {
        totalMatches += 1
        if (matches.size < maxResults.coerceAtLeast(0)) {
            val snippetStart = maxOf(bufferStart, matchStart - SEARCH_SNIPPET_CONTEXT)
            val snippetEnd = minOf(bufferEnd, matchEnd + SEARCH_SNIPPET_CONTEXT)
            val snippet = buffer.substring(
                (snippetStart - bufferStart).toInt(),
                (snippetEnd - bufferStart).toInt(),
            ).replace(Regex("\\s+"), " ").trim()
            matches += DocumentSearchMatch(matchStart, sectionFor(matchStart), snippet)
        } else if (nextOffset == null) {
            nextOffset = matchStart
        }
    }

    private fun trimBuffer(safeEnd: Long) {
        val keepFrom = maxOf(0L, minOf(cursor, safeEnd) - SEARCH_SNIPPET_CONTEXT - 64)
        if (keepFrom > bufferStart) {
            buffer.delete(0, (keepFrom - bufferStart).toInt())
            bufferStart = keepFrom
        }
    }
}

private fun isIdeographicPair(previous: Char?, char: Char): Boolean {
    if (previous == null || previous == ' ') return false
    return Character.isIdeographic(previous.code) && Character.isIdeographic(char.code)
}

private fun looseQueryRegex(query: String): Regex {
    val builder = StringBuilder()
    var previous: Char? = null
    var index = 0
    while (index < query.length) {
        val char = query[index]
        if (char.isWhitespace()) {
            while (index < query.length && query[index].isWhitespace()) index += 1
            if (previous != null && index < query.length) {
                builder.append("\\s{1,").append(SEARCH_MAX_WHITESPACE_GAP).append('}')
            }
            previous = ' '
            continue
        }
        if (isIdeographicPair(previous, char)) {
            builder.append("\\s{0,").append(SEARCH_MAX_WHITESPACE_GAP).append('}')
        }
        builder.append(Regex.escape(char.toString()))
        previous = char
        index += 1
    }
    return Regex(builder.toString(), RegexOption.IGNORE_CASE)
}

private fun looseQueryMaxMatchChars(query: String): Int {
    var total = query.length + 64
    var previous: Char? = null
    for (char in query) {
        if (char.isWhitespace()) {
            if (previous != null && previous != ' ') total += SEARCH_MAX_WHITESPACE_GAP
            previous = ' '
        } else {
            if (isIdeographicPair(previous, char)) total += SEARCH_MAX_WHITESPACE_GAP
            previous = char
        }
    }
    return total
}
