package me.rerere.asr.providers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.SegmentFailureOutcome
import me.rerere.asr.SegmentRetryQueue
import me.rerere.asr.SegmentTranscribeException
import me.rerere.asr.appendAmplitude
import me.rerere.asr.calculateRmsAmplitude
import me.rerere.asr.drainBufferedAudio
import me.rerere.asr.joinRecorderWithTimeout
import me.rerere.common.log.AppLogger
import me.rerere.speech.http.readBoundedString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections

private const val TAG = "DeepSeekASR"

// 服务端单次上限 8 MiB / 120 秒（https://api-docs.deepseek.com/zh-cn/guides/asr）；
// 客户端提前在 6 MiB 切段，留出 WAV 头与网络重传的余量。
private const val MAX_SEGMENT_BYTES = 6 * 1024 * 1024

// 最小段长度：16 kHz / 16 bit / mono 下 100 ms = 3200 字节。更短的碎片（stop 时的残留）
// 直接丢弃，避免发给服务端后按 400 处理。
private const val MIN_SEGMENT_BYTES = 3200

private const val MAX_ASR_RESPONSE_BYTES = 4 * 1024 * 1024

/**
 * DeepSeek 语音识别控制器（整段上传，非流式）。
 *
 * 契约来源：https://api-docs.deepseek.com/zh-cn/guides/asr
 * - `POST {baseUrl}/v1/tools/asr`，`Authorization: Bearer <apiKey>`，`multipart/form-data` 的 `file` 字段。
 * - 音频须为 16 位 PCM **WAV**（或 Ogg Opus），采样率取 8000/16000/22050/24000/32000/44100/48000；
 *   单声道或双声道（双声道只识别左声道）。
 * - 单次 ≤ 8 MiB、≤ 120 秒、上传须在 10 分钟内完成；**不支持流式**，也没有语种参数（自动识别）。
 * - 响应 `{request_id, text, duration_ms}`；错误：400 音频格式/字段错误、408 上传超时、413 超 8 MiB、
 *   429 并发超限、503 繁忙、504 识别超时。
 *
 * 采集侧按 [ASRProviderSetting.DeepSeek.segmentDurationSec] 分段（0 = 仅 stop 时上传一次），
 * 每段封成最小 WAV 后上传，文本按段顺序拼接。
 */
