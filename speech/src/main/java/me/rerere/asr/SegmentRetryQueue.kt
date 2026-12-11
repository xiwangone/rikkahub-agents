package me.rerere.asr

import java.io.IOException

/**
 * 分段识别单次尝试失败。retryable=false 表示重发同一段也不会成功
 * （如鉴权失败、音频格式被拒），队列会立即放弃该段并由调用方提示用户。
 */
internal class SegmentTranscribeException(
    message: String,
    val retryable: Boolean,
) : IOException(message)

/** 队列中的一段待识别 PCM。attempts 为已失败的尝试次数。 */
internal class PendingSegment(
    val pcm: ByteArray,
) {
    var attempts: Int = 0
        internal set
}

internal sealed interface SegmentFailureOutcome {
    /** 该段留在队头，等待 delayMs 后重试；后续段不越过它，保证文本顺序。 */
    data class Retry(val delayMs: Long, val attempt: Int) : SegmentFailureOutcome

    /** 尝试耗尽或不可重试：该段已出队，调用方必须提示用户该段丢失。 */
    data class Exhausted(val segment: PendingSegment) : SegmentFailureOutcome
}

/**
 * 分段 ASR 的待识别队列：段按录制顺序入队，消费者只处理队头。
 *
 * 失败段不丢弃、不越序：留在队头按退避重试，尝试耗尽后才出队并返回
 * [SegmentFailureOutcome.Exhausted]，由调用方把丢失明确提示给用户。
 * 容量上限防止网络长时间不可用时 PCM 无界堆积；入队被拒时调用方保留
 * 原缓冲区（段合并进下一段），不静默丢弃。
 */
internal class SegmentRetryQueue(
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val maxPendingSegments: Int = DEFAULT_MAX_PENDING_SEGMENTS,
    private val maxPendingBytes: Int = DEFAULT_MAX_PENDING_BYTES,
) {
    private val lock = Any()
    private val segments = ArrayDeque<PendingSegment>()
    private var pendingBytes = 0

    val size: Int
        get() = synchronized(lock) { segments.size }

    fun canAccept(byteCount: Int): Boolean =
        synchronized(lock) {
            segments.size < maxPendingSegments && pendingBytes + byteCount <= maxPendingBytes
        }

    /** 入队成功返回 true；容量不足返回 false，调用方须保留原数据。 */
    fun enqueue(pcm: ByteArray): Boolean =
        synchronized(lock) {
            if (segments.size >= maxPendingSegments || pendingBytes + pcm.size > maxPendingBytes) {
                false
            } else {
                segments.addLast(PendingSegment(pcm))
                pendingBytes += pcm.size
                true
            }
        }

    fun head(): PendingSegment? = synchronized(lock) { segments.firstOrNull() }

    /** 队头识别成功后出队。 */
    fun completeHead() {
        synchronized(lock) {
            val head = segments.removeFirstOrNull() ?: return
            pendingBytes -= head.pcm.size
        }
    }

    /**
     * 记录队头一次失败。仍可重试时段留在队头并给出退避时长；
     * 耗尽或不可重试时出队并返回 [SegmentFailureOutcome.Exhausted]。
     */
    fun failHead(retryable: Boolean): SegmentFailureOutcome =
        synchronized(lock) {
            val head = segments.firstOrNull()
                ?: return SegmentFailureOutcome.Exhausted(PendingSegment(ByteArray(0)))
            head.attempts += 1
            if (!retryable || head.attempts >= maxAttempts) {
                segments.removeFirst()
                pendingBytes -= head.pcm.size
                SegmentFailureOutcome.Exhausted(head)
            } else {
                SegmentFailureOutcome.Retry(
                    delayMs = backoffMs(head.attempts),
                    attempt = head.attempts,
                )
            }
        }

    fun clear() {
        synchronized(lock) {
            segments.clear()
            pendingBytes = 0
        }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val DEFAULT_MAX_PENDING_SEGMENTS = 12

        // 单段上限 6 MiB，24 MiB 约容纳 4 个满段，足够覆盖重试期间的新段。
        const val DEFAULT_MAX_PENDING_BYTES = 24 * 1024 * 1024

        /** 第 attempt 次失败后的退避：300ms、600ms。 */
        fun backoffMs(attempt: Int): Long = 300L * attempt.coerceAtLeast(1)
    }
}
