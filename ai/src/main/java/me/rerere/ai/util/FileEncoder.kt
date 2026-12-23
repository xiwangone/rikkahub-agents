package me.rerere.ai.util

import android.content.Context
import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import android.util.Base64OutputStream
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * 发给云模型前的图片上限。
 *
 * 主流视觉模型内部只用到约 1.15–2 MP，超出部分只增费用/时延、易 413/超时；
 * 与端侧 `toBitmap` 的 1536 分开维护（截屏/表格类需要更清，这里取 2048 长边）。
 */
private const val DEFAULT_IMAGE_MAX_DIMENSION = 2048
private const val DEFAULT_IMAGE_MAX_PIXELS = 2_500_000L
private const val DEFAULT_JPEG_QUALITY = 85

/** 小于此体积的 data: 图直接透传（避免无谓的解码 + 重编码）。 */
private const val DATA_URL_PASSTHROUGH_LIMIT_BYTES = 512 * 1024

/** 远端 http(s) 图片 / 音频单次读取上限：超限即视为读取失败，不再无界吃内存。 */
private const val MAX_HTTP_DOWNLOAD_BYTES = 32L * 1024 * 1024

/**
 * 本地文件 / content URI 单次读取上限，与远端分支同口径（32MB）：
 * 本地内容由用户自选，误选大文件时同样不能在编码前整份读进内存。
 */
internal const val MAX_LOCAL_READ_BYTES = 32L * 1024 * 1024

/**
 * Per-file cap for inline audio/video base64 (20 MiB, aligned with common
 * multimodal inline-data limits) so large media is not buffered whole in memory.
 */
internal const val MAX_MEDIA_BASE64_BYTES = 20L * 1024 * 1024

/**
 * 分块读取输入流，累计超过 [maxBytes] 即抛 [java.io.IOException]。
 * 远端内容体积不可信，[InputStream.readBytes] 会按实际大小无界分配。
 */
internal fun InputStream.readBytesBounded(maxBytes: Long): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw java.io.IOException("Read exceeds the $maxBytes byte limit")
        }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/**
 * True when [address] is loopback, link-local, site-local, any-local, multicast,
 * CGNAT (100.64.0.0/10), or IPv6 unique-local (fc00::/7): never a valid target for a
 * model/provider-supplied media URL. Mirrors the app module's egress guard; duplicated
 * here because the ai module cannot depend on the app module.
 */
internal fun java.net.InetAddress.isBlockedMediaTarget(): Boolean {
    val localOrSpecial = isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress
    if (localOrSpecial || isSiteLocalAddress || isMulticastAddress) return true
    if (this is java.net.Inet4Address) {
        val first = address[0].toInt() and 0xFF
        val second = address[1].toInt() and 0xFF
        if (first == 100 && second in 64..127) return true
    }
    if (this is java.net.Inet6Address) {
        val first = address[0].toInt() and 0xFF
        if (first and 0xFE == 0xFC) return true
    }
    return false
}

/**
 * Parse a numeric IPv4 literal in `inet_aton` forms (single number, `a.b`, `a.b.c`,
 * dotted quad; decimal, octal, or hex parts). Returns null for hostnames, which are
 * never handed to a resolver here.
 */
