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

private const val TAG = "GroqTTSProvider"

class GroqTTSProvider : TTSProvider<TTSProviderSetting.Groq> {
    private val httpClient =
        OkHttpClient
            .Builder()
            .readTimeout(120, TimeUnit.SECONDS)
            .addCleartextGate()
            .build()

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.Groq,
        request: TTSRequest,
    ): Flow<AudioChunk> =
        flow {
            val requestBody =
                JSONObject().apply {
                    put("model", providerSetting.model)
                    put("input", request.text)
                    put("voice", providerSetting.voice)
                    put("response_format", "wav")
                }

            AppLogger.i(TAG, "generateSpeech: $requestBody")

            val httpRequest =
                Request
                    .Builder()
                    .url("${providerSetting.baseUrl}/audio/speech")
                    .addHeader("Authorization", "Bearer ${providerSetting.apiKey}")
                    .addHeader("Content-Type", "application/json")
                    .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

            val audioData = httpClient.newCall(httpRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLogger.e(TAG, "generateSpeech: ${response.code} ${response.message}")
                    AppLogger.e(TAG, "generateSpeech: ${response.body.string()}")
                    throw TTSProviderException(
                        message = "Groq TTS request failed: ${response.code} ${response.message}",
                        statusCode = response.code,
                    )
                }

                response.body.readBoundedBytes(MAX_TTS_AUDIO_BYTES)
            }

            emit(
                AudioChunk(
                    data = audioData,
                    format = AudioFormat.WAV,
                    isLast = true,
                    metadata =
                        mapOf(
                            "provider" to "groq",
                            "model" to providerSetting.model,
                            "voice" to providerSetting.voice,
                            "response_format" to "wav",
                        ),
                ),
            )
        }
}
