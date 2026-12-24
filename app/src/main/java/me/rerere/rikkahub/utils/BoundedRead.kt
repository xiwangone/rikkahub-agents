package me.rerere.rikkahub.utils

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Streams UTF-8 text from [InputStream] while enforcing a hard byte cap [maxBytes].
 * Throws [IOException] as soon as the cap is exceeded rather than buffering an unbounded file in memory.
 */
internal fun InputStream.readUtf8Bounded(
    maxBytes: Long,
    label: String = "file",
): String = readBytesBounded(maxBytes, label).toString(Charsets.UTF_8)

/** Same hard cap as [readUtf8Bounded], returning raw bytes (zip entries, packages). */
internal fun InputStream.readBytesBounded(
    maxBytes: Long,
    label: String = "file",
): ByteArray {
    require(maxBytes > 0L) { "maxBytes must be positive" }
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw IOException("Input $label exceeds the $maxBytes byte limit")
        }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
