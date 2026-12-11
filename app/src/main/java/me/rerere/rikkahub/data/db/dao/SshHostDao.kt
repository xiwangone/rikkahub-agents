package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import me.rerere.rikkahub.data.db.entity.SshHostEntity

@Dao
interface SshHostDao {
    @Query("SELECT * FROM ssh_hosts ORDER BY name ASC")
    suspend fun getAll(): List<SshHostEntity>

    @Query("SELECT * FROM ssh_hosts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): SshHostEntity?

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
     * 只改三列，不碰整行：整行写回会与编辑页保存竞态，丢字段。
     * 返回实际更新的行数；名字对不上行时返回 0，调用方不要再按成功算。
     */
    @Query(
        "UPDATE ssh_hosts SET lastConnectedAtMs = :atMs, " +
            "lastConnectedAddress = :address, lastConnectionOk = :ok WHERE name = :name"
    )
    suspend fun recordConnectionResult(name: String, atMs: Long, address: String, ok: Boolean): Int

    /**
     * 按稳定 id 落盘：id 已存在则更新整行，不存在则插入。name 是可改的
     * 查找键且有唯一索引，撞上另一行的 name 时抛约束异常，不会把对方
     * 整行盖掉；调用方（仓储层）先按 id/name 解析身份，冲突只剩并发
     * 竞态，抛错可见。
     */
    @Upsert
    suspend fun upsert(host: SshHostEntity)

    /**
     * 批量写回：调用方先算好全量再一次提交。改名同步（凭证引用改名、主机改名）逐台
     * 写回时中途失败会留新旧混杂的中间态；一次提交则要么全写、要么整批回滚。
     * Room 会把带方法体的 @Transaction 方法包进事务；内存假 DAO 继承默认实现
     * （逐条调 upsert），生产行为由 Room 保证。
     */
    @Transaction
    suspend fun upsertAll(hosts: List<SshHostEntity>) {
        hosts.forEach { upsert(it) }
    }

    /**
     * 主机改名的一次性写集：改名行更新 + 其余主机引用改写，同一事务提交。
     * 身份是稳定 id，改名只是更新 name 列，不再删旧行插新行；引用改写失败
     * 时整批回滚，不留悬空引用。
     */
    @Transaction
    suspend fun renameHost(newHost: SshHostEntity, rewrittenHosts: List<SshHostEntity>) {
        upsert(newHost)
        rewrittenHosts.forEach { upsert(it) }
    }

    @Query("DELETE FROM ssh_hosts WHERE name = :name")
    suspend fun deleteByName(name: String): Int
}