internal fun parseNumericIpv4Literal(host: String): java.net.InetAddress? {
    if (host.contains(':')) return null
    val parts = host.split('.')
    if (parts.size !in 1..4) return null
    val values = LongArray(parts.size)
    for ((index, part) in parts.withIndex()) {
        values[index] = parseIpv4Part(part) ?: return null
    }
    val combined: Long = when (parts.size) {
        1 -> values[0].takeIf { it <= 0xFFFFFFFFL } ?: return null
        2 -> if (values[0] > 0xFF || values[1] > 0xFFFFFF) return null
            else (values[0] shl 24) or values[1]
        3 -> if (values[0] > 0xFF || values[1] > 0xFF || values[2] > 0xFFFF) return null
            else (values[0] shl 24) or (values[1] shl 16) or values[2]
        else -> {
            if (values.any { it > 0xFF }) return null
            (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
        }
    }
    val bytes = byteArrayOf(
        ((combined shr 24) and 0xFF).toByte(),
        ((combined shr 16) and 0xFF).toByte(),
        ((combined shr 8) and 0xFF).toByte(),
        (combined and 0xFF).toByte(),
    )
    return java.net.InetAddress.getByAddress(bytes)
}

private fun parseIpv4Part(part: String): Long? {
    if (part.isEmpty()) return null
    return when {
        part.startsWith("0x", ignoreCase = true) -> {
            val digits = part.substring(2)
            val allHex = digits.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
            if (digits.isEmpty() || !allHex) {
                null
            } else {
                digits.toLongOrNull(16)
            }
        }
        part.length > 1 && part[0] == '0' -> {
            if (!part.all { it in '0'..'7' }) null else part.toLongOrNull(8)
        }
        part.all { it.isDigit() } -> part.toLongOrNull(10)
        else -> null
    }
}

private val NUMERIC_IPV4_ATTEMPT_RE =
    Regex("""^(0[xX][0-9a-fA-F]+|[0-9]+)(\.(0[xX][0-9a-fA-F]+|[0-9]+)){0,3}$""")

/**
 * Refuse a media URL whose host is, or resolves to, a blocked target. Literal hosts
 * are judged without DNS; hostnames are resolved and the whole answer set is rejected
 * if any address is blocked. Numeric-looking hosts that do not parse fail closed.
 */
internal fun checkMediaUrlTarget(url: java.net.URL) {
    require(url.protocol == "http" || url.protocol == "https") {
        "Unsupported media URL scheme: ${url.protocol}"
    }
    val host = url.host.orEmpty()
    require(host.isNotEmpty()) { "Media URL has no host" }
    if (host.contains(':')) {
        val address = runCatching { java.net.InetAddress.getByName(host) }.getOrNull()
        require(address != null && !address.isBlockedMediaTarget()) {
            "blocked_private_address: $host"
        }
        return
    }
    parseNumericIpv4Literal(host)?.let { literal ->
        require(!literal.isBlockedMediaTarget()) { "blocked_private_address: $host" }
        return
    }
    require(!NUMERIC_IPV4_ATTEMPT_RE.matches(host)) { "blocked_private_address: $host" }
    val addresses = java.net.InetAddress.getAllByName(host)
    require(addresses.none { it.isBlockedMediaTarget() }) {
        "blocked_private_address: $host"
    }
}

/**
 * Bounded HTTP(S) fetch for model/provider-supplied media URLs: every hop (including
 * redirects, followed manually) passes [checkMediaUrlTarget] before dialing, and the
 * body is capped at [maxBytes]. DNS rebinding between the check and the connect is a
 * known residual; literal and normally-resolving private targets are refused.
 */
/**
 * Resolve one media-fetch redirect hop. An https-to-http downgrade is
 * refused outright instead of relying on the cleartext gate: a host
 * with a standing plain-http approval would otherwise be fetched in
 * cleartext after starting on https, with no decision point.
 */
internal fun resolveMediaRedirect(current: java.net.URL, location: String): java.net.URL {
    val next = java.net.URL(current, location)
    if (current.protocol == "https" && next.protocol == "http" &&
        !me.rerere.common.http.CleartextGate.allowHttpsDowngrade
    ) {
        throw me.rerere.common.http.CleartextDeniedException(
            next.host,
            "https to http redirect downgrade is refused",
        )
    }
    return next
}

internal fun fetchHttpBounded(url: String, maxBytes: Long): ByteArray {
    var current = java.net.URL(url)
    repeat(6) { hop ->
        checkMediaUrlTarget(current)
        // Every hop passes the cleartext gate before dialing; an
        // https-to-http downgrade hop is refused in resolveMediaRedirect.
        me.rerere.common.http.CleartextGate.requireAllowed(
            current.protocol,
            current.host,
            if (current.port > 0) current.port else current.defaultPort,
        )
        val conn = current.openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = false
        try {
            val code = conn.responseCode
            if (code in 301..308) {
                val location = conn.getHeaderField("Location")
                    ?: throw java.io.IOException("Redirect without Location from $current")
                check(hop < 5) { "Too many redirects fetching media" }
                current = resolveMediaRedirect(current, location)
                return@repeat
            }
            check(code in 200..299) { "Media download failed with HTTP $code" }
            return conn.inputStream.use { it.readBytesBounded(maxBytes) }
        } finally {
            conn.disconnect()
        }
    }
    throw java.io.IOException("Too many redirects fetching media")
}

data class EncodedImage(
    val base64: String,
    val mimeType: String
)

/** Stable, machine-recognizable failure raised when image encoding cannot produce a payload. */
internal class ImageEncodingException(cause: Throwable? = null) :
    IllegalStateException("image_encoding_failed: image could not be encoded", cause)

/** Validate the encoder result before it can be cached or serialized into an outgoing request. */
internal fun requireImageEncodingOutput(encoded: String, encoderSucceeded: Boolean): String {
    if (!encoderSucceeded || encoded.isEmpty()) throw ImageEncodingException()
    return encoded
}

internal enum class ExifTransformType {
    NONE,
    FLIP_HORIZONTAL,
    ROTATE_180,
    FLIP_VERTICAL,
    TRANSPOSE,
    ROTATE_90,
    TRANSVERSE,
    ROTATE_270,
}

internal fun mapExifOrientationToTransform(orientation: Int): ExifTransformType = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifInterface.ORIENTATION_NORMAL,
    ExifInterface.ORIENTATION_UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

/**
 * `encodeBase64` 的结果缓存。
 *
 * 动因：同一张历史图**每轮请求都会被重新编码**（解码 + 缩放 + JPEG + base64），长会话多图时是纯重复劳动（P104）。
 * key 含压缩参数与 withPrefix（参数一变自然失效）；对超长 url（data URL 可达数 MB）只取长度+哈希+前缀，
 * 避免把图本身当 key 存内存。容量固定（最多 16 张，每张约 0.3–1 MB）。
 */
private object EncodedImageCache {
    private const val MAX_ENTRIES = 16

    private val cacheEntries =
        object : LinkedHashMap<String, EncodedImage>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, EncodedImage>?): Boolean =
                size > MAX_ENTRIES
        }

    private fun keyOf(url: String, withPrefix: Boolean): String =
        "${DEFAULT_IMAGE_MAX_DIMENSION}x${DEFAULT_IMAGE_MAX_PIXELS}q$DEFAULT_JPEG_QUALITY|$withPrefix|" +
            "${url.length}|${url.hashCode()}|${url.take(48)}"

    @Synchronized
    fun get(url: String, withPrefix: Boolean): EncodedImage? = cacheEntries[keyOf(url, withPrefix)]

    @Synchronized
    fun put(url: String, withPrefix: Boolean, value: EncodedImage) {
        cacheEntries[keyOf(url, withPrefix)] = value
    }
}

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true): Result<EncodedImage> {
    EncodedImageCache.get(url, withPrefix)?.let { return Result.success(it) }
    val result = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val mimeType = file.guessMimeType().getOrThrow()
            // 统一进行压缩处理
            val (encoded, outputMimeType) = file.compressAndEncode(mimeType)
            EncodedImage(
                base64 = if (withPrefix) "data:$outputMimeType;base64,$encoded" else encoded,
                mimeType = outputMimeType
            )
        }

        this.url.startsWith("data:") -> {
            val mimeType = url.substringAfter("data:").substringBefore(";")
            val rawPayload = url.substringAfter(",", missingDelimiterValue = "")
            if (rawPayload.length <= DATA_URL_PASSTHROUGH_LIMIT_BYTES / 3 * 4 + 4) {
                // 小图直接透传：withPrefix=false 要的是裸 payload，而不是整个 data: URL
                val payload = if (withPrefix) url else rawPayload
                EncodedImage(base64 = payload, mimeType = mimeType)
            } else {
                // 大图必须和 file:// 走同一条压缩路径，否则一张几 MB 的 data: 图会原样进请求体（见 P104）
                val bytes = Base64.decode(rawPayload, Base64.DEFAULT)
                val options = sampleOpts(bytes, DEFAULT_IMAGE_MAX_DIMENSION)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?: throw IllegalArgumentException("Failed to decode data URL image")
                val encoded =
                    try {
                        bitmap.compressToBase64Jpeg(DEFAULT_JPEG_QUALITY)
                    } finally {
                        bitmap.recycle()
                    }
                EncodedImage(
                    base64 = if (withPrefix) "data:image/jpeg;base64,$encoded" else encoded,
                    mimeType = "image/jpeg",
                )
            }
        }
        this.url.startsWith("http") -> {
            // HTTP URL 无法确定 mime type，默认使用 image/png
            EncodedImage(base64 = url, mimeType = "image/png")
        }
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
    }
    // Failures stay a failed Result (export and history replay degrade per part),
    // but always as the typed, stable ImageEncodingException so request builders
    // can surface a visible placeholder instead of an empty part.
    val normalized = result.exceptionOrNull()?.let { failure ->
        if (failure is ImageEncodingException) result
        else Result.failure(ImageEncodingException(failure))
    } ?: result
    return normalized.onSuccess { EncodedImageCache.put(url, withPrefix, it) }
}

