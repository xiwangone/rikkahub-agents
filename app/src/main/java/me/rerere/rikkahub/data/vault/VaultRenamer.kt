package me.rerere.rikkahub.data.vault

import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.db.dao.VaultCredentialDao
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog

/**
 * 改名的实际执行（由 [CredentialVaultRepository.renameEntry] 在串行锁内调用）。
 *
 * 顺序：校验新名 → 查源/目标（目标被占时只有同值副本可续做）→ 解密校验 →
 * 建新条目（未显式覆盖的字段全部沿用源条目，含 metaJson 与创建时间）→
 * 同步配置引用 → 删源条目。任一步失败源条目都保留；引用同步失败时
 * 新旧两条都留（部分引用可能已指向新名，删新条目会让它们悬空）。
 */
internal class VaultRenamer(
    private val dao: VaultCredentialDao,
    private val repository: CredentialVaultRepository,
) {

    suspend fun rename(
        oldName: String,
        newName: String,
        valueOverride: String?,
        description: String?,
        group: String?,
        publicKey: String?,
        type: String?,
        metaJson: String?,
        syncRefs: suspend () -> Int,
    ): VaultRenameOutcome {
        if (oldName == newName) return VaultRenameOutcome.SameName
        if (!CredentialVaultRepository.validateCredentialName(newName)) {
            return VaultRenameOutcome.InvalidName
        }
        val source = dao.getByName(oldName) ?: return VaultRenameOutcome.SourceMissing
        val occupied = dao.getByName(newName)
        if (occupied != null && !resumableRenameTarget(source, occupied) { repository.decryptStoredValue(it) }) {
            return VaultRenameOutcome.TargetExists(typeConflict = hasTypeConflict(source, occupied))
        }
        val finalValue = finalValue(source, valueOverride)
            ?: return VaultRenameOutcome.DecryptFailed
        val target = buildTarget(
            source = source,
            occupied = occupied,
            newName = newName,
            finalValue = finalValue,
            overrides = Overrides(valueOverride, description, group, publicKey, type, metaJson),
        )
        if (occupied != null) dao.update(target) else dao.insertIfAbsent(target)
        syncCache(newName)
        val syncedRefs = syncOrPartial(oldName, newName, syncRefs)
            ?: return VaultRenameOutcome.PartialSync(lastSyncError)
        dao.delete(source)
        VaultProviderKeyRefs.removeOne(oldName)
        return VaultRenameOutcome.Renamed(syncedRefs)
    }

    private var lastSyncError: String? = null

    /** 引用同步：成功返回处数；失败记下原因返回 null（新旧两条都保留）。取消照常上抛。 */
    private suspend fun syncOrPartial(
        oldName: String,
        newName: String,
        syncRefs: suspend () -> Int,
    ): Int? {
        val result = runCatching { syncRefs() }
        val error = result.exceptionOrNull() ?: return result.getOrNull()
        if (error is CancellationException) throw error
        AppLog.w(TAG, "rename reference sync failed for $oldName -> $newName; both entries kept", error)
        lastSyncError = error.message ?: error::class.simpleName
        return null
    }

    /**
     * 改名后的值：显式给了新值用新值；否则沿用源值并先解密校验——
     * 解不开返回 null 中止改名，不以空值建新名再删旧名。
     */
    private fun finalValue(source: VaultCredentialEntity, valueOverride: String?): String? {
        val overrideValue = valueOverride?.takeIf { it.isNotBlank() }
        if (overrideValue != null) {
            val clean = CredentialValueSanitizer.sanitize(overrideValue)
            require(clean.isNotEmpty()) {
                "Credential value only contains invisible characters, rename refused: ${source.name}"
            }
            val oldStored = repository.decryptStoredValue(source)
            return if (oldStored != null) {
                VaultMultiValue.mergeMainUpdate(oldStored, clean)
            } else {
                clean
            }
        }
        if (source.valueEncrypted.isBlank()) return ""
        return repository.decryptStoredValue(source)
    }

    /** 组装目标条目：未显式覆盖的字段全部沿用源条目。 */
    private data class Overrides(
        val valueOverride: String?,
        val description: String?,
        val group: String?,
        val publicKey: String?,
        val type: String?,
        val metaJson: String?,
    )

    private fun buildTarget(
        source: VaultCredentialEntity,
        occupied: VaultCredentialEntity?,
        newName: String,
        finalValue: String,
        overrides: Overrides,
    ): VaultCredentialEntity {
        val finalPub = normalizePublicKey(overrides.publicKey ?: source.publicKey)
        return (occupied ?: source).copy(
            id = occupied?.id ?: 0,
            name = newName,
            description = overrides.description ?: source.description,
            grp = (overrides.group ?: source.grp).ifBlank { "Other" },
            publicKey = finalPub,
            type = resolveType(overrides.type.orEmpty(), source.type, newName, finalValue, finalPub),
            metaJson = finalMeta(source, overrides.metaJson, finalValue),
            valueEncrypted = if (overrides.valueOverride.isNullOrBlank()) {
                source.valueEncrypted
            } else {
                ProviderCredentialCipher.encrypt(finalValue)
            },
            // 长度字段记主值长度（与新建/更新路径一致），多值封装不计入。
            valueLength = (VaultMultiValue.mainOf(finalValue) ?: finalValue).length,
            createdAt = occupied?.createdAt ?: source.createdAt,
            updatedAt = System.currentTimeMillis(),
        )
    }

    /**
     * 改名后的 meta：没传沿用源条目；传空串显式清空；传非法 JSON 视为没传
     * （不拿脏数据洗掉已有 meta）。指纹按最终值重算。
     */
    private fun finalMeta(source: VaultCredentialEntity, metaJson: String?, finalValue: String): String {
        val baseMeta = when {
            metaJson == null -> CredentialMeta.decode(source.metaJson)
            metaJson.isBlank() -> emptyMap()
            else -> CredentialMeta.decode(CredentialMeta.sanitize(metaJson))
                .ifEmpty { CredentialMeta.decode(source.metaJson) }
        }
        val valueFp = if (finalValue.isBlank()) null else repository.fingerprint(finalValue)
        return CredentialMeta.encode(
            (baseMeta - "value_fp") + listOfNotNull(valueFp?.let { "value_fp" to it }),
        )
    }

    /** 改名后同步新名解析缓存；失败时丢弃该条缓存（宁可解析不到，也不留旧值）。 */
    private suspend fun syncCache(name: String) {
        try {
            VaultProviderKeyRefs.updateOne(repository, name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLiteException) {
            AppLog.e("VaultCache", "Key-ref cache sync failed after rename; dropped cached entry for $name", e)
            VaultProviderKeyRefs.removeOne(name)
        } catch (e: IllegalStateException) {
            AppLog.e("VaultCache", "Key-ref cache sync failed after rename; dropped cached entry for $name", e)
            VaultProviderKeyRefs.removeOne(name)
        }
    }

    private companion object {
        const val TAG = "VaultRenamer"
    }
}
