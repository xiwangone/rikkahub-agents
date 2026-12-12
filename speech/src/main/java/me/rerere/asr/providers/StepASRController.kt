package me.rerere.asr.providers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Base64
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import me.rerere.common.log.AppLogger

private const val TAG = "StepASR"

// 提前在 6MB 触发分段, 与 MiMo 一致, 避免单段过大导致网络传输失败.
private const val MAX_SEGMENT_BYTES = 6 * 1024 * 1024

// 最小段长度: 16kHz/16bit/mono 下 100ms = 3200 字节。短于这个长度直接丢弃,
// 避免把超短碎片 (比如 stop 时缓冲区里的残留) 发给服务端导致 400。
private const val MIN_SEGMENT_BYTES = 3200

// SSE 响应上限: 单段音频最长约 6MB PCM, 识别文本远小于此. 超限即停止读取并返回
// 已有文本, 避免服务端失控响应无界增长.
private const val MAX_SSE_BYTES = 16 * 1024 * 1024
private const val MAX_TRANSCRIPT_CHARS = 1_000_000
private const val MAX_DATA_LINES_PER_EVENT = 10_000

/**
 * 阶跃星辰 Step ASR Controller。
 *
 * 与 MiMo 类似也是 HTTP 一次性提交 + 分段上传, 走 Step ASR SSE 端点:
 * - JSON body: audio.data=<pcm base64> / audio.input.transcription / audio.input.format
 * - 鉴权: `Authorization: Bearer sk-xxx`
 * - 响应: text/event-stream, 事件类型包括 transcript.text.delta / transcript.text.done / error
 *
 * 官方文档: https://platform.stepfun.com/docs/zh/api-reference/audio/asr-sse
 */
