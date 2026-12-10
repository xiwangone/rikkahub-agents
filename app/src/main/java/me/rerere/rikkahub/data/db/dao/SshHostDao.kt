package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.SshHostEntity

@Dao
interface SshHostDao {
    @Query("SELECT * FROM ssh_hosts ORDER BY name ASC")
    suspend fun getAll(): List<SshHostEntity>

    @Query("SELECT * FROM ssh_hosts WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): SshHostEntity?

    @Query("SELECT * FROM ssh_hosts WHERE host = :host LIMIT 1")
    suspend fun getByHost(host: String): SshHostEntity?

    /**
     * 记录一次连接尝试的结果（终端建连 / 测试连接 / 工具执行成功时调）。
     * 只改三列，不碰整行：整行 upsert 会与编辑页保存竞态，丢字段。
     * 返回实际更新的行数；名字对不上行时返回 0，调用方不要再按成功算。
     */
    @Query(
        "UPDATE ssh_hosts SET lastConnectedAtMs = :atMs, " +
            "lastConnectedAddress = :address, lastConnectionOk = :ok WHERE name = :name"
    )
    suspend fun recordConnectionResult(name: String, atMs: Long, address: String, ok: Boolean): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(host: SshHostEntity)

    @Delete
    suspend fun delete(host: SshHostEntity)

    @Query("DELETE FROM ssh_hosts WHERE name = :name")
    suspend fun deleteByName(name: String)
}
