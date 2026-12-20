package me.rerere.tts.provider.providers

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.SseEvent
import me.rerere.common.http.sseFlow
import me.rerere.tts.model.AudioChunk
import me.rerere.tts.model.AudioFormat
import me.rerere.tts.model.TTSRequest
import me.rerere.tts.provider.TTSProvider
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import okhttp3.MediaType.Companion.toMediaType
import me.rerere.common.http.addCleartextGate
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import me.rerere.common.log.AppLogger

private const val TAG = "MiniMaxTTSProvider"

@Serializable
private data class MiniMaxResponseData(
    val audio: String,
    val status: Int,
    val ced: String,
)

@Serializable
private data class MiniMaxResponse(
    val data: MiniMaxResponseData,
)

class MiniMaxTTSProvider : TTSProvider<TTSProviderSetting.MiniMax> {
    private val httpClient =
        OkHttpClient
            .Builder()
            .readTimeout(60, TimeUnit.SECONDS)
            .addCleartextGate()
            .build()

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    @Suppress("TooGenericExceptionCaught") // 有意宽 catch：单个音频块跨 JSON 解码/hex 转换/SSE 多类异常，类型不可枚举；失败只跳过该块并计数，不能断掉整条流。
    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.MiniMax,
        request: TTSRequest,
    ): Flow<AudioChunk> =
        flow {
            val requestBody =
                buildJsonObject {
                    put("model", providerSetting.model)
                    put("text", request.text)
                    put("stream", true)
                    put("output_format", "hex")
                    put(
                        "stream_options",
                        buildJsonObject {
                            put("exclude_aggregated_audio", true)
                        },
                    )
                    put(
                        "voice_setting",
                        buildJsonObject {
                            put("voice_id", providerSetting.voiceId)
                            put("speed", providerSetting.speed)
                        },
                    )
                }

            AppLogger.i(TAG, "generateSpeech: $requestBody")

            val httpRequest =
                Request
                    .Builder()
                    .url("${providerSetting.baseUrl}/t2a_v2")
                    .addHeader("Authorization", "Bearer ${providerSetting.apiKey}")
                    .addHeader("Content-Type", "application/json")
                    .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
                    .build()

            var hasEmittedAudio = false
            var failedChunkCount = 0

            httpClient.sseFlow(httpRequest).collect {
                when (it) {
                    is SseEvent.Open -> {
                        AppLogger.i(TAG, "SSE connection opened")
                    }

                    is SseEvent.Event -> {
                        try {
                            val data = json.decodeFromString<MiniMaxResponse>(it.data)

                            // Convert hex string to bytes
                            val audioBytes = hexStringToBytes(data.data.audio)

                            emit(
                                AudioChunk(
                                    data = audioBytes,
                                    format = AudioFormat.MP3, // MiniMax returns MP3 format
                                    sampleRate = 32000, // Default sample rate from MiniMax
                                    isLast = false, // Will be set to true on last chunk
                                    metadata =
                                        mapOf(
                                            "provider" to "minimax",
                                            "model" to providerSetting.model,
                                            "voice" to providerSetting.voiceId,
                                            "status" to data.data.status.toString(),
                                            "ced" to data.data.ced,
                                        ),
                                ),
                            )
                            hasEmittedAudio = true
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            // A failed chunk is skipped, but never silently: count it so the
                            // terminal chunk records how much audio was lost to decode errors.
                            failedChunkCount++
                            AppLogger.e(TAG, "Failed to process audio chunk", e)
                        }
                    }

                    is SseEvent.Closed -> {
                        AppLogger.i(TAG, "SSE connection closed")
                        // A stream with no audio at all is a failed synthesis, not an empty
                        // success: callers would otherwise play zero bytes of audio.
                        if (!hasEmittedAudio) {
                            throw IllegalStateException("MiniMax TTS returned no audio chunks")
                        }
                        if (failedChunkCount > 0) {
                            AppLogger.e(TAG, "MiniMax TTS finished with $failedChunkCount failed audio chunks")
                        }
                        // Emit final chunk if we haven't already
                        emit(
                            AudioChunk(
                                data = byteArrayOf(), // Empty data for last chunk
                                format = AudioFormat.MP3,
                                sampleRate = 32000,
                                isLast = true,
                                metadata =
                                    buildMap {
                                        put("provider", "minimax")
                                        if (failedChunkCount > 0) {
                                            put("failedChunks", failedChunkCount.toString())
                                        }
                                    },
                            ),
                        )
                    }

                    is SseEvent.Failure -> {
                        AppLogger.e(TAG, "SSE connection failed", it.throwable)
                        val statusCode = it.response?.code
                        if (statusCode != null) {
                            throw TTSProviderException(
                                message = "MiniMax TTS streaming failed: HTTP $statusCode",
                                statusCode = statusCode,
                                cause = it.throwable
                            )
                        }
                        throw it.throwable ?: Exception("MiniMax TTS streaming failed")
                    }
                }
            }
        }
}

private fun hexStringToBytes(hexString: String): ByteArray {
    val cleanHex = hexString.replace("\\s+".toRegex(), "")
    val length = cleanHex.length

    // Check for even number of characters
    if (length % 2 != 0) {
        throw IllegalArgumentException("Hex string must have even number of characters")
    }

    val bytes = ByteArray(length / 2)
    for (i in 0 until length step 2) {
        val hexByte = cleanHex.substring(i, i + 2)
        bytes[i / 2] = hexByte.toInt(16).toByte()
    }
    return bytes
}
