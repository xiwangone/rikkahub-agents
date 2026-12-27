package me.rerere.locallm

import android.content.Context
import me.rerere.common.log.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream

private const val TAG = "ModelInstall"

/**
 * Downloads a local-LLM model file from a URL into app-private storage.
 *
 * Resume-aware: a leftover `.partial` from a prior interrupted attempt triggers a
 * `Range: bytes=<existing-size>-` request, the server's 206 Partial Content response is
 * appended in place, and progress emits start at the resumed offset. Server-side fall-
 * backs: 200 OK → silently overwrite from 0; 416 → delete + signal restart-needed.
 *
 * Atomic rename to the final filename only on success, after a magic-byte integrity
 * check. Cancel-safe: a cancelled coroutine leaves no partial file (it is deleted on
 * failure paths and never renamed on cancellation before [Progress.Done]).
 *
 * Files land under `${context.filesDir}/local-models/litert/<basename>`.
 */
object ModelInstall {

    private const val LOCAL_MODELS_DIRNAME = "local-models"

    /**
     * 正在下载的目标路径集合（规范化绝对路径）。
     *
     * `.partial` 是按目标派生的固定名（断点续传靠它找回上次进度），同一目标
     * 并发两次下载会往同一个 partial 里交错写、拼出坏文件。同目标第二次下载
     * 直接以 [Progress.Failed] 明示拒绝，不排队也不覆盖；不同目标互不影响。
     */
    private val inFlightTargets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Progress events emitted by [download]. Terminal events are [Done] and [Failed].
     */
    /** Same-target concurrent download refusal; UI maps this to localized text. */
    class AlreadyDownloadingException(val fileName: String) : IllegalStateException(
        "This model is already downloading: $fileName. Wait for it to finish before starting again."
    )

    sealed class Progress {
        data class Started(val totalBytes: Long?) : Progress()
        data class Tick(val bytesRead: Long, val totalBytes: Long?) : Progress()

        /** The selected mirror failed and the download is retrying against the
         *  official source. Emitted so the UI can say so instead of silently
         *  switching hosts mid-download. [failedHost] names the mirror that failed. */
        data class FellBack(val failedHost: String) : Progress()

        /** [sha256] is the downloaded file's hash, always computed: catalog installs
         *  compare it against the registered value, manual installs surface it so the
         *  user can verify a file from a source they chose themselves. */
        data class Done(val file: File, val sha256: String? = null) : Progress()

        /** [retryable] marks failures a different host could plausibly fix (connect,
         *  timeout, HTTP error, wrong bytes from a mirror). The mirror fallback in
         *  [download] keys off it; other failures surface immediately. A mid-body
         *  read interruption or short download is NOT retryable: falling back would
         *  delete the partial and defeat resume on the same host. */
        data class Failed(val cause: Throwable, val retryable: Boolean = false) : Progress()
    }

    /**
     * Normalise a HuggingFace URL so that both the viewer (blob) form and the direct
     * download (resolve) form work.
     *
     * HuggingFace "view file" URLs look like:
     *   https://huggingface.co/<user>/<repo>/blob/main/<file>
     * The actual download URL is:
     *   https://huggingface.co/<user>/<repo>/resolve/main/<file>
     *
     * Pasting the viewer URL into the manual-install field would previously succeed
     * HTTP-wise (200 OK) but return an HTML page, not the model binary. This transform
     * converts blob → resolve for any huggingface.co path. Non-HF URLs are returned
     * unchanged.
     *
     * Note the rewritten URL still names a branch (e.g. /resolve/main/), not a commit:
     * the file can move between two download attempts. Resume against such a URL is
     * therefore refused (see [canSafelyResume]) — only /resolve/<40-hex-commit>/
     * URLs are treated as immutable.
     */
    fun normalizeHuggingFaceUrl(url: String, extraHosts: Set<String> = emptySet()): String {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()
            ?: return url
        val known = host == ModelMirrors.OFFICIAL_HOST || host == ModelMirrors.HF_MIRROR_HOST ||
            extraHosts.any { it.equals(host, ignoreCase = true) }
        if (!known) return url
        // Single regex handles all branches (main, dev, v1, etc.); the earlier literal
        // replace for /blob/main/ was redundant since the regex already covers it.
        return url.replace(Regex("/blob/([^/]+)/")) { m -> "/resolve/${m.groupValues[1]}/" }
    }

