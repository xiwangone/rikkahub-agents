package me.rerere.rikkahub.data.sync

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Keep in sync with the smallest chunk size accepted by [BackupCrypto.encryptFile]. */
internal const val MIN_BACKUP_CRYPTO_CHUNK_SIZE_BYTES = 1024

private const val BACKUP_CRYPTO_HEADER_BYTES = 37L
private const val BACKUP_CRYPTO_V2_CHUNK_OVERHEAD_BYTES = 21L

/**
 * Raw download budget: an 8 GiB plaintext ZIP plus the largest V2 framing overhead for the
 * minimum supported chunk size. This also leaves room for ordinary ZIP metadata on unencrypted
 * backups while bounding bytes written to cache.
 */
internal const val MAX_BACKUP_DOWNLOAD_BYTES =
    MAX_BACKUP_ARCHIVE_BYTES + BACKUP_CRYPTO_HEADER_BYTES +
        ((MAX_BACKUP_ARCHIVE_BYTES + MIN_BACKUP_CRYPTO_CHUNK_SIZE_BYTES - 1) /
            MIN_BACKUP_CRYPTO_CHUNK_SIZE_BYTES) * BACKUP_CRYPTO_V2_CHUNK_OVERHEAD_BYTES

/**
 * Write one remote backup response to [targetFile], checking a trustworthy length header first
 * and enforcing the same limit against bytes actually read. A failed/oversized stream is removed.
 */
internal fun writeBackupDownloadToFile(
    input: InputStream,
    targetFile: File,
    maxBytes: Long = MAX_BACKUP_DOWNLOAD_BYTES,
    declaredContentLength: Long? = null,
) {
    require(maxBytes >= 0) { "maxBytes must be non-negative" }
    if (declaredContentLength != null && declaredContentLength > maxBytes) {
        throw backupDownloadLimitException(maxBytes)
    }

    var success = false
    try {
        targetFile.outputStream().use { output ->
            copyBackupDownloadBytes(input, output, maxBytes)
        }
        success = true
    } finally {
        if (!success) targetFile.delete()
    }
}

/** Copy at most [maxBytes]; on overflow, only the in-budget prefix is written before failure. */
internal fun copyBackupDownloadBytes(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long,
): Long {
    require(maxBytes >= 0) { "maxBytes must be non-negative" }
    val buffer = ByteArray(8 * 1024)
    var total = 0L

    while (true) {
        val count = input.read(buffer)
        if (count < 0) return total
        if (count == 0) {
            val value = input.read()
            if (value < 0) return total
            if (total == maxBytes) throw backupDownloadLimitException(maxBytes)
            output.write(value)
            total++
            continue
        }

        val remaining = maxBytes - total
        if (count.toLong() > remaining) {
            if (remaining > 0) output.write(buffer, 0, remaining.toInt())
            throw backupDownloadLimitException(maxBytes)
        }
        output.write(buffer, 0, count)
        total += count
    }
}

private fun backupDownloadLimitException(maxBytes: Long) =
    BackupCorruptException("Backup download exceeds raw size limit of $maxBytes bytes")
