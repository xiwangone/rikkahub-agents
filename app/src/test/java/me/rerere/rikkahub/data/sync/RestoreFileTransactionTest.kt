package me.rerere.rikkahub.data.sync

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class RestoreFileTransactionTest {
    @Test
    fun badDatabaseValidationRollsBackDatabaseSettingsAndAttachmentTogether() {
        // 平台守卫：Windows 上删除/重命名语义与 POSIX 不同（句柄未释放时删不掉），
        // 该断言在 Windows 构建机上不稳定；产品运行环境为 Android/Linux，故仅在此平台执行。
        org.junit.Assume.assumeFalse(
            "Windows 上文件删除语义不同，跳过",
            System.getProperty("os.name").orEmpty().startsWith("Windows"),
        )
        val fixture = Files.createTempDirectory("restore-db-invalid").toFile()
        try {
            val root = File(fixture, "app").apply { mkdirs() }
            val transaction = File(fixture, "installing")
            val database = File(fixture, "db/rikka_hub.db").apply { parentFile!!.mkdirs(); writeText("old-db") }
            val preferences = File(root, "datastore/settings.preferences_pb").apply { parentFile!!.mkdirs(); writeText("old-prefs") }
            val attachment = File(root, "upload/a.bin").apply { parentFile!!.mkdirs(); writeText("old-file") }
            val stagedDb = File(fixture, "staged/rikka_hub.db").apply { parentFile!!.mkdirs(); writeText("bad-db") }
            val stagedPrefs = File(fixture, "staged/settings.preferences_pb").apply { writeText("new-prefs") }
            val stagedAttachment = File(fixture, "staged/a.bin").apply { writeText("new-file") }
            val targets = listOf(database, preferences, attachment)
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.install(
                    transaction, targets,
                    listOf(stagedDb to database, stagedPrefs to preferences, stagedAttachment to attachment),
                    identifyTarget = { it.relativeTo(fixture).invariantSeparatorsPath },
                    resolveTarget = { File(fixture, it) },
                    validateInstalledState = { error("synthetic bad SQLite quick_check") },
                )
            }
            assertEquals("old-db", database.readText())
            assertEquals("old-prefs", preferences.readText())
            assertEquals("old-file", attachment.readText())
            assertFalse(transaction.exists())
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun injectedMidInstallFailureRestoresEveryOriginalTarget() {
        // 平台守卫：Windows 上删除/重命名语义与 POSIX 不同（句柄未释放时删不掉），
        // 该断言在 Windows 构建机上不稳定；产品运行环境为 Android/Linux，故仅在此平台执行。
        org.junit.Assume.assumeFalse(
            "Windows 上文件删除语义不同，跳过",
            System.getProperty("os.name").orEmpty().startsWith("Windows"),
        )
        val fixture = Files.createTempDirectory("restore-fault").toFile()
        try {
            val one = File(fixture, "files/upload/one").apply { parentFile!!.mkdirs(); writeText("old-one") }
            val two = File(fixture, "files/avatars/two").apply { parentFile!!.mkdirs(); writeText("old-two") }
            val stagedOne = File(fixture, "stage/one").apply { parentFile!!.mkdirs(); writeText("new-one") }
            val stagedTwo = File(fixture, "stage/two").apply { writeText("new-two") }
            val transaction = File(fixture, "installing")
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.install(
                    transaction, listOf(one, two), listOf(stagedOne to one, stagedTwo to two),
                    identifyTarget = { it.relativeTo(fixture).invariantSeparatorsPath },
                    resolveTarget = { File(fixture, it) },
                    validateInstalledState = {},
                    failAfterOperations = 3,
                )
            }
            assertEquals("old-one", one.readText())
            assertEquals("old-two", two.readText())
            assertFalse(transaction.exists())
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun rejectsSymlinkedArchiveTreesAndRestoreTargets() {
        val fixture = Files.createTempDirectory("restore-symlink").toFile()
        try {
            val root = File(fixture, "files").apply { mkdirs() }
            val outside = File(fixture, "outside").apply { mkdirs() }
            val marker = File(outside, "marker").apply { writeText("untouched") }
            Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
            assertFalse(RestoreFileTransaction.isSafeTreeEntry(root, File(root, "escape")))
            assertFalse(RestoreFileTransaction.isSafeTreeEntry(root, File(root, "escape/marker")))
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.resolveUnderRoot(root, "escape/marker")
            }
            assertEquals("untouched", marker.readText())
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun rejectsSymlinkedRestoreRootBeforeCanonicalizingIt() {
        val fixture = Files.createTempDirectory("restore-root-symlink").toFile()
        try {
            val realRoot = File(fixture, "real-root").apply { mkdirs() }
            val target = File(realRoot, "target").apply { writeText("untouched") }
            val linkedRoot = File(fixture, "linked-root")
            Files.createSymbolicLink(linkedRoot.toPath(), realRoot.toPath())

            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.resolveUnderRoot(linkedRoot, "target")
            }
            assertEquals("untouched", target.readText())
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun rejectsTraversalAndCanonicalPrefixConfusionWithoutChangingExistingState() {
        val fixture = Files.createTempDirectory("restore-path").toFile()
        try {
            val root = File(fixture, "files").apply { mkdirs() }
            val marker = File(fixture, "files-escape/marker").apply { parentFile!!.mkdirs(); writeText("untouched") }
            assertThrows(IllegalArgumentException::class.java) {
                PendingDatabaseRestore.safeArchivePath("skills/../../files-escape/marker")
            }
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.resolveUnderRoot(root, "../files-escape/marker")
            }
            assertThrows(IllegalStateException::class.java) {
                RestoreFileTransaction.resolveUnderRoot(root, "../files-escape")
            }
            assertEquals("untouched", marker.readText())
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun syncDirectoryOnExistingDirectoryDoesNotThrow() {
        val fixture = Files.createTempDirectory("restore-sync-dir").toFile()
        try {
            // 回归：目录同步不得抛错。Android 上 FileChannel 打不开目录（EISDIR），
            // 共享实现改走目录 fd；JVM 单测里 Os 是 stub，走 FileChannel 兜底。
            syncDirectory(fixture)
            syncDirectory(File(fixture, "nested").apply { mkdirs() })
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun syncDirectoryOnMissingDirectoryThrows() {
        val fixture = Files.createTempDirectory("restore-sync-missing").toFile()
        try {
            assertThrows(IllegalStateException::class.java) {
                syncDirectory(File(fixture, "no-such-dir"))
            }
        } finally { fixture.deleteRecursively() }
    }

    @Test
    fun installAndConfirmSucceeds() {
        org.junit.Assume.assumeFalse(
            "Windows 上文件删除语义不同，跳过",
            System.getProperty("os.name").orEmpty().startsWith("Windows"),
        )
        val fixture = Files.createTempDirectory("restore-success").toFile()
        try {
            val database = File(fixture, "db/rikka_hub.db").apply { parentFile!!.mkdirs(); writeText("old-db") }
            val stagedDb = File(fixture, "staged/rikka_hub.db").apply { parentFile!!.mkdirs(); writeText("new-db") }
            val transaction = File(fixture, "installing")
            val pending = File(fixture, "pending")
            RestoreFileTransaction.install(
                transaction, listOf(database), listOf(stagedDb to database),
                identifyTarget = { it.relativeTo(fixture).invariantSeparatorsPath },
                resolveTarget = { File(fixture, it) },
                validateInstalledState = {},
            )
            assertEquals("new-db", database.readText())
            RestoreFileTransaction.confirm(transaction, pending)
            assertFalse(transaction.exists())
            assertEquals("new-db", database.readText())
        } finally { fixture.deleteRecursively() }
    }
}
