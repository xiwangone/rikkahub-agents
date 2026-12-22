package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity

/** Non-secret columns needed to show a credential reference and hide trashed entries. */
data class CredentialNameProjection(
    val name: String,
    val metaJson: String,
)

internal const val CREDENTIAL_NAME_PROJECTION_SQL =
    "SELECT name, metaJson FROM vault_credentials ORDER BY grp ASC, name ASC"

@Dao
interface VaultCredentialDao {
    @Query("SELECT * FROM vault_credentials ORDER BY grp ASC, name ASC")
    suspend fun getAll(): List<VaultCredentialEntity>

    /** @-completion must never materialize valueEncrypted or any other credential secret column. */
    @Query(CREDENTIAL_NAME_PROJECTION_SQL)
    suspend fun getCredentialNameProjections(): List<CredentialNameProjection>

    @Query("SELECT * FROM vault_credentials WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): VaultCredentialEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: VaultCredentialEntity): Long

    /** Strict insert used by rename flows: never replace a concurrent or pre-existing target. */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertIfAbsent(entry: VaultCredentialEntity): Long

    @Update
    suspend fun update(entry: VaultCredentialEntity)

    /** 批量写回（回填类型等逐条改完一次提交的场景用），代替逐条 update 的 N+1。 */
    @Update
    suspend fun updateAll(entries: List<VaultCredentialEntity>)

    @Delete
    suspend fun delete(entry: VaultCredentialEntity)

    @Query("SELECT COUNT(*) FROM vault_credentials")
    suspend fun count(): Int

    @Query("DELETE FROM vault_credentials")
    suspend fun clearAll()
}
