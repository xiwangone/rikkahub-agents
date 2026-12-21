package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileEncoderFailClosedTest {
    @Test
    fun `fake encoder failure never yields a partial payload`() {
        val fakeEncoderOutput = "partial-base64"
        val failure = runCatching {
            requireImageEncodingOutput(fakeEncoderOutput, encoderSucceeded = false)
        }.exceptionOrNull()

        assertTrue(failure is ImageEncodingException)
        assertTrue(failure?.message.orEmpty().startsWith("image_encoding_failed:"))
    }

    @Test
    fun `empty output is rejected even if encoder reports success`() {
        val failure = runCatching {
            requireImageEncodingOutput("", encoderSucceeded = true)
        }.exceptionOrNull()

        assertTrue(failure is ImageEncodingException)
        assertTrue(failure?.message.orEmpty().startsWith("image_encoding_failed:"))
    }

    @Test
    fun `successful fake encoder output is returned unchanged`() {
        assertEquals(
            "synthetic-base64",
            requireImageEncodingOutput("synthetic-base64", encoderSucceeded = true),
        )
    }
}
