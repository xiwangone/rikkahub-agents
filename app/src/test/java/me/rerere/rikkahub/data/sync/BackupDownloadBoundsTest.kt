package me.rerere.rikkahub.data.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

class BackupDownloadBoundsTest {
    @Test
    fun `raw download limit includes the maximum supported V2 framing overhead`() {
        assertEquals(8_766_095_397L, MAX_BACKUP_DOWNLOAD_BYTES)
    }

    @Test
    fun `bounded copy accepts the exact limit`() {
        val output = ByteArrayOutputStream()
        val copied = copyBackupDownloadBytes(ByteArrayInputStream(bytes("1234")), output, maxBytes = 4)

        assertEquals(4L, copied)
        assertArrayEquals(bytes("1234"), output.toByteArray())
    }

    @Test
    fun `bounded copy writes no byte past the limit before rejecting the next byte`() {
        val output = ByteArrayOutputStream()

        expectBackupCorrupt {
            copyBackupDownloadBytes(ByteArrayInputStream(bytes("12345")), output, maxBytes = 4)
        }

        assertArrayEquals(bytes("1234"), output.toByteArray())
    }

    @Test
    fun `declared oversized content length is rejected before touching target file`() {
        val target = temporaryTarget()
        target.writeText("existing")

        expectBackupCorrupt {
            writeBackupDownloadToFile(
                input = ByteArrayInputStream(byteArrayOf()),
                targetFile = target,
                maxBytes = 4,
                declaredContentLength = 5,
            )
        }

        assertEquals("existing", target.readText())
    }

    @Test
    fun `missing content length still enforces the raw byte cap and removes partial file`() {
        val target = temporaryTarget()

        expectBackupCorrupt {
            writeBackupDownloadToFile(
                input = ByteArrayInputStream(bytes("12345")),
                targetFile = target,
                maxBytes = 4,
                declaredContentLength = null,
            )
        }

        assertFalse(target.exists())
    }

    @Test
    fun `underreported content length cannot bypass actual byte counting`() {
        val target = temporaryTarget()

        expectBackupCorrupt {
            writeBackupDownloadToFile(
                input = ByteArrayInputStream(bytes("12345")),
                targetFile = target,
                maxBytes = 4,
                declaredContentLength = 4,
            )
        }

        assertFalse(target.exists())
    }

    @Test
    fun `file download accepts the exact limit`() {
        val target = temporaryTarget()

        writeBackupDownloadToFile(
            input = ByteArrayInputStream(bytes("1234")),
            targetFile = target,
            maxBytes = 4,
            declaredContentLength = 4,
        )

        assertEquals("1234", target.readText())
    }

    private fun temporaryTarget(): File = File.createTempFile("backup-download-", ".zip")

    private fun bytes(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    private fun expectBackupCorrupt(block: () -> Unit) {
        try {
            block()
            fail("expected BackupCorruptException")
        } catch (_: BackupCorruptException) {
            // expected
        }
    }
}
