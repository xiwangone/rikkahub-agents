package me.rerere.rikkahub.data.sync

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 安全模式文件快照（不经过 Room）：VACUUM INTO 正常路径与低版本回退用的
 * 文件拷贝。Robolectric 自带的 SQLite 支持 VACUUM INTO，无法直接模拟
 * API 26–29 的旧 SQLite 报错，因此回退触发条件只作代码核对；
 * 这里验证回退实际执行的拷贝机制：WAL 未 checkpoint 的帧随 -wal 一起走，
 * 打开快照时由 SQLite 回放，数据不丢。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class DatabaseBackupFileSnapshotTest {

    private fun fixtureDir(name: String): File {
        val context = RuntimeEnvironment.getApplication()
        return File(context.cacheDir, name).apply { mkdirs() }
    }

    private fun createRoomLikeDb(file: File, wal: Boolean = false): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
        db.execSQL("CREATE TABLE ConversationEntity (id TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE message_node (id TEXT PRIMARY KEY)")
        db.execSQL("INSERT INTO ConversationEntity (id) VALUES ('c1')")
        db.execSQL("PRAGMA user_version = 51")
        // journal_mode 会返回一行结果，不能走 execSQL（Robolectric 的 execSQL
        // 拒绝返回行的语句，报 "Queries can be performed using ... only"）；
        // 用 rawQuery 执行并消费掉返回行，模式照常切到 WAL。
        if (wal) db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        return db
    }

    @Test
    fun `vacuum snapshot validates`() {
        val dir = fixtureDir("snapshot-vacuum-${System.nanoTime()}")
        try {
            val source = File(dir, "rikka_hub.db")
            createRoomLikeDb(source).close()
            val snapshot = File(dir, "snapshot.db")
            DatabaseBackup.createFileSnapshot(source, snapshot)
            assertTrue(snapshot.isFile)
            DatabaseBackup.validate(snapshot)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `file copy carries uncheckpointed wal frames`() {
        val dir = fixtureDir("snapshot-wal-${System.nanoTime()}")
        val dbFile = File(dir, "rikka_hub.db")
        val db = createRoomLikeDb(dbFile, wal = true)
        try {
            // WAL 模式下再写一行，不 checkpoint：帧只在 -wal 里。
            db.execSQL("INSERT INTO ConversationEntity (id) VALUES ('c2')")
            val walFile = File(dbFile.absolutePath + "-wal")
            assertTrue("expected a -wal file with uncheckpointed frames", walFile.isFile)
            val copy = File(dir, "copy.db")
            DatabaseBackup.copyDatabaseFileWithWal(dbFile, copy)
            // 拷贝完成后才关源库：关库会 checkpoint 源库的 -wal，但拷贝件自带 -wal，
            // 打开时回放，c2 仍在。
            assertEquals(listOf("c1", "c2"), readConversationIds(copy))
            DatabaseBackup.validate(copy)
        } finally {
            db.close()
            dir.deleteRecursively()
        }
    }

    /** 打开一份数据库拷贝并读出 ConversationEntity 的 id：拷贝自带的 -wal 在打开时回放。 */
    private fun readConversationIds(copy: File): List<String> =
        SQLiteDatabase.openDatabase(copy.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { copied ->
            copied.rawQuery("SELECT id FROM ConversationEntity ORDER BY id", null).use { cursor ->
                val ids = mutableListOf<String>()
                while (cursor.moveToNext()) ids += cursor.getString(0)
                ids
            }
        }
}