    /**
     * Whether a leftover `.partial` may be resumed against [normalizedUrl].
     *
     * A HuggingFace `/resolve/<branch>/` URL names a moving target: the branch can
     * advance between two attempts, and resuming would splice the old partial's bytes
     * with the new revision's bytes into one file. The header magic check only looks
     * at the first bytes (which come from the old partial), so the mix would pass
     * validation and register as a working model. Only a full 40-hex commit hash in
     * the resolve path pins the file, so only that form may resume. Non-HuggingFace
     * URLs carry no pinning signal either way and keep the previous resume behaviour.
     */
    fun canSafelyResume(normalizedUrl: String): Boolean {
        // Any /resolve/<rev>/ path is a moving target unless <rev> is a pinned commit,
        // whatever host serves it: a mirror syncing a newer revision between attempts
        // splices exactly like the official host advancing a branch would. Only the
        // decoded path segments count: a pinned-looking string in the query, an
        // encoded slash, or upper-case RESOLVE must not smuggle a branch URL past.
        val rawPath = runCatching { java.net.URI(normalizedUrl).rawPath }.getOrNull()
            ?: return false
        val segments = percentDecode(rawPath).lowercase()
            .split('/').filter { it.isNotEmpty() }
        val resolveAt = segments.indexOf("resolve")
        if (resolveAt < 0) return true
        val rev = segments.getOrNull(resolveAt + 1) ?: return false
        return rev.length == 40 && rev.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun percentDecode(segment: String): String {
        if (!segment.contains('%')) return segment
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < segment.length) {
            val c = segment[i]
            if (c == '%' && i + 2 < segment.length) {
                val hex = segment.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.write(hex)
                    i += 3
                    continue
                }
            }
            bytes.write(c.code)
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    fun isValidDownloadUrl(url: String): Boolean {
        if (url.isBlank()) return false
        return runCatching {
            val parsed = java.net.URI(url)
            parsed.scheme == "https" && parsed.host?.isNotBlank() == true
        }.getOrDefault(false)
    }

    fun runtimeForExtension(extension: String): LocalRuntime? = when (extension.lowercase()) {
        "litertlm" -> LocalRuntime.LiteRT
        "gguf" -> LocalRuntime.LlamaCpp
        else -> null
    }

    fun extractFileNameFromUrl(url: String): String {
        val withoutQuery = url.substringBefore('?').substringBefore('#')
        val raw = withoutQuery.substringAfterLast('/')
        // Reject anything that could escape the model directory or name the directory
        // itself: "..", ".", an empty segment, or a segment carrying a path separator.
        // Callers treat an empty result as "no usable file name in this URL".
        if (raw.isBlank() || raw == "." || raw == "..") return ""
        if (raw.contains('/') || raw.contains('\\')) return ""
        return raw
    }

    fun targetFile(baseDir: File, runtime: LocalRuntime, fileName: String): File {
        val sub = when (runtime) {
            LocalRuntime.LiteRT -> "litert"
            LocalRuntime.LlamaCpp -> "llamacpp"
        }
        // Never let a hostile or empty file name resolve to the model directory
        // itself (or its parent): fall back to a plain file name in that case.
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
            .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "model"
        return File(File(baseDir, sub), safeName)
    }

    fun localModelsDir(context: Context): File =
        File(context.filesDir, LOCAL_MODELS_DIRNAME).apply { mkdirs() }

    /**
     * Returns true if [firstBytes] looks like a valid file of the type implied by
     * [extension]. Used as a post-download integrity check to refuse files that
     * downloaded successfully but whose contents are wrong (sparse-fill, server
     * misroute, partial corruption, etc.).
     */
    fun isValidMagicForExtension(extension: String, firstBytes: ByteArray): Boolean {
        if (firstBytes.size < 4) return false
        return when (extension.lowercase()) {
            "litertlm", "tflite", "task" -> {
                // LiteRT-LM files start with ASCII "LITERTLM"
                // (0x4c 0x49 0x54 0x45 0x52 0x54 0x4c 0x4d).
                // .tflite / .task files start with TFL3 (0x54 0x46 0x4c 0x33) at offset 4 in the
                // FlatBuffer header (offset 0..3 is the size prefix). The simplest check: first
                // 8 bytes are "LITERTLM" OR bytes 4..7 are "TFL3". Reject all-zero, all-FF,
                // or HTML-like first bytes.
                val isLitertlm = firstBytes.size >= 8 &&
                    firstBytes[0] == 0x4c.toByte() && firstBytes[1] == 0x49.toByte() &&
                    firstBytes[2] == 0x54.toByte() && firstBytes[3] == 0x45.toByte() &&
                    firstBytes[4] == 0x52.toByte() && firstBytes[5] == 0x54.toByte() &&
                    firstBytes[6] == 0x4c.toByte() && firstBytes[7] == 0x4d.toByte()
                val isTflite = firstBytes.size >= 8 &&
                    firstBytes[4] == 0x54.toByte() && firstBytes[5] == 0x46.toByte() &&
                    firstBytes[6] == 0x4c.toByte() && firstBytes[7] == 0x33.toByte()
                isLitertlm || isTflite
            }
            "gguf" -> {
                // GGUF files start with the ASCII magic "GGUF"
                // (0x47 0x47 0x55 0x46). A truncated download or an HTML error page
                // served in its place falls through to this arm without it and was
                // previously accepted as a model.
                firstBytes[0] == 0x47.toByte() && firstBytes[1] == 0x47.toByte() &&
                    firstBytes[2] == 0x55.toByte() && firstBytes[3] == 0x46.toByte()
            }
            else -> {
                // Unknown extension — accept by default but reject obvious zeros / HTML.
                !looksLikeHtml(firstBytes, firstBytes.size) && firstBytes.any { it != 0x00.toByte() }
            }
        }
    }

    /**
     * Re-validates an already-imported model file on disk by its header magic bytes.
     * The import copy validates before renaming into place, but registration is a
     * separate step that must not trust the copy alone: a file replaced or truncated
     * between copy and registration must fail here instead of being registered and
     * auto-enabled as a working model.
     */
    fun isValidModelFile(file: File, extension: String): Boolean {
        if (!file.isFile) return false
        val firstBytes = ByteArray(16)
        val bytesRead = runCatching {
            file.inputStream().use { it.read(firstBytes) }
        }.getOrDefault(-1)
        if (bytesRead <= 0) return false
        return isValidMagicForExtension(extension, firstBytes.copyOf(bytesRead))
    }

    /**
     * Download [url] into [target], emitting progress as it goes. Atomic rename to
     * [target] only on success after a magic-byte integrity check.
     *
     * Resume logic is intentionally omitted in v1 (Phase 22A). Always starts fresh —
     * any leftover .partial file is deleted before the request is issued. Resume with
     * proper FileOutputStream(file, append=true) handling comes in 22B.
     *
     * Root cause of the previous sparse-file corruption: the old resume path called
     * File.outputStream() (which is FileOutputStream(file, append=false) — truncates to
     * zero on open) and then seeked the resulting FileChannel to `existing` bytes past
     * EOF. This produced a file of the right total length where bytes 0..existing were
     * all-zero (sparse fill) and the real data started at offset `existing`.
     *
     * HuggingFace blob URLs are automatically normalised to resolve URLs before the
     * request is issued. Callers may also pre-normalise with [normalizeHuggingFaceUrl].
     */
    /**
     * Downloads [url] to [target], optionally through a mirror source.
     *
     * When [mirror] is set and [url] is HuggingFace-shaped, the host is swapped for the
     * mirror's (path unchanged). If that attempt fails in a way another host could fix
     * (connect/timeout/HTTP error, or bytes that fail the size/sha256 check), the
     * download retries once against the official host and emits [Progress.FellBack] so
     * the switch is visible, never silent. A manually pasted non-HF URL is never
     * rerouted and never falls back.
     *
     * [expectedSizeBytes] / [expectedSha256] come from the curated catalogs. A mismatch
     * deletes the partial and fails loudly: a mirror serving wrong bytes must not
     * register as a working model.
     */
    fun download(
        client: OkHttpClient,
        url: String,
        target: File,
        expectedSizeBytes: Long? = null,
        expectedSha256: String? = null,
        mirror: ModelMirrorSource? = null,
    ): Flow<Progress> = flow {
        val inFlightKey = target.canonicalPath
        if (!inFlightTargets.add(inFlightKey)) {
            emit(
                Progress.Failed(AlreadyDownloadingException(target.name))
            )
            return@flow
        }
        try {
            downloadGuarded(client, url, target, expectedSizeBytes, expectedSha256, mirror)
                .collect { emit(it) }
        } finally {
            inFlightTargets.remove(inFlightKey)
        }
    }.flowOn(Dispatchers.IO)

    private fun downloadGuarded(
        client: OkHttpClient,
        url: String,
        target: File,
        expectedSizeBytes: Long?,
        expectedSha256: String?,
        mirror: ModelMirrorSource?,
    ): Flow<Progress> = flow {
        val mirrorHost = mirror?.let {
            runCatching { java.net.URI(it.baseUrl).host }.getOrNull()
        }
        val normalized = normalizeHuggingFaceUrl(url, setOfNotNull(mirrorHost))
        val primary = if (mirror != null) ModelMirrors.applySource(normalized, mirror) else normalized
        // Fallback is computed from the pre-mirror URL, never from primary: a custom
        // source may carry a path prefix, and swapping only the host of primary
        // would request that prefix from the official host and 404.
        val fallback = when {
            primary == normalized -> ModelMirrors.officialForm(primary)
            ModelMirrors.isHuggingFaceShaped(normalized) -> normalized
            else -> ModelMirrors.officialForm(normalized)
        }?.takeIf { it != primary }
        var fellBack = false
        downloadOnce(client, primary, target, expectedSizeBytes, expectedSha256).collect { p ->
            if (p is Progress.Failed && p.retryable && fallback != null && !fellBack) {
                fellBack = true
                val failedHost = runCatching { java.net.URI(primary).host }.getOrNull().orEmpty()
                AppLogger.w(TAG, "Mirror $failedHost failed (${p.cause.message}); retrying official source")
                emit(Progress.FellBack(failedHost))
                // Bytes from the failed host must not splice with the official retry.
                deletePartial(File(target.absolutePath + ".partial"))
                downloadOnce(client, fallback, target, expectedSizeBytes, expectedSha256).collect { emit(it) }
            } else {
                emit(p)
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun downloadOnce(
        client: OkHttpClient,
        url: String,
        target: File,
        expectedSizeBytes: Long?,
        expectedSha256: String?,
    ): Flow<Progress> = flow {
        target.parentFile?.mkdirs()
        if (target.exists() && target.isDirectory) {
            emit(Progress.Failed(IllegalStateException(
                "Download target is a directory, not a file: ${target.absolutePath}"
            )))
            return@flow
        }
        val partial = File(target.absolutePath + ".partial")
        // Resume only when the sidecar identifies this exact request URL and has a
        // validator (or the caller's trusted catalog SHA-256). The final redirect URL
        // and validator are checked again against a 206 response before appending:
        // mirrors/CDNs may serve different objects despite an unchanged request host.
        //
        // The per-commit guarantee only holds for a pinned commit hash in the resolve
        // path. A branch name (e.g. /resolve/main/) can move between attempts, and
        // resuming against it would splice two revisions into one file that still
        // passes the header magic check — so an unpinned URL restarts from zero
        // instead of resuming (see canSafelyResume).
        val normalized = normalizeHuggingFaceUrl(url)
        val requestHost = runCatching { java.net.URI(normalized).host }.getOrNull()?.lowercase()
        var resumeFrom = if (partial.exists() && partial.length() > 0) partial.length() else 0L
        // Bind partial bytes to the complete source URL, not merely the host. Legacy
        // sidecars and partials without a validator are deliberately not resumable.
        val partialMeta = readPartialMeta(partial)
        val expectedSha = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val matchingTrustedDigest = expectedSha != null &&
            partialMeta?.expectedSha256?.equals(expectedSha, ignoreCase = true) == true
        val hasStoredValidator = usableEtag(partialMeta?.etag) != null || partialMeta?.lastModified != null
        if (resumeFrom > 0 && (
                partialMeta?.host != requestHost ||
                    partialMeta?.requestUrlHash != urlFingerprint(normalized) ||
                    (!hasStoredValidator && !matchingTrustedDigest)
                )
        ) {
            AppLogger.w(
                TAG,
                "Partial file source or validator does not match the requested URL; " +
                    "discarding $resumeFrom partial bytes and restarting from 0",
            )
            deletePartial(partial)
            resumeFrom = 0L
        }
        if (resumeFrom > 0 && !canSafelyResume(normalized)) {
            AppLogger.w(
                TAG,
                "Partial file exists but $normalized is not pinned to a commit hash; " +
                    "discarding $resumeFrom partial bytes and restarting from 0 so a " +
                    "branch update cannot splice two revisions into one file",
            )
            deletePartial(partial)
            resumeFrom = 0L
        }

        val requestBuilder = Request.Builder().url(normalized)
        if (resumeFrom > 0) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
            // If-Range makes the server answer 200 (full body) instead of 206 when
            // the file changed since the partial was written; the 200 path below
            // then overwrites instead of splicing.
            (usableEtag(partialMeta?.etag) ?: partialMeta?.lastModified)?.let {
                requestBuilder.header("If-Range", it)
            }
        }
        val request = requestBuilder.build()
        // Never let a mirror bounce an https download down to plain http, whatever
        // client the caller handed in.
        val guardedClient = client.newBuilder().followSslRedirects(false).build()

        // Connect/DNS/timeout failures throw here, before any response exists. They are
        // the canonical mirror-fallback trigger, so they emit Failed(retryable) instead
        // of propagating out of the flow.
        var response = try {
            guardedClient.newCall(request).execute()
        } catch (e: java.io.IOException) {
            AppLogger.w(TAG, "Download connect failed for $normalized: ${e.message}")
            emit(Progress.Failed(e, retryable = true))
            return@flow
        }
        if (resumeFrom > 0 && response.code == 206) {
            // The final (post-redirect) URL must be the one that produced the
            // partial, and either a strong validator must still match or a
            // trusted catalog digest must cover the whole file. A changed
            // redirect destination restarts even if the ETag happens to match:
            // a different host may serve different bytes under the same tag.
            val storedEtag = usableEtag(partialMeta?.etag)
            val storedLastModified = partialMeta?.lastModified
            val validatorMatches = partialMeta != null &&
                (storedEtag != null || storedLastModified != null) &&
                (storedEtag == null || storedEtag == usableEtag(response.header("ETag"))) &&
                (storedLastModified == null || storedLastModified == response.header("Last-Modified"))
            val responseMetaMatches = partialMeta != null &&
                partialMeta.requestUrlHash == urlFingerprint(normalized) &&
                partialMeta.finalUrlHash == urlFingerprint(response.request.url.toString()) &&
                (validatorMatches || matchingTrustedDigest)
            if (!responseMetaMatches) {
                AppLogger.w(TAG, "Resume response source or validator changed; restarting")
                response.close()
                deletePartial(partial)
                resumeFrom = 0L
                val freshRequest = Request.Builder().url(normalized).build()
                response = try {
                    guardedClient.newCall(freshRequest).execute()
                } catch (e: java.io.IOException) {
                    emit(Progress.Failed(e, retryable = true))
                    return@flow
                }
            }
        }
        response.use { response ->
            val finalUrl = response.request.url
            if (normalized.startsWith("https://") && !finalUrl.isHttps) {
                AppLogger.w(TAG, "Download refused: https request redirected to $finalUrl")
                emit(Progress.Failed(
                    IllegalStateException("Download source redirected to a non-https address."),
                    retryable = true,
                ))
                return@flow
            }
            // 416 Range Not Satisfiable — partial bigger than server file (corruption or
            // server-side replacement). Restart fresh.
            if (response.code == 416 && resumeFrom > 0) {
                AppLogger.w(TAG, "Server returned 416 (Range Not Satisfiable) — partial=$resumeFrom; restarting from 0")
                deletePartial(partial)
                // Fall through to a clean retry by emitting Failed + letting the caller retry.
                emit(Progress.Failed(IllegalStateException(
                    "Existing partial file no longer matches server. Tap Install again to restart."
                )))
                return@flow
            }
            if (!response.isSuccessful) {
                AppLogger.w(TAG, "Download failed: HTTP ${response.code} for $normalized")
                emit(Progress.Failed(IllegalStateException("HTTP ${response.code}"), retryable = true))
                return@flow
            }

            // Reject HTML responses immediately — a 200 OK from HuggingFace viewer pages,
            // Cloudflare error pages, etc. would otherwise land silently as an HTML file.
            val contentType = response.header("Content-Type").orEmpty()
            if (contentType.startsWith("text/html") || contentType.startsWith("application/xhtml")) {
                AppLogger.w(TAG, "Download rejected: HTML content-type '$contentType' for $normalized")
                emit(Progress.Failed(IllegalStateException(
                    "Server returned an HTML page, not a model file. " +
                    "Use a /resolve/ URL — for HuggingFace, /blob/ paths auto-rewrite to /resolve/."
                ), retryable = true))
                return@flow
            }

            // 206 Partial Content means the server honoured our Range header → append to
            // the existing partial. 200 OK means the server ignored the Range header (or
            // we didn't send one) → overwrite the partial from byte 0. Total file size
            // comes from Content-Range when resuming (`bytes 1024-4095/4096`); from
            // Content-Length when fresh.
            val isResume = response.code == 206 && resumeFrom > 0
            val total: Long? = if (isResume) {
                response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            } else {
                response.header("Content-Length")?.toLongOrNull()
            }
            emit(Progress.Started(total))
            writePartialMeta(
                partial,
                PartialMeta(
                    host = requestHost.orEmpty(),
                    etag = response.header("ETag"),
                    lastModified = response.header("Last-Modified"),
                    requestUrlHash = urlFingerprint(normalized),
                    finalUrlHash = urlFingerprint(finalUrl.toString()),
                    expectedSha256 = expectedSha,
                ),
            )

            val effectiveResumeFrom = if (isResume) resumeFrom else 0L
            if (effectiveResumeFrom > 0) {
                // Surface the current bytes-on-disk so the UI's first tick shows the
                // right starting percentage instead of jumping from 0% to the resumed
                // figure on the next data chunk.
                emit(Progress.Tick(effectiveResumeFrom, total))
            } else if (resumeFrom > 0) {
                // We sent Range but server returned 200 — clear the partial so we don't
                // double-write its old contents.
                AppLogger.w(TAG, "Server returned 200 (Range not honoured); restarting partial from 0")
                deletePartial(partial)
            }

            val body = response.body

            // Skip the HTML magic-byte sniff when resuming — those bytes are already on
            // disk from the prior attempt, and the body now starts mid-file. A false
            // positive would otherwise nuke valid partials.
            var sniffed = isResume
            var bailed = false
            // FileOutputStream(file, append=true) when resuming so we extend rather than
            // truncate. partial.outputStream() truncates implicitly.
            val out = if (isResume) {
                java.io.FileOutputStream(partial, /* append = */ true)
            } else {
                partial.outputStream()
            }
            // Wrap the read loop. SocketException ("Software caused connection abort"),
            // SSL handshake errors, and IOException all happen mid-stream when the OS
            // tears down the socket — user backgrounded the app, WiFi flipped, server
            // closed the connection, etc. Without this catch the throw propagates up
            // through .collect{}, lands on whatever dispatcher the collector runs on
            // (Main, in our case), and crashes the process. The partial bytes already
            // on disk are intact and resumable on the next Install tap because of the
            // Range-resume logic above.
            var totalRead = effectiveResumeFrom
            val ioFailure: Throwable? = try {
                out.use { sink ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (!sniffed) {
                                sniffed = true
                                if (looksLikeHtml(buf, n)) {
                                    bailed = true
                                    break
                                }
                            }
                            sink.write(buf, 0, n)
                            totalRead += n
                            emit(Progress.Tick(totalRead, total))
                        }
                    }
                }
                null
            } catch (e: java.io.IOException) {
                e
            }
            if (ioFailure != null) {
                AppLogger.w(TAG, "Download read interrupted: ${ioFailure::class.simpleName}: ${ioFailure.message}")
                emit(Progress.Failed(java.io.IOException(
                    "Download interrupted (${ioFailure::class.simpleName}: ${ioFailure.message}). " +
                    "Tap Install again to resume from where it stopped.",
                    ioFailure,
                    // 读取中断不跨源回退：回退会删 partial，断点续传失效；留给同主机续传。
                ), retryable = false))
                return@flow
            }

            if (bailed) {
                deletePartial(partial)
                AppLogger.w(TAG, "Download aborted: HTML magic bytes detected in response body for $normalized")
                emit(Progress.Failed(IllegalStateException(
                    "Server returned an HTML page (magic-byte check failed). Check the URL."
                ), retryable = true))
                return@flow
            }

            // The read loop above treats a clean EOF (n <= 0) as "done", but a server or
            // proxy can close the connection early without ever throwing - the socket just
            // ends. Content-Length (or, resuming, Content-Range's total) is the only way to
            // tell that apart from a real completed download; without this check a short
            // read silently passed the magic-byte check below whenever the truncation
            // landed after the first few bytes, and got registered as a working model.
            if (total != null && totalRead < total) {
                AppLogger.w(TAG, "Download short: got $totalRead of $total bytes for $normalized")
                emit(Progress.Failed(java.io.IOException(
                    "Download incomplete: received $totalRead of $total bytes. " +
                    "Tap Install again to resume from where it stopped."
                    // 下载不完整同样保留 partial、不跨源回退，下次在同一主机续传。
                ), retryable = false))
                return@flow
            }
            if (total == null) {
                // No Content-Length / Content-Range total was declared, so a truncated
                // transfer is indistinguishable from a complete one. Record that the
                // file's integrity was NOT verified beyond the header magic check below
                // instead of silently registering it as a good model.
                AppLogger.w(
                    TAG,
                    "Download finished without a declared total size for $normalized; " +
                        "integrity verified by header magic bytes only, truncation past " +
                        "the header cannot be detected for this file",
                )
            }

            // Post-download magic-byte validation: ensure the file we just wrote is
            // actually a valid model file. Catches sparse-file / partial-write
            // corruption, server misroutes, and other ways the bytes can go wrong.
            val ext = target.name.substringAfterLast('.', "").lowercase()
            val firstBytes = ByteArray(16)
            val bytesRead = partial.inputStream().use { it.read(firstBytes) }
            if (bytesRead > 0 && !isValidMagicForExtension(ext, firstBytes.copyOf(bytesRead))) {
                val hexDump = firstBytes.take(8).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
                AppLogger.w(TAG, "Magic-byte check failed for .$ext — first bytes: $hexDump ($normalized)")
                deletePartial(partial)
                emit(Progress.Failed(IllegalStateException(
                    "Downloaded file does not have the expected magic bytes for .$ext " +
                    "(starts with: $hexDump). " +
                    "The server may have served the wrong content, or the download was corrupted."
                ), retryable = true))
                return@flow
            }

            // Catalog integrity: exact size and sha256 registered from the publisher's
            // file listing. This is what makes a mirror safe to use — wrong bytes from
            // any host fail here, delete the partial, and (via retryable) fall back to
            // the official source once. The hash is computed either way so manual
            // installs can surface it for the user to verify themselves.
            val actualSize = partial.length()
            if (expectedSizeBytes != null && actualSize != expectedSizeBytes) {
                AppLogger.w(TAG, "Size check failed: got $actualSize, expected $expectedSizeBytes ($normalized)")
                val cleaned = deletePartial(partial)
                emit(Progress.Failed(IllegalStateException(
                    "Downloaded file size mismatch: got $actualSize bytes, expected $expectedSizeBytes. " +
                    "The source may have served the wrong file; nothing was installed." +
                    if (cleaned) "" else " The partial file could not be deleted: ${partial.absolutePath}"
                ), retryable = true))
                return@flow
            }
            val sha256 = sha256Hex(partial)
            if (expectedSha256 != null && !sha256.equals(expectedSha256, ignoreCase = true)) {
                AppLogger.w(TAG, "sha256 check failed: got $sha256, expected $expectedSha256 ($normalized)")
                val cleaned = deletePartial(partial)
                emit(Progress.Failed(IllegalStateException(
                    "Downloaded file sha256 mismatch (got $sha256). " +
                    "The source may have served the wrong or corrupted file; nothing was installed." +
                    if (cleaned) "" else " The partial file could not be deleted: ${partial.absolutePath}"
                ), retryable = true))
                return@flow
            }

            if (target.exists()) target.delete()
            val renamed = partial.renameTo(target)
            if (!renamed) {
                // renameTo() returns false silently on cross-partition moves or permission errors.
                AppLogger.e(TAG, "Rename failed: ${partial.absolutePath} -> ${target.absolutePath}")
                deletePartial(partial)
                emit(Progress.Failed(IllegalStateException(
                    "Failed to move downloaded file to its final location: ${target.absolutePath}. " +
                    "Check available storage and permissions."
                )))
                return@flow
            }
            runCatching { partialMetaFile(partial).delete() }
            AppLogger.i(TAG, "Download complete: ${target.absolutePath}")
            emit(Progress.Done(target, sha256))
        }
    }.flowOn(Dispatchers.IO)

    /** Provenance of a `.partial`: which host wrote it and its validators. */
    internal data class PartialMeta(
        val host: String,
        val etag: String?,
        val lastModified: String?,
        val requestUrlHash: String? = null,
        val finalUrlHash: String? = null,
        val expectedSha256: String? = null,
    )

    private fun urlFingerprint(url: String): String = java.security.MessageDigest
        .getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun usableEtag(etag: String?): String? =
        etag?.takeUnless { it.startsWith("W/", ignoreCase = true) }

    internal fun partialMetaFile(partial: File): File = File(partial.absolutePath + ".meta")

    internal fun writePartialMeta(partial: File, meta: PartialMeta) {
        runCatching {
            partialMetaFile(partial).writeText(
                listOf(
                    "v2",
                    meta.host,
                    meta.etag.orEmpty(),
                    meta.lastModified.orEmpty(),
                    meta.requestUrlHash.orEmpty(),
                    meta.finalUrlHash.orEmpty(),
                    meta.expectedSha256.orEmpty(),
                )
                    .joinToString("\n"),
            )
        }
    }

    internal fun readPartialMeta(partial: File): PartialMeta? {
        val file = partialMetaFile(partial)
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.firstOrNull()?.trim() != "v2") return null
        val host = lines.getOrNull(1)?.trim()?.lowercase().orEmpty()
        if (host.isEmpty()) return null
        return PartialMeta(
            host = host,
            etag = lines.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() },
            lastModified = lines.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() },
            requestUrlHash = lines.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() },
            finalUrlHash = lines.getOrNull(5)?.trim()?.takeIf { it.isNotEmpty() },
            expectedSha256 = lines.getOrNull(6)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /** Deletes the partial and its provenance sidecar. Returns false when the
     *  partial itself could not be removed; the sidecar is removed either way,
     *  so a leftover partial can never be resumed as a trusted prefix. */
    internal fun deletePartial(partial: File): Boolean {
        val removed = runCatching { !partial.exists() || partial.delete() }
            .getOrDefault(false)
        runCatching { partialMetaFile(partial).delete() }
        if (!removed) {
            AppLogger.e(TAG, "Could not delete partial file ${partial.absolutePath}")
        }
        return removed
    }

    /** Streaming sha256 of [file] as lowercase hex. */
    fun sha256Hex(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /**
     * Copies [input] into [target], emitting the same [Progress] events as [download]. Used
     * to import a model file the user already has on-device (SAF file picker): there is
     * nothing to fetch or resume, just a local stream copy, but sharing [Progress] lets
     * callers register a finished import exactly like a finished download.
     *
     * The magic-byte check runs against [expectedExtension] on the FIRST bytes read, before
     * anything is written to disk — a mis-picked file fails immediately instead of after
     * copying gigabytes for nothing. [expectedExtension] is passed explicitly rather than
     * derived from [target]'s name, since the picker lets the user choose any file regardless
     * of its own claimed name/extension.
     */
    fun copyFromStream(
        input: InputStream,
        target: File,
        totalBytes: Long?,
        expectedExtension: String,
    ): Flow<Progress> = flow {
        target.parentFile?.mkdirs()
        if (target.exists() && target.isDirectory) {
            emit(Progress.Failed(IllegalStateException(
                "Import target is a directory, not a file: ${target.absolutePath}"
            )))
            return@flow
        }
        val partial = File(target.absolutePath + ".partial")
        emit(Progress.Started(totalBytes))

        var invalidMagic = false
        var totalRead = 0L
        val ioFailure: Throwable? = try {
            input.use { source ->
                partial.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024)
                    // InputStream.read(ByteArray) is only guaranteed to return at least one
                    // byte, not eight — a network-backed SAF provider (Google Drive and
                    // similar) can hand back 1-3 bytes on the very first read. Accumulate
                    // across reads into a dedicated 8-byte buffer until either 8 bytes are
                    // in hand or the stream hits EOF, then validate once. Eight bytes are
                    // required because the "LITERTLM" magic is 8 bytes and the "TFL3"
                    // marker sits at bytes 4..7; a 4-byte buffer could never validate a
                    // .litertlm file. Every byte read during accumulation is still
                    // written to sink below, so the copy stays byte-exact regardless of
                    // how the reads happen to chunk.
                    val sniffBuf = ByteArray(8)
                    var sniffLen = 0
                    var sniffed = false
                    while (true) {
                        val n = source.read(buf)
                        if (n <= 0) {
                            // EOF before 8 bytes accumulated (including a 0-byte file, where
                            // sniffLen stays 0): validate whatever was collected.
                            // isValidMagicForExtension rejects anything shorter than 4 bytes,
                            // and .litertlm additionally needs the full 8-byte magic.
                            if (!sniffed) {
                                sniffed = true
                                if (!isValidMagicForExtension(expectedExtension, sniffBuf.copyOf(sniffLen))) {
                                    invalidMagic = true
                                }
                            }
                            break
                        }
                        sink.write(buf, 0, n)
                        totalRead += n
                        emit(Progress.Tick(totalRead, totalBytes))
                        if (!sniffed) {
                            val need = (8 - sniffLen).coerceAtMost(n)
                            System.arraycopy(buf, 0, sniffBuf, sniffLen, need)
                            sniffLen += need
                            if (sniffLen >= 8) {
                                sniffed = true
                                if (!isValidMagicForExtension(expectedExtension, sniffBuf)) {
                                    invalidMagic = true
                                    break
                                }
                            }
                        }
                    }
                }
            }
            null
        } catch (e: java.io.IOException) {
            e
        }

        if (invalidMagic) {
            AppLogger.w(TAG, "Import rejected: first bytes are not a valid .$expectedExtension file")
            deletePartial(partial)
            emit(Progress.Failed(IllegalArgumentException(
                "Selected file does not look like a valid .$expectedExtension model " +
                "(unexpected magic bytes)."
            )))
            return@flow
        }
        if (ioFailure != null) {
            AppLogger.w(TAG, "Import read interrupted: ${ioFailure::class.simpleName}: ${ioFailure.message}")
            deletePartial(partial)
            emit(Progress.Failed(java.io.IOException(
                "Import interrupted (${ioFailure::class.simpleName}: ${ioFailure.message}).",
                ioFailure,
            )))
            return@flow
        }
        // Length check against the caller-declared size: a short stream is a truncated
        // import, not a complete file. Without a declared size there is nothing to
        // compare against, so record that integrity was verified by header magic only.
        if (totalBytes != null && totalRead < totalBytes) {
            AppLogger.w(TAG, "Import short: got $totalRead of $totalBytes bytes")
            deletePartial(partial)
            emit(Progress.Failed(java.io.IOException(
                "Import incomplete: received $totalRead of $totalBytes bytes."
            )))
            return@flow
        }
        if (totalBytes == null) {
            AppLogger.w(
                TAG,
                "Import finished without a declared total size; integrity verified by " +
                    "header magic bytes only, truncation past the header cannot be detected",
            )
        }

        if (target.exists()) target.delete()
        val renamed = partial.renameTo(target)
        if (!renamed) {
            AppLogger.e(TAG, "Rename failed: ${partial.absolutePath} -> ${target.absolutePath}")
            deletePartial(partial)
            emit(Progress.Failed(IllegalStateException(
                "Failed to move the imported file to its final location: ${target.absolutePath}."
            )))
            return@flow
        }
        AppLogger.i(TAG, "Import complete: ${target.absolutePath}")
        emit(Progress.Done(target))
    }.flowOn(Dispatchers.IO)
}

/**
 * Returns true if the first [count] bytes of [buf] look like an HTML document.
 * Used to abort downloads that succeeded HTTP-wise but returned an error page.
 */
fun looksLikeHtml(buf: ByteArray, count: Int): Boolean {
    val sample = String(buf, 0, count.coerceAtMost(256), Charsets.UTF_8)
        .trimStart()
        .lowercase()
    return sample.startsWith("<!doctype") ||
           sample.startsWith("<html") ||
           sample.startsWith("<head") ||
           sample.startsWith("<body") ||
           sample.startsWith("<?xml")
}
