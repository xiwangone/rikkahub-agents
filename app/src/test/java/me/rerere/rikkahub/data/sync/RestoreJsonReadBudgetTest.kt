package me.rerere.rikkahub.data.sync

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RestoreJsonReadBudgetTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `settings entry at limit is accepted and one byte over is rejected`() {
        val budget = RestoreJsonReadBudget(settingsLimitBytes = 4)
        assertEquals("null", budget.readSettings(ByteArrayInputStream("null".toByteArray())))
        expectIOException {
            RestoreJsonReadBudget(settingsLimitBytes = 4)
                .readSettings(ByteArrayInputStream("12345".toByteArray()))
        }
    }

    @Test
    fun `duplicate settings entries share the settings byte budget`() {
        val budget = RestoreJsonReadBudget(settingsLimitBytes = 4)
        assertEquals("123", budget.readSettings(ByteArrayInputStream("123".toByteArray())))
        expectIOException {
            budget.readSettings(ByteArrayInputStream("45".toByteArray()))
        }
    }

    @Test
    fun `migration entry and aggregate limits use actual decompressed bytes`() {
        val budget = RestoreJsonReadBudget(
            migrationEntryLimitBytes = 4,
            migrationTotalLimitBytes = 6,
        )
        assertEquals("1234", budget.readMigrationEntry(ByteArrayInputStream("1234".toByteArray()), "migration/a.json"))
        assertEquals("56", budget.readMigrationEntry(ByteArrayInputStream("56".toByteArray()), "migration/b.json"))
        expectIOException {
            budget.readMigrationEntry(ByteArrayInputStream("7".toByteArray()), "migration/c.json")
        }
    }

    @Test
    fun `a single migration entry cannot exceed its own limit`() {
        val budget = RestoreJsonReadBudget(
            migrationEntryLimitBytes = 3,
            migrationTotalLimitBytes = 10,
        )
        expectIOException {
            budget.readMigrationEntry(ByteArrayInputStream("1234".toByteArray()), "migration/large.json")
        }
    }

    @Test
    fun `reader probes only one byte past the configured limit`() {
        val input = CountingInputStream("123456789".toByteArray())
        expectIOException {
            RestoreJsonReadBudget(settingsLimitBytes = 4).readSettings(input)
        }
        assertEquals(5, input.bytesRead)
    }

    @Test
    fun `invalid UTF-8 is rejected`() {
        expectIOException {
            RestoreJsonReadBudget(settingsLimitBytes = 4)
                .readSettings(ByteArrayInputStream(byteArrayOf(0xC3.toByte())))
        }
    }

    @Test
    fun `migration text entries share budget and oversized errors are propagated`() {
        val zip = tmp.newFile("migration.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            mapOf(
                "migration/MANIFEST.json" to "1234",
                "migration/credentials.json" to "56",
                "migration/providers.json" to "7",
            ).forEach { (name, value) ->
                out.putNextEntry(ZipEntry(name))
                out.write(value.toByteArray())
                out.closeEntry()
            }
        }

        val budget = RestoreJsonReadBudget(migrationEntryLimitBytes = 4, migrationTotalLimitBytes = 6)
        assertEquals("1234", readTextEntry(zip, "migration/MANIFEST.json", budget))
        assertEquals("56", readTextEntry(zip, "migration/credentials.json", budget))
        expectIOException { readTextEntry(zip, "migration/providers.json", budget) }
    }

    private fun expectIOException(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IOException")
        } catch (_: IOException) {
            // expected
        }
    }

    private class CountingInputStream(private val bytes: ByteArray) : InputStream() {
        var bytesRead = 0
            private set
        private var position = 0

        override fun read(): Int {
            if (position >= bytes.size) return -1
            bytesRead++
            return bytes[position++].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            System.arraycopy(bytes, position, buffer, offset, count)
            position += count
            bytesRead += count
            return count
        }
    }
}
