package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream

enum class BackupProgressStage {
    PACKAGING,
    ENCRYPTING,
    UPLOADING,
    DOWNLOADING,
    DECRYPTING,
    EXTRACTING,
}

data class BackupProgress(
    val stage: BackupProgressStage,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = -1L,
) {
    val fraction: Float?
        get() = if (totalBytes > 0L) (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
}

/**
 * Streams bytes from [InputStream] to [OutputStream] while checking coroutine cancellation
 * on every chunk and emitting throttled [BackupProgress] updates.
 */
internal suspend fun InputStream.copyToCancellable(
    out: OutputStream,
    stage: BackupProgressStage,
    totalBytes: Long = -1L,
    bufferSize: Int = 64 * 1024,
    onProgress: ((BackupProgress) -> Unit)? = null,
): Long {
    val buffer = ByteArray(bufferSize)
    var copied = 0L
    var lastReported = 0L
    val reportInterval = 256L * 1024L
    onProgress?.invoke(BackupProgress(stage, 0L, totalBytes))
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = read(buffer)
        if (read < 0) break
        out.write(buffer, 0, read)
        copied += read
        if (onProgress != null && copied - lastReported >= reportInterval) {
            lastReported = copied
            onProgress(BackupProgress(stage, copied, totalBytes))
        }
    }
    onProgress?.invoke(BackupProgress(stage, copied, totalBytes))
    return copied
}
