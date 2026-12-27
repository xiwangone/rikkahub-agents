package me.rerere.locallm

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** An [OkHttpClient] whose single interceptor answers every call with [bodyBytes] and an
 *  optional Content-Length header, without ever touching the network - lets [ModelInstall.download]
 *  be tested against a controlled response body/header pair. */
private fun clientReturning(bodyBytes: ByteArray, declaredContentLength: Long?): OkHttpClient =
    OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val builder = Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyBytes.toResponseBody("application/octet-stream".toMediaType()))
            if (declaredContentLength != null) {
                builder.header("Content-Length", declaredContentLength.toString())
            }
            builder.build()
        })
        .build()

/** Builds a fully local fake response; [responseUrl] simulates a redirect destination. */
private fun scriptedResponse(
    request: okhttp3.Request,
    code: Int,
    bodyBytes: ByteArray,
    declaredContentLength: Long,
    headers: Map<String, String> = emptyMap(),
    responseUrl: String? = null,
): Response {
    val responseRequest = if (responseUrl == null) request else request.newBuilder().url(responseUrl).build()
    val builder = Response.Builder()
        .request(responseRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("Synthetic")
        .body(bodyBytes.toResponseBody("application/octet-stream".toMediaType()))
        .header("Content-Length", declaredContentLength.toString())
    headers.forEach { (name, value) -> builder.header(name, value) }
    return builder.build()
}

/** A GGUF magic header followed by [payloadSize] arbitrary bytes. */
private fun ggufBytes(payloadSize: Int): ByteArray =
    byteArrayOf(0x47, 0x47, 0x55, 0x46) + ByteArray(payloadSize) { (it % 251).toByte() }

/** A .litertlm magic header ("LITERTLM", 8 bytes) followed by [payloadSize] arbitrary bytes. */
private fun litertlmBytes(payloadSize: Int): ByteArray =
    "LITERTLM".toByteArray(Charsets.US_ASCII) + ByteArray(payloadSize) { (it % 251).toByte() }

/** Delivers [goodBytes] on the first read, then throws to simulate a dropped connection
 *  mid-copy (SocketException / IOException territory). */
private class FailingInputStream(private val goodBytes: ByteArray) : InputStream() {
    private var delivered = false
    override fun read(): Int = throw UnsupportedOperationException("not used by copyFromStream")
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (!delivered) {
            delivered = true
            System.arraycopy(goodBytes, 0, b, off, goodBytes.size)
            return goodBytes.size
        }
        throw IOException("simulated connection drop")
    }
}

/** Delivers [content] in caller-specified chunk sizes across successive reads, simulating a
 *  network-backed SAF DocumentsProvider (Google Drive and similar) whose first read(s) can
 *  hand back as few as 1 byte — InputStream.read(ByteArray) only guarantees at least one byte,
 *  never four. [chunkSizes] gives each read's byte count in order; once exhausted, every
 *  remaining byte is delivered in one final read. */
private class ChunkedInputStream(
    private val content: ByteArray,
    private val chunkSizes: List<Int>,
) : InputStream() {
    private var pos = 0
    private var chunkIndex = 0
    override fun read(): Int = throw UnsupportedOperationException("not used by copyFromStream")
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= content.size) return -1
        val want = if (chunkIndex < chunkSizes.size) chunkSizes[chunkIndex] else content.size - pos
        chunkIndex++
        val n = want.coerceAtMost(content.size - pos).coerceAtMost(len)
        System.arraycopy(content, pos, b, off, n)
        pos += n
        return n
    }
}

class ModelInstallTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private suspend fun seedInterruptedDownload(
        target: File,
        url: String,
        body: ByteArray,
        etag: String? = null,
        responseUrl: String = url,
    ): ByteArray {
        val prefix = body.copyOf(700)
        val headers = etag?.let { mapOf("ETag" to it) }.orEmpty()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                scriptedResponse(chain.request(), 200, prefix, body.size.toLong(), headers, responseUrl)
            })
            .build()
        val events = ModelInstall.download(client, url, target).toList()
        assertTrue("synthetic truncated transfer should fail", events.last() is ModelInstall.Progress.Failed)
        assertArrayEquals(prefix, File(target.absolutePath + ".partial").readBytes())
        return prefix
    }

    @Test fun `validUrl accepts well-formed https URLs`() {
        assertTrue(ModelInstall.isValidDownloadUrl("https://huggingface.co/foo/bar/resolve/main/model.task"))
        assertTrue(ModelInstall.isValidDownloadUrl("https://example.com/path/to/model.litertlm"))
    }

    @Test fun `validUrl rejects http URLs`() {
        assertEquals(false, ModelInstall.isValidDownloadUrl("http://example.com/model.task"))
    }

    @Test fun `validUrl rejects malformed input`() {
        assertEquals(false, ModelInstall.isValidDownloadUrl(""))
        assertEquals(false, ModelInstall.isValidDownloadUrl("not a url"))
        assertEquals(false, ModelInstall.isValidDownloadUrl("file:///etc/passwd"))
    }

    @Test fun `runtimeForExtension routes litertlm to LiteRT, gguf to llama_cpp, and unknowns to null`() {
        assertEquals(LocalRuntime.LiteRT, ModelInstall.runtimeForExtension("litertlm"))
        assertEquals(LocalRuntime.LlamaCpp, ModelInstall.runtimeForExtension("gguf"))
        assertEquals(null, ModelInstall.runtimeForExtension("task"))
        assertEquals(null, ModelInstall.runtimeForExtension("tflite"))
    }

    @Test fun `runtimeForExtension is case-insensitive`() {
        assertEquals(LocalRuntime.LiteRT, ModelInstall.runtimeForExtension("LITERTLM"))
        assertEquals(LocalRuntime.LlamaCpp, ModelInstall.runtimeForExtension("GGUF"))
    }

    @Test fun `runtimeForExtension returns null for unrecognised extension`() {
        assertEquals(null, ModelInstall.runtimeForExtension("bin"))
        assertEquals(null, ModelInstall.runtimeForExtension(""))
    }

    @Test fun `extractFileNameFromUrl pulls the last path segment`() {
        assertEquals(
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            ModelInstall.extractFileNameFromUrl("https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"),
        )
    }

    @Test fun `extractFileNameFromUrl handles query strings`() {
        assertEquals(
            "model.task",
            ModelInstall.extractFileNameFromUrl("https://example.com/path/model.task?download=1"),
        )
    }

    @Test fun `targetFile builds a path under the runtime-specific subdir`() {
        val baseDir = File("/data/data/com.test/files/local-models")
        val out = ModelInstall.targetFile(baseDir, LocalRuntime.LiteRT, "model.task")
        assertEquals(
            "/data/data/com.test/files/local-models/litert/model.task",
            out.absolutePath,
        )
    }

    // normalizeHuggingFaceUrl ---------------------------------------------------

    @Test fun `normalizeHuggingFaceUrl transforms blob-main to resolve-main`() {
        val blob = "https://huggingface.co/paulsp94/Qwen3.5-2B-LiteRT-LM/blob/main/qwen35_2b_q4.litertlm"
        val expected = "https://huggingface.co/paulsp94/Qwen3.5-2B-LiteRT-LM/resolve/main/qwen35_2b_q4.litertlm"
        assertEquals(expected, ModelInstall.normalizeHuggingFaceUrl(blob))
    }

    @Test fun `normalizeHuggingFaceUrl does not alter a resolve URL`() {
        val resolve = "https://huggingface.co/paulsp94/Qwen3.5-2B-LiteRT-LM/resolve/main/qwen35_2b_q4.litertlm"
        assertEquals(resolve, ModelInstall.normalizeHuggingFaceUrl(resolve))
    }

    @Test fun `normalizeHuggingFaceUrl transforms blob with non-main branch`() {
        val blob = "https://huggingface.co/foo/bar/blob/dev/model.litertlm"
        val expected = "https://huggingface.co/foo/bar/resolve/dev/model.litertlm"
        assertEquals(expected, ModelInstall.normalizeHuggingFaceUrl(blob))
    }

    @Test fun `normalizeHuggingFaceUrl passes through non-huggingface URLs unchanged`() {
        val url = "https://example.com/models/blob/main/model.litertlm"
        assertEquals(url, ModelInstall.normalizeHuggingFaceUrl(url))
    }

    @Test fun `isValidDownloadUrl accepts blob-form HF URL (normalised before download)`() {
        // blob URLs are valid https; validation passes, then normalizeHuggingFaceUrl converts
        // /blob/ → /resolve/ before the HTTP call. Test that validation does NOT reject them.
        assertTrue(ModelInstall.isValidDownloadUrl(
            "https://huggingface.co/paulsp94/Qwen3.5-2B-LiteRT-LM/blob/main/qwen35_2b_q4.litertlm"
        ))
    }

    // looksLikeHtml ------------------------------------------------------------

    @Test fun `looksLikeHtml detects DOCTYPE preamble`() {
        val html = "<!DOCTYPE html><html>".toByteArray()
        assertTrue(looksLikeHtml(html, html.size))
    }

    @Test fun `looksLikeHtml detects lowercase doctype`() {
        val html = "<!doctype html><html>".toByteArray()
        assertTrue(looksLikeHtml(html, html.size))
    }

    @Test fun `looksLikeHtml ignores leading whitespace`() {
        val html = "  \n\n<html>".toByteArray()
        assertTrue(looksLikeHtml(html, html.size))
    }

    @Test fun `looksLikeHtml detects xml preamble`() {
        val xml = "<?xml version=\"1.0\"?>".toByteArray()
        assertTrue(looksLikeHtml(xml, xml.size))
    }

    @Test fun `looksLikeHtml false for binary model magic bytes`() {
        // "LMFF" + arbitrary bytes — binary model header, not HTML
        val bin = byteArrayOf(0x4C, 0x4D, 0x46, 0x46, 0x00, 0x01, 0x02, 0x03)
        assertFalse(looksLikeHtml(bin, bin.size))
    }

    // isValidMagicForExtension -------------------------------------------------

    @Test fun `isValidMagicForExtension accepts LITERTLM magic for litertlm`() {
        val bytes = "LITERTLM      ".toByteArray().copyOf(16)
        assertTrue(ModelInstall.isValidMagicForExtension("litertlm", bytes))
        assertTrue(ModelInstall.isValidMagicForExtension("LITERTLM", bytes))  // case-insensitive
    }

    @Test fun `isValidMagicForExtension rejects all-zero file for litertlm`() {
        val bytes = ByteArray(16)  // all zeros
        assertFalse(ModelInstall.isValidMagicForExtension("litertlm", bytes))
    }

    @Test fun `isValidMagicForExtension rejects HTML file for litertlm`() {
        val bytes = "<!DOCTYPE html><html>".toByteArray().copyOf(16)
        assertFalse(ModelInstall.isValidMagicForExtension("litertlm", bytes))
    }

    @Test fun `isValidMagicForExtension accepts GGUF magic for gguf`() {
        val bytes = byteArrayOf(0x47, 0x47, 0x55, 0x46) + ByteArray(12)
        assertTrue(ModelInstall.isValidMagicForExtension("gguf", bytes))
        assertTrue(ModelInstall.isValidMagicForExtension("GGUF", bytes))  // case-insensitive
    }

    @Test fun `isValidMagicForExtension rejects a truncated or HTML-error download named gguf`() {
        // A truncated download or an HTML error page saved under a .gguf name must not be
        // accepted as a model — this is the regression the magic check exists to catch.
        val html = "<!DOCTYPE html><html>".toByteArray().copyOf(16)
        assertFalse(ModelInstall.isValidMagicForExtension("gguf", html))
        assertFalse(ModelInstall.isValidMagicForExtension("gguf", ByteArray(16)))
    }

    @Test fun `isValidMagicForExtension rejects buffer shorter than 4 bytes`() {
        // Any buffer < 4 bytes returns false regardless of extension.
        assertFalse(ModelInstall.isValidMagicForExtension("litertlm", byteArrayOf()))
        assertFalse(ModelInstall.isValidMagicForExtension("litertlm", byteArrayOf(0x4c)))
    }

    @Test fun `isValidMagicForExtension unknown extension rejects all-zero bytes`() {
        // The else branch: all-zero bytes should be rejected (looks like sparse-fill).
        val zeros = ByteArray(16)
        assertFalse(ModelInstall.isValidMagicForExtension("bin", zeros))
    }

    @Test fun `isValidMagicForExtension unknown extension accepts non-zero non-html bytes`() {
        // The else branch: a non-zero, non-HTML buffer should be accepted.
        val bytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()) + ByteArray(12)
        assertTrue(ModelInstall.isValidMagicForExtension("bin", bytes))
    }

    @Test fun `looksLikeHtml returns false for empty count`() {
        // count=0 means no bytes were read — not HTML.
        val buf = ByteArray(64)
        assertFalse(looksLikeHtml(buf, 0))
    }

    @Test fun `extractFileNameFromUrl returns empty string for bare domain URL`() {
        // Edge case: URL with no file path segment after the last slash.
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/"))
    }

    @Test fun `extractFileNameFromUrl rejects dotdot and dot segments`() {
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/.."))
        assertEquals("", ModelInstall.extractFileNameFromUrl("https://example.com/."))
    }

    @Test fun `targetFile never resolves to the model directory itself`() {
        val baseDir = tempFolder.newFolder()
        assertEquals(
            File(File(baseDir, "litert"), "model"),
            ModelInstall.targetFile(baseDir, LocalRuntime.LiteRT, ".."),
        )
        assertEquals(
            File(File(baseDir, "litert"), "model"),
            ModelInstall.targetFile(baseDir, LocalRuntime.LiteRT, ""),
        )
    }

    @Test fun `canSafelyResume only allows pinned commit URLs on HuggingFace`() {
        val commit = "a".repeat(40)
        assertTrue(ModelInstall.canSafelyResume(
            "https://huggingface.co/user/repo/resolve/$commit/model.litertlm"))
        assertFalse(ModelInstall.canSafelyResume(
            "https://huggingface.co/user/repo/resolve/main/model.litertlm"))
        assertTrue(ModelInstall.canSafelyResume("https://example.com/model.gguf"))
    }

    @Test fun `normalizeHuggingFaceUrl handles blob with main branch via regex only`() {
        // Verify the single-regex path correctly transforms /blob/main/ (regression guard
        // after removing the redundant literal string replace).
        val blob = "https://huggingface.co/user/repo/blob/main/file.litertlm"
        val expected = "https://huggingface.co/user/repo/resolve/main/file.litertlm"
        assertEquals(expected, ModelInstall.normalizeHuggingFaceUrl(blob))
    }

    // copyFromStream (SAF "install a GGUF I already have" import) -------------

    @Test fun `copyFromStream writes matching bytes and ends in Done`() = runBlocking {
        val content = ggufBytes(5000)
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            input = ByteArrayInputStream(content),
            target = target,
            totalBytes = content.size.toLong(),
            expectedExtension = "gguf",
        ).toList()

        assertTrue(events.first() is ModelInstall.Progress.Started)
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertTrue(target.exists())
        assertArrayEquals(content, target.readBytes())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream reports a monotonically increasing byte count across multiple buffer fills`() = runBlocking {
        val content = ggufBytes(200_000) // several 64KB-buffer iterations
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            ByteArrayInputStream(content), target, content.size.toLong(), "gguf",
        ).toList()

        val ticks = events.filterIsInstance<ModelInstall.Progress.Tick>()
        assertTrue(ticks.size > 1)
        assertEquals(content.size.toLong(), ticks.last().bytesRead)
        assertTrue(ticks.zipWithNext().all { (a, b) -> b.bytesRead > a.bytesRead })
    }

    @Test fun `copyFromStream rejects a file whose first bytes are not the expected magic`() = runBlocking {
        val notGguf = "not a gguf file, just some text".toByteArray()
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            ByteArrayInputStream(notGguf), target, notGguf.size.toLong(), "gguf",
        ).toList()

        val failed = events.last() as ModelInstall.Progress.Failed
        assertTrue(failed.cause is IllegalArgumentException)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream validates against expectedExtension regardless of the target's own name`() = runBlocking {
        // The picked file is named "model.gguf" (matches the runtime's target), but its
        // content is HTML — expectedExtension must still be honoured over target.name.
        val html = "<!DOCTYPE html><html></html>".toByteArray()
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            ByteArrayInputStream(html), target, html.size.toLong(), "gguf",
        ).toList()

        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
    }

    @Test fun `copyFromStream overwrites an existing target file`() = runBlocking {
        val target = File(tempFolder.newFolder(), "model.gguf")
        target.writeBytes(ggufBytes(10)) // stale previous install
        val newContent = ggufBytes(50)

        ModelInstall.copyFromStream(
            ByteArrayInputStream(newContent), target, newContent.size.toLong(), "gguf",
        ).toList()

        assertArrayEquals(newContent, target.readBytes())
    }

    @Test fun `copyFromStream surfaces a mid-stream IOException as Failed and cleans up the partial`() = runBlocking {
        val target = File(tempFolder.newFolder(), "model.gguf")
        val source = FailingInputStream(ggufBytes(10))

        val events = ModelInstall.copyFromStream(source, target, null, "gguf").toList()

        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream still validates and copies byte-exact when the first reads return fewer than 4 bytes`() = runBlocking {
        // A network-backed SAF DocumentsProvider (Google Drive, etc.) can return 1-3 bytes on
        // an early read; InputStream.read(ByteArray) only guarantees at least one. The four
        // magic bytes now arrive one at a time across the first four reads.
        val content = ggufBytes(5000)
        val target = File(tempFolder.newFolder(), "model.gguf")
        val source = ChunkedInputStream(content, chunkSizes = listOf(1, 1, 1, 1))

        val events = ModelInstall.copyFromStream(
            input = source, target = target, totalBytes = content.size.toLong(), expectedExtension = "gguf",
        ).toList()

        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(content, target.readBytes())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream rejects a genuinely truncated file that never reaches 4 bytes across short reads`() = runBlocking {
        // Only 2 bytes ever arrive, delivered one at a time, then EOF — must still be rejected
        // by the same size check as a single too-short read, not treated as "keep waiting".
        val tooShort = byteArrayOf(0x47, 0x47)
        val target = File(tempFolder.newFolder(), "model.gguf")
        val source = ChunkedInputStream(tooShort, chunkSizes = listOf(1, 1))

        val events = ModelInstall.copyFromStream(
            input = source, target = target, totalBytes = 2L, expectedExtension = "gguf",
        ).toList()

        val failed = events.last() as ModelInstall.Progress.Failed
        assertTrue(failed.cause is IllegalArgumentException)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream accepts a litertlm file once the 8-byte magic is sniffed`() = runBlocking {
        // The LITERTLM magic is 8 bytes; a 4-byte sniff buffer could never validate it.
        val content = litertlmBytes(5000)
        val target = File(tempFolder.newFolder(), "model.litertlm")

        val events = ModelInstall.copyFromStream(
            input = ByteArrayInputStream(content),
            target = target,
            totalBytes = content.size.toLong(),
            expectedExtension = "litertlm",
        ).toList()

        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(content, target.readBytes())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream accepts a litertlm file when the magic arrives one byte at a time`() = runBlocking {
        val content = litertlmBytes(5000)
        val target = File(tempFolder.newFolder(), "model.litertlm")
        val source = ChunkedInputStream(content, chunkSizes = listOf(1, 1, 1, 1, 1, 1, 1, 1))

        val events = ModelInstall.copyFromStream(
            input = source, target = target, totalBytes = content.size.toLong(), expectedExtension = "litertlm",
        ).toList()

        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(content, target.readBytes())
    }

    @Test fun `copyFromStream rejects a short import when totalBytes is declared`() = runBlocking {
        val content = ggufBytes(5000)
        val truncated = content.copyOf(3000)
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            ByteArrayInputStream(truncated), target, totalBytes = content.size.toLong(), expectedExtension = "gguf",
        ).toList()

        val failed = events.last() as ModelInstall.Progress.Failed
        assertTrue(failed.cause is IOException)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream rejects a completely empty picked file instead of registering it`() = runBlocking {
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            ByteArrayInputStream(ByteArray(0)), target, totalBytes = 0L, expectedExtension = "gguf",
        ).toList()

        val failed = events.last() as ModelInstall.Progress.Failed
        assertTrue(failed.cause is IllegalArgumentException)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `copyFromStream passes a null totalBytes through unchanged`() = runBlocking {
        val content = ggufBytes(10)
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            ByteArrayInputStream(content), target, totalBytes = null, expectedExtension = "gguf",
        ).toList()

        assertEquals(null, (events.first() as ModelInstall.Progress.Started).totalBytes)
        assertEquals(null, (events.filterIsInstance<ModelInstall.Progress.Tick>().first()).totalBytes)
    }

    // download() short-read rejection -------------------------------------------

    @Test fun `download rejects a response that ends before Content-Length bytes arrive`() = runBlocking {
        // The connection closes cleanly (no exception) after 3000 of the 5000 declared
        // bytes - a server/proxy truncation, not a socket error. The bytes that did
        // arrive still start with a valid GGUF magic header, so only a byte-count check
        // against Content-Length can catch this.
        val fullContent = ggufBytes(5000)
        val truncated = fullContent.copyOf(3000)
        val client = clientReturning(truncated, declaredContentLength = fullContent.size.toLong())
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.download(client, "https://example.com/model.gguf", target).toList()

        val failed = events.last() as ModelInstall.Progress.Failed
        assertTrue("expected an IOException, got ${failed.cause}", failed.cause is IOException)
        assertFalse("a short read must not be registered as an installed model", target.exists())
    }

    @Test fun `download accepts a response whose byte count matches Content-Length exactly`() = runBlocking {
        val content = ggufBytes(5000)
        val client = clientReturning(content, declaredContentLength = content.size.toLong())
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.download(client, "https://example.com/model.gguf", target).toList()

        assertTrue("expected Done, got ${events.last()}", events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(content, target.readBytes())
    }

    @Test fun `download does not reject a short read when the server sends no Content-Length at all`() = runBlocking {
        // Without a Content-Length there is nothing to compare totalRead against, so the
        // existing magic-byte check is the only signal available - this must not regress
        // into rejecting every no-Content-Length response outright.
        val content = ggufBytes(200)
        val client = clientReturning(content, declaredContentLength = null)
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.download(client, "https://example.com/model.gguf", target).toList()

        assertTrue("expected Done, got ${events.last()}", events.last() is ModelInstall.Progress.Done)
    }

    // Import regression: the first 64 header bytes must survive the copy --------
    //
    // The settings import flow used to probe the first 64 bytes for the magic check
    // and then copy only the remainder, so the imported file lost its header and
    // could never load while the UI still reported success. copyFromStream is the
    // single copy path now: these tests pin that the probed header bytes land in
    // the target file, byte for byte.

    @Test fun `copyFromStream keeps the first 64 header bytes intact`() = runBlocking {
        // Distinctive 64-byte header (GGUF magic + sequential filler) followed by a
        // payload: any dropped prefix shows up immediately in the comparison.
        val header = byteArrayOf(0x47, 0x47, 0x55, 0x46) + ByteArray(60) { it.toByte() }
        val content = header + ByteArray(5000) { (it % 251).toByte() }
        val target = File(tempFolder.newFolder(), "model.gguf")

        val events = ModelInstall.copyFromStream(
            input = ByteArrayInputStream(content),
            target = target,
            totalBytes = content.size.toLong(),
            expectedExtension = "gguf",
        ).toList()

        assertTrue("expected Done, got ${events.last()}", events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(content, target.readBytes())
    }

    @Test fun `copyFromStream keeps the first 64 header bytes intact for litertlm`() = runBlocking {
        val header = "LITERTLM".toByteArray(Charsets.US_ASCII) + ByteArray(56) { it.toByte() }
        val content = header + ByteArray(5000) { (it % 251).toByte() }
        val target = File(tempFolder.newFolder(), "model.litertlm")

        val events = ModelInstall.copyFromStream(
            input = ByteArrayInputStream(content),
            target = target,
            totalBytes = content.size.toLong(),
            expectedExtension = "litertlm",
        ).toList()

        assertTrue("expected Done, got ${events.last()}", events.last() is ModelInstall.Progress.Done)
        assertArrayEquals(content, target.readBytes())
    }

    // isValidModelFile (registration-time re-validation) ------------------------

    @Test fun `isValidModelFile accepts a complete GGUF file on disk`() {
        val file = File(tempFolder.newFolder(), "model.gguf")
        file.writeBytes(ggufBytes(5000))
        assertTrue(ModelInstall.isValidModelFile(file, "gguf"))
    }

    @Test fun `isValidModelFile rejects a GGUF file missing its first 64 bytes`() {
        // Exactly what the old probe-then-copy import produced: header gone, payload
        // intact. Registration must refuse it instead of enabling a model that cannot load.
        val file = File(tempFolder.newFolder(), "model.gguf")
        file.writeBytes(ggufBytes(5000).drop(64).toByteArray())
        assertFalse(ModelInstall.isValidModelFile(file, "gguf"))
    }

    @Test fun `isValidModelFile accepts a complete litertlm file on disk`() {
        val file = File(tempFolder.newFolder(), "model.litertlm")
        file.writeBytes(litertlmBytes(5000))
        assertTrue(ModelInstall.isValidModelFile(file, "litertlm"))
    }

    @Test fun `isValidModelFile rejects an empty file and a missing file`() {
        val empty = File(tempFolder.newFolder(), "empty.gguf")
        empty.writeBytes(ByteArray(0))
        assertFalse(ModelInstall.isValidModelFile(empty, "gguf"))
        assertFalse(ModelInstall.isValidModelFile(File(tempFolder.newFolder(), "nope.gguf"), "gguf"))
    }

    // mirror fallback + catalog integrity ---------------------------------------

    /** Answers by request host: mirror host gets [mirrorCode], official gets the body. */
    private fun clientByHost(mirrorCode: Int, bodyBytes: ByteArray): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val host = chain.request().url.host
                val code = if (host == "hf-mirror.com") mirrorCode else 200
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("M")
                    .body(
                        (if (code == 200) bodyBytes else ByteArray(0))
                            .toResponseBody("application/octet-stream".toMediaType()),
                    )
                    .header("Content-Length", if (code == 200) bodyBytes.size.toString() else "0")
                    .build()
            })
            .build()

    @Test fun `mirror HTTP failure falls back to official with a FellBack event`() = runBlocking {
        val body = ggufBytes(2000)
        val target = File(tempFolder.newFolder(), "model.gguf")
        val events = ModelInstall.download(
            client = clientByHost(mirrorCode = 404, bodyBytes = body),
            url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            target = target,
            mirror = ModelMirrors.HF_MIRROR,
        ).toList()
        assertTrue(events.any { it is ModelInstall.Progress.FellBack })
        val done = events.last() as ModelInstall.Progress.Done
        assertArrayEquals(body, target.readBytes())
        assertEquals(ModelInstall.sha256Hex(target), done.sha256)
    }

    @Test fun `mirror short download keeps the partial and does not fall back`() = runBlocking {
        // 镜像中途断流（Content-Length 声明 5000，只到 3000）：不跨源回退、保留 partial 供同主机续传。
        val full = ggufBytes(5000)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val mirror = chain.request().url.host == "hf-mirror.com"
                val bytes = if (mirror) full.copyOf(3000) else full
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
                    .header("Content-Length", full.size.toString())
                    .build()
            })
            .build()
        val target = File(tempFolder.newFolder(), "model.gguf")
        val events = ModelInstall.download(
            client = client,
            url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            target = target,
            mirror = ModelMirrors.HF_MIRROR,
        ).toList()
        assertFalse(events.any { it is ModelInstall.Progress.FellBack })
        val failed = events.last() as ModelInstall.Progress.Failed
        assertFalse(failed.retryable)
        assertFalse(target.exists())
        assertTrue(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `sha256 mismatch deletes the file and fails`() = runBlocking {
        val body = ggufBytes(2000)
        val target = File(tempFolder.newFolder(), "model.gguf")
        val events = ModelInstall.download(
            client = clientReturning(body, body.size.toLong()),
            url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            target = target,
            expectedSha256 = "0".repeat(64),
        ).toList()
        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
        assertFalse(File(target.absolutePath + ".partial").exists())
    }

    @Test fun `size mismatch deletes the file and fails`() = runBlocking {
        val body = ggufBytes(2000)
        val target = File(tempFolder.newFolder(), "model.gguf")
        val events = ModelInstall.download(
            client = clientReturning(body, body.size.toLong()),
            url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            target = target,
            expectedSizeBytes = body.size + 1L,
        ).toList()
        assertTrue(events.last() is ModelInstall.Progress.Failed)
        assertFalse(target.exists())
    }

    @Test fun `matching size and sha256 pass and Done carries the hash`() = runBlocking {
        val body = ggufBytes(2000)
        val dir = tempFolder.newFolder()
        val probe = File(dir, "probe.gguf").apply { writeBytes(body) }
        val sha = ModelInstall.sha256Hex(probe)
        val target = File(dir, "model.gguf")
        val events = ModelInstall.download(
            client = clientReturning(body, body.size.toLong()),
            url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            target = target,
            expectedSizeBytes = body.size.toLong(),
            expectedSha256 = sha,
        ).toList()
        val done = events.last() as ModelInstall.Progress.Done
        assertEquals(sha, done.sha256)
    }

    @Test fun `mirror resolve URLs do not resume against a branch`() {
        assertFalse(
            ModelInstall.canSafelyResume(
                "https://hf-mirror.com/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            ),
        )
        assertTrue(
            ModelInstall.canSafelyResume(
                "https://hf-mirror.com/Qwen/Qwen3-4B-GGUF/resolve/" +
                    "0123456789abcdef0123456789abcdef01234567/model.gguf",
            ),
        )
        assertTrue(ModelInstall.canSafelyResume("https://example.com/models/custom.gguf"))
    }

    @Test fun `canSafelyResume ignores query and encoding tricks`() {
        val commit = "0123456789abcdef0123456789abcdef01234567"
        assertFalse(
            ModelInstall.canSafelyResume(
                "https://hf-mirror.com/org/repo/resolve/main/a.gguf?x=/resolve/$commit/",
            ),
        )
        assertFalse(
            ModelInstall.canSafelyResume(
                "https://hf-mirror.com/org/repo/resolve%2Fmain%2Fa.gguf",
            ),
        )
        assertFalse(
            ModelInstall.canSafelyResume(
                "https://hf-mirror.com/org/repo/RESOLVE/main/a.gguf",
            ),
        )
        assertTrue(
            ModelInstall.canSafelyResume(
                "https://hf-mirror.com/org/repo/resolve/$commit/a.gguf",
            ),
        )
    }

    @Test fun `custom prefix mirror failure falls back to official without prefix`() = runBlocking {
        val body = ggufBytes(2000)
        val target = File(tempFolder.newFolder(), "model.gguf")
        val seenHosts = mutableListOf<String>()
        val seenPaths = mutableListOf<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val url = chain.request().url
                seenHosts += url.host
                seenPaths += url.encodedPath
                val code = if (url.host == "mirror.example.com") 404 else 200
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("M")
                    .body(
                        (if (code == 200) body else ByteArray(0))
                            .toResponseBody("application/octet-stream".toMediaType()),
                    )
                    .header("Content-Length", if (code == 200) body.size.toString() else "0")
                    .build()
            })
            .build()
        val custom = ModelMirrorSource("custom-x", "X", "https://mirror.example.com/hf")
        val events = ModelInstall.download(
            client = client,
            url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf",
            target = target,
            mirror = custom,
        ).toList()
        assertTrue(events.any { it is ModelInstall.Progress.FellBack })
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(listOf("mirror.example.com", "huggingface.co"), seenHosts)
        assertEquals("/hf/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf", seenPaths[0])
        assertEquals("/Qwen/Qwen3-4B-GGUF/resolve/main/model.gguf", seenPaths[1])
    }

    @Test fun `same mirror resumes a partial when final URL and ETag still match`() = runBlocking {
        val body = ggufBytes(2400)
        val url = "https://mirror-a.example.com/model.gguf"
        val target = File(tempFolder.newFolder(), "model.gguf")
        val prefix = seedInterruptedDownload(target, url, body, etag = "\"v1\"")
        val seenRanges = mutableListOf<String?>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                seenRanges += chain.request().header("Range")
                val tail = body.copyOfRange(prefix.size, body.size)
                scriptedResponse(
                    chain.request(), 206, tail, tail.size.toLong(),
                    mapOf("ETag" to "\"v1\"", "Content-Range" to "bytes ${prefix.size}-${body.size - 1}/${body.size}"),
                )
            })
            .build()
        val events = ModelInstall.download(client, url, target).toList()
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(listOf("bytes=${prefix.size}-"), seenRanges)
        assertArrayEquals(body, target.readBytes())
    }

    @Test fun `switching mirror URL discards partial and starts from byte zero`() = runBlocking {
        val body = ggufBytes(2400)
        val target = File(tempFolder.newFolder(), "model.gguf")
        seedInterruptedDownload(target, "https://mirror-a.example.com/model.gguf", body, etag = "\"v1\"")
        val newUrl = "https://mirror-b.example.com/model.gguf"
        var range: String? = "unset"
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                range = chain.request().header("Range")
                scriptedResponse(chain.request(), 200, body, body.size.toLong(), mapOf("ETag" to "\"v1\""))
            })
            .build()
        val events = ModelInstall.download(client, newUrl, target).toList()
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(null, range)
        assertArrayEquals(body, target.readBytes())
    }

    @Test fun `changed ETag in a 206 response discards partial and retries without Range`() = runBlocking {
        val body = ggufBytes(2400)
        val url = "https://mirror.example.com/model.gguf"
        val target = File(tempFolder.newFolder(), "model.gguf")
        val prefix = seedInterruptedDownload(target, url, body, etag = "\"v1\"")
        val seenRanges = mutableListOf<String?>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val range = chain.request().header("Range")
                seenRanges += range
                if (range != null) {
                    val tail = body.copyOfRange(prefix.size, body.size)
                    scriptedResponse(
                        chain.request(), 206, tail, tail.size.toLong(),
                        mapOf("ETag" to "\"v2\"", "Content-Range" to "bytes ${prefix.size}-${body.size - 1}/${body.size}"),
                    )
                } else {
                    scriptedResponse(chain.request(), 200, body, body.size.toLong(), mapOf("ETag" to "\"v2\""))
                }
            })
            .build()
        val events = ModelInstall.download(client, url, target).toList()
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(listOf("bytes=${prefix.size}-", null), seenRanges)
        assertArrayEquals(body, target.readBytes())
    }

    @Test fun `changed redirect destination in a 206 response discards partial`() = runBlocking {
        val body = ggufBytes(2400)
        val url = "https://mirror.example.com/model.gguf"
        val cdnOne = "https://cdn-one.example.com/model.gguf"
        val cdnTwo = "https://cdn-two.example.com/model.gguf"
        val target = File(tempFolder.newFolder(), "model.gguf")
        val prefix = seedInterruptedDownload(target, url, body, etag = "\"v1\"", responseUrl = cdnOne)
        val seenRanges = mutableListOf<String?>()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val range = chain.request().header("Range")
                seenRanges += range
                if (range != null) {
                    val tail = body.copyOfRange(prefix.size, body.size)
                    scriptedResponse(
                        chain.request(), 206, tail, tail.size.toLong(),
                        mapOf("ETag" to "\"v1\"", "Content-Range" to "bytes ${prefix.size}-${body.size - 1}/${body.size}"),
                        responseUrl = cdnTwo,
                    )
                } else {
                    scriptedResponse(
                        chain.request(), 200, body, body.size.toLong(), mapOf("ETag" to "\"v1\""),
                        responseUrl = cdnTwo,
                    )
                }
            })
            .build()
        val events = ModelInstall.download(client, url, target).toList()
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(listOf("bytes=${prefix.size}-", null), seenRanges)
        assertArrayEquals(body, target.readBytes())
    }

    @Test fun `partial without a validator is discarded before requesting a range`() = runBlocking {
        val body = ggufBytes(2400)
        val url = "https://mirror.example.com/model.gguf"
        val target = File(tempFolder.newFolder(), "model.gguf")
        seedInterruptedDownload(target, url, body)
        var range: String? = "unset"
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                range = chain.request().header("Range")
                scriptedResponse(chain.request(), 200, body, body.size.toLong())
            })
            .build()
        val events = ModelInstall.download(client, url, target).toList()
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(null, range)
        assertArrayEquals(body, target.readBytes())
    }

    @Test fun `partial from another host is discarded not resumed`() = runBlocking {
        val body = ggufBytes(2000)
        val dir = tempFolder.newFolder()
        val target = File(dir, "model.gguf")
        val partial = File(target.absolutePath + ".partial")
        partial.writeBytes(ByteArray(500) { 0x55 })
        ModelInstall.writePartialMeta(
            partial,
            ModelInstall.PartialMeta("other.example.com", null, null),
        )
        var rangeHeader: String? = "unset"
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                rangeHeader = chain.request().header("Range")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("M")
                    .body(body.toResponseBody("application/octet-stream".toMediaType()))
                    .header("Content-Length", body.size.toString())
                    .build()
            })
            .build()
        val commit = "a".repeat(40)
        val events = ModelInstall.download(
            client = client,
            url = "https://huggingface.co/org/repo/resolve/$commit/model.gguf",
            target = target,
        ).toList()
        assertTrue(events.last() is ModelInstall.Progress.Done)
        assertEquals(null, rangeHeader)
        assertArrayEquals(body, target.readBytes())
    }

    @Test
    fun `second download to same target fails visibly while first is in flight`() = runBlocking {
        val target = File(tempFolder.newFolder("models"), "model.gguf")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val body = ByteArray(1024) { 0x47 }
        // GGUF magic so the first download can complete after release.
        "GGUF".toByteArray().copyInto(body)
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                entered.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/octet-stream".toMediaType()))
                    .header("Content-Length", body.size.toString())
                    .build()
            })
            .build()
        val firstEvents = java.util.concurrent.atomic.AtomicReference<List<ModelInstall.Progress>>()
        val first = Thread {
            firstEvents.set(
                runBlocking {
                    ModelInstall.download(client, "https://example.com/model.gguf", target).toList()
                }
            )
        }.apply { start() }
        assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val second = ModelInstall.download(client, "https://example.com/model.gguf", target).toList()
        val failed = second.single() as ModelInstall.Progress.Failed
        assertTrue(failed.cause is ModelInstall.AlreadyDownloadingException)
        assertEquals("model.gguf", (failed.cause as ModelInstall.AlreadyDownloadingException).fileName)
        release.countDown()
        first.join(15_000)
        assertTrue(firstEvents.get().last() is ModelInstall.Progress.Done)
        // Guard released: a later download to the same target runs again.
        val third = ModelInstall.download(client, "https://example.com/model.gguf", target).toList()
        assertTrue(third.last() is ModelInstall.Progress.Done)
    }
}
