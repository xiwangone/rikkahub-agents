package me.rerere.rikkahub.data.vault

import android.database.sqlite.SQLiteException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog

/**
 * Repository extensions split out of the repository class body: value
 * fingerprinting, reference-cache sync, and conditional write-back that
 * acts only on the exact row inspected before an async operation.
 */

/**
 * 值指纹（设备密钥 HMAC-SHA256，截断为 16 位十六进制）。
 *
 * 用途是**不见值比对**——回答"两条是否相同 / 值是否变过"，而不暴露明文。
 * 密钥是设备级生成、不出 KeyStore 的 HMAC 密钥：离线字典反推必须拿到本设备
 * 的密钥，换设备或清应用数据都会换密钥。此指纹仅用于本地比对，不要写进配
 * 置或日志。存量条目 meta 里的旧指纹（无盐 SHA-256）在条目下次保存时才刷新
 * 为新指纹；判重列表按存量指纹分组，跨代条目在重存前可能漏判（与"无指纹旧条
 * 目不计入"是同一口径的惰性迁移）。
 *
 * 密钥不可用（KeyStore 损坏/锁死/StrongBox 故障）时返回 null，不抛异常：
 * 调用方按「指纹不可用」降级——判重跳过、新条目不写指纹；保存本身不受影响。
 * 只接住 KeyStore 相关的失败类型；其他编程错误继续抛出。
 */
fun CredentialVaultRepository.fingerprint(value: String): String? {
    return try {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(fingerprintKeyProvider())
        mac.doFinal(value.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    } catch (e: GeneralSecurityException) {
        AppLog.w("CredentialVaultRepository", "fingerprint unavailable: keystore failure", e)
        null
    } catch (e: ProviderException) {
        AppLog.w("CredentialVaultRepository", "fingerprint unavailable: keystore provider failure", e)
        null
    } catch (e: IOException) {
        AppLog.w("CredentialVaultRepository", "fingerprint unavailable: keystore io failure", e)
        null
    }
}

/** Sync the reference cache after a write; on failure drop the entry (fail-closed). */
internal suspend fun CredentialVaultRepository.syncKeyRefCache(name: String, after: String) {
    try {
        VaultProviderKeyRefs.updateOne(this, name)
    } catch (e: CancellationException) {
        throw e
    } catch (e: SQLiteException) {
        AppLog.e("VaultCache", "Key-ref cache sync failed after $after; dropped cached entry for $name", e)
        VaultProviderKeyRefs.removeOne(name)
    } catch (e: IllegalStateException) {
        AppLog.e("VaultCache", "Key-ref cache sync failed after $after; dropped cached entry for $name", e)
        VaultProviderKeyRefs.removeOne(name)
    }
}

/**
 * Permanently delete only the exact trashed row the caller inspected.
 * Re-reading under the write lock means a concurrent restore or edit
 * turns the delete into a no-op (returns false) instead of deleting a
 * newer active credential. Caller logs the permanent-delete audit row.
 */
suspend fun CredentialVaultRepository.deleteTrashedIfUnchanged(expected: VaultCredentialEntity): Boolean =
    writeMutex.withLock {
        if (!isVaultEntryTrashed(expected.metaJson)) return@withLock false
        val current = dao.getByName(expected.name)
        if (current != expected) return@withLock false
        dao.delete(current)
        VaultProviderKeyRefs.removeOne(expected.name)
        true
    }

/**
 * Persist a rotated OAuth refresh token only if the row observed before
 * the network request is still exactly that row and not trashed. A
 * credential deleted, trashed, or edited during the request is never
 * resurrected or overwritten by the delayed response; returns false so
 * the caller can fail explicitly instead of using the rotated token.
 *
 * Rotation replaces only the main value: extra multi-value fields (with
 * their expiry/biometric flags) are merged from the full stored form
 * under the same lock, and the metadata summary is regenerated from the
 * merged form. A stored form that cannot be decrypted or parsed leaves
 * the row untouched (false) instead of dropping its fields.
 */
suspend fun CredentialVaultRepository.updateRefreshTokenIfUnchanged(
    expected: VaultCredentialEntity,
    expectedSecret: String,
    rotatedValue: String,
): Boolean = writeMutex.withLock {
    if (isVaultEntryTrashed(expected.metaJson)) return@withLock false
    val current = dao.getByName(expected.name)
    if (current != expected) return@withLock false
    val oldStored = decryptStoredValue(current) ?: return@withLock false
    val oldParsed = VaultMultiValue.parseOrNull(oldStored) ?: return@withLock false
    if (oldParsed.main != expectedSecret) return@withLock false
    val cleanMain = CredentialValueSanitizer.sanitize(rotatedValue)
    if (cleanMain.isBlank()) return@withLock false
    // The rotated token is a literal main value, never an envelope: encode
    // it with the old fields so they survive even if the token text happens
    // to start with the envelope prefix.
    val cleanValue = if (oldParsed.fields.isEmpty() &&
        !oldStored.trimStart().startsWith(VaultMultiValue.VALUE_PREFIX)
    ) {
        cleanMain
    } else {
        VaultMultiValue.encode(cleanMain, oldParsed.fields, forceEnvelope = true)
    }
    val finalType = resolveType(current.type, current.type, current.name, cleanValue, current.publicKey)
    val valueFp = fingerprint(cleanValue)
    dao.update(
        current.copy(
            valueEncrypted = ProviderCredentialCipher.encrypt(cleanValue),
            valueLength = (VaultMultiValue.mainOf(cleanValue) ?: cleanValue).length,
            type = finalType,
            metaJson = CredentialMeta.encode(
                CredentialMeta.decode(current.metaJson) -
                    "trashed_at" - "field_names" - "field_expiries" - "field_biometric" +
                    typedSummaryMeta(finalType, cleanValue, current.publicKey) +
                    listOfNotNull(valueFp?.let { "value_fp" to it }),
            ),
            updatedAt = System.currentTimeMillis(),
        ),
    )
    runCatching { logAccess(current.name, "repository", "save_update") }
    syncKeyRefCache(current.name, "OAuth refresh")
    true
}

/**
 * Decrypt the main value (display/use; caller discards after use).
 * Extra multi-value fields are not part of the main value; a corrupt
 * envelope yields null instead of leaking envelope text as a secret.
 */
fun CredentialVaultRepository.decryptValue(entry: VaultCredentialEntity): String? =
    decryptStoredValue(entry)?.let { VaultMultiValue.mainOf(it) }

/**
 * Same-name import with a different value counts as an overwrite, compared
 * by fingerprint rather than plaintext. An unavailable fingerprint never
 * counts (null == null would misread different values as equal).
 */
internal fun CredentialVaultRepository.importOverwritesDifferentValue(
    existing: VaultCredentialEntity,
    incomingValue: String,
): Boolean {
    if (incomingValue.isBlank()) return false
    val oldFp = decryptValue(existing)?.let { fingerprint(it) }
    val newFp = fingerprint(CredentialValueSanitizer.sanitize(incomingValue))
    return oldFp != null && newFp != null && oldFp != newFp
}
