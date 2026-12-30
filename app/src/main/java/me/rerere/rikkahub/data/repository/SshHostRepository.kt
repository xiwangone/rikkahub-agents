package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.log.AppLog

import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity

/** 密文前缀：用于区分「已是密文」与「历史明文」，实现平滑升级 + 幂等加密。 */
private const val ENC_PREFIX = "enc:v1:"

/**
 * SSH 主机存取。**本类是 ssh_hosts 的唯一出入口**（`SshHostDao` 只在此处使用），
 * 因此把三格敏感值（password / privateKey / passphrase）的**加解密放在这一层**：
 * 上层（工具 / 设置页 / 连接逻辑）拿到的永远是明文，写法与从前一致。
 *
 * 为什么这么做：这三格此前以明文落 Room；现在改为落盘即密文（AES-GCM，密钥在
 * AndroidKeyStore，随应用卸载清除），用户仍然照填、无需理解引用语法。
 * `$$凭据名` 引用是**另一套机制**（引用名本身不是秘密），与这里不冲突 ——
 * 它同样被加密存储，读取时原样还原。
 *
 * 兼容与失败语义：
 * - 历史明文（无前缀）读取时原样返回，不需要迁移；
 * - 密钥丢失（卸载重装、跨设备恢复备份）导致解密失败时**绝不把密文原文当密码发出**：
 *   单主机读取（[getByName]/[getByHost]/[getByHostAndPort]，连接路径）抛 [UndecryptableCredentialException]，
 *   调用方须向用户明示「凭证无法解密」并请其重填；
 *   列表读取（[getAll]，仅供展示/备份/引用扫描，不作认证材料）逐主机宽容：
 *   解不开的字段保留密文原文（保盘上数据与备份可还原性），并记一条警告日志。
 *   宽容只适用于列表路径——任何连接用途必须走单主机读取，解不开时抛错。
 *   此分层与 providers 字段级加密的 degraded 口径一致：用时快速失败，盘上原密文不丢。
 */
/**
 * 已加密字段解不开：Keystore 密钥丢失（卸载重装、跨设备恢复备份）或密文损坏。
 * 密文原文绝不能作为密码/私钥发出——调用方须向用户明示「凭证无法解密」，请其重填。
 */
class UndecryptableCredentialException(
    val hostName: String,
    val field: String,
) : IllegalStateException("Credential cannot be decrypted: $field for host $hostName (the key may be lost). Re-enter the credentials for this host.")

