package me.rerere.rikkahub.data.sync

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppConfigRestoreProgressTest {
    @Test
    fun `completed stores persist across instances and remain scoped to payload identity`() {
        val directory = Files.createTempDirectory("app-config-progress").toFile()
        try {
            val first = AppConfigRestoreProgress(directory, "payload-a")
            assertFalse(first.isComplete("telegram"))
            first.markComplete("telegram")

            val resumed = AppConfigRestoreProgress(directory, "payload-a")
            assertTrue(resumed.isComplete("telegram"))
            assertFalse(resumed.isComplete("browser"))

            val differentPayload = AppConfigRestoreProgress(directory, "payload-b")
            assertFalse(differentPayload.isComplete("telegram"))
            assertTrue(resumed.clear())
            assertFalse(AppConfigRestoreProgress(directory, "payload-a").isComplete("telegram"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `unknown progress marker names are rejected`() {
        val directory = Files.createTempDirectory("app-config-progress-invalid").toFile()
        try {
            AppConfigRestoreProgress(directory, "payload-c").markComplete("../../outside")
        } finally {
            directory.deleteRecursively()
        }
    }
}
