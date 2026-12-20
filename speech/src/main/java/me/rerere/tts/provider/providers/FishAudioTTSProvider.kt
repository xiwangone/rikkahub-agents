package me.rerere.tts.provider.providers

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import me.rerere.common.log.AppLogger
import me.rerere.speech.http.MAX_TTS_AUDIO_BYTES
import me.rerere.speech.http.readBoundedBytes

private const val TAG = "FishAudioTTSProvider"

class FishAudioTTSProvider : TTSProvider<TTSProviderSetting.FishAudio> {
    private val httpClient =
        OkHttpClient
            .Builder()
            .readTimeout(120, TimeUnit.SECONDS)
            .addCleartextGate()
            .build()

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.FishAudio,
        request: TTSRequest,
    ): Flow<AudioChunk> =
        flow {
            val requestBody =
                JSONObject().apply {
                    put("text", request.text)
                    if (providerSetting.referenceId.isNotBlank()) {
                        put("reference_id", providerSetting.referenceId)
                    }
                    put("format", providerSetting.format)
                    put("temperature", providerSetting.temperature.toDouble())
                    put("top_p", providerSetting.topP.toDouble())
                    put(
                        "prosody",
                        JSONObject().apply {
                            put("speed", providerSetting.speed.toDouble())
                        },
                    )
                    put("chunk_length", providerSetting.chunkLength)
                    put("normalize", providerSetting.normalize)
                    put("latency", providerSetting.latency)
                }

            AppLogger.i(TAG, "generateSpeech: model=${providerSetting.model}, referenceId=${providerSetting.referenceId}")

            val httpRequest =
                Request
                    .Builder()
                    .url("${providerSetting.baseUrl}/v1/tts")
                    .addHeader("Authorization", "Bearer ${providerSetting.apiKey}")
                    .addHeader("Content-Type", "application/json")
                    .addHeader("model", providerSetting.model)
                    .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

            val audioData = httpClient.newCall(httpRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string()
                    AppLogger.e(TAG, "generateSpeech: ${response.code} ${response.message}")
                    AppLogger.e(TAG, "generateSpeech: $errorBody")
                    throw TTSProviderException(
                        message = "Fish Audio TTS request failed: ${response.code} ${response.message}",
                        statusCode = response.code,
                    )
                }

                response.body.readBoundedBytes(MAX_TTS_AUDIO_BYTES)
            }

            val audioFormat =
                when (providerSetting.format.lowercase()) {
                    "mp3" -> AudioFormat.MP3
                    "wav" -> AudioFormat.WAV
                    "pcm" -> AudioFormat.PCM
                    "opus" -> AudioFormat.OPUS
                    else -> AudioFormat.MP3
                }

            emit(
                AudioChunk(
                    data = audioData,
                    format = audioFormat,
                    isLast = true,
                    metadata =
                        mapOf(
                            "provider" to "fish-audio",
                            "model" to providerSetting.model,
                            "referenceId" to providerSetting.referenceId,
                        ),
                ),
            )
        }
}