class SshHostRepository(
    private val dao: SshHostDao,
    private val platformDao: me.rerere.rikkahub.data.db.dao.SshHostPlatformDao? = null,
    // 主机改名后同步远程工作区跳板引用的回调；null 时运行时经 Koin 取
    // WorkspaceRepository（避免构造期循环依赖），单测可注入假实现。
    private val workspaceJumpHostRenamer: (suspend (oldName: String, newName: String) -> Unit)? = null,
    // 主机改名后同步 ACP 子代理所选主机名（settings.acpSubagentHostName）的回调；
    // null 时运行时经 Koin 取 SettingsStore，单测可注入假实现。
    private val acpHostRenamer: (suspend (oldName: String, newName: String) -> Unit)? = null,
) {
    /**
     * 列表读取：仅供展示/备份/引用扫描。解不开的字段保留密文原文（见类注释分层口径），
     * 绝不能把返回实体的 secret 字段当作认证材料——连接一律走 [getByName]/[getByHost]/[getByHostAndPort]。
     */
    suspend fun getAll(): List<SshHostEntity> = dao.getAll().map { it.withSecretsDecrypted(lenient = true) }

    /**
     * 未解密原行，仅供保存合并：密文字段保持盘上原样，调用方不得展示，
     * 也不得当认证材料使用（连接路径仍走 [getByName]，解不开即抛错明示）。
     */
    internal suspend fun getByNameForEdit(name: String): SshHostEntity? = dao.getByName(name)

    /** 单主机读取（连接路径）：任一加密字段解不开即抛 [UndecryptableCredentialException]。 */
    suspend fun getByName(name: String): SshHostEntity? = dao.getByName(name)?.withSecretsDecrypted(lenient = false)

    /** 单主机读取（连接路径）：任一加密字段解不开即抛 [UndecryptableCredentialException]。 */
    suspend fun getByHost(host: String): SshHostEntity? = dao.getByHost(host)?.withSecretsDecrypted(lenient = false)

    /** 单主机读取（连接路径）：按地址 + 端口精确取一行，任一加密字段解不开即抛 [UndecryptableCredentialException]。 */
    suspend fun getByHostAndPort(host: String, port: Int): SshHostEntity? =
        dao.getByHostAndPort(host, port)?.withSecretsDecrypted(lenient = false)

    /**
     * 保存一台主机。身份是稳定 id，[host] 自带的 id 只是线索之一：编辑对话框
     * 与保存工具构造的是新实体（id 为新生成值），真正的身份要按下面的顺序
     * 对齐到已有行，保存才不会把一台主机拆成两行或盖掉另一台：
     * 1. 传了 [previousName]（编辑页保存）：以旧名行或同 id 行为准；
     * 2. 没传：先按 name 对齐（保存工具 / 逻辑备份导入的合并语义——同名即
     *    同一台，沿用已有行的 id，传入的异地 id 丢弃），name 对不上再按
     *    id 对齐（带真实 id 改名，引用随之改写）；
     * 3. 都对不上：新行插入，保留传入 id（跨设备导入的身份得以延续）。
     *
     * 新名已被另一台主机占用时拒绝并抛错，避免把对方整行覆盖掉（对话框里
     * 已先拦，这里是并发兜底；唯一索引是最后一道，冲突同样抛错可见）。
     * 改名时其余主机里指向旧名的引用改写为新名，与改名行同一事务提交
     * （[SshHostDao.renameHost]）；被改名主机自身的 jumpHost/fallback 里若
     * 还指着旧名（改名前自指），同样改写为新名。改名行已落新名、但引用
     * 同步失败后以同一 [previousName] 重试保存时，即使已有行已是新名也
     * 重跑引用同步，不退化为普通保存报成功。
     * 改名与删除语义不同：删除清掉引用，改名把引用改写为新名。
     */
    suspend fun upsert(host: SshHostEntity, previousName: String? = null) {
        val existing = when {
            previousName != null -> dao.getByName(previousName) ?: dao.getById(host.id)
            else -> dao.getByName(host.name) ?: dao.getById(host.id)
        }
        val nameOwner = dao.getByName(host.name)
        if (nameOwner != null && nameOwner.id != existing?.id) {
            error("SSH host name already exists: ${host.name}")
        }
        AppLog.i("SshHostRepo", "upsert: ${host.name} (${host.host}:${host.port})")
        val resolved = if (existing != null) host.copy(id = existing.id) else host
        val renameFrom = resolveRenameFrom(existing, previousName, resolved.name)
        if (renameFrom != null) {
            renameAndSyncReferences(resolved, renameFrom)
        } else {
            dao.upsert(resolved.withSecretsEncrypted())
        }
    }

    /**
     * The old name references must be rewritten from, or null for a plain
     * save. A rename whose row already landed under the new name but whose
     * reference sync failed is retried with the same previousName: the
     * existing row is found by id and already carries the new name, yet
     * the sync must run again instead of degrading to a plain upsert
     * that reports success with stale references.
     */
    private fun resolveRenameFrom(
        existing: SshHostEntity?,
        previousName: String?,
        resolvedName: String,
    ): String? {
        val oldName = existing?.name
        return when {
            oldName != null && oldName != resolvedName -> oldName
            existing != null && previousName != null && previousName != resolvedName ->
                previousName
            else -> null
        }
    }

    /** Commit the renamed row plus rewritten in-table references, then sync external references. */
    private suspend fun renameAndSyncReferences(resolved: SshHostEntity, renameFrom: String) {
        val rewrittenHost = rewriteHostReferences(resolved, renameFrom, resolved.name) ?: resolved
        val rewrittenOthers = getAll()
            .filter { it.id != resolved.id }
            .mapNotNull { rewriteHostReferences(it, renameFrom, resolved.name) }
        dao.renameHost(
            rewrittenHost.withSecretsEncrypted(),
            rewrittenOthers.map { it.withSecretsEncrypted() },
        )
        syncExternalRenameReferences(renameFrom, resolved.name)
    }

    /**
     * ssh_hosts 内部的 jumpHost/fallback 名已改写；远程工作区的 ssh_config.jumpHost
     * 与 ACP 子代理所选主机名存的也是主机名，不在这一层改就会静默悬空
     * （连接时才报不存在）。两处都尝试同步，任一失败聚合抛错明示：
     * 主机行已改名，但引用没跟上不能报保存成功。
     */
    private suspend fun syncExternalRenameReferences(renameFrom: String, newName: String) {
        val syncFailures = mutableListOf<Throwable>()
        runCatching { rewriteWorkspaceJumpHostReferences(renameFrom, newName) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else syncFailures += it }
        runCatching { rewriteAcpHostReference(renameFrom, newName) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else syncFailures += it }
        if (syncFailures.isNotEmpty()) {
            throw IllegalStateException(
                "SSH host renamed to $newName, but name references could not be " +
                    "synced: " + syncFailures.joinToString { it.message ?: it.javaClass.simpleName },
                syncFailures.first(),
            )
        }
    }

    /**
     * [deleteByName] 的结果：[deleted] 为真表示该名字在删除前确实存在一行；
     * [cleanedReferences] 是被清理掉引用（jumpHost / fallback）的主机名（按名字排序）。
     * 不存在的名字返回 `deleted = false` 且空列表，不顺带改写其他主机。
     */
    data class DeleteHostResult(
        val deleted: Boolean,
        val cleanedReferences: List<String>,
    )

    /**
     * 删除一台主机，并清理其余主机里指向它的悬空引用（[SshHostEntity.jumpHost] 与
     * [SshHostEntity.fallbackHostsJson] 里的同名条目）。本类是 ssh_hosts 的唯一出入口，
     * 列表页与工具两条删除路径都走这里，一次清理即覆盖两处。
     *
     * 只清被删这个名字：此前已悬空的其他名字（指向从未存在的主机）不动，那是另一笔
     * 脏数据，不在删除时顺手改写。顺序是先删行、再清理：清理中途失败也不影响删除
     * 本身，残留的引用与修复前一致（不比修复前差）；清理失败记警告日志、不抛错，
     * 不把一次成功的删除报成失败（与 [recordConnectionResult] 的次要写入口径一致）。
     * 不存在的名字返回 [DeleteHostResult.deleted] 为 false：删一个不存在的名字不应顺带改写其他主机。
     *
     * 返回 [DeleteHostResult]：是否真删到一行与被清理到的主机名（按名字排序；无命中返回空列表），供调用方告知用户。
     * 改名（[upsert] 传 previousName）不走这里：改名时引用应改写为新名而不是清掉。
     */
    suspend fun deleteByName(name: String): DeleteHostResult {
        AppLog.i("SshHostRepo", "delete: $name")
        val existed = dao.getByName(name) != null
        dao.deleteByName(name)
        val cleaned = if (existed) clearDanglingReferences(name) else emptyList()
        return DeleteHostResult(deleted = existed, cleanedReferences = cleaned)
    }

    /**
     * 清掉其余主机里指向 [deletedName] 的引用，返回被清理到的主机名。
     * jumpHost 按拨号解析（resolveJump）的口径比对：去空白后精确相等；
     * fallback 名单按执行候选链的口径比对：与名单条目精确相等。
     * 名单 JSON 损坏时原样不动（解析不出来就没法安全改写，不猜）；
     * 名单删空后置 null（与保存时“空名单存 null”的口径一致）。
     * 只改引用字段：upsert 会把整行写回，凭据按既有加解密口径原样过一遍
     * （宽容读取留下的密文原文带 ENC_PREFIX、不重复加密）。
     */
    private suspend fun clearDanglingReferences(deletedName: String): List<String> {
        val cleaned = mutableListOf<String>()
        runCatching {
            for (host in getAll()) {
                var updated = host
                if (host.jumpHost?.trim() == deletedName) {
                    updated = updated.copy(jumpHost = null)
                }
                val fallbackNames = parseFallbackNameList(host.fallbackHostsJson)
                if (fallbackNames != null && deletedName in fallbackNames) {
                    val remaining = fallbackNames.filter { it != deletedName }
                    updated = updated.copy(
                        fallbackHostsJson = remaining.takeIf { it.isNotEmpty() }
                            ?.let { buildFallbackNameListJson(it) },
                    )
                }
                if (updated != host) {
                    dao.upsert(updated.withSecretsEncrypted())
                    cleaned += host.name
                }
            }
        }.onFailure { e ->
            AppLog.w("SshHostRepo", "clearing references to deleted host $deletedName failed", e)
        }
        return cleaned
    }

    /**
     * 记录一次连接尝试的结果（终端建连 / 测试连接 / 工具执行成功时调）。
     * 失败永不抛错：连接结果写不回去不能反过来把一次成功的连接报成失败。
     * 返回是否写成功（供单测断言；调用方不关心时忽略）。
     */
    suspend fun recordConnectionResult(name: String, ok: Boolean, address: String): Boolean =
        runCatching {
            dao.recordConnectionResult(name, System.currentTimeMillis(), address, ok) > 0
        }.onFailure { e ->
            AppLog.w("SshHostRepo", "record connection result failed for $name", e)
        }.getOrDefault(false)

    /**
     * 记录自动探测到的平台：只写 AUTO 行（手动选过的平台不覆盖，见 DAO）。
     * 失败永不抛错：平台写不回去不能反过来把一次成功的连接报成失败。
     * 返回是否写成功（供单测断言；调用方不关心时忽略）。
     */
    suspend fun recordDetectedPlatform(name: String, isWindows: Boolean): Boolean =
        runCatching {
            (platformDao?.recordDetectedPlatform(name, if (isWindows) "WINDOWS" else "LINUX") ?: 0) > 0
        }.onFailure { e ->
            AppLog.w("SshHostRepo", "record detected platform failed for $name", e)
        }.getOrDefault(false)

    /**
     * 批量写回已算好的全量主机行（凭证引用改名用）：调用方先算好全部改动再一次
     * 提交，写一半失败时由 [SshHostDao.upsertAll] 的事务整批回滚。
     */
    suspend fun upsertAll(hosts: List<SshHostEntity>) {
        if (hosts.isEmpty()) return
        dao.upsertAll(hosts.map { it.withSecretsEncrypted() })
    }

    /**
     * 主机改名后，把远程工作区里以旧名作跳板的 `ssh_config.jumpHost` 一并改成新名。
     *
     * 与 ssh_hosts 内部的引用改写分开：那是同表内的一笔事务，工作区在另一张表、
     * 另一个仓储里，跨存储没有统一事务，失败由 upsert 聚合抛错明示。
     * 取不到 WorkspaceRepository（单测 / Koin 未初始化）就跳过并记警告，
     * 删除主机不走这里：把工作区的跳板引用悄悄清掉
     * 等于把流量改成直连，宁可让连接时报错。
     */
    private suspend fun rewriteWorkspaceJumpHostReferences(oldName: String, newName: String) {
        val renamer = workspaceJumpHostRenamer ?: run {
            val workspaceRepository = runCatching {
                org.koin.core.context.GlobalContext.getOrNull()
                    ?.getOrNull<WorkspaceRepository>()
            }.getOrNull()
            if (workspaceRepository == null) {
                AppLog.w(
                    "SshHostRepo",
                    "workspace repository unavailable, jump host references not rewritten: $oldName -> $newName",
                )
                return
            }
            val rename: suspend (String, String) -> Unit = { old, new ->
                workspaceRepository.renameJumpHostReferences(old, new)
            }
            rename
        }
        // 失败上抛由 upsert 聚合明示，不再只记日志报成功。
        renamer(oldName, newName)
    }

    /**
     * 主机改名后，把 ACP 子代理所选主机名（settings.acpSubagentHostName）
     * 一并改成新名。此前只有设置页保存路径顺手同步，工具/导入等经仓储层
     * 改名的路径会留下悬空旧名，ACP 调用时才报主机不存在。
     * 取不到 SettingsStore（单测 / Koin 未初始化）跳过并记警告；
     * 写失败上抛由 upsert 聚合明示。
     */
    private suspend fun rewriteAcpHostReference(oldName: String, newName: String) {
        val renamer = acpHostRenamer ?: run {
            val settingsStore = runCatching {
                org.koin.core.context.GlobalContext.getOrNull()
                    ?.getOrNull<me.rerere.rikkahub.data.datastore.SettingsStore>()
            }.getOrNull()
            if (settingsStore == null) {
                AppLog.w(
                    "SshHostRepo",
                    "settings store unavailable, ACP host reference not rewritten: $oldName -> $newName",
                )
                return
            }
            val rename: suspend (String, String) -> Unit = { old, new ->
                settingsStore.update { settings ->
                    if (settings.acpSubagentHostName == old) {
                        settings.copy(acpSubagentHostName = new)
                    } else {
                        settings
                    }
                }
            }
            rename
        }
        renamer(oldName, newName)
    }

    /**
     * 把一台主机里指向 [oldName] 的引用改写为 [newName]，无命中返回 null。
     * jumpHost 去空白后精确比对（与拨号解析口径一致）；fallback 名单按条目精确
     * 比对，改写后保持原序——新名已在名单里时只删旧名，不留重复条目。
     * 名单 JSON 损坏时返回 null（解析不出来就没法安全改写，不猜）。
     */
    private fun rewriteHostReferences(host: SshHostEntity, oldName: String, newName: String): SshHostEntity? {
        var updated = host
        if (host.jumpHost?.trim() == oldName) {
            updated = updated.copy(jumpHost = newName)
        }
        val fallbackNames = parseFallbackNameList(host.fallbackHostsJson)
        if (fallbackNames != null && oldName in fallbackNames) {
            val rewritten = fallbackNames.map { if (it == oldName) newName else it }.distinct()
            updated = updated.copy(
                fallbackHostsJson = rewritten.takeIf { it.isNotEmpty() }
                    ?.let { buildFallbackNameListJson(it) },
            )
        }
        return if (updated != host) updated else null
    }
}

