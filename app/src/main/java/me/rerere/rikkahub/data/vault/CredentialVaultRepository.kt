package me.rerere.rikkahub.data.vault

import android.database.sqlite.SQLiteException
import me.rerere.rikkahub.data.crypto.KeystoreHmacKey
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.db.dao.VaultAuditLogDao
import me.rerere.rikkahub.data.db.dao.VaultCredentialDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog

/**
 * 密钥库凭证仓库（Credential Vault Repository）。
 *
 * 职责：
 * - 增删改查凭证条目（value 以 AES-GCM 密文存 Room，复用 ProviderCredentialCipher）
 * - 导入凭证文件（.vault / CSV / Bitwarden JSON / load-creds.sh，解析 → 逐条 upsert）
 * - 脱敏展示（明文仅内存解密，展示前 mask）
 * - 密钥使用审计：记录每次查看/导出/备份，双上限清理（500 条 / 30 天）
 */
/**
 * 快速入库结果（供"引用处直接粘贴明文"使用）。
 *
 * @param name 最终使用的凭证名（可能复用已有条目）
 * @param reusedExisting 是否**复用**了库内已有的同值条目（避免重复入库）
 * @param type 最终类型（显式传入或自动推断）
 * @param renamedFrom 同值已存在、但旧名是退化名（`CRED`）时改名的旧名；
 *   调用方据此同步配置里的引用（`$$旧名` → `$$新名`），否则旧引用静默失效
 * @param endpointStored 本次是否把端点存进了条目的 `endpoint` 元数据
 */
data class QuickImportResult(
    val name: String,
    val reusedExisting: Boolean,
    val type: String,
    val renamedFrom: String? = null,
    val endpointStored: Boolean = false,
    /** 同值重导时描述了变化（值未动）；供 UI 区分“只是补了描述”与“原样复用”。 */
    val descriptionUpdated: Boolean = false,
    /** 新建时因同名已存在而加了 `_2` 类后缀；供 UI 说明“另存为新条目”而不是静默多出一条。 */
    val nameSuffixed: Boolean = false,
)

/**
 * 批量导入结果。
 *
 * @param overwrittenDifferentValue 同名但**值不同**、因而被覆盖的条目名
 *   —— 导入常用于恢复/合并，静默覆盖会悄悄丢掉正在用的密钥，所以要回报出来
 * @param parsed 解析出的条目总数（= imported + skipped），供 UI 展示「已导入 N 条（共解析 M 条）」
 */
data class ImportResult(
    val imported: Int,
    val overwrittenDifferentValue: List<String> = emptyList(),
    val skipped: Int = 0,
    /** Names of skipped entries, so callers can retain/report them instead of dropping silently. */
    val skippedNames: List<String> = emptyList(),
    val parsed: Int = 0,
)

/**
 * 文件导入结果（区分成功与两类**可预期**的失败，便于调用方给出本地化提示）。
 * 加密包口令错/包被篡改属于异常，不经本类型返回。
 */
sealed interface VaultImportOutcome {
    /** 成功：已按导入策略逐条 upsert。 */
    data class Success(val result: ImportResult) : VaultImportOutcome

    /** 无法识别格式（既非 .vault / CSV / Bitwarden JSON / load-creds.sh）。 */
    data object Unrecognized : VaultImportOutcome

    /** 是 .vault 加密包但未提供口令。 */
    data object PasswordRequired : VaultImportOutcome

    /** .vault 口令错误或包损坏（两者不可区分），调用方给明确提示。 */
    data object WrongPasswordOrCorrupt : VaultImportOutcome
}

/**
 * 统一改名（[CredentialVaultRepository.renameEntry]）的结果。
 *
 * 失败分支一律**不动源条目**：目标占用、解密失败、引用同步未完成时源条目都保留，
 * 调用方据此给用户/模型可见的下一步，而不是静默丢数据。
 */
sealed interface VaultRenameOutcome {
    /** 改名完成：新条目已建、引用已同步、源条目已删。[syncedRefs] 为同步的引用处数。 */
    data class Renamed(val syncedRefs: Int) : VaultRenameOutcome

    /** 新旧同名：无事发生，条目原样保留。 */
    data object SameName : VaultRenameOutcome

    /** 源条目不存在。 */
    data object SourceMissing : VaultRenameOutcome

    /** 新名不合规（大写蛇形）。 */
    data object InvalidName : VaultRenameOutcome

    /**
     * 目标名已被另一条凭证占用且不能续做。[typeConflict] 为真表示两边类型不同
     * （对齐类型可解），否则是值不同/不可比（只能换名字）。
     */
    data class TargetExists(val typeConflict: Boolean) : VaultRenameOutcome

    /** 源条目解密失败：中止改名，源条目保留（不以空值建新名再删旧名）。 */
    data object DecryptFailed : VaultRenameOutcome

    /** 新条目已建但引用同步失败：新旧两条都保留，避免已改的引用悬空。 */
    data class PartialSync(val message: String?) : VaultRenameOutcome
}

/**
 * .vault 备份恢复结果：实际恢复的独立条目数与失败条目名（包内原名）。
 * 目标名碰撞的条目计入失败，不计入成功数。
 */
data class VaultRestoreBatchResult(
    val succeeded: Int,
    val failedNames: List<String>,
)

/** 清空审计的回执占位名（不是真实凭证）。 */
internal const val AUDIT_CLEAR_RECEIPT = "—"

