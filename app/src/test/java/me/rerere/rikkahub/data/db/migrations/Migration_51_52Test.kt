package me.rerere.rikkahub.data.db.migrations

import android.app.Application
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Migration test for the 51 -> 52 auto-migration.
 *
 * Version 52 adds five nullable columns to `ssh_hosts` (pure add-column, so an
 * [androidx.room.AutoMigration] covers it — no hand-written migration):
 * - `title`：自定义显示标题（为空回落主机名）；
 * - `fallbackAddressesJson`：备用拨号地址（JSON 数组）；
 * - `lastConnectedAtMs` / `lastConnectedAddress` / `lastConnectionOk`：
 *   最近一次连接尝试的记录（列表状态点用）。
 *
 * Stock rows must survive with the new columns NULL, and the new columns must
 * accept writes afterwards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class Migration_51_52Test {
    private val testDbName = "migration-51-52-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    private fun hostValues(name: String): ContentValues = ContentValues().apply {
        put("name", name)
        put("host", "10.0.0.1")
        put("port", 22)
        put("user", "tester")
        put("createdAtMs", 1700000000000L)
    }

    @Test
    fun migrate51To52_addsNewColumnsWithNullDefaults() {
        helper.createDatabase(testDbName, 51).apply {
            insert("ssh_hosts", SQLiteDatabase.CONFLICT_NONE, hostValues("old-host"))
            close()
        }

        // AutoMigration(51 -> 52): no explicit migration object — Room applies the
        // registered auto-migration. runMigrationsAndValidate also checks the
        // resulting schema against the exported 52.json.
        val db = helper.runMigrationsAndValidate(testDbName, 52, true)

        // 存量行保留，新列全为 null。
        db.query(
            "SELECT title, fallbackAddressesJson, lastConnectedAtMs, " +
                "lastConnectedAddress, lastConnectionOk FROM ssh_hosts WHERE name = 'old-host'"
        ).use { cursor ->
            assertTrue("stock row should survive the migration", cursor.moveToFirst())
            assertTrue("title should default to NULL", cursor.isNull(0))
            assertTrue("fallbackAddressesJson should default to NULL", cursor.isNull(1))
            assertTrue("lastConnectedAtMs should default to NULL", cursor.isNull(2))
            assertTrue("lastConnectedAddress should default to NULL", cursor.isNull(3))
            assertTrue("lastConnectionOk should default to NULL", cursor.isNull(4))
        }

        // 新列可写：标题 + 连接记录落盘后能读回。
        db.execSQL(
            "UPDATE ssh_hosts SET title = 'My Server', lastConnectedAtMs = 1700000001000, " +
                "lastConnectedAddress = '10.0.0.1:22', lastConnectionOk = 1 WHERE name = 'old-host'"
        )
        db.query(
            "SELECT title, lastConnectedAddress, lastConnectionOk FROM ssh_hosts WHERE name = 'old-host'"
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("My Server", cursor.getString(0))
            assertEquals("10.0.0.1:22", cursor.getString(1))
            assertEquals(1, cursor.getInt(2))
        }
        db.close()
    }
}