/**
 * Decode this image part into a [Bitmap] suitable for handing to a local on-device runtime
 * (e.g. LiteRT-LM's [com.google.ai.edge.litertlm.Content.ImageBytes]). Supports `file://`,
 * `content://`, `data:`, and `http(s)://` (the http path reads via Android's content
 * resolver-shaped fallback; pass an OkHttp client externally if you need a richer http
 * fetcher). Returns null when the bitmap cannot be decoded — callers should treat that as
 * "drop this image part" and surface a polite skip to the user.
 *
 * Auto-rotates per EXIF on `file://` paths and bounds the longest side to [maxDimension]
 * so a 12-MP camera image doesn't allocate a 100-MB ARGB_8888 buffer in the multimodal
 * vision encoder's input layer.
 */
fun UIMessagePart.Image.toBitmap(
    context: Context,
    maxDimension: Int = 1536,
): Bitmap? {
    val raw: Bitmap? = runCatching {
        when {
            url.startsWith("data:") -> {
                // data:image/<mime>;base64,<payload>  — decode the base64 directly.
                val payload = url.substringAfter(",", missingDelimiterValue = "")
                if (payload.isEmpty()) return@runCatching null
                val bytes = Base64.decode(payload, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sampleOpts(bytes, maxDimension))
            }
            url.startsWith("file://") -> {
                val path = url.toUri().path ?: return@runCatching null
                BitmapFactory.decodeFile(path, sampleOptsFromFile(path, maxDimension))
            }
            url.startsWith("content://") -> {
                val uri: Uri = url.toUri()
                context.contentResolver.openInputStream(uri).use { stream ->
                    decodeStreamWithSampling(stream, maxDimension, context, uri)
                }
            }
            url.startsWith("http://") || url.startsWith("https://") -> {
                // Bare HTTP fetch — pull as a single buffered read. This path is used by
                // chat surfaces that pasted an https image URL directly; it does NOT honor
                // the app's OkHttp interceptors (auth, network-change pool eviction, etc).
                // Callers that need those should resolve the URL upstream and hand us a
                // file:// or data: instead.
                val bytes = fetchHttpBounded(url, MAX_HTTP_DOWNLOAD_BYTES)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sampleOpts(bytes, maxDimension))
            }
            else -> null
        }
    }.getOrNull()
    if (raw == null) return null
    // Apply EXIF rotation only for file:// (we have a real path to read EXIF from).
    val rotated = if (url.startsWith("file://")) {
        val path = url.toUri().path
        if (path != null) File(path).normalizeByExif(raw) else raw
    } else raw
    return rotated
}

