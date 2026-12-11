package me.rerere.rikkahub.data.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

internal const val MAX_RESTORE_SETTINGS_JSON_BYTES = 8L * 1024L * 1024L
internal const val MAX_RESTORE_MIGRATION_JSON_ENTRY_BYTES = 8L * 1024L * 1024L
internal const val MAX_RESTORE_MIGRATION_JSON_TOTAL_BYTES = 16L * 1024L * 1024L

internal sealed class RestoreJsonReadException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class RestoreEntryTooLargeException(
    entryName: String,
    maxBytes: Long,
) : RestoreJsonReadException("Backup ZIP entry '$entryName' exceeds the $maxBytes-byte restore limit")

internal class InvalidRestoreJsonEncodingException(
    entryName: String,
    cause: CharacterCodingException,
) : RestoreJsonReadException("Backup ZIP entry '$entryName' is not valid UTF-8", cause)

/**
 * Per-restore limits for JSON entries parsed and retained in memory. Limits are enforced
 * against bytes actually decompressed from the ZIP stream, not ZipEntry.size.
 */
internal class RestoreJsonReadBudget(
    private val settingsLimitBytes: Long = MAX_RESTORE_SETTINGS_JSON_BYTES,
    private val migrationEntryLimitBytes: Long = MAX_RESTORE_MIGRATION_JSON_ENTRY_BYTES,
    private val migrationTotalLimitBytes: Long = MAX_RESTORE_MIGRATION_JSON_TOTAL_BYTES,
) {
    private var settingsBytesRead = 0L
    private var migrationBytesRead = 0L

    init {
        require(settingsLimitBytes >= 0)
        require(migrationEntryLimitBytes >= 0)
        require(migrationTotalLimitBytes >= 0)
    }

    fun readSettings(input: InputStream, entryName: String = "settings.json"): String {
        val remaining = settingsLimitBytes - settingsBytesRead
        if (remaining < 0) throw RestoreEntryTooLargeException(entryName, settingsLimitBytes)
        val bytes = readBoundedBytes(input, remaining, entryName)
        settingsBytesRead += bytes.size.toLong()
        return decodeUtf8(bytes, entryName)
    }

    fun readMigrationEntry(input: InputStream, entryName: String): String {
        val remainingTotal = migrationTotalLimitBytes - migrationBytesRead
        if (remainingTotal < 0) throw RestoreEntryTooLargeException(entryName, migrationTotalLimitBytes)
        val limit = minOf(migrationEntryLimitBytes, remainingTotal)
        val bytes = readBoundedBytes(input, limit, entryName)
        migrationBytesRead += bytes.size.toLong()
        return decodeUtf8(bytes, entryName)
    }
}

internal fun readBoundedUtf8(input: InputStream, maxBytes: Long, entryName: String): String =
    decodeUtf8(readBoundedBytes(input, maxBytes, entryName), entryName)

private fun decodeUtf8(bytes: ByteArray, entryName: String): String =
    try {
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        throw InvalidRestoreJsonEncodingException(entryName, e)
    }

private fun readBoundedBytes(input: InputStream, maxBytes: Long, entryName: String): ByteArray {
    require(maxBytes >= 0)
    val output = ByteArrayOutputStream(minOf(maxBytes, DEFAULT_BUFFER_SIZE.toLong()).toInt())
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (true) {
        val remaining = maxBytes - total
        if (remaining == 0L) {
            // Probe only one byte past the cap; do not decompress an entire extra buffer.
            if (input.read() < 0) break
            throw RestoreEntryTooLargeException(entryName, maxBytes)
        }

        val requested = minOf(buffer.size.toLong(), remaining).toInt()
        val count = input.read(buffer, 0, requested)
        if (count < 0) break
        if (count == 0) {
            // Defensive handling for streams that return 0 for a non-empty read request.
            val singleByte = input.read()
            if (singleByte < 0) break
            output.write(singleByte)
            total++
            continue
        }
        output.write(buffer, 0, count)
        total += count
    }
    return output.toByteArray()
}