class CredentialVaultRepository(
    internal val dao: VaultCredentialDao,
    internal val auditDao: VaultAuditLogDao,
    internal val vaultPreferences: VaultPreferences,
    /**
     * 值指纹的设备密钥来源：默认取 AndroidKeyStore 里的 HMAC 密钥（惰性调用，只在
     * 算指纹时才碰 KeyStore，构造仓库本身不碰）。单测可注入固定密钥。
     */
    internal val fingerprintKeyProvider: () -> javax.crypto.SecretKey =
        { KeystoreHmacKey.getOrCreate(FINGERPRINT_KEY_ALIAS) },
) {

    /** 审计写入串行化：聚合需「查目标 → 计次/插入」原子，单进程内用互斥锁就够（不动 Room 事务）。 */
    internal val auditWriteMutex = Mutex()

    /**
     * Single write lock for every credential mutation (save / trash /
     * import / rename / delete / conditional write-back). `name` has no
     * unique index, and several flows are read-check-write sequences, so
     * serializing them in-process makes each sequence atomic against the
     * others. The DAO is only reached through this repository (and the
     * renamer it drives under the same lock), so no second writer exists.
     * Public entry points take the lock; `*Locked` bodies assume it is held
     * and must never call a public entry point (the mutex is not reentrant).
     */
    internal val writeMutex = Mutex()

    suspend fun getAll(): List<VaultCredentialEntity> = dao.getAll()

    /** 找出库内与给定值**完全相同**的条目名（比对指纹，不比明文）；已清洗后的值传入。 */
    suspend fun findSameValueNames(value: String): List<String> {
        // 指纹算不出时无法判重：返回空而不是把所有条目都当成同值（null == null 的陷阱）。
        val target = fingerprint(CredentialValueSanitizer.sanitize(value)) ?: return emptyList()
        // 回收站条目不算可复用的同值条目：复用它等于把引用指向一个已被删除的条目。
        return dao.getAll().mapNotNull { e ->
            if (isVaultEntryTrashed(e.metaJson)) return@mapNotNull null
            val v = decryptValue(e) ?: return@mapNotNull null
            if (fingerprint(v) == target) e.name else null
        }
    }

    /** 全库重复分组：指纹相同的条目归为一组（只返回成员 >1 的组）。 */
    suspend fun findDuplicateGroups(): List<List<String>> {
        val byHash = LinkedHashMap<String, MutableList<String>>()
        dao.getAll().forEach { e ->
            val v = decryptValue(e) ?: return@forEach
            // 指纹算不出时该条不参与分组（不能用 null 当分组键，否则所有条目会被归为一组）。
            val fp = fingerprint(v) ?: return@forEach
            byHash.getOrPut(fp) { mutableListOf() }.add(e.name)
        }
        return byHash.values.filter { it.size > 1 }.map { it.toList() }
    }

    /**
     * 快速入库（供"引用处直接粘贴明文"使用）。
     *
     * 流程：清洗 → **查重**（同值已存在则直接复用，不重复建条目）→ 保存（类型自动推断）
     * → 返回最终凭证名。调用方据此把该处改成引用，而不是留下明文。
     */
    /** 公钥并入结果：宿主私钥条目名 + 是否靠指纹命中。 */
    data class PublicKeyMergeResult(val hostName: String, val byFingerprint: Boolean)

    /** 一条「值本身是公钥」的条目及其可并入的宿主（存量清理入口用，只读）。 */
    data class PublicKeyOnlyEntry(val entry: VaultCredentialEntity, val hostName: String?)

    /**
     * 把一段**公钥行**并入对应私钥条目（公钥不单列）。
     *
     * 匹配优先级：
     * 1. **指纹**：库里已有 `publicKey` 的条目逐个算指纹比对（精确，不怕改过名）；
     * 2. **名称启发式**：`X.PUB` / `X_PUB` / `X_PUBLIC` → `X`（够用但可能错配，故排在指纹之后）。
     *
     * 返回 null = 没找到宿主，调用方自行决定（提示或按普通条目新建）。
     */
    suspend fun mergePublicKeyLine(publicKeyLine: String, preferredName: String = ""): PublicKeyMergeResult? =
        writeMutex.withLock { mergePublicKeyLineLocked(publicKeyLine, preferredName) }

    private suspend fun mergePublicKeyLineLocked(publicKeyLine: String, preferredName: String = ""): PublicKeyMergeResult? {
        val value = normalizePublicKey(publicKeyLine.trim())
        if (value.isEmpty()) return null
        val now = System.currentTimeMillis()

        // ① 指纹匹配（最可靠）
        val target = SshKeyGenerator.fingerprint(value)
        if (target != null) {
            val host = dao.getAll().firstOrNull { e ->
                !isVaultEntryTrashed(e.metaJson) &&
                    e.publicKey.isNotBlank() && SshKeyGenerator.fingerprint(e.publicKey) == target
            }
            if (host != null) {
                dao.update(host.copy(publicKey = value, updatedAt = now))
                logAccess(host.name, "manual", "public_key_merged")
                return PublicKeyMergeResult(host.name, byFingerprint = true)
            }
        }

        // ② 名称启发式
        for (candidate in SshKeyFormat.privateKeyNameCandidates(preferredName)) {
            val host = dao.getByName(candidate)?.takeIf { !isVaultEntryTrashed(it.metaJson) } ?: continue
            dao.update(host.copy(publicKey = value, updatedAt = now))
            logAccess(host.name, "manual", "public_key_merged")
            return PublicKeyMergeResult(host.name, byFingerprint = false)
        }
        return null
    }

    /**
     * 扫描「值本身是公钥」的条目（存量清理用，只读）。
     * 每条附上若能匹配到的宿主名（指纹优先，其次名称），供 UI 列候选。
     */
    suspend fun findPublicKeyOnlyEntries(): List<PublicKeyOnlyEntry> {
        val all = dao.getAll()
        return all.mapNotNull { e ->
            val v = decryptValue(e) ?: return@mapNotNull null
            if (!SshKeyFormat.isPublicKeyLine(v)) return@mapNotNull null
            val fp = SshKeyGenerator.fingerprint(v.trim())
            val host = all.firstOrNull { h ->
                h.name != e.name && h.publicKey.isNotBlank() &&
                    fp != null && SshKeyGenerator.fingerprint(h.publicKey) == fp
            }?.name ?: SshKeyFormat.privateKeyNameCandidates(e.name)
                .firstOrNull { cand -> all.any { it.name == cand } }
            PublicKeyOnlyEntry(e, host)
        }
    }

    suspend fun quickImport(
        rawValue: String,
        preferredName: String,
        description: String = "",
        group: String = "",
        type: String = "",
        endpoint: String? = null,
    ): QuickImportResult = writeMutex.withLock {
        quickImportLocked(rawValue, preferredName, description, group, type, endpoint)
    }

    private suspend fun quickImportLocked(
        rawValue: String,
        preferredName: String,
        description: String = "",
        /** 为空 = 不指定（新建时回退 "Other"，改名时保留旧分组）。 */
        group: String = "",
        /** 显式类型（提供商 apiKey 传 "api-key"）；为空则按既有规则推断。 */
        type: String = "",
        /** 一并入库的端点（存进 `endpoint` 元数据）；为空不写。 */
        endpoint: String? = null,
    ): QuickImportResult {
        val sanitized = CredentialValueSanitizer.sanitize(rawValue)
        require(sanitized.isNotBlank()) { "Credential value is empty or only invisible characters" }

        // 公钥不单列：粘贴的是公钥行 → 先并入对应私钥条目（指纹 → 名称），命中即复用、不新建
        if (SshKeyFormat.isPublicKeyLine(sanitized)) {
            mergePublicKeyLineLocked(sanitized, preferredName)?.let { merged ->
                return QuickImportResult(
                    name = merged.hostName,
                    reusedExisting = true,
                    type = CredentialType.SSH_KEY,
                )
            }
        }

        val desiredBase = CredentialNameNormalizer.normalizeName(preferredName)
        val endpointMeta = endpoint?.takeIf { it.isNotBlank() }

        // 查重：同值已在库里就直接复用，顺带避免用户重复粘贴造成多份副本
        val sameName = findSameValueNames(sanitized).firstOrNull()
        if (sameName != null) {
            val existing = dao.getByName(sameName)
            var endpointStored = false
            var descriptionUpdated = false
            // 同值重导：值不动，只让元信息跟上 —— 端点并入已有键，描述改成这次的。
            // 描述里带提供商名与端点，是随配置/版本变化的信息，需要能被重导修正。
            if (existing != null) {
                val mergedMeta = if (endpointMeta != null) {
                    CredentialMeta.encode(
                        CredentialMeta.decode(existing.metaJson) + ("endpoint" to endpointMeta),
                    )
                } else {
                    existing.metaJson
                }
                val nextDescription = description.ifBlank { existing.description }
                val metaChanged = mergedMeta != existing.metaJson
                val descChanged = nextDescription != existing.description
                if (metaChanged || descChanged) {
                    saveLocked(
                        name = sameName,
                        value = "",
                        description = nextDescription,
                        group = existing.grp,
                        publicKey = existing.publicKey,
                        type = existing.type,
                        metaJson = mergedMeta,
                    )
                }
                endpointStored = endpointMeta != null
                descriptionUpdated = descChanged
            }
            // 退化名不静默复用：同值已存在、但名字是 CRED 这类兜底产物，且新名字不同时改名。
            // （旧行为直接复用旧名，于是"改拼音重导还是 CRED"，只能手动删了重导才生效。）
            if (existing != null && CredentialNameNormalizer.isDegenerateName(sameName) && desiredBase != sameName) {
                val newName = CredentialNameNormalizer.uniqueName(desiredBase) { dao.getByName(it) != null }
                val carriedMeta = CredentialMeta.encode(
                    CredentialMeta.decode(existing.metaJson) +
                        listOfNotNull(endpointMeta?.let { "endpoint" to it }),
                )
                // 走统一改名流程：保留原行完整密文（含多值附加字段），只覆盖
                // 本次导入显式给出的描述/分组/类型/元数据。不能用粘贴的主值
                // 建新行再删旧行——附加字段会随旧行一起丢失。
                val outcome = VaultRenamer(dao, this).rename(
                    oldName = sameName,
                    newName = newName,
                    valueOverride = null,
                    description = description.ifBlank { existing.description },
                    group = group.ifBlank { existing.grp },
                    publicKey = null,
                    type = type.ifBlank { existing.type },
                    metaJson = carriedMeta,
                    syncRefs = { 0 },
                )
                check(outcome is VaultRenameOutcome.Renamed) {
                    "Quick import rename failed for $sameName -> $newName: $outcome"
                }
                // 引用同步由调用方在 renamedFrom != null 时做（只改库内会让配置里的旧引用失效）
                logAccess(sameName, "repository", "rename_from")
                logAccess(newName, "repository", "rename_to")
                return QuickImportResult(
                    name = newName,
                    reusedExisting = true,
                    type = dao.getByName(newName)?.type.orEmpty(),
                    renamedFrom = sameName,
                    endpointStored = endpointStored,
                )
            }
            return QuickImportResult(
                name = sameName,
                reusedExisting = true,
                type = existing?.type.orEmpty(),
                endpointStored = endpointStored,
                descriptionUpdated = descriptionUpdated,
            )
        }

        // 新建：同名不同值时加 _2/_3 后缀，不再静默覆盖（旧行为直接 save 同名覆盖旧值，
        // 于是两个中文提供商导入都叫 CRED，后一个的值悄悄顶掉前一个）。
        val name = CredentialNameNormalizer.uniqueName(desiredBase) { dao.getByName(it) != null }
        val metaJson = endpointMeta?.let { CredentialMeta.encode(mapOf("endpoint" to it)) }.orEmpty()
        saveLocked(name = name, value = sanitized, description = description, group = group, type = type, metaJson = metaJson)
        return QuickImportResult(
            name = name,
            reusedExisting = false,
            type = dao.getByName(name)?.type.orEmpty(),
            endpointStored = endpointMeta != null,
            nameSuffixed = name != desiredBase,
        )
    }

    suspend fun getByName(name: String): VaultCredentialEntity? = dao.getByName(name)

    /**
     * 移入 / 移出回收站：只改 meta 的 trashed_at 并同步引用缓存。
     *
     * 不能走 [save]：save 的 metaJson 传空表示「保留原 meta」，而恢复一个
     * meta 只有 trashed_at 的条目时，去掉该键后编码结果恰好是空串——会被
     * 当成「不改」回退到带 trashed_at 的旧 meta，恢复静默无效。本函数直接
     * 写 DAO，空 meta 就是空 meta。
     *
     * @return 是否真的发生了状态迁移；条目不存在或已在目标状态返回 false，
     *   调用方据此如实回报，不把「没动」说成「已恢复」。
     */
    suspend fun setTrashed(name: String, trashed: Boolean): Boolean =
        writeMutex.withLock { setTrashedLocked(name, trashed) }

    /** 保存（新增/更新）：加密后落库。value 传空且已有同名条目时保留原值（编辑留空=不改）。 */
    suspend fun save(
        name: String,
        value: String,
        description: String,
        group: String,
        publicKey: String = "",
        type: String = "",
        /** 非敏感元数据（明文 JSON，白名单见 CredentialMeta）；编辑时留空 = 保留原值。 */
        metaJson: String = "",
    ): Unit = writeMutex.withLock {
        saveLocked(name, value, description, group, publicKey, type, metaJson)
    }

    private suspend fun saveLocked(
        name: String,
        value: String,
        description: String,
        group: String,
        publicKey: String = "",
        type: String = "",
        metaJson: String = "",
    ) {
        // 命名规范校验（大写蛇形）。存量脏名改到此名时同样拦截；导入路径见 importEntries
        require(validateCredentialName(name)) {
            "Credential name is invalid: $name (must be UPPER_SNAKE_CASE like GITHUB_TOKEN; no lowercase, hyphens, or spaces)"
        }
        // 只含不可见字符的值等于"写入一个空密钥"：明确拒绝，而不是静默存空
        require(value.isBlank() || CredentialValueSanitizer.sanitize(value).isNotEmpty()) {
            "Credential value only contains invisible characters, save refused: $name"
        }
        val existing = dao.getByName(name)
        if (existing != null && value.isBlank()) {
            // 编辑留空 = 保留原值，仅更新描述/分组
            val now = System.currentTimeMillis()
            val pub = normalizePublicKey(publicKey)
            dao.update(
                existing.copy(
                    description = description,
                    grp = group,
                    publicKey = pub,
                    type = resolveType(type, existing.type, name, "", pub),
                    metaJson = CredentialMeta.sanitize(metaJson).ifEmpty { existing.metaJson },
                    updatedAt = now,
                )
            )
        } else {
            upsertEntry(
                name = name,
                value = value,
                description = description,
                group = group,
                publicKey = publicKey,
                type = type,
                metaJson = metaJson,
            )
        }
        logAccess(name, "repository", if (existing != null) "save_update" else "save_create")
        syncKeyRefCache(name, "save")
    }

    /**
     * 只新建、不覆盖：同名已存在直接抛 [IllegalStateException]，绝不静默覆盖已有条目
     * （生成密钥 / 建占位 / 界面生成都走这里）。查与写在 writeMutex 内串行，
     * 并发同名新建只有一个能成，另一个明确失败。
     */
    suspend fun insertNew(
        name: String,
        value: String,
        description: String,
        group: String,
        publicKey: String = "",
        type: String = "",
        metaJson: String = "",
        createdAt: Long? = null,
    ) = writeMutex.withLock {
        // 同名预查读失败时无法确认条目不存在：拒绝新建（不拿读失败当不存在去覆盖），
        // 同时丢弃该名字的引用缓存——缓存值此刻无法与 DB 核对，留着可能解析出旧值；
        // 下次刷新成功时再补回。异常照常上抛，调用方明确知道本次没建成。
        val existing = try {
            dao.getByName(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLiteException) {
            AppLog.e("VaultCache", "Existence check failed before insert; dropped cached entry for $name", e)
            VaultProviderKeyRefs.removeOne(name)
            throw e
        } catch (e: IllegalStateException) {
            AppLog.e("VaultCache", "Existence check failed before insert; dropped cached entry for $name", e)
            VaultProviderKeyRefs.removeOne(name)
            throw e
        }
        check(existing == null) {
            // 回收站同名仍占着名字：说清先恢复或永久删除，不只报「已存在」
            // 让调用方以为列表里能找到它。
            if (existing != null && isVaultEntryTrashed(existing.metaJson)) {
                "Credential already exists in trash: $name (restore it or permanently delete it first)"
            } else {
                "Credential already exists: $name"
            }
        }
        require(validateCredentialName(name)) {
            "Credential name is invalid: $name (must be UPPER_SNAKE_CASE like GITHUB_TOKEN; no lowercase, hyphens, or spaces)"
        }
        require(CredentialType.isValid(type)) { "Unknown credential type: $type" }
        val cleanValue = CredentialValueSanitizer.sanitize(value)
        require(value.isBlank() || cleanValue.isNotEmpty()) {
            "Credential value only contains invisible characters, save refused: $name"
        }
        val now = System.currentTimeMillis()
        val cleanPub = normalizePublicKey(publicKey)
        val valueFp = if (cleanValue.isBlank()) null else fingerprint(cleanValue)
        // 新建条目不带回收站标记：旧备份 / 旧 meta 里的 trashed_at 带进来会让新条目出生即消失。
        val resolvedType = resolveType(type, "", name, cleanValue, cleanPub)
        val finalMeta = CredentialMeta.encode(
            CredentialMeta.decode(metaJson) - "trashed_at" +
                typedSummaryMeta(resolvedType, cleanValue, cleanPub) +
                listOfNotNull(valueFp?.let { "value_fp" to it }),
        )
        dao.insertIfAbsent(
            VaultCredentialEntity(
                name = name,
                description = description,
                grp = group.ifBlank { "Other" },
                publicKey = cleanPub,
                valueEncrypted = ProviderCredentialCipher.encrypt(cleanValue),
                valueLength = (VaultMultiValue.mainOf(cleanValue) ?: cleanValue).length,
                type = resolvedType,
                metaJson = finalMeta,
                createdAt = createdAt ?: now,
                updatedAt = now,
            ),
        )
        // Audit/provider cache failures must not turn a successful insert into an ambiguous rename result.
        runCatching { logAccess(name, "repository", "save_create") }
        syncKeyRefCache(name, "insert")
    }

    /**
     * 统一改名：全字段保留 + 查冲突 + 解密失败中止，界面与各工具共用这一条路径。
     *
     * 顺序：校验新名 → 查源/目标（目标被占时只有同值副本可续做）→ 解密校验 →
     * 建新条目（未显式覆盖的字段全部沿用源条目，含 metaJson 与创建时间）→
     * [syncRefs] 同步配置引用 → 删源条目。任一步失败源条目都保留；
     * 引用同步失败时新旧两条都留（部分引用可能已指向新名，删新条目会让它们悬空）。
     *
     * 覆盖参数为 null 表示沿用源条目；[valueOverride] 为空串同样表示沿用原值
     * （编辑器留空 = 不改值，改名时不能把原值丢成空占位）；[metaJson] 传空串表示
     * 显式清空元数据，传非法 JSON 则视为没传（不拿脏数据洗掉已有 meta）。
     */
    suspend fun renameEntry(
        oldName: String,
        newName: String,
        valueOverride: String? = null,
        description: String? = null,
        group: String? = null,
        publicKey: String? = null,
        type: String? = null,
        metaJson: String? = null,
        syncRefs: suspend () -> Int = { 0 },
    ): VaultRenameOutcome = writeMutex.withLock {
        VaultRenamer(dao, this).rename(
            oldName = oldName,
            newName = newName,
            valueOverride = valueOverride,
            description = description,
            group = group,
            publicKey = publicKey,
            type = type,
            metaJson = metaJson,
            syncRefs = syncRefs,
        )
    }

    /**
     * Batch import (parsed entries upserted one by one).
     *
     * A plain import is an explicit user restore: importing a trashed name
     * clears its recycle-bin marker. With [preserveTrashState] (migration
     * restore, which is not that explicit action) an entry trashed on either
     * side stays trashed, so a migration never silently resurrects it.
     */
    suspend fun importEntries(
        entries: List<CredentialImporter.ParsedEntry>,
        preserveTrashState: Boolean = false,
    ): ImportResult = writeMutex.withLock { importEntriesLocked(entries, preserveTrashState) }

    private suspend fun importEntriesLocked(
        entries: List<CredentialImporter.ParsedEntry>,
        preserveTrashState: Boolean,
    ): ImportResult {
        var imported = 0
        var skipped = 0
        val skippedNames = mutableListOf<String>()
        val overwritten = mutableListOf<String>()
        entries.forEach { e ->
            val existing = dao.getByName(e.name)
            if (shouldSkipOnImport(existing, e.name, e.value)) { skipped++; skippedNames += e.name; return@forEach }
            // 导入留空 = 保留原值（与 save 语义一致：避免重导清空已存密钥）
            val keepValue = existing != null && e.value.isBlank()
            // 导入公钥留空 = 保留原公钥（防重导清空已存公钥）
            val keepPub = existing != null && e.publicKey.isBlank()
            if (!keepValue && existing != null && importOverwritesDifferentValue(existing, e.value)) {
                overwritten += e.name
            }
            if (keepValue) {
                // 只更新元数据
                dao.update(
                    existing!!.copy(
                        description = e.description.ifEmpty { existing.description },
                        grp = if (e.group.isBlank()) existing.grp else e.group,
                        publicKey = if (keepPub) existing.publicKey else normalizePublicKey(e.publicKey),
                        // 类型要跟着走：导入文件里的 `# type:` 是显式信息，"值留空"只表示
                        // 不改密钥，不该把类型一起丢掉（旧写法直接沿用 existing.type，
                        // 于是重导一次带 type 标注的文件仍补不上空类型）
                        type = e.type.ifBlank { existing.type },
                        // 导入 meta 先归一化：非法 JSON / 白名单外键不覆盖已有 meta；
                        // 值未变，指纹沿用本机的（导入文件里的 value_fp 是别台设备的，带进来会误判重复）
                        // 显式导入同名条目视为恢复使用：去掉回收站标记，不让导入结果静默消失。
                        metaJson = CredentialMeta.encode(
                            CredentialMeta.decode(
                                importedMetaKeepingFingerprint(e.metaJson, existing.metaJson),
                            ) - "trashed_at",
                        ),
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            } else {
                upsertEntry(
                    name = e.name,
                    value = e.value,
                    description = e.description,
                    group = e.group,
                    publicKey = e.publicKey,
                    keepPub = keepPub,
                    type = e.type,
                    metaJson = e.metaJson,
                )
            }
            imported++
            if (preserveTrashState && importKeepsTrashState(e.metaJson, existing?.metaJson)) {
                setTrashedLocked(e.name, trashed = true)
            }
        }
        // 批量导入涉及多条：保留全量刷新（一次性，避免逐条解密带来的重复开销）
        // 刷新失败不能让导入变失败，但也不能留着整库旧值继续被解析：
        // 清空缓存（fail-closed），下次刷新时再补回。
        // 刷新只做一次 Room 读（getAll），现实失败是 SQLiteException 与 IllegalStateException
        // （连接池已关闭）；解密与元数据解析均容错，不抛。
        try {
            VaultProviderKeyRefs.refresh(this)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SQLiteException) {
            AppLog.e("VaultCache", "Key-ref cache refresh failed after import; cleared cache", e)
            VaultProviderKeyRefs.clear()
        } catch (e: IllegalStateException) {
            AppLog.e("VaultCache", "Key-ref cache refresh failed after import; cleared cache", e)
            VaultProviderKeyRefs.clear()
        }
        return ImportResult(
            imported = imported,
            overwrittenDifferentValue = overwritten,
            skipped = skipped,
            skippedNames = skippedNames,
            parsed = entries.size,
        )
    }

    /**
     * 从文件内容导入：按格式自动识别 → 解析 → 逐条 upsert。
     *
     * - 语义与 [importEntries] 完全一致（即与既有 load-creds.sh 导入同一策略：同名条目值留空保留原值/
     *   值不同则覆盖并回报、名称不合规或值非法则跳过）；
     * - 支持的四种格式与导出侧**一一对称**，识别规则见 [CredentialImporter.detectFormat]；
     * - [password] 仅 .vault 加密包需要；口令错/包被篡改时抛异常（由调用方提示）。
     */
    suspend fun importFromContent(
        content: String,
        fileName: String? = null,
        password: String = "",
    ): VaultImportOutcome {
        val format = CredentialImporter.detectFormat(fileName, content) ?: return VaultImportOutcome.Unrecognized
        if (format == CredentialImporter.Format.VAULT && password.isBlank()) return VaultImportOutcome.PasswordRequired
        val parsed = try {
            CredentialImporter.parseAsEntries(content, format, password)
        } catch (e: VaultDecryptException) {
            AppLog.w("CredentialVaultRepository", "vault import decrypt failed", e)
            return VaultImportOutcome.WrongPasswordOrCorrupt
        }
        return VaultImportOutcome.Success(importEntries(parsed))
    }

    /**
     * 恢复 .vault 备份包内的条目（整批预检后逐条写入）。
     *
     * 目标名规则：包内名称本身合规时原样恢复（`TOKEN_` 与 `TOKEN` 是两条
     * 不同记录，不得二次规范化成同名）；不合规时才规范化。写入前预检整批
     * 目标名，任何多对一映射（规范化碰撞或包内重名）的条目都不写入并计入
     * 失败名单，避免后写覆盖先写却按两条成功计数。其余条目逐条保存，
     * 单条失败只影响该条；取消照常上抛。
     */
    suspend fun restoreVaultBackup(entries: List<VaultExporter.Quad>): VaultRestoreBatchResult =
        writeMutex.withLock {
            val targets = entries.map { entry ->
                if (validateCredentialName(entry.name)) {
                    entry.name
                } else {
                    CredentialNameNormalizer.normalizeName(entry.name)
                }
            }
            val collidingTargets = targets.groupingBy { it }.eachCount()
                .filterValues { it > 1 }.keys
            var succeeded = 0
            val failedNames = mutableListOf<String>()
            entries.forEachIndexed { index, entry ->
                val target = targets[index]
                if (target in collidingTargets) {
                    failedNames += entry.name
                    return@forEachIndexed
                }
                try {
                    saveLocked(
                        name = target,
                        value = entry.plaintext,
                        description = entry.description,
                        group = entry.group.ifEmpty { "Other" },
                        publicKey = entry.publicKey,
                        type = entry.type,
                        metaJson = entry.metaJson,
                    )
                    succeeded++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    AppLog.w("CredentialVaultRepository", "vault restore failed for ${entry.name}", e)
                    failedNames += entry.name
                } catch (e: IllegalStateException) {
                    AppLog.w("CredentialVaultRepository", "vault restore failed for ${entry.name}", e)
                    failedNames += entry.name
                } catch (e: java.security.GeneralSecurityException) {
                    AppLog.w("CredentialVaultRepository", "vault restore failed for ${entry.name}", e)
                    failedNames += entry.name
                } catch (e: android.database.SQLException) {
                    AppLog.w("CredentialVaultRepository", "vault restore failed for ${entry.name}", e)
                    failedNames += entry.name
                }
            }
            VaultRestoreBatchResult(succeeded = succeeded, failedNames = failedNames)
        }

    /** 新增/覆盖写入：加密后 upsert（同名单覆盖，描述/分组用传入值）。 */
    private suspend fun upsertEntry(
        name: String,
        value: String,
        description: String,
        group: String,
        publicKey: String = "",
        keepPub: Boolean = false,
        type: String = "",
        metaJson: String = "",
    ) {
        val now = System.currentTimeMillis()
        // 落库前统一清洗（剔除不可见控制符）；长度字段以清洗后的值为准，避免展示与实际不一致
        val rawCleanValue = CredentialValueSanitizer.sanitize(value)
        val cleanPub = normalizePublicKey(publicKey)
        val existing = dao.getByName(name)
        // A plain main-value update keeps extra fields; an explicit envelope
        // (editor/import) is authoritative, including an emptied field list.
        val cleanValue = existing?.let { decryptStoredValue(it) }
            ?.let { VaultMultiValue.mergeMainUpdate(it, rawCleanValue) } ?: rawCleanValue
        val encrypted = ProviderCredentialCipher.encrypt(cleanValue)
        val valueFp = if (cleanValue.isBlank()) null else fingerprint(cleanValue)
        if (existing != null) {
            // keepPub 是唯一「留空即保留」开关：导入路径自己算（公钥留空 = 防重导清空），
            // UI 保存路径传 false —— 此时空串就是用户点了清空公钥，不能再回退旧值。
            val finalPub = if (keepPub) existing.publicKey else cleanPub
            dao.update(
                existing.copy(
                    description = description.ifEmpty { existing.description },
                    grp = group.ifEmpty { existing.grp },
                    publicKey = finalPub,
                    valueEncrypted = encrypted,
                    valueLength = (VaultMultiValue.mainOf(cleanValue) ?: cleanValue).length,
                    type = resolveType(type, existing.type, name, cleanValue, finalPub),
                    // 导入留空 = 保留原元数据（与 publicKey 同款语义，防重导清空）；指纹每次刷新。
                    // 写入新值即恢复使用：同名条目在回收站时去掉 trashed_at，否则新值写进去
                    // 仍被回收站标记藏住，表现为「新建后直接消失」。
                    metaJson = CredentialMeta.encode(
                        CredentialMeta.decode(CredentialMeta.sanitize(metaJson).ifEmpty { existing.metaJson }) -
                            "trashed_at" - "field_names" - "field_expiries" - "field_biometric" +
                            typedSummaryMeta(
                                resolveType(type, existing.type, name, cleanValue, finalPub),
                                cleanValue,
                                finalPub,
                            ) +
                            listOfNotNull(valueFp?.let { "value_fp" to it }),
                    ),
                    updatedAt = now,
                )
            )
        } else {
            dao.upsert(
                VaultCredentialEntity(
                    name = name,
                    description = description,
                    grp = group.ifEmpty { "Other" },
                    publicKey = cleanPub,
                    valueEncrypted = encrypted,
                    valueLength = (VaultMultiValue.mainOf(cleanValue) ?: cleanValue).length,
                    type = resolveType(type, "", name, cleanValue, cleanPub),
                    metaJson = CredentialMeta.encode(
                        CredentialMeta.decode(metaJson) - "trashed_at" -
                            "field_names" - "field_expiries" - "field_biometric" +
                            typedSummaryMeta(
                                resolveType(type, "", name, cleanValue, cleanPub),
                                cleanValue,
                                cleanPub,
                            ) +
                            listOfNotNull(valueFp?.let { "value_fp" to it }),
                    ),
                    createdAt = now,
                    updatedAt = now,
                )
            )
        }
    }

    /**
     * 回填缺失的类型（历史数据一次性补全，**幂等**）。
     *
     * 为什么需要：数据库迁移只新增列并默认空，不会给存量条目分类；而推断只发生在
     * 写入路径，因此存量条目的类型会长期为空、使用方读不到。这里统一按名称与结构补全。
     *
     * 有意**不改 updatedAt**：避免污染"最后修改"语义，也避免多余触发掩码规则刷新。
     */
    suspend fun backfillMissingTypes(): Int = writeMutex.withLock {
        val updated = dao.getAll().mapNotNull { e ->
            if (e.type.isNotBlank()) return@mapNotNull null
            val value = decryptValue(e) ?: return@mapNotNull null
            e.copy(type = CredentialType.infer(e.name, value, e.publicKey))
        }
        if (updated.isNotEmpty()) dao.updateAll(updated)
        return updated.size
    }

    suspend fun delete(entry: VaultCredentialEntity): Unit =
        writeMutex.withLock { deleteLocked(entry) }

    private suspend fun deleteLocked(entry: VaultCredentialEntity) {
        logAccess(entry.name, "repository", "delete")
        dao.delete(entry)
        // 删除后同步移除缓存，避免继续解析到已删条目。
        // removeOne 是纯内存操作（改 map 引用 + 发 revision），不抛异常，无需 try/catch 兜底。
        VaultProviderKeyRefs.removeOne(entry.name)
    }

    /**
     * 清空全部凭证，返回删除条数。
     *
     * 库删掉还不够：解析缓存是全量 name→明文、掩码缓存是全量明文规则，
     * 不清掉已删凭证的 `$$引用` 会继续解析出明文、明文也会继续留在内存里。
     * 清空本身记一条审计（占位名 + `vault_cleared`，属长留存动作），
     * 否则「谁在什么时候把库清空了」无从查起。
     */
    suspend fun clearAll(): Int = writeMutex.withLock {
        val removed = dao.count()
        // Receipt first, via a direct insert that throws on failure (the
        // best-effort logAccess path swallows insert errors): if the receipt
        // cannot be persisted the vault stays intact and the caller sees the
        // failure, so a successful clear always has its audit receipt.
        auditDao.insert(
            me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity(
                credentialName = AUDIT_CLEAR_RECEIPT,
                caller = "manual",
                action = "vault_cleared",
            ),
        )
        dao.clearAll()
        VaultProviderKeyRefs.clear()
        SecretMasker.clearCache()
        return removed
    }

    suspend fun count(): Int = dao.count()

    companion object {
        private const val TAG = "CredentialVaultRepository"

        /** 脱敏展示：前3后3+***；长度 ≤6 全掩 */
        fun mask(value: String): String {
            if (value.isEmpty()) return "(empty)"
            if (value.length <= 6) return "*".repeat(value.length)
            return value.take(3) + "***" + value.takeLast(3)
        }

        /**
         * 凭证命名规范：大写蛇形。
         * 规则：^[A-Z][A-Z0-9_]*$ —— 首字符大写字母，仅大写字母/数字/下划线。
         * 语义后缀（建议非强制）：_TOKEN / _API_KEY / _KEY / _PUB / _PWD / _PASS / _PATH / _ACCOUNT。
         */
        private val NAME_REGEX = Regex("^[A-Z][A-Z0-9_]*$")

        /**
         * 值指纹的设备密钥在 AndroidKeyStore 里的条目名（勿改名——改名等于换密钥，旧指纹全废）。
         */
        const val FINGERPRINT_KEY_ALIAS = "rikkahub_vault_fingerprint"

        /**
         * 值指纹（纯函数版）：给定密钥的 HMAC-SHA256，截断为 16 位十六进制。
         *
         * 与实例方法 [CredentialVaultRepository.fingerprint] 同值——实例方法只是用设备
         * 密钥调这个纯函数。单测与不需要碰 KeyStore 的调用方用这个版本；不要在这里
         * 传固定写死的密钥（那等于回到无盐散列）。
         */
        fun fingerprint(value: String, key: ByteArray): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(value.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        }

        /**
         * 把任意输入规范化成合规凭证名（`^[A-Z][A-Z0-9_]*$`）。
         *
         * 实现见 [CredentialNameNormalizer]：中文先转拼音再折叠（七牛云 → QINIUYUN），
         * 而不是旧的"非法字符一刀切"（中文整段被换成下划线、最后只剩 `CRED`）。
         */
        fun normalizeName(raw: String): String = CredentialNameNormalizer.normalizeName(raw)

        /** 校验凭证名是否合规。空名/小写/连字符/空格/中文均不合规。 */
        fun validateCredentialName(name: String): Boolean =
            name.isNotBlank() && NAME_REGEX.matches(name)
    }
}

/**
 * 导入时该条是否跳过：新名称不合规（存量脏名放行，不阻断旧数据回导），
 * 或值只剩不可见字符（与命名不合规同策略，不中断整批导入）。
 */
private fun shouldSkipOnImport(existing: VaultCredentialEntity?, name: String, value: String): Boolean {
    if (existing == null && !CredentialVaultRepository.validateCredentialName(name)) return true
    return value.isNotBlank() && CredentialValueSanitizer.sanitize(value).isEmpty()
}

internal suspend fun CredentialVaultRepository.setTrashedLocked(name: String, trashed: Boolean): Boolean {
    val entry = dao.getByName(name) ?: return false
    val meta = CredentialMeta.decode(entry.metaJson).toMutableMap()
    if (trashed == meta.containsKey("trashed_at")) return false
    if (trashed) {
        meta["trashed_at"] = System.currentTimeMillis().toString()
    } else {
        meta.remove("trashed_at")
    }
    dao.update(
        entry.copy(
            metaJson = CredentialMeta.encode(meta),
            updatedAt = System.currentTimeMillis(),
        ),
    )
    syncKeyRefCache(name, "trash change")
    return true
}


/**
 * 值留空导入时的 meta 合并：导入 meta 归一化后为空（没带 / 非法 / 全在白名单外）
 * 就保留已有 meta；带了有效 meta 则用导入的，但 `value_fp` 换回本机已有指纹
 * （值没变，导入文件里的指纹来自别台设备，留着会让判重失真）。
 */
internal fun importedMetaKeepingFingerprint(importedMetaJson: String, existingMetaJson: String): String {
    val imported = CredentialMeta.decode(CredentialMeta.sanitize(importedMetaJson, stripValueFp = true))
    if (imported.isEmpty()) return existingMetaJson
    val existingFp = CredentialMeta.decode(existingMetaJson)["value_fp"]
    return CredentialMeta.encode(imported + listOfNotNull(existingFp?.let { "value_fp" to it }))
}

/**
 * 公钥入库前规范化（所有写入点统一走这里）。
 *
 * 为什么要写时规范化：公钥行的 base64 段一旦多了一个 `=`（剪贴板/换行/手工编辑都会
 * 引入），严格解码直接失败，之后**所有**依赖它的环节一起失效 —— 指纹显示"(解析失败)"、
 * 公钥并入按指纹匹配不上、部署到 authorized_keys 也报 "is not a public key file"，
 * 而用户只看到"指纹解析失败"，完全想不到是存储里那一行本身是坏的。
 * 只在"结构与 OpenSSH 一致、仅填充多余"时重写；解析不了的原样保留（不静默丢用户数据，
 * 由使用侧通过 [SshKeyGenerator.publicKeyLineIssue] 报出具体原因）。
 */
internal fun normalizePublicKey(publicKey: String): String =
    if (publicKey.isBlank()) publicKey
    else (SshKeyGenerator.canonicalizePublicKeyLine(publicKey) ?: publicKey)

/**
 * 类型解析：显式传入优先 → 否则沿用库内已有值 → 再否则按名称与结构推断。
 * 历史数据 type 为空，首次保存/导入时自动补全，无需用户手工分类。
 */
internal fun resolveType(
    requested: String,
    existing: String,
    name: String,
    value: String,
    publicKey: String,
): String {
    // Alias spellings converge to the current type name on write. An unknown
    // existing type is preserved (read paths fall back without crashing)
    // rather than silently reclassified from the name alone.
    val normalizedRequested = CredentialType.normalize(requested)
    if (normalizedRequested in CredentialType.KNOWN) return normalizedRequested
    if (requested.isNotBlank()) return normalizedRequested
    val normalizedExisting = CredentialType.normalize(existing)
    if (normalizedExisting in CredentialType.KNOWN) return normalizedExisting
    if (existing.isNotBlank()) return existing
    return CredentialType.infer(name, VaultMultiValue.mainOf(value) ?: value, publicKey)
}

/** Decrypt the full stored form, including any multi-value envelope. */
fun CredentialVaultRepository.decryptStoredValue(entry: VaultCredentialEntity): String? =
    ProviderCredentialCipher.decrypt(entry.valueEncrypted)

/** Migration import keeps recycle-bin state from either side of the merge. */
internal fun importKeepsTrashState(incomingMetaJson: String, existingMetaJson: String?): Boolean =
    isVaultEntryTrashed(incomingMetaJson) ||
        (existingMetaJson != null && isVaultEntryTrashed(existingMetaJson))