/**
 * Read this audio part's raw container bytes (mp3 / wav / flac / m4a) into a [ByteArray]
 * the on-device runtime can hand off to its audio executor. We do NOT decode to PCM here
 * — LiteRT-LM's [com.google.ai.edge.litertlm.Content.AudioBytes] accepts the encoded
 * container; the runtime decodes internally. Returns null when the URL can't be opened.
 */
fun UIMessagePart.Audio.audioBytes(context: Context): ByteArray? {
    return runCatching {
        when {
            url.startsWith("data:") -> {
                val payload = url.substringAfter(",", missingDelimiterValue = "")
                if (payload.isEmpty()) return@runCatching null
                Base64.decode(payload, Base64.DEFAULT)
            }
            url.startsWith("file://") -> {
                val path = url.toUri().path ?: return@runCatching null
                File(path).takeIf { it.exists() }?.inputStream()?.use { it.readBytesBounded(MAX_LOCAL_READ_BYTES) }
            }
            url.startsWith("content://") -> {
                context.contentResolver.openInputStream(url.toUri())?.use { it.readBytesBounded(MAX_LOCAL_READ_BYTES) }
            }
            url.startsWith("http://") || url.startsWith("https://") -> {
                fetchHttpBounded(url, MAX_HTTP_DOWNLOAD_BYTES)
            }
            else -> null
        }
    }.getOrNull()
}

