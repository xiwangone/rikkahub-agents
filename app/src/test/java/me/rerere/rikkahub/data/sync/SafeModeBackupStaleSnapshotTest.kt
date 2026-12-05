package me.rerere.rikkahub.data.sync

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 安全模式导出在快照文件残留时仍能成功：上次导出中途被杀会在 cacheDir 留下
 * 固定名的快照文件，createFileSnapshot 要求目标不存在，不先删就会一直失败。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SafeModeBackupStaleSnapshotTest {

    @Test
    fun `export succeeds when a stale snapshot file exists`() {
        val context = RuntimeEnvironment.getApplication()
        val dbFile = context.getDatabasePath("rikka_hub")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE t (id INTEGER PRIMARY KEY)")
            db.execSQL("INSERT INTO t (id) VALUES (1)")
        }
        // 模拟上次导出中途被杀留下的残留快照文件。
        val stale = File(context.cacheDir, "safe-mode-${DatabaseBackup.ARCHIVE_DATABASE}")
        stale.writeText("stale partial snapshot")
        assertTrue(stale.isFile)

        val output = ByteArrayOutputStream()
        SafeModeBackup.export(context, output)
        assertTrue(output.size() > 0)

        val entries = mutableListOf<String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries += entry.name
                zip.closeEntry()
            }
        }
        assertEquals(listOf(DatabaseBackup.ARCHIVE_DATABASE), entries)
        assertTrue("stale snapshot must be cleaned up after export", !stale.exists())
    }
}
