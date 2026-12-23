package me.rerere.rikkahub.ui.components.webview

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Outcome of loading cached preview content, so the page can say what happened. */
internal sealed interface WebViewContentLoad {
    data class Found(val content: String) : WebViewContentLoad
    data object Missing : WebViewContentLoad
    data object TooLarge : WebViewContentLoad
    data object Failed : WebViewContentLoad
}

internal object WebViewContentCache {
    private const val DIRECTORY_NAME = "webview_content"
    private const val HASH_LENGTH = 64
    private val maxAgeMillis = TimeUnit.DAYS.toMillis(7)
    private val hexDigits = "0123456789abcdef".toCharArray()

    /** Single preview entry budget, enforced on both write and read. */
    internal const val MAX_ENTRY_BYTES = 2 * 1024 * 1024

    /** Whole-cache budgets; oldest entries are evicted first. */
    internal const val MAX_TOTAL_BYTES = 16L * 1024 * 1024
    internal const val MAX_ENTRIES = 64

    /**
     * Store [content] and return its id, or null when it exceeds the entry
     * budget or cannot be written. Callers surface the null instead of
     * navigating to a preview that will come up blank.
     */
    fun store(
        cacheDir: File,
        content: String,
    ): String? {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_ENTRY_BYTES) return null
        val id = bytes.sha256()
        val directory = File(cacheDir, DIRECTORY_NAME)
        if (!directory.isDirectory && !directory.mkdirs()) return null

        val file = File(directory, id)
        val written = runCatching {
            if (!file.isFile) {
                file.writeBytes(bytes)
            }
            file.setLastModified(System.currentTimeMillis())
            true
        }.getOrDefault(false)
        if (!written) return null

        removeExpiredFiles(directory)
        enforceQuota(directory, keep = file)
        return id
    }

    /** [store] on the IO dispatcher, for click handlers on the main thread. */
    suspend fun storeAsync(
        cacheDir: File,
        content: String,
    ): String? = withContext(Dispatchers.IO) { store(cacheDir, content) }

    fun load(
        cacheDir: File,
        id: String,
    ): String? = (loadResult(cacheDir, id) as? WebViewContentLoad.Found)?.content

    fun loadResult(
        cacheDir: File,
        id: String,
    ): WebViewContentLoad {
        if (!id.isSha256()) return WebViewContentLoad.Missing

        val file = File(File(cacheDir, DIRECTORY_NAME), id)
        if (!file.isFile) return WebViewContentLoad.Missing
        if (file.length() > MAX_ENTRY_BYTES) return WebViewContentLoad.TooLarge

        return runCatching {
            val bytes = file.inputStream().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var remaining = MAX_ENTRY_BYTES + 1
                while (remaining > 0) {
                    val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
                out.toByteArray()
            }
            if (bytes.size > MAX_ENTRY_BYTES) {
                WebViewContentLoad.TooLarge
            } else {
                file.setLastModified(System.currentTimeMillis())
                WebViewContentLoad.Found(String(bytes, Charsets.UTF_8))
            }
        }.getOrDefault(WebViewContentLoad.Failed)
    }

    private fun removeExpiredFiles(directory: File) {
        val expirationTime = System.currentTimeMillis() - maxAgeMillis
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < expirationTime) {
                file.delete()
            }
        }
    }

    /** Evict oldest entries until count and total-size budgets both hold. */
    private fun enforceQuota(directory: File, keep: File) {
        val files = directory.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.lastModified() }
            ?.toMutableList()
            ?: return
        var totalBytes = files.sumOf { it.length() }
        while (files.size > MAX_ENTRIES || totalBytes > MAX_TOTAL_BYTES) {
            val victim = files.firstOrNull { it.absolutePath != keep.absolutePath } ?: break
            files.remove(victim)
            totalBytes -= victim.length()
            victim.delete()
        }
    }

    private fun ByteArray.sha256(): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(this)
        return CharArray(bytes.size * 2)
            .also { result ->
                bytes.forEachIndexed { index, byte ->
                    val value = byte.toInt() and 0xff
                    result[index * 2] = hexDigits[value ushr 4]
                    result[index * 2 + 1] = hexDigits[value and 0x0f]
                }
            }.concatToString()
    }

    private fun String.isSha256(): Boolean = length == HASH_LENGTH && all { it in '0'..'9' || it in 'a'..'f' }
}