private fun sampleOpts(bytes: ByteArray, maxDimension: Int): BitmapFactory.Options {
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probe)
    return BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(probe, maxDimension, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
}

private fun sampleOptsFromFile(path: String, maxDimension: Int): BitmapFactory.Options {
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, probe)
    return BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(probe, maxDimension, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
}

private fun decodeStreamWithSampling(
    stream: InputStream?,
    maxDimension: Int,
    context: Context,
    uri: Uri,
): Bitmap? {
    // Probing inSampleSize on a non-seekable content:// stream means a second open.
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, probe)
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(probe, maxDimension, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeStream(stream, null, opts)
}

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val encoded = file.encodeToBase64Streaming(MAX_MEDIA_BASE64_BYTES)
            if (withPrefix) "data:video/mp4;base64,$encoded" else encoded
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val encoded = file.encodeToBase64Streaming(MAX_MEDIA_BASE64_BYTES)
            if (withPrefix) "data:audio/mp3;base64,$encoded" else encoded
        }

        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

private fun File.compressAndEncode(
    mimeType: String,
    maxDimension: Int = DEFAULT_IMAGE_MAX_DIMENSION,
    maxPixels: Long = DEFAULT_IMAGE_MAX_PIXELS,
    quality: Int = DEFAULT_JPEG_QUALITY,
): Pair<String, String> {
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") {
        return Pair(encodeToBase64Streaming(), mimeType)
    }

    // 读取图片尺寸
    val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(absolutePath, options)

    options.inSampleSize = calculateImageInSampleSize(
        width = options.outWidth,
        height = options.outHeight,
        maxDimension = maxDimension,
        maxPixels = maxPixels
    )
    options.inJustDecodeBounds = false

    val bitmap = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException("Failed to decode image: $absolutePath")
    val normalizedBitmap = normalizeByExif(bitmap)

    return try {
        Pair(normalizedBitmap.compressToBase64Jpeg(quality), "image/jpeg")
    } finally {
        if (normalizedBitmap !== bitmap) {
            normalizedBitmap.recycle()
        }
        bitmap.recycle()
    }
}

/** JPEG + base64 的统一出口：强制 JPEG，因为很多提供商不支持 webp。 */
private fun Bitmap.compressToBase64Jpeg(quality: Int): String {
    val out = ByteArrayOutputStream()
    val encoderSucceeded = Base64OutputStream(out, Base64.NO_WRAP).use { stream ->
        compress(Bitmap.CompressFormat.JPEG, quality, stream)
    }
    return requireImageEncodingOutput(
        encoded = out.toString(Charsets.ISO_8859_1.name()),
        encoderSucceeded = encoderSucceeded,
    )
}

private fun File.normalizeByExif(bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val transform = mapExifOrientationToTransform(orientation)
    return applyExifTransform(bitmap, transform)
}

