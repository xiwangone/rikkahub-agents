package me.rerere.rikkahub.data.sync

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/** 常规备份可能包含数据库、媒体和工作区文件；按实际展开字节计数，保留较大空间。 */
internal const val MAX_BACKUP_ARCHIVE_BYTES = 8L * 1024 * 1024 * 1024
internal const val MAX_BACKUP_ARCHIVE_ENTRIES = 100_000
internal const val MAX_BACKUP_JSON_ENTRY_BYTES = 32L * 1024 * 1024
internal const val MAX_BACKUP_JSON_TOTAL_BYTES = 64L * 1024 * 1024

/** ZIP 输入流：计入所有实际展开字节，并将目录和被跳过条目一并纳入条目上限。 */
internal class BoundedBackupZipInputStream(
    input: InputStream,
    private val maxExpandedBytes: Long = MAX_BACKUP_ARCHIVE_BYTES,
    private val maxEntries: Int = MAX_BACKUP_ARCHIVE_ENTRIES,
) : ZipInputStream(input) {
    private var expandedBytes = 0L
    private var entryCount = 0

    init {
        require(maxExpandedBytes >= 0) { "maxExpandedBytes must be non-negative" }
        require(maxEntries >= 0) { "maxEntries must be non-negative" }
    }

    override fun getNextEntry(): ZipEntry? {
        val entry = super.getNextEntry() ?: return null
        if (entryCount >= maxEntries) {
            throw BackupCorruptException("Backup ZIP contains more than $maxEntries entries")
        }
        entryCount++
        return entry
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(buffer, offset, length)
        if (count > 0) {
            if (count.toLong() > maxExpandedBytes - expandedBytes) {
                throw BackupCorruptException(
                    "Backup ZIP exceeds uncompressed size limit of $maxExpandedBytes bytes",
                )
            }
            expandedBytes += count
        }
        return count
    }
}

/** Read one JSON entry without materializing more than its per-entry and aggregate budgets. */
internal class BackupJsonBudget(
    private val maxEntryBytes: Long = MAX_BACKUP_JSON_ENTRY_BYTES,
    private val maxTotalBytes: Long = MAX_BACKUP_JSON_TOTAL_BYTES,
) {
    private var consumedBytes = 0L

    init {
        require(maxEntryBytes >= 0) { "maxEntryBytes must be non-negative" }
        require(maxTotalBytes >= 0) { "maxTotalBytes must be non-negative" }
    }

    fun readText(input: InputStream): String {
        val remaining = maxTotalBytes - consumedBytes
        if (remaining < 0) {
            throw BackupCorruptException("Backup JSON exceeds total size limit of $maxTotalBytes bytes")
        }
        val limit = minOf(maxEntryBytes, remaining)
        val bytes = readBytesCapped(input, limit, "Backup JSON")
        consumedBytes += bytes.size
        return bytes.toString(Charsets.UTF_8)
    }
}

internal fun readBytesCapped(input: InputStream, maxBytes: Long, label: String): ByteArray {
    require(maxBytes >= 0) { "maxBytes must be non-negative" }
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count.toLong() > maxBytes - total) {
            throw BackupCorruptException("$label exceeds size limit of $maxBytes bytes")
        }
        output.write(buffer, 0, count)
        total += count
    }
    return output.toByteArray()
}

/** Caps decrypted ZIP bytes before they are written to the temporary plaintext archive. */
internal class LimitedBackupOutputStream(
    private val output: OutputStream,
    private val maxBytes: Long,
) : OutputStream() {
    private var writtenBytes = 0L

    init {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
    }

    override fun write(value: Int) {
        ensureWithinLimit(1)
        output.write(value)
        writtenBytes++
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        ensureWithinLimit(length.toLong())
        output.write(buffer, offset, length)
        writtenBytes += length
    }

    override fun flush() = output.flush()

    private fun ensureWithinLimit(count: Long) {
        if (count > maxBytes - writtenBytes) {
            throw BackupCorruptException(
                "Decrypted backup exceeds uncompressed size limit of $maxBytes bytes",
            )
        }
    }
}
