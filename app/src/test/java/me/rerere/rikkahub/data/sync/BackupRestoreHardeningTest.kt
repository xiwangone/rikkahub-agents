package me.rerere.rikkahub.data.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import me.rerere.rikkahub.data.sync.importer.CherryStudioProviderImporter
import me.rerere.rikkahub.data.sync.webdav.isWebDavCollectionSelf
import me.rerere.rikkahub.data.sync.webdav.resolveWebDavHref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRestoreHardeningTest {

    @Test
    fun installPreflightRejectsIdentityMismatchBeforeMovingOriginals() {
        val fixture = Files.createTempDirectory("restore-preflight").toFile()
        try {
            val target = File(fixture, "files/a.txt").apply {
                parentFile!!.mkdirs(); writeText("old")
            }
            val staged = File(fixture, "stage/a.txt").apply {
                parentFile!!.mkdirs(); writeText("new")
            }
            val transaction = File(fixture, "installing")
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.install(
                    transaction, listOf(target), listOf(staged to target),
                    identifyTarget = { "../databases/rikka_hub" },
                    resolveTarget = { File(fixture, "files/elsewhere.txt") },
                    validateInstalledState = {},
                )
            }
            assertEquals("old", target.readText())
            assertEquals("new", staged.readText())
            assertFalse(transaction.exists())
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun installPreflightRejectsMissingStagedFileBeforeMovingOriginals() {
        val fixture = Files.createTempDirectory("restore-preflight-missing").toFile()
        try {
            val target = File(fixture, "files/rikka_hub").apply {
                parentFile!!.mkdirs(); writeText("old-db")
            }
            val transaction = File(fixture, "installing")
            assertThrows(IllegalArgumentException::class.java) {
                RestoreFileTransaction.install(
                    transaction, listOf(target),
                    listOf(File(fixture, "stage/rikka_hub.db") to target),
                    identifyTarget = { "db/rikka_hub" },
                    resolveTarget = { target },
                    validateInstalledState = {},
                )
            }
            assertEquals("old-db", target.readText())
            assertFalse(transaction.exists())
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun journalRoundTripsTabAndNewlineNamesAndRollsBack() {
        val fixture = Files.createTempDirectory("restore-journal").toFile()
        try {
            val target = File(fixture, "files/skills/a\tb\nc.txt").apply {
                parentFile!!.mkdirs(); writeText("old")
            }
            val staged = File(fixture, "stage/new.txt").apply {
                parentFile!!.mkdirs(); writeText("new")
            }
            val transaction = File(fixture, "installing")
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.install(
                    transaction, listOf(target), listOf(staged to target),
                    identifyTarget = { "skills/a\tb\nc.txt" },
                    resolveTarget = { File(fixture, "files/$it") },
                    validateInstalledState = { error("synthetic validation failure") },
                )
            }
            assertEquals("old", target.readText())
            assertFalse(transaction.exists())
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun legacyJournalWithSiblingDatabasePathRollsBack() {
        val fixture = Files.createTempDirectory("restore-legacy-journal").toFile()
        try {
            val transaction = File(fixture, "installing").apply { mkdirs() }
            val originals = File(transaction, "originals").apply { mkdirs() }
            File(originals, "0-rikka_hub").writeText("old-db")
            File(transaction, "journal").writeText("0-rikka_hub\ttrue\t../databases/rikka_hub\n")
            val liveDb = File(fixture, "databases/rikka_hub").apply {
                parentFile!!.mkdirs(); writeText("new-db")
            }
            RestoreFileTransaction.rollback(transaction) { path ->
                // 与生产 resolveTarget 相同的旧日志口径：规范化后只接受库目录内目标。
                val canonical = File(fixture, "files/$path").canonicalFile
                check(canonical.parentFile == File(fixture, "databases").canonicalFile)
                canonical
            }
            assertEquals("old-db", liveDb.readText())
            assertFalse(transaction.exists())
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun finalizeCommittedIsIdempotentAndClearsPendingFirst() {
        val fixture = Files.createTempDirectory("restore-finalize").toFile()
        try {
            val transaction = File(fixture, "installing").apply { mkdirs() }
            File(transaction, "COMMITTED").writeText("ok")
            val pending = File(fixture, "pending").apply { mkdirs() }
            File(pending, "manifest").writeText("v2")
            RestoreFileTransaction.finalizeCommitted(transaction, pending)
            assertFalse(pending.exists())
            assertFalse(transaction.exists())
            // 中断后重跑收尾是空操作，不抛错。
            RestoreFileTransaction.finalizeCommitted(transaction, pending)
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun boundedZipOutputEnforcesTotalAndJsonBudgets() {
        val out = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) {
            BoundedBackupZipOutputStream(out, maxExpandedBytes = 10).use { zip ->
                zip.putNextEntry(ZipEntry("upload/a.bin"))
                zip.write(ByteArray(11))
                zip.closeEntry()
            }
        }
        val jsonOut = ByteArrayOutputStream()
        assertThrows(IllegalStateException::class.java) {
            BoundedBackupZipOutputStream(
                jsonOut,
                maxJsonEntryBytes = 4,
                maxJsonTotalBytes = 100,
            ).use { zip ->
                zip.putNextEntry(ZipEntry("migration/credentials.json"))
                zip.write("12345".toByteArray())
                zip.closeEntry()
            }
        }
    }

    @Test
    fun boundedZipInputCountsSkippedEntries() {
        val bytes = ByteArrayOutputStream().also { raw ->
            ZipOutputStream(raw).use { zip ->
                zip.putNextEntry(ZipEntry("upload/big.bin"))
                zip.write(ByteArray(4096))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("settings.json"))
                zip.write("{}".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        assertThrows(BackupCorruptException::class.java) {
            BoundedBackupZipInputStream(ByteArrayInputStream(bytes), maxExpandedBytes = 1024).use { zip ->
                // 不读第一条内容，直接推进：跳过的数据同样计费并超限。
                zip.nextEntry
                zip.nextEntry
            }
        }
    }

    @Test
    fun sanitizeRemoteErrorBodyRedactsAndTruncates() {
        val raw = "GET https://example.com/dav/backup.zip?sig=abc123 failed " +
            "Authorization: Basic dXNlcjpwYXNz api_key=sk-secret token: xyz"
        val sanitized = sanitizeRemoteErrorBody(raw)
        assertFalse(sanitized.contains("abc123"))
        assertFalse(sanitized.contains("dXNlcjpwYXNz"))
        assertFalse(sanitized.contains("sk-secret"))
        assertFalse(sanitized.contains("xyz"))
        assertTrue(sanitizeRemoteErrorBody("x".repeat(5000)).length <= 2049)
    }

    @Test
    fun webDavHrefMustStayInsideCollection() {
        val collection = "https://dav.example.com/remote/rikkahub_backups"
        assertEquals(
            "https://dav.example.com/remote/rikkahub_backups/backup_1.zip",
            resolveWebDavHref(collection, "/remote/rikkahub_backups/backup_1.zip"),
        )
        assertEquals(
            "https://dav.example.com/remote/rikkahub_backups/backup_1.zip",
            resolveWebDavHref(collection, "backup_1.zip"),
        )
        assertNull(resolveWebDavHref(collection, "/remote/other/backup_1.zip"))
        assertNull(resolveWebDavHref(collection, "https://evil.example.com/remote/rikkahub_backups/backup_1.zip"))
        assertNull(resolveWebDavHref(collection, "../rikkahub_backups_evil/backup_1.zip"))
        assertTrue(isWebDavCollectionSelf(collection, "/remote/rikkahub_backups/"))
        assertFalse(isWebDavCollectionSelf(collection, "/remote/rikkahub_backups/backup_1.zip"))
    }

    @Test
    fun corruptZipListingThrowsInsteadOfEmpty() {
        val fixture = Files.createTempDirectory("corrupt-zip").toFile()
        try {
            val file = File(fixture, "broken.zip").apply { writeText("not a zip at all") }
            assertThrows(BackupCorruptException::class.java) { listZipEntryNames(file) }
            assertThrows(BackupCorruptException::class.java) {
                readTextEntry(file, "migration/MANIFEST.json")
            }
        } finally {
            fixture.deleteRecursively()
        }
    }

    @Test
    fun cherryStudioRejectsOversizedDataJson() {
        val fixture = Files.createTempDirectory("cherry-oversized").toFile()
        try {
            val file = File(fixture, "cherry.zip")
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("data.json"))
                // 声明大小靠实际写入撑过上限（32 MiB）。
                val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
                repeat(33) { zip.write(chunk) }
                zip.closeEntry()
            }
            assertThrows(IllegalArgumentException::class.java) {
                CherryStudioProviderImporter.importProviders(file)
            }
        } finally {
            fixture.deleteRecursively()
        }
    }
}