class StepASRController(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val provider: ASRProviderSetting.Step,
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
    // Incremental join of completedTranscripts: publishTranscript runs after every
    // flushed segment, so re-joining the whole history each time is quadratic in
    // transcript length. Segments are append-only (cleared in start()), so the joined
    // text can be maintained by appending.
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

        // Step 是 HTTP 一次性接口, 没有 WebSocket 连接阶段, 直接进入 Listening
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
                        "Step ASR recording tail could not be captured completely; " +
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
                        "Step ASR tail segment could not be transcribed; " +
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
            "Step ASR could not transcribe a ${seconds}s segment " +
                "(attempts: $attempts, lost segments: $lostSegmentCount); " +
                "that part of the recording was lost. ${cause.message ?: ""}".trim()
        AppLogger.e(TAG, message, cause)
        lastLostSegmentError = message
        // 只写 errorMessage 触发用户提示，不改 status：录音与后续段识别继续。
        _state.update { it.copy(errorMessage = message) }
    }

    private suspend fun transcribeSegment(pcmBytes: ByteArray): String {
        val transcription =
            JSONObject()
                .put("model", provider.model)
                .put("enable_itn", provider.enableItn)
                .put("enable_timestamp", provider.enableTimestamp)
        if (provider.language.isNotBlank()) {
            transcription.put("language", provider.language)
        }
        if (provider.hotwords.isNotEmpty()) {
            transcription.put("hotwords", JSONArray(provider.hotwords))
        }

        val body =
            JSONObject()
                .put(
                    "audio",
                    JSONObject()
                        .put("data", Base64.encodeToString(pcmBytes, Base64.NO_WRAP))
                        .put(
                            "input",
                            JSONObject()
                                .put("transcription", transcription)
                                .put(
                                    "format",
                                    JSONObject()
                                        .put("type", "pcm")
                                        .put("codec", "pcm_s16le")
                                        .put("rate", provider.sampleRate)
                                        .put("bits", 16)
                                        .put("channel", 1),
                                ),
                        ),
                )

        val request =
            Request
                .Builder()
                .url("${provider.baseUrl.trimEnd('/')}/v1/audio/asr/sse")
                .addHeader("Authorization", "Bearer ${provider.apiKey}")
                .addHeader("Accept", "text/event-stream")
                .addHeader("Content-Type", "application/json")
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

        val text = executeOnce(request).trim()

        return text
    }

    private suspend fun executeOnce(request: Request): String =
        withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw SegmentTranscribeException(
                        "Step ASR HTTP ${resp.code}: ${resp.body.string()}",
                        retryable = resp.code == 408 || resp.code == 429 || resp.code >= 500,
                    )
                }
                parseSseTranscript(resp.body.source())
            }
        }

    private fun parseSseTranscript(source: BufferedSource): String {
        val transcript = StringBuilder()
        var eventType: String? = null
        val dataLines = mutableListOf<String>()
        var bytesRead = 0

        fun dispatchEvent(): Boolean {
            if (eventType == null && dataLines.isEmpty()) return false
            val data = dataLines.joinToString("\n")
            val shouldStop = handleSseEvent(eventType, data, transcript)
            eventType = null
            dataLines.clear()
            return shouldStop
        }

        while (true) {
            val line = source.readUtf8Line() ?: break
            bytesRead += line.length
            if (bytesRead > MAX_SSE_BYTES || transcript.length > MAX_TRANSCRIPT_CHARS) {
                AppLogger.w(TAG, "SSE stream exceeded limit (bytes=$bytesRead), stopping read")
                break
            }
            if (line.isEmpty()) {
                if (dispatchEvent()) break
                continue
            }
            if (line.startsWith(":")) continue

            val separatorIndex = line.indexOf(':')
            val field = if (separatorIndex == -1) line else line.substring(0, separatorIndex)
            val value =
                if (separatorIndex == -1) {
                    ""
                } else {
                    line.substring(separatorIndex + 1).removePrefix(" ")
                }
            when (field) {
                "event" -> eventType = value
                "data" -> if (dataLines.size < MAX_DATA_LINES_PER_EVENT) dataLines.add(value)
            }
        }
        dispatchEvent()
        return transcript.toString().trim()
    }

    private fun handleSseEvent(
        eventType: String?,
        data: String,
        transcript: StringBuilder,
    ): Boolean {
        if (data == "[DONE]") return true

        val json = runCatching { JSONObject(data) }.getOrNull()
        val type =
            eventType
                ?.takeIf { it.isNotBlank() }
                ?: json?.optString("type")?.takeIf { it.isNotBlank() }

        return when (type) {
            "transcript.text.delta" -> {
                transcript.append(extractTranscriptText(json, if (json == null) data else ""))
                false
            }

            "transcript.text.done" -> {
                val finalText = extractTranscriptText(json, "")
                if (finalText.isNotBlank()) {
                    transcript.clear()
                    transcript.append(finalText)
                }
                true
            }

            "error" -> {
                throw IOException("Step ASR error: ${extractErrorMessage(json, data)}")
            }

            else -> {
                val text = extractTranscriptText(json, "")
                if (text.isNotBlank()) {
                    transcript.append(text)
                }
                false
            }
        }
    }

    private fun extractTranscriptText(
        json: JSONObject?,
        fallback: String,
    ): String {
        if (json == null) return fallback
        val directKeys = listOf("delta", "text", "content", "transcript")
        for (key in directKeys) {
            val value = json.opt(key) ?: continue
            if (value is JSONObject) {
                val nestedValue = extractTranscriptText(value, "")
                if (nestedValue.isNotBlank()) return nestedValue
            } else {
                val text = value.toString()
                if (text.isNotBlank()) return text
            }
        }

        val nestedKeys = listOf("data", "result", "transcript")
        for (key in nestedKeys) {
            val nested = json.optJSONObject(key) ?: continue
            val value = extractTranscriptText(nested, "")
            if (value.isNotBlank()) return value
        }
        return fallback
    }

    private fun extractErrorMessage(
        json: JSONObject?,
        fallback: String,
    ): String {
        if (json == null) return fallback
        val error = json.optJSONObject("error")
        if (error != null) {
            val message = error.optString("message", "")
            if (message.isNotBlank()) return message
        }
        return json.optString("message", fallback)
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
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}
