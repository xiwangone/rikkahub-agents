package me.rerere.rikkahub.data.sync

import android.app.Application
import android.content.Context
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    private fun restoreRoot(): File = File(context.noBackupFilesDir, "pending-db-restore")

    @After
    fun tearDown() {
        runCatching { restoreRoot().deleteRecursively() }
        runCatching { File(context.filesDir, "AGENTS.md").delete() }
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
    fun `no pending restore is a no-op`() {
        assertFalse(PendingDatabaseRestore.applyAtStartup(context))
    }
}
