package me.rerere.rikkahub.data.db.migrations

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "Migration_52_53"

/**
 * v52 -> v53 (ssh_hosts stable id).
 *
 * `SshHostEntity` identity moves from the user-editable `name` to a stable
 * generated `id`: `id` becomes the primary key and `name` keeps uniqueness
 * through a unique index. Before this, saving was a REPLACE upsert keyed by
 * name — renaming left the old row behind unless the caller deleted it, and
 * saving under a name another host already used overwrote that host's row.
 *
 * Hand-written instead of an AutoMigration: the primary key changes, which
 * SQLite cannot alter in place, and every stock row needs a freshly
 * generated id. The table is rebuilt (create new, copy with generated ids,
 * drop old, rename, create the unique name index) inside one transaction,
 * so a failure leaves the v52 table untouched. The CREATE statements must
 * match the schema Room generates from
 * [me.rerere.rikkahub.data.db.entity.SshHostEntity] exactly, or
 * `runMigrationsAndValidate` fails the test.
 *
 * References between hosts (`jumpHost`, `fallbackHostsJson`) still store
 * names and are copied verbatim: they resolve by name at connect time and
 * rename/delete maintenance already rewrites them transactionally.
 */
val Migration_52_53 = object : Migration(52, 53) {
    override fun migrate(db: SupportSQLiteDatabase) {
        AppLog.i(TAG, "migrate: start migrate from 52 to 53 (ssh_hosts stable id)")
        db.beginTransaction()
        try {
            if (!db.hasColumn("ssh_hosts", "id")) {
                rebuildSshHostsWithStableId(db)
            }
            db.setTransactionSuccessful()
            AppLog.i(TAG, "migrate: migrate from 52 to 53 success")
        } finally {
            db.endTransaction()
        }
    }

    private fun rebuildSshHostsWithStableId(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ssh_hosts_new` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                "`host` TEXT NOT NULL, `port` INTEGER NOT NULL, `user` TEXT NOT NULL, `password` TEXT, " +
                "`privateKey` TEXT, `passphrase` TEXT, `vaultCredentialRef` TEXT, `templateRef` TEXT, " +
                "`fallbackHostsJson` TEXT, `jumpHost` TEXT, `sshOptions` TEXT, " +
                "`platform` TEXT NOT NULL DEFAULT 'AUTO', `allowHostKeyRotation` INTEGER NOT NULL DEFAULT 0, " +
                "`certificate` TEXT, `vaultCertificateRef` TEXT, `proxyCommand` TEXT, " +
                "`createdAtMs` INTEGER NOT NULL, `title` TEXT, `fallbackAddressesJson` TEXT, " +
                "`lastConnectedAtMs` INTEGER, `lastConnectedAddress` TEXT, `lastConnectionOk` INTEGER, " +
                "PRIMARY KEY(`id`))"
        )
        var copied = 0
        db.query("SELECT * FROM `ssh_hosts`").use { cursor ->
            while (cursor.moveToNext()) {
                val values = ContentValues()
                values.put("id", UUID.randomUUID().toString())
                for (i in 0 until cursor.columnCount) {
                    copyColumn(cursor, i, values)
                }
                // ABORT on conflict: any failure here (or at unique-index creation
                // below) fails the migration loudly and rolls the transaction
                // back with the v52 table intact, instead of silently dropping
                // or merging rows.
                db.insert("ssh_hosts_new", SQLiteDatabase.CONFLICT_ABORT, values)
                copied++
            }
        }
        db.execSQL("DROP TABLE `ssh_hosts`")
        db.execSQL("ALTER TABLE `ssh_hosts_new` RENAME TO `ssh_hosts`")
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_ssh_hosts_name` ON `ssh_hosts` (`name`)"
        )
        AppLog.i(TAG, "migrate: ssh_hosts rebuilt with stable ids, rows=$copied")
    }

    private fun copyColumn(cursor: Cursor, index: Int, values: ContentValues) {
        val column = cursor.getColumnName(index)
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> values.putNull(column)
            Cursor.FIELD_TYPE_INTEGER -> values.put(column, cursor.getLong(index))
            Cursor.FIELD_TYPE_FLOAT -> values.put(column, cursor.getDouble(index))
            Cursor.FIELD_TYPE_BLOB -> values.put(column, cursor.getBlob(index))
            else -> values.put(column, cursor.getString(index))
        }
    }
}