class DeepSeekASRController(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val provider: ASRProviderSetting.DeepSeek,
) : ASRController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(ASRState(isAvailable = true))
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var recorderJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var onTranscriptChange: ((String) -> Unit)? = null

    // 同一时刻只允许一个 flush 协程在跑, 避免乱序拼结果
    @Volatile
    private var flushJob: Job? = null

    // 待识别段队列: 失败段留在队头重试, 不丢弃、不越序
    private val pendingSegments = SegmentRetryQueue()

    // stop 后录音协程先读尽 AudioRecord 内部缓冲再退出, 尾部音频不截断
    @Volatile
    private var captureStopRequested = false

    @Volatile
    private var lostSegmentCount = 0

    // 最近一次丢段提示: 后续段成功也不清掉, 保证用户能看到
    @Volatile
    private var lastLostSegmentError: String? = null

    private var queueFullLogged = false
    private val flushConsumerLock = Any()

    // 会话代次: start 后旧消费者不得把上一会话的段发布进新会话
    @Volatile
    private var sessionGeneration = 0

    private val bufferLock = Any()
    private var currentBuffer = ByteArrayOutputStream()
    private var segmentStartElapsedMs = 0L
    private val completedTranscripts = Collections.synchronizedList(mutableListOf<String>())

    @Volatile
    private var completedTranscriptText: String = ""

    override fun start(onTranscriptChange: (String) -> Unit) {
        if (state.value.isRecording) return
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            setError("Microphone permission is required")
            return
        }

        this.onTranscriptChange = onTranscriptChange
        synchronized(bufferLock) {
            currentBuffer = ByteArrayOutputStream()
            segmentStartElapsedMs = SystemClock.elapsedRealtime()
        }
        completedTranscripts.clear()
        completedTranscriptText = ""
        flushJob?.cancel()
        flushJob = null
        pendingSegments.clear()
        captureStopRequested = false
        lostSegmentCount = 0
        lastLostSegmentError = null
        queueFullLogged = false
        sessionGeneration += 1

        // 一次性 HTTP 接口，没有连接阶段，直接进入 Listening
        _state.update {
            ASRState(
                status = ASRStatus.Listening,
                isAvailable = true,
            )
        }
        startRecorder()
    }

    override fun stop() {
        _state.update { it.copy(status = ASRStatus.Stopping) }

        // scope 已取消（dispose 先于 stop）时 launch 不会执行，状态会永远卡在 Stopping：
        // 此时尾段已无从上传，直接回 Idle。
        if (!scope.isActive) {
            recorderJob?.cancel()
            releaseRecorder()
            _state.update { it.copy(status = ASRStatus.Idle, errorMessage = null) }
            return
        }

        // 先通知录音协程读尽内部缓冲并退出，再把尾块入队识别；
        // 直接取消协程或停录音会截断尾部音频，尾块也可能写回新缓冲区无人处理。
        captureStopRequested = true
        val recording = recorderJob
        scope.launch(Dispatchers.IO) {
            val recorderExited =
                joinRecorderWithTimeout(recording) {
                    recording?.cancel()
                    runCatching { audioRecord?.stop() }
                }
            if (!recorderExited) {
                AppLogger.e(TAG, "Recorder did not exit after stop; tail audio may be incomplete")
                if (lastLostSegmentError == null) {
                    lastLostSegmentError =
                        "DeepSeek ASR recording tail could not be captured completely; " +
                            "the end of the recording may be missing."
                }
            }
            flushJob?.join()
            var tailEnqueued = enqueueCurrentBuffer(final = true)
            if (!tailEnqueued) {
                // 队列满时尾块留在缓冲区：等队列排空后再入队一次，仍失败则明确提示。
                ensureFlushConsumer()
                flushJob?.join()
                tailEnqueued = enqueueCurrentBuffer(final = true)
            }
            ensureFlushConsumer()
            flushJob?.join()
            if (!tailEnqueued && synchronized(bufferLock) { currentBuffer.size() } >= MIN_SEGMENT_BYTES) {
                AppLogger.e(TAG, "Tail segment could not be queued; tail transcript lost")
                if (lastLostSegmentError == null) {
                    lastLostSegmentError =
                        "DeepSeek ASR tail segment could not be transcribed; " +
                            "the end of the recording was lost."
                }
            }
            // 丢段提示保留到 Idle，不能随 stop 清掉，否则用户无从知晓。
            _state.update { it.copy(status = ASRStatus.Idle, errorMessage = lastLostSegmentError) }
        }
    }

    override fun dispose() {
        recorderJob?.cancel()
        flushJob?.cancel()
        pendingSegments.clear()
        releaseRecorder()
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder() {
        recorderJob?.cancel()
        recorderJob =
            scope.launch(Dispatchers.IO) {
                val sampleRate = provider.sampleRate
                val minBufferSize =
                    AudioRecord.getMinBufferSize(
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                    )
                val bufferSize =
                    minBufferSize
                        .coerceAtLeast(sampleRate / 10 * 2)
                        .coerceAtLeast(4096)

                val recorder =
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize * 2,
                    )
                audioRecord = recorder

                try {
                    recorder.startRecording()
                    val buffer = ByteArray(bufferSize)
                    val segmentMs = provider.segmentDurationSec.coerceAtLeast(0) * 1000L

                    fun processChunk(read: Int) {
                        val amplitude = calculateRmsAmplitude(buffer, read)
                        _state.update { it.copy(amplitudes = it.amplitudes.appendAmplitude(amplitude)) }
                        val shouldFlush =
                            synchronized(bufferLock) {
                                currentBuffer.write(buffer, 0, read)
                                if (segmentMs <= 0) {
                                    currentBuffer.size() >= MAX_SEGMENT_BYTES
                                } else {
                                    val elapsed = SystemClock.elapsedRealtime() - segmentStartElapsedMs
                                    currentBuffer.size() >= MAX_SEGMENT_BYTES || elapsed >= segmentMs
                                }
                            }
                        if (shouldFlush) {
                            triggerFlush()
                        }
                    }

                    while (isActive) {
                        val read = recorder.read(buffer, 0, buffer.size)
                        if (read > 0) {
                            processChunk(read)
                        } else if (read < 0 && !captureStopRequested) {
                            throw IllegalStateException("AudioRecord read error: $read")
                        }
                        if (captureStopRequested) {
                            // 读尽内部缓冲里已采集的尾部音频再退出，松手不截字。
                            drainBufferedAudio(maxBytes = bufferSize * 2) { maxBytes ->
                                val drained =
                                    recorder.read(
                                        buffer,
                                        0,
                                        minOf(buffer.size, maxBytes),
                                        AudioRecord.READ_NON_BLOCKING,
                                    )
                                if (drained > 0) processChunk(drained)
                                drained
                            }
                            break
                        }
                    }
                } catch (e: IllegalStateException) {
                    if (isActive && !captureStopRequested) {
                        AppLogger.e(TAG, "Audio recording failed", e)
                        setError(e.message ?: "Audio recording failed")
                    }
                } catch (e: SecurityException) {
                    if (isActive && !captureStopRequested) {
                        AppLogger.e(TAG, "Audio recording failed", e)
                        setError(e.message ?: "Audio recording failed")
                    }
                } finally {
                    releaseRecorder(recorder)
                }
            }
    }

    private fun triggerFlush() {
        if (enqueueCurrentBuffer(final = false)) {
            ensureFlushConsumer()
        }
    }

    /**
     * 把当前缓冲区作为一段入队。队列满时保留缓冲区不取走，段合并进下一段，
     * 录音循环后续触发时再入队；短于最小段长的尾部碎片按既有口径丢弃并记日志。
     */
    private fun enqueueCurrentBuffer(final: Boolean): Boolean {
        synchronized(bufferLock) {
            val size = currentBuffer.size()
            if (size < MIN_SEGMENT_BYTES) {
                if (final && size > 0) {
                    AppLogger.d(TAG, "Skip final segment: PCM too short ($size bytes)")
                    currentBuffer = ByteArrayOutputStream()
                    segmentStartElapsedMs = SystemClock.elapsedRealtime()
                }
                return false
            }
            if (!pendingSegments.canAccept(size)) {
                if (!queueFullLogged) {
                    queueFullLogged = true
                    AppLogger.w(TAG, "Segment queue full; keeping audio in the recording buffer")
                }
                return false
            }
            val bytes = currentBuffer.toByteArray()
            if (!pendingSegments.enqueue(bytes)) return false
            currentBuffer = ByteArrayOutputStream()
            segmentStartElapsedMs = SystemClock.elapsedRealtime()
            queueFullLogged = false
            return true
        }
    }

    private fun ensureFlushConsumer() {
        synchronized(flushConsumerLock) {
            if (flushJob?.isActive == true) return
            val generation = sessionGeneration
            flushJob =
                scope.launch(Dispatchers.IO) {
                    try {
                        drainPendingSegments(generation)
                    } finally {
                        // 入队与消费者退出竞态时段可能 stranded：退出前在锁内复查，
                        // 队列非空就再起一个消费者。ensure 与此处共用同一把锁。
                        // 只清/重启自己：start() 已换上新会话的消费者时（旧消费者卡在阻塞的
                        // HTTP 上、cancel 打断不了），不能把新的 flushJob 清掉再起一个并发消费者。
                        synchronized(flushConsumerLock) {
                            if (flushJob === coroutineContext[Job]) {
                                flushJob = null
                                if (pendingSegments.head() != null && scope.isActive) {
                                    ensureFlushConsumer()
                                }
                            }
                        }
                    }
                }
        }
    }

    /**
     * 按录制顺序逐段识别。失败段留在队头退避重试，后续段不越序；
     * 尝试耗尽才出队并提示用户该段丢失，绝不静默丢弃。
     */
    private suspend fun drainPendingSegments(generation: Int) {
        while (true) {
            if (generation != sessionGeneration) return
            val segment = pendingSegments.head() ?: return
            try {
                val text = transcribeSegment(segment.pcm)
                pendingSegments.completeHead()
                if (text.isNotEmpty() && generation == sessionGeneration && currentCoroutineContext().isActive) {
                    synchronized(completedTranscripts) {
                        completedTranscripts.add(text)
                        completedTranscriptText =
                            if (completedTranscriptText.isEmpty()) text else "$completedTranscriptText $text"
                    }
                    publishTranscript()
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                // 取消要重抛：吞掉会破坏结构化并发（如 stop() 里 flushJob?.join() 等的取消语义）
                throw ce
            } catch (e: Exception) {
                val retryable = (e as? SegmentTranscribeException)?.retryable ?: true
                when (val outcome = pendingSegments.failHead(retryable)) {
                    is SegmentFailureOutcome.Retry -> {
                        AppLogger.w(
                            TAG,
                            "Segment transcribe attempt ${outcome.attempt} failed: ${e.message}; retrying",
                        )
                        delay(outcome.delayMs)
                    }

                    is SegmentFailureOutcome.Exhausted ->
                        notifySegmentLost(outcome.segment.attempts, segment.pcm.size, e)
                }
            }
        }
    }

    private fun notifySegmentLost(
        attempts: Int,
        pcmBytes: Int,
        cause: Exception,
    ) {
        lostSegmentCount += 1
        val seconds = pcmBytes / (provider.sampleRate * 2)
        val message =
            "DeepSeek ASR could not transcribe a ${seconds}s segment " +
                "(attempts: $attempts, lost segments: $lostSegmentCount); " +
                "that part of the recording was lost. ${cause.message ?: ""}".trim()
        AppLogger.e(TAG, message, cause)
        lastLostSegmentError = message
        // 只写 errorMessage 触发用户提示，不改 status：录音与后续段识别继续。
        _state.update { it.copy(errorMessage = message) }
    }

    private suspend fun transcribeSegment(pcmBytes: ByteArray): String {
        val wavBytes =
            pcm16ToWav(
                pcm = pcmBytes,
                sampleRate = provider.sampleRate,
                channels = 1,
                bitsPerSample = 16,
            )

        val multipart =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "segment.wav", wavBytes.toRequestBody(WAV_MEDIA_TYPE))
                .build()

        val request =
            Request
                .Builder()
                .url("${provider.baseUrl.trimEnd('/')}/v1/tools/asr")
                .addHeader("Authorization", "Bearer ${provider.apiKey}")
                .post(multipart)
                .build()

        val text =
            withContext(Dispatchers.IO) {
                httpClient.newCall(request).execute().use { resp ->
                    val respBody = resp.body.readBoundedString(MAX_ASR_RESPONSE_BYTES)
                    if (!resp.isSuccessful) {
                        throw SegmentTranscribeException(
                            "DeepSeek ASR HTTP ${resp.code}: ${respBody.take(300)}",
                            retryable = resp.code == 408 || resp.code == 429 || resp.code >= 500,
                        )
                    }
                    val json =
                        runCatching { JSONObject(respBody) }.getOrElse {
                            throw IOException("DeepSeek ASR response is not valid JSON: ${respBody.take(300)}")
                        }
                    json.optString("text", "").trim()
                }
            }

        return text
    }

    private fun publishTranscript() {
        val transcript = completedTranscriptText
        // 丢段提示不被后续成功段清掉，保证用户能看到；下次 start 时重置。
        _state.update { it.copy(transcript = transcript, errorMessage = it.errorMessage ?: lastLostSegmentError) }
        scope.launch { onTranscriptChange?.invoke(transcript) }
    }

    private fun setError(message: String) {
        _state.update {
            it.copy(
                status = ASRStatus.Error,
                errorMessage = message,
            )
        }
    }

    private fun releaseRecorder(recording: AudioRecord? = audioRecord) {
        runCatching { recording?.stop() }
        runCatching { recording?.release() }
        // 只清自己这一代的字段，避免旧录音协程的收尾误清新会话的录音器。
        if (audioRecord === recording) {
            audioRecord = null
            recorderJob = null
        }
    }

    companion object {
        private val WAV_MEDIA_TYPE = "audio/wav".toMediaType()

        /**
         * 把 raw PCM16 little-endian 数据封装成最小 WAV (RIFF/WAVE/fmt/data)。
         * DeepSeek 的 `file` 字段只接受 16 位 PCM WAV 或 Ogg Opus，AudioRecord 输出的是裸 PCM。
         */
        private fun pcm16ToWav(
            pcm: ByteArray,
            sampleRate: Int,
            channels: Int,
            bitsPerSample: Int,
        ): ByteArray {
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = channels * bitsPerSample / 8
            val dataSize = pcm.size
            val out = ByteArrayOutputStream(44 + dataSize)

            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            writeIntLe(out, 36 + dataSize)
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII))
            writeIntLe(out, 16)
            writeShortLe(out, 1)
            writeShortLe(out, channels)
            writeIntLe(out, sampleRate)
            writeIntLe(out, byteRate)
            writeShortLe(out, blockAlign)
            writeShortLe(out, bitsPerSample)
            out.write("data".toByteArray(Charsets.US_ASCII))
            writeIntLe(out, dataSize)
            out.write(pcm)
            return out.toByteArray()
        }

        private fun writeIntLe(
            out: ByteArrayOutputStream,
            value: Int,
        ) {
            out.write(value and 0xFF)
            out.write(value shr 8 and 0xFF)
            out.write(value shr 16 and 0xFF)
            out.write(value shr 24 and 0xFF)
        }

        private fun writeShortLe(
            out: ByteArrayOutputStream,
            value: Int,
        ) {
            out.write(value and 0xFF)
            out.write(value shr 8 and 0xFF)
        }
    }
}
