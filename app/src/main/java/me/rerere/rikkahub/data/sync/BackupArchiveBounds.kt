package me.rerere.rikkahub.data.sync

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) {
            if (1L > maxExpandedBytes - expandedBytes) {
                throw BackupCorruptException(
                    "Backup ZIP exceeds uncompressed size limit of $maxExpandedBytes bytes",
                )
            }
            expandedBytes++
        }
        return value
    }

    /**
     * 关闭条目时先把未读数据经 [read] 排空计数：目录标记与被跳过条目的
     * 展开字节同样计入总量，不依赖平台 ZipInputStream 内部是否走 read。
     */
    override fun closeEntry() {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (read(buffer) > 0) {
            // 排空即计数，内容丢弃。
        }
        super.closeEntry()
    }
}

/**
 * 写包侧预算：与恢复侧共用同一组上限（总量/条目数/JSON 单项与累计），
 * 超限在导出途中中止并删除半成品，避免产出自己恢复不了的包。
 * write 收到的是未压缩字节，正好与展开预算同口径。
 */
internal class BoundedBackupZipOutputStream(
    output: OutputStream,
    private val maxExpandedBytes: Long = MAX_BACKUP_ARCHIVE_BYTES,
    private val maxEntries: Int = MAX_BACKUP_ARCHIVE_ENTRIES,
    private val maxJsonEntryBytes: Long = MAX_BACKUP_JSON_ENTRY_BYTES,
    private val maxJsonTotalBytes: Long = MAX_BACKUP_JSON_TOTAL_BYTES,
) : ZipOutputStream(output) {
    private var expandedBytes = 0L
    private var entryCount = 0
    private var jsonTotalBytes = 0L
    private var currentEntryName: String? = null
    private var currentJsonBytes = 0L

    override fun putNextEntry(entry: ZipEntry) {
        if (entryCount >= maxEntries) {
            throw IllegalStateException(
                "Backup would contain more than $maxEntries entries and could not be restored; " +
                    "reduce the selected folders and retry",
            )
        }
        entryCount++
        currentEntryName = entry.name
        currentJsonBytes = 0L
        super.putNextEntry(entry)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        account(length.toLong())
        super.write(buffer, offset, length)
    }

    override fun write(value: Int) {
        account(1L)
        super.write(value)
    }

    override fun closeEntry() {
        super.closeEntry()
        currentEntryName = null
        currentJsonBytes = 0L
    }

    private fun account(count: Long) {
        if (count > maxExpandedBytes - expandedBytes) {
            throw IllegalStateException(
                "Backup exceeds the restorable size limit of $maxExpandedBytes bytes; " +
                    "reduce the selected items and retry",
            )
        }
        expandedBytes += count
        val name = currentEntryName ?: return
        if (name == "settings.json" ||
            (name.startsWith("migration/") && name.endsWith(".json"))
        ) {
            if (count > maxJsonEntryBytes - currentJsonBytes ||
                count > maxJsonTotalBytes - jsonTotalBytes
            ) {
                throw IllegalStateException(
                    "Backup JSON section $name exceeds the restorable size limit; " +
                        "reduce providers or credentials and retry",
                )
            }
            currentJsonBytes += count
            jsonTotalBytes += count
        }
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
