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

private const val TAG = "ElevenLabsTTSProvider"

class ElevenLabsTTSProvider : TTSProvider<TTSProviderSetting.ElevenLabs> {
    private val httpClient =
        OkHttpClient
            .Builder()
            .readTimeout(120, TimeUnit.SECONDS)
            .addCleartextGate()
            .build()

    override fun generateSpeech(
        context: Context,
        providerSetting: TTSProviderSetting.ElevenLabs,
        request: TTSRequest,
    ): Flow<AudioChunk> =
        flow {
            val requestBody =
                JSONObject().apply {
                    put("text", request.text)
                    put("model_id", providerSetting.model)
                    put(
                        "voice_settings",
                        JSONObject().apply {
                            put("stability", providerSetting.stability.toDouble())
                            put("similarity_boost", providerSetting.similarityBoost.toDouble())
                        },
                    )
                }

            AppLogger.i(TAG, "generateSpeech: model=${providerSetting.model}, voiceId=${providerSetting.voiceId}")

            val httpRequest =
                Request
                    .Builder()
                    .url(
                        "${providerSetting.baseUrl}/v1/text-to-speech/${providerSetting.voiceId}?output_format=mp3_44100_128",
                    ).addHeader("xi-api-key", providerSetting.apiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

            val audioData = httpClient.newCall(httpRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string()
                    AppLogger.e(TAG, "generateSpeech: ${response.code} ${response.message}")
                    AppLogger.e(TAG, "generateSpeech: $errorBody")
                    throw TTSProviderException(
                        message = "ElevenLabs TTS request failed: ${response.code} ${response.message}",
                        statusCode = response.code,
                    )
                }

                response.body.readBoundedBytes(MAX_TTS_AUDIO_BYTES)
            }

            emit(
                AudioChunk(
                    data = audioData,
                    format = AudioFormat.MP3,
                    isLast = true,
                    metadata =
                        mapOf(
                            "provider" to "elevenlabs",
                            "model" to providerSetting.model,
                            "voiceId" to providerSetting.voiceId,
                        ),
                ),
            )
        }
}
