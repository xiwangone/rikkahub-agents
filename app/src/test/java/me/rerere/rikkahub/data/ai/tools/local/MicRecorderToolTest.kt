package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MicRecorderToolTest {

    @Test
    fun `clean stop with audio data is a success`() {
        assertNull(
            micRecordingFailure(
                started = true,
                stopFailed = false,
                recorderError = null,
                outputLength = 4096L,
            ),
        )
    }

    @Test
    fun `stop failure is reported instead of success`() {
        assertNotNull(
            micRecordingFailure(
                started = true,
                stopFailed = true,
                recorderError = null,
                outputLength = 4096L,
            ),
        )
    }

    @Test
    fun `recorder error and empty or missing output are failures`() {
        assertNotNull(
            micRecordingFailure(started = true, stopFailed = false, recorderError = 1, outputLength = 4096L),
        )
        assertNotNull(
            micRecordingFailure(started = true, stopFailed = false, recorderError = null, outputLength = 0L),
        )
        assertNotNull(
            micRecordingFailure(started = true, stopFailed = false, recorderError = null, outputLength = -1L),
        )
        assertNotNull(
            micRecordingFailure(started = false, stopFailed = false, recorderError = null, outputLength = -1L),
        )
    }
}
