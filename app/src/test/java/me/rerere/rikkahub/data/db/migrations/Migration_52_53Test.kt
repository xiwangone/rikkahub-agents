package me.rerere.rikkahub.data.db.migrations

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Migration test for the hand-written 52 -> 53 migration (ssh_hosts stable id).
 *
 * Version 53 moves `ssh_hosts` identity from the user-editable `name` to a
 * generated stable `id` (primary key), with `name` kept unique by an index.
 * Before this, saving was a REPLACE upsert keyed by name: renaming could
 * leave the old row behind and saving under a taken name overwrote that
 * host's row.
 *
 * Stock rows must survive with every column intact, each gaining a distinct
 * non-blank id; name references (`jumpHost`, `fallbackHostsJson`) are copied
 * verbatim and keep resolving by name. Afterwards the unique name index must
 * reject a duplicate name instead of overwriting, and renaming a row must
 * keep its id.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class Migration_52_53Test {
    private val testDbName = "migration-52-53-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    private fun hostValues(
        name: String,
        host: String,
        jumpHost: String? = null,
        fallbackHostsJson: String? = null,
    ): ContentValues = ContentValues().apply {
        put("name", name)
        put("host", host)
        put("port", 22)
        put("user", "tester")
        put("password", "enc:v1:stock-ciphertext")
        put("jumpHost", jumpHost)
        put("fallbackHostsJson", fallbackHostsJson)
        put("platform", "LINUX")
        put("createdAtMs", 1700000000000L)
        put("title", "Stock $name")
        put("lastConnectedAddress", "$host:22")
        put("lastConnectionOk", 1)
    }

    @Test
    fun migrate52To53_assignsStableIdsAndKeepsRowsAndReferences() {
        helper.createDatabase(testDbName, 52).apply {
            insert("ssh_hosts", SQLiteDatabase.CONFLICT_NONE, hostValues("bastion", "203.0.113.1"))
            insert(
                "ssh_hosts",
                SQLiteDatabase.CONFLICT_NONE,
                hostValues("target", "203.0.113.2", jumpHost = "bastion", fallbackHostsJson = """["bastion"]"""),
            )
            insert("ssh_hosts", SQLiteDatabase.CONFLICT_NONE, hostValues("plain", "203.0.113.3"))
            close()
        }

        // runMigrationsAndValidate also checks the resulting schema against 53.json.
        val db = helper.runMigrationsAndValidate(testDbName, 53, true, Migration_52_53)

        val ids = mutableMapOf<String, String>()
        db.query("SELECT id, name, host, password, jumpHost, fallbackHostsJson, title, lastConnectionOk FROM ssh_hosts")
            .use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val name = cursor.getString(1)
                    assertTrue("id must not be blank for $name", id.isNotBlank())
                    ids[name] = id
                    // 存量列原样保留（密文、标题、连接记录都不动）。
                    assertEquals("enc:v1:stock-ciphertext", cursor.getString(3))
                    assertEquals("Stock $name", cursor.getString(6))
                    assertEquals(1, cursor.getInt(7))
                    if (name == "target") {
                        assertEquals("203.0.113.2", cursor.getString(2))
                        // 按名引用原样保留，迁移后仍按名解析。
                        assertEquals("bastion", cursor.getString(4))
                        assertEquals("""["bastion"]""", cursor.getString(5))
                    }
                }
            }
        assertEquals(setOf("bastion", "target", "plain"), ids.keys)
        assertEquals("ids must be distinct per row", 3, ids.values.toSet().size)
        db.close()
    }

    @Test
    fun migrate52To53_nameUniqueIndexRejectsDuplicatesAndRenameKeepsId() {
        helper.createDatabase(testDbName, 52).apply {
            insert("ssh_hosts", SQLiteDatabase.CONFLICT_NONE, hostValues("bastion", "203.0.113.1"))
            close()
        }
        val db = helper.runMigrationsAndValidate(testDbName, 53, true, Migration_52_53)

        val idBefore = db.query("SELECT id FROM ssh_hosts WHERE name = 'bastion'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getString(0)
        }

        // 同名再插一行（新 id）必须被唯一索引拒绝，而不是覆盖原行。
        val duplicate = ContentValues().apply {
            put("id", "duplicate-id-0001")
            put("name", "bastion")
            put("host", "203.0.113.99")
            put("port", 22)
            put("user", "tester")
            put("createdAtMs", 1700000001000L)
        }
        assertThrows(SQLiteConstraintException::class.java) {
            db.insert("ssh_hosts", SQLiteDatabase.CONFLICT_ABORT, duplicate)
        }
        db.query("SELECT host FROM ssh_hosts WHERE name = 'bastion'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("203.0.113.1", cursor.getString(0))
        }

        // 改名只是更新 name 列，id 不变、仍是一行。
        db.execSQL("UPDATE ssh_hosts SET name = 'gateway' WHERE name = 'bastion'")
        db.query("SELECT id, name FROM ssh_hosts").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(idBefore, cursor.getString(0))
            assertEquals("gateway", cursor.getString(1))
            assertTrue("rename must not leave the old row behind", !cursor.moveToNext())
        }
        assertNotEquals("", idBefore)
        db.close()
    }

    @Test
    fun migrate52To53_emptyTableMigratesCleanly() {
        helper.createDatabase(testDbName, 52).apply { close() }
        val db = helper.runMigrationsAndValidate(testDbName, 53, true, Migration_52_53)
        db.query("SELECT COUNT(*) FROM ssh_hosts").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        db.close()
    }
}
