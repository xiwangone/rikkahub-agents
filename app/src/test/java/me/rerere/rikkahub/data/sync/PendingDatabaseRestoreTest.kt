package me.rerere.rikkahub.data.sync

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * C1 regression: a restore whose first startup dies before `confirmStartup`
 * must not poison every later startup.
 *
 * Before the fix, the rollback in `recoverInterruptedInstall` restored the
 * install targets but left `pending/` behind. The staged files had already
 * been moved out of it during install, so the next startup's `readManifest`
 * failed on the missing payload (thrown from `attachBaseContext`) and the app
 * could never start again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PendingDatabaseRestoreTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val legacyDb = "pending-restore-legacy-241-unit-test"
    private val currentDb = "pending-restore-current-unit-test"

    // 2.4.1 备份的真实标记：user_version 24 + 它自己的（外来）identity
    private val legacyVersion = 24
    private val legacyIdentity = "0ea1aaebfa031c7995c45a1e35822e1a"

    private val appSpecificTables = listOf(
        "scheduled_jobs", "scheduled_job_runs", "ssh_hosts", "telegram_chats",
        "workflows", "workflow_runs", "agent_runs",
    )

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    private fun restoreRoot(): File = File(context.noBackupFilesDir, "pending-db-restore")

    @After
    fun tearDown() {
        context.deleteDatabase(legacyDb)
        context.deleteDatabase(currentDb)
        runCatching { restoreRoot().deleteRecursively() }
        runCatching { File(context.filesDir, "AGENTS.md").delete() }
    }

    /**
     * Robolectric 的 native SQLite 运行时没有 Linux aarch64 构建（CI 的 x86_64 正常）。
     * 只在该平台跳过真正开库的用例，避免本地 arm64 环境误报；其余平台照常执行。
     */
    private fun assumeNativeSqlite() {
        val os = System.getProperty("os.name").orEmpty()
        val arch = System.getProperty("os.arch").orEmpty()
        assumeFalse(
            "Robolectric native SQLite is not available on Linux $arch",
            os.startsWith("Linux") && (arch == "aarch64" || arch == "arm64"),
        )
    }

    /** 用 27.json 建库、写一条会话，再降级成 2.4.1 备份的样子（无独有表、user_version 24、外来 identity）。 */
    private fun createLegacy241BackupFile(): File {
        helper.createDatabase(legacyDb, ImportedDatabaseReconciler.LEGACY_BASELINE_VERSION).apply {
            execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>("c1", "hello", "[]", 1_000L, 1_000L),
            )
            close()
        }
        SQLiteDatabase.openDatabase(context.getDatabasePath(legacyDb).absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            appSpecificTables.forEach { raw.execSQL("DROP TABLE IF EXISTS `$it`") }
            raw.execSQL("UPDATE room_master_table SET identity_hash = ? WHERE id = 42", arrayOf<Any?>(legacyIdentity))
            raw.version = legacyVersion
        }
        return context.getDatabasePath(legacyDb)
    }

    private fun rawVersion(file: File): Int =
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            .use { it.version }

    private fun rawIdentityHash(file: File): String =
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id = 42", null).use { c ->
                check(c.moveToFirst()) { "room_master_table has no identity row" }
                c.getString(0)
            }
        }

    @Test
    fun `crash before confirmStartup does not poison the next startup`() {
        // Files-only restore: no database validation involved.
        val stage = PendingDatabaseRestore.createStage(context)
        PendingDatabaseRestore.extractFile(stage, "AGENTS.md", "restored".byteInputStream())
        PendingDatabaseRestore.publish(context, stage)

        // First startup installs the restore (confirmStartup never runs:
        // the process is killed here, like a crash before confirmation).
        assertTrue(PendingDatabaseRestore.applyAtStartup(context))
        assertEquals("restored", File(context.filesDir, "AGENTS.md").readText())

        // Second startup must roll back to the pre-restore state and report
        // "no pending restore" instead of throwing on the leftover manifest.
        assertFalse(PendingDatabaseRestore.applyAtStartup(context))
        assertFalse(File(context.filesDir, "AGENTS.md").exists())
        assertFalse(File(restoreRoot(), "pending").exists())
    }

    @Test
    fun `file names with tab and newline survive manifest and journal`() {
        val stage = PendingDatabaseRestore.createStage(context)
        val weirdName = "skills/a\tb\nc.txt"
        PendingDatabaseRestore.extractFile(stage, weirdName, "payload".byteInputStream())
        PendingDatabaseRestore.publish(context, stage)

        assertTrue(PendingDatabaseRestore.applyAtStartup(context))
        assertEquals("payload", File(context.filesDir, weirdName).readText())
        PendingDatabaseRestore.confirmStartup(context)
        assertFalse(File(restoreRoot(), "pending").exists())
        assertFalse(File(restoreRoot(), "installing").exists())
        File(context.filesDir, "skills").deleteRecursively()
    }

    @Test
    fun `corrupt manifest is quarantined instead of bricking startup`() {
        val pending = File(restoreRoot(), "pending").apply { mkdirs() }
        File(pending, "manifest").writeText("v9\ndatabase=false\n")

        assertFalse(PendingDatabaseRestore.applyAtStartup(context))
        assertFalse(pending.exists())
        assertTrue(
            restoreRoot().listFiles().orEmpty().any { it.name.startsWith("pending.failed-") },
        )
    }

    @Test
    fun `archive database name maps to live database target`() {
        assumeNativeSqlite()
        helper.createDatabase(currentDb, AppDatabase.VERSION).close()
        val stage = PendingDatabaseRestore.createStage(context)
        Files.copy(context.getDatabasePath(currentDb).toPath(), File(stage, "rikka_hub.db").toPath())
        PendingDatabaseRestore.publish(context, stage)

        assertTrue(PendingDatabaseRestore.applyAtStartup(context))
        val live = context.getDatabasePath("rikka_hub")
        assertTrue(live.isFile)
        assertEquals(AppDatabase.VERSION, rawVersion(live))
        PendingDatabaseRestore.confirmStartup(context)
        context.deleteDatabase("rikka_hub")
    }

    @Test
    fun `no pending restore is a no-op`() {
        assertFalse(PendingDatabaseRestore.applyAtStartup(context))
    }

    @Test
    fun `prepareForPublish restamps a legacy staged database to v27`() {
        assumeNativeSqlite()
        val stage = PendingDatabaseRestore.createStage(context)
        try {
            Files.copy(createLegacy241BackupFile().toPath(), File(stage, "rikka_hub.db").toPath())

            PendingDatabaseRestore.prepareForPublish(context, stage)

            val staged = File(stage, "rikka_hub.db")
            assertEquals(ImportedDatabaseReconciler.LEGACY_BASELINE_VERSION, rawVersion(staged))
            assertEquals(ImportedDatabaseReconciler.LEGACY_BASELINE_IDENTITY_HASH, rawIdentityHash(staged))
            // 无 live 库时恢复前副本静默跳过，不报错、也不留副本
            assertFalse(
                File(context.getDatabasePath("rikka_hub.db").parentFile, "rikka_hub.db.pre-restore-backup").exists(),
            )
        } finally {
            PendingDatabaseRestore.discardStage(stage)
        }
    }

    @Test
    fun `discardPending unblocks a retry after a failed publish`() {
        assumeNativeSqlite()
        helper.createDatabase(currentDb, AppDatabase.VERSION).close()
        val stage = PendingDatabaseRestore.createStage(context)
        try {
            Files.copy(context.getDatabasePath(currentDb).toPath(), File(stage, "rikka_hub.db").toPath())
            PendingDatabaseRestore.publish(context, stage)

            // 发布后再次建暂存会被挂起的恢复拦住
            try {
                PendingDatabaseRestore.createStage(context)
                fail("expected createStage to refuse while a restore is pending")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message?.contains("Another restore is pending") == true)
            }

            PendingDatabaseRestore.discardPending(context)
            val retryStage = PendingDatabaseRestore.createStage(context)
            PendingDatabaseRestore.discardStage(retryStage)
        } finally {
            PendingDatabaseRestore.discardStage(stage)
        }
    }

    @Test
    fun `invalid staged restore records a failure marker instead of silent success`() {
        val pending = File(restoreRoot(), "pending").apply { mkdirs() }
        File(pending, "manifest").writeText("not-a-manifest\n")
        assertFalse(PendingDatabaseRestore.applyAtStartup(context))
        assertFalse("invalid pending must be quarantined", pending.exists())
        assertTrue(
            "failure must be surfaced once",
            PendingDatabaseRestore.consumeRestoreFailure(context),
        )
        assertFalse(PendingDatabaseRestore.consumeRestoreFailure(context))
    }

    @Test
    fun `stale cleanup preserves an active stage from this process`() {
        val active = PendingDatabaseRestore.createStage(context)
        val oldTimestamp = System.currentTimeMillis() - 3L * 60 * 60 * 1000
        assertTrue(active.setLastModified(oldTimestamp))
        try {
            val another = PendingDatabaseRestore.createStage(context)
            try {
                assertTrue(active.isDirectory)
            } finally {
                PendingDatabaseRestore.discardStage(another)
            }
        } finally {
            PendingDatabaseRestore.discardStage(active)
        }
    }
}
