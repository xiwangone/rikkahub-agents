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
     * 按地址 + 端口精确取一行：同一地址可挂多台主机（不同端口 / 用户），
     * 只按地址查（[getByHost]）可能取到另一台主机的行。平台解析等按连接
     * 目标查找的调用方一律走这里。
     */
    @Query("SELECT * FROM ssh_hosts WHERE host = :host AND port = :port LIMIT 1")
    suspend fun getByHostAndPort(host: String, port: Int): SshHostEntity?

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