private fun applyExifTransform(bitmap: Bitmap, transform: ExifTransformType): Bitmap {
    if (transform == ExifTransformType.NONE) return bitmap

    val matrix = Matrix()
    when (transform) {
        ExifTransformType.NONE -> return bitmap
        ExifTransformType.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifTransformType.ROTATE_180 -> matrix.setRotate(180f)
        ExifTransformType.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifTransformType.TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_90 -> matrix.setRotate(90f)
        ExifTransformType.TRANSVERSE -> {
            matrix.setRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_270 -> matrix.setRotate(270f)
    }

    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrElse { bitmap }
}

internal fun File.checkBase64Size(maxBytes: Long = MAX_LOCAL_READ_BYTES) {
    val fileSize = length()
    if (fileSize > maxBytes) {
        throw IllegalArgumentException(
            "File exceeds the $maxBytes byte base64 limit ($fileSize bytes)",
        )
    }
}

private fun File.encodeToBase64Streaming(maxBytes: Long = MAX_LOCAL_READ_BYTES): String {
    checkBase64Size(maxBytes)
    val byteArrayOutputStream = ByteArrayOutputStream()
    Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
        inputStream().use { input -> copyBounded(input, base64Stream, maxBytes) }
    }
    return byteArrayOutputStream.toString(Charsets.ISO_8859_1.name())
}

private fun copyBounded(input: java.io.InputStream, out: java.io.OutputStream, maxBytes: Long) {
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw IllegalArgumentException(
                "File exceeds the $maxBytes byte base64 limit",
            )
        }
        out.write(buffer, 0, read)
    }
}

internal fun calculateImageInSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int,
    maxPixels: Long
): Int {
    if (width <= 0 || height <= 0) return 1

    var inSampleSize = 1
    while (
        (height / inSampleSize) > maxDimension ||
        (width / inSampleSize) > maxDimension ||
        (width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels
    ) {
        inSampleSize *= 2
    }
    return inSampleSize
}

// Dimension-only sampling for the on-device decode paths (sampleOpts /
// sampleOptsFromFile / decodeStreamWithSampling). compressAndEncode uses the
// pixel-capped calculateImageInSampleSize above; these callers intentionally
// bound by max edge length only and must keep their original behaviour.
private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
    val height = options.outHeight
    val width = options.outWidth
    var inSampleSize = 1
    while ((height / inSampleSize) > reqHeight || (width / inSampleSize) > reqWidth) {
        inSampleSize *= 2
    }
    return inSampleSize
}

private fun File.guessMimeType(): Result<String> = runCatching {
    inputStream().use { input ->
        val bytes = ByteArray(16)
        val read = input.read(bytes)
        if (read < 12) error("File too short to determine MIME type")

        // 判断 HEIF/HEIC/AVIF 格式：ISO-BMFF 容器，"ftyp" box 位于字节 4..8，主品牌码位于 8..12
        // 新手机的 HDR HEIF 照片常用 heix/hevc/mif1/msf1 等品牌码，而非仅 heic，需全部识别
        if (bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp") {
            when (bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)) {
                "heic", "heix", "heim", "heis",
                "hevc", "hevx", "hevm", "hevs",
                "mif1", "msf1", "heif",
                    -> return@runCatching "image/heic"

                "avif", "avis" -> return@runCatching "image/avif"
            }
        }

        // 判断 JPEG 格式：开头为 0xFF 0xD8
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            return@runCatching "image/jpeg"
        }

        // 判断 PNG 格式：开头为 89 50 4E 47 0D 0A 1A 0A
        if (bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        ) {
            return@runCatching "image/png"
        }

        // 判断WebP格式：开头为 "RIFF" + 4字节长度 + "WEBP"
        if (bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8, 12)
                .toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return@runCatching "image/webp"
        }

        // 判断 GIF 格式：开头为 "GIF89a" 或 "GIF87a"
        val header = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (header == "GIF89a" || header == "GIF87a") {
            return@runCatching "image/gif"
        }

        error(
            "Failed to guess MIME type: $header, ${
                bytes.joinToString(",") {
                    it.toUByte().toString()
                }
            }"
        )
    }
}
