package me.rerere.asr

import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull

/** stop 后读尽 AudioRecord 内部缓冲的最长时长。 */
internal const val CAPTURE_DRAIN_MAX_MS = 500L

/** 等录音协程自行退出（完成 drain）的超时，超时后强制停止录音。 */
internal const val RECORDER_JOIN_TIMEOUT_MS = 2_000L

/**
 * 读尽录音设备内部缓冲中已采集但尚未被读走的音频。
 *
 * [readChunk] 以非阻塞方式最多读入给定字节数并处理数据，返回实际字节数；
 * 返回 0 表示内部缓冲已空，负数表示读取错误，两者都结束 drain。
 * 总量以 [maxBytes]（内部缓冲容量）封顶，避免把 stop 之后新采集的
 * 音频也无限读进来；时长以 [maxDurationMs] 封顶。
 *
 * 返回 drain 到的总字节数。
 */
internal fun drainBufferedAudio(
    maxBytes: Int,
    maxDurationMs: Long = CAPTURE_DRAIN_MAX_MS,
    nowMs: () -> Long = System::currentTimeMillis,
    readChunk: (maxBytes: Int) -> Int,
): Int {
    val startMs = nowMs()
    var drained = 0
    while (drained < maxBytes) {
        if (nowMs() - startMs >= maxDurationMs) break
        val read = readChunk(maxBytes - drained)
        if (read <= 0) break
        drained += read
    }
    return drained
}

/**
 * 等录音协程退出。录音协程收到停止信号后会先 drain 内部缓冲再退出，
 * 因此不能在 join 前取消协程或停止录音设备，否则尾部音频被截断。
 * 超时未退出时调用 [forceStop] 强制停止并再等一轮；仍未退出返回 false，
 * 调用方须把尾部可能不完整明确提示给用户。
 */
internal suspend fun joinRecorderWithTimeout(
    job: Job?,
    timeoutMs: Long = RECORDER_JOIN_TIMEOUT_MS,
    forceStop: () -> Unit,
): Boolean {
    if (job == null) return true
    // Only a completed join proves the recorder actually ended: a cancelled
    // job reports isActive=false while its blocked native read may still be
    // running, so isActive must not shortcut the failure result.
    if (withTimeoutOrNull(timeoutMs) { job.join() } != null) return true
    forceStop()
    return withTimeoutOrNull(timeoutMs) { job.join() } != null
}
