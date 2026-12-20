package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.io.IOException
import java.util.UUID
import me.rerere.common.http.optInt
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors

fun micRecorderTool(context: Context): Tool = Tool(
    name = "record_audio",
    description = """
        Record audio from the microphone for a bounded duration. Returns the local file path
        of the AAC/m4a recording. Use sparingly — recording without user awareness is intrusive.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("duration_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Recording duration in milliseconds (default 10000, min 1000, max 300000)")
                })
            }
        )
    },
    execute = {
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.RECORD_AUDIO))) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "permission_denied", message = "permission RECORD_AUDIO not granted", hint = "Grant the required permission or choose a different target.").toString()
                )
            )
        }

        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val durationMs = (params.optInt("duration_ms") ?: 10_000)
            .coerceIn(1_000, 300_000)

        val recordingsDir = File(context.cacheDir, "recordings").apply { mkdirs() }
        pruneOldCacheScreenshots(recordingsDir)
        val outputFile = File(recordingsDir, "${UUID.randomUUID()}.m4a")

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        var started = false
        var stopFailed = false
        var recorderError: Int? = null
        var failure: String? = null
        recorder.setOnErrorListener { _, what, _ -> recorderError = what }
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setOutputFile(outputFile.absolutePath)
            try {
                recorder.prepare()
            } catch (e: IOException) {
                failure = "recorder failed: ${e.message ?: "unknown"}"
            }
            if (failure == null) {
                try {
                    recorder.start()
                    started = true
                } catch (e: IllegalStateException) {
                    failure = "recorder failed to start: ${e.message ?: "unknown"}"
                }
            }
            if (started) delay(durationMs.toLong())
        } finally {
            if (started) {
                try {
                    recorder.stop()
                } catch (_: RuntimeException) {
                    // No valid audio was received (interrupted or pre-empted);
                    // the output file is empty or corrupt, so this is a failure.
                    stopFailed = true
                }
            }
            try {
                recorder.release()
            } catch (_: RuntimeException) {
                // Release failure does not change the recording outcome.
            }
        }

        val problem = failure ?: micRecordingFailure(
            started = started,
            stopFailed = stopFailed,
            recorderError = recorderError,
            outputLength = if (outputFile.isFile) outputFile.length() else -1L,
        )
        if (problem != null) {
            outputFile.delete()
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "tool_failed", message = problem).toString()
                )
            )
        }

        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("success", true)
                    put("path", outputFile.absolutePath)
                    put("duration_ms", durationMs)
                    put("size_bytes", outputFile.length())
                }.toString()
            )
        )
    }
)

/**
 * Decide whether a finished recording is usable. Returns a failure message, or
 * null when the recording stopped cleanly and produced a non-empty file.
 * [outputLength] is -1 when the output file does not exist.
 */
internal fun micRecordingFailure(
    started: Boolean,
    stopFailed: Boolean,
    recorderError: Int?,
    outputLength: Long,
): String? = when {
    !started -> "recorder did not start"
    recorderError != null -> "recorder error during recording (code $recorderError)"
    stopFailed -> "recording was interrupted before any valid audio was captured"
    outputLength <= 0L -> "recording produced no audio data"
    else -> null
}
