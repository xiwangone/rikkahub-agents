package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import me.rerere.ai.ui.StreamChunk

/** Attempt-local state: reset only before opening a new model stream. */
internal class GenerationStreamProgress {
    var receivedAnyChunk: Boolean = false
        private set
    var receivedMeaningfulOutput: Boolean = false
        private set
    var receivedTruncatedFinish: Boolean = false
        private set

    fun record(chunk: StreamChunk): Boolean {
        receivedAnyChunk = true
        if (chunk is StreamChunk.Finish && chunk.truncated) receivedTruncatedFinish = true
        val meaningful = isMeaningfulStreamChunk(chunk)
        if (meaningful) receivedMeaningfulOutput = true
        return meaningful
    }

    fun reset() {
        receivedAnyChunk = false
        receivedMeaningfulOutput = false
        receivedTruncatedFinish = false
    }
}

/** Observe real provider chunks before rendering/coalescing can buffer or discard them. */
internal fun Flow<StreamChunk>.trackGenerationStreamProgress(
    progress: GenerationStreamProgress,
    onMeaningfulOutput: () -> Unit = {},
    onNonMeaningfulCompletion: () -> Unit = {},
): Flow<StreamChunk> = onEach { chunk ->
    if (progress.record(chunk)) onMeaningfulOutput()
}.onCompletion { cause ->
    // Never replace a provider/downstream failure or cancellation with an empty-stream error.
    if (cause == null) {
        if (shouldReportEmptyGenerationStream(
                receivedAnyChunk = progress.receivedAnyChunk,
                truncated = progress.receivedTruncatedFinish,
                receivedMeaningfulOutput = progress.receivedMeaningfulOutput,
            )
        ) {
            // A truncated empty stream must fail (and retry while attempts
            // remain) instead of being recorded as a successful empty reply.
            throw IOException(
                if (progress.receivedTruncatedFinish) {
                    "Model stream truncated before meaningful output"
                } else {
                    "Model stream closed without meaningful output"
                },
            )
        }
        if (!progress.receivedMeaningfulOutput) onNonMeaningfulCompletion()
    }
}
