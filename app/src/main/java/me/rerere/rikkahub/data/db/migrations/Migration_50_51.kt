package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "Migration_50_51"

/**
 * v50 → v51.
 *
 * v51 adds a composite UNIQUE index on `message_node (conversation_id, node_index)`:
 * at most one node per (conversation, nodeIndex), so the DAO's REPLACE insert
 * dedups per-node instead of letting two nodes share one position.
 *
 * Hand-written instead of an AutoMigration: rows with a duplicated
 * (conversation_id, node_index) could already be stored (before v51 only
 * `conversation_id` was indexed, so different node ids could carry the same
 * nodeIndex), and creating the unique index over such rows fails, leaving the
 * database unopenable. The migration therefore deletes the duplicates first —
 * keeping the most recently inserted row per (conversation_id, node_index) —
 * and only then creates the index. The CREATE INDEX statement must match the
 * schema Room generates from
 * [me.rerere.rikkahub.data.db.entity.MessageNodeEntity] exactly, or
 * `runMigrationsAndValidate` fails the test.
 */
val Migration_50_51 = object : Migration(50, 51) {
    override fun migrate(db: SupportSQLiteDatabase) {
        AppLog.i(TAG, "migrate: start migrate from 50 to 51 (dedup message_node, add unique node index)")
        db.beginTransaction()
        try {
            db.execSQL(
                """
                DELETE FROM message_node
                WHERE rowid NOT IN (
                    SELECT MAX(rowid) FROM message_node
                    GROUP BY conversation_id, node_index
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "`index_message_node_conversation_id_node_index` " +
                    "ON `message_node` (`conversation_id`, `node_index`)"
            )
            db.setTransactionSuccessful()
            AppLog.i(TAG, "migrate: migrate from 50 to 51 success")
        } finally {
            db.endTransaction()
        }
    }
}