private fun SshHostEntity.withSecretsEncrypted(): SshHostEntity = copy(
    password = password?.encryptSecret(),
    privateKey = privateKey?.encryptSecret(),
    passphrase = passphrase?.encryptSecret(),
)

private fun SshHostEntity.withSecretsDecrypted(lenient: Boolean): SshHostEntity = copy(
    password = password?.decryptSecret(name, "password", lenient),
    privateKey = privateKey?.decryptSecret(name, "privateKey", lenient),
    passphrase = passphrase?.decryptSecret(name, "passphrase", lenient),
)

private fun String.encryptSecret(): String =
    if (startsWith(ENC_PREFIX)) this else ENC_PREFIX + ProviderCredentialCipher.encrypt(this)

/**
 * 解密单个字段。解不开时绝不回退密文原文：
 * - 严格模式（连接路径）：抛 [UndecryptableCredentialException]，调用方明示用户；
 * - 宽容模式（列表路径）：记警告日志并保留密文原文，仅供展示/备份/引用扫描。
 */
private fun String.decryptSecret(hostName: String, field: String, lenient: Boolean): String =
    if (!startsWith(ENC_PREFIX)) {
        this
    } else {
        ProviderCredentialCipher.decrypt(removePrefix(ENC_PREFIX)) ?: run {
            if (lenient) {
                AppLog.w("SshHostRepo", "$field for host $hostName cannot be decrypted (the key may be lost); keeping the ciphertext in the list, the connection will report a clear error")
                this
            } else {
                throw UndecryptableCredentialException(hostName, field)
            }
        }
    }
