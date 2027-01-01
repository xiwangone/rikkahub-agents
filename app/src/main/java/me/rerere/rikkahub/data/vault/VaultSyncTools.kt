package me.rerere.rikkahub.data.vault

import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.log.AppLog
import org.koin.java.KoinJavaComponent.getKoin
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull

/**
 * Vault 凭证导入导出与整理工具（`vault_export_loadcreds` / `vault_import_loadcreds` /
 * `vault_compare_loadcreds` / `vault_credential_merge` / `vault_credential_normalize_names`）。
 *
 * 安全模型：
 * - `vault_export_loadcreds`：需有效 Vault 授权与调用审批，将解密后的凭证明文导出写入工作区脚本
 *   （`/workspace/tmp/load-creds-export.sh`）；明文仅存在于该工作区文件内，工具向 AI 返回的内容
 *   不含明文，仅含导出条数、文件路径与用完删除提醒。
 * - 其余导入、比对、合并与名称规范化工具仅在 App 进程内读写凭证库，工具返回值只含变量名与变更摘要。
 */

private fun vaultExportParameters(): InputSchema.Obj =
            InputSchema.Obj(
                properties =
                    buildJsonObject {
                        // 目标工作区：不传 = 第一个本地工作区；传了 = 指定区（名字或 id，SSH 区需再传 confirm=true）。
                        put(
                            "workspace",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "Target workspace label (name#id-prefix, from workspace_list) or full id; a plain name is not accepted; default = first local workspace")
                            },
                        )
                        put(
                            "confirm",
                            buildJsonObject {
                                put("type", "boolean")
                                put("description", "Set true to confirm a remote (SSH) workspace as the source or destination for plaintext credentials. Required when workspace names an SSH workspace; ignored for local workspaces. Default false (remote targets are refused without it).")
                            },
                        )
                        put(
                            "names",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "Optional comma-separated credential names to export as a subset; omitted = whole authorized vault")
                            },
                        )
                        put(
                            "format",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "script (default, plaintext load-creds.sh) or encrypted (.vault JSON, AES-256-GCM; requires passphrase_credential_name)")
                            },
                        )
                        put(
                            "passphrase_credential_name",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "Vault credential whose value is the export passphrase for format=encrypted; the passphrase itself is never passed or returned")
                            },
                        )
                        put(
                            "fields",
                            buildJsonObject {
                                put("type", "string")
                                put("description", "Optional per-credential field selection: NAME:field1,field2;NAME2:* (single fields or batch). Omitted = all fields. Unknown field names fail explicitly.")
                            },
                        )
                        put(
                            "include_main",
                            buildJsonObject {
                                put("type", "boolean")
                                put("description", "With fields selection, include the main value too (default true). Set false to export only the selected fields.")
                            },
                        )
                        put(
                            "ttl_hours",
                            buildJsonObject {
                                put("type", "integer")
                                put("description", "Hours before the plaintext file is deleted automatically (default 4; 0 = keep it)")
                            },
                        )
                    },
                required = emptyList(),
            )

private fun vaultExportFooter(exportFormat: String): String =
    if (exportFormat == "encrypted") {
        "🔐 The file is an encrypted .vault JSON (AES-256-GCM; passphrase from the named credential). " +
            "Import it back with vault_import_loadcreds or the UI import; delete it when done."
    } else {
        "Includes group/description/SSH public-key comments. After editing, sync it back with vault_import_loadcreds or the UI import.\n" +
            "⚠️ This file contains plaintext secrets; delete it when done."
    }

private suspend fun exportableEntries(
    repository: CredentialVaultRepository,
    namesSpec: String?,
): List<me.rerere.rikkahub.data.db.entity.VaultCredentialEntity> {
    val wantedNames = namesSpec
        ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
    // Recycle-bin entries never join a whole-vault export.
    return repository.getAll()
        .filter { !isVaultEntryTrashed(it.metaJson) }
        .filter { wantedNames == null || it.name in wantedNames }
}

/** Note naming entries skipped for biometric lock; empty when none were skipped. */
internal fun biometricSkippedNote(skippedNames: List<String>): String =
    if (skippedNames.isEmpty()) {
        ""
    } else {
        "\nSkipped biometric-locked credentials (export them from the app UI after verification): " +
            skippedNames.joinToString(", ")
    }

/**
 * Note naming authorized entries whose stored value could not be decrypted;
 * empty when none. Such entries must not vanish from the export report.
 */
internal fun undecryptableSkippedNote(skippedNames: List<String>): String =
    if (skippedNames.isEmpty()) {
        ""
    } else {
        "\nSkipped undecryptable credentials (stored value could not be decrypted): " +
            skippedNames.joinToString(", ")
    }

/**
 * Why a merge must not proceed, or null when both entries are usable.
 * A recycle-bin entry cannot be used by references, so repointing references
 * to it (or deleting a usable source in its favour) would strand them.
 */
internal fun mergeBlockReason(
    sourceName: String,
    sourceMetaJson: String?,
    targetName: String,
    targetMetaJson: String?,
): String? = when {
    sourceMetaJson == null -> "Source credential does not exist: $sourceName"
    targetMetaJson == null -> "Target credential does not exist: $targetName"
    isVaultEntryTrashed(sourceMetaJson) ->
        "Source credential $sourceName is in the recycle bin; restore it before merging"
    isVaultEntryTrashed(targetMetaJson) ->
        "Target credential $targetName is in the recycle bin; restore it before merging"
    else -> null
}

private suspend fun collectExportableQuads(
    entries: List<me.rerere.rikkahub.data.db.entity.VaultCredentialEntity>,
    repository: CredentialVaultRepository,
    sessionManager: VaultSessionManager,
): Pair<List<VaultExporter.Quad>, List<String>> {
    val undecryptableNames = mutableListOf<String>()
    val quads = entries.mapNotNull { e ->
        if (!sessionManager.hasActiveAuthorization(e.name)) {
            null
        } else {
            val stored = repository.decryptStoredValue(e)
            if (stored == null) undecryptableNames += e.name
            stored?.let { e.toQuad(it) }
        }
    }
    return quads to undecryptableNames
}

private fun emptyExportMessage(vaultEmpty: Boolean, skippedNote: String): String = when {
    vaultEmpty -> "❌ The vault is empty, nothing to export"
    skippedNote.isNotEmpty() -> "❌ No credentials exported.$skippedNote"
    else -> "❌ No credentials exported: session is not authorized for any entry in the vault"
}

/** 将凭证库导出为 load-creds.sh 风格脚本（含分组/描述/公钥注释，与导入格式对称）。 */
fun vaultExportLoadCredsTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_export_loadcreds",
    description =
        "Export the whole vault as a load-creds.sh style shell script and write it to the workspace " +
            "at /workspace/tmp/load-creds-export.sh. The script carries group headers, description comments, " +
            "SSH public key comments and export lines — fully symmetric with the importer, so editing the " +
            "script and importing it back loses nothing (value / description / group / public key). " +
            "format=encrypted writes an encrypted .vault JSON instead (default path " +
            "/workspace/tmp/load-creds-export.vault.json, AES-256-GCM with passphrase_credential_name). " +
            "Requires active vault authorization. Biometric-locked entries (entry or field lock) are skipped and reported by name; export those from the app UI after verification. With format=script plaintext secrets appear ONLY inside " +
            "the generated file on the workspace; delete it after use.",
    parameters = { vaultExportParameters() },
    needsApproval = { true },
    prepareForApproval = { input ->
        val wsRepository =
            runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
        if (wsRepository == null) {
            ToolApprovalPreparation.Failed(listOf(UIMessagePart.Text("❌ Workspace unavailable")))
        } else {
            val fmt = input.jsonObjectOrNull?.optString("format")?.trim()?.lowercase().orEmpty()
            prepareVaultExportApprovalInput(wsRepository, input, vaultExportDefaultRelativePath(fmt))
        }
    },
    execute = { params ->
        val sessionManager = VaultSessionManager(context)
        if (!sessionManager.hasActiveAuthorization()) {
            listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool"))
        } else {
            val exportParams0 = params.jsonObjectOrNull
            val entries = exportableEntries(repository, exportParams0?.optString("names"))
            // 名字级收敛：整库导出只导出白名单内的条目——受限会话不能把整个库倒出去。
            val (quads, undecryptableNames) =
                collectExportableQuads(entries, repository, sessionManager)
            val undecryptableNote = undecryptableSkippedNote(undecryptableNames)
            val fieldSelected = try {
                applyExportFieldSelection(
                    quads,
                    exportParams0?.optString("fields"),
                    exportParams0?.optBoolean("include_main") != false,
                )
            } catch (e: VaultTypedException) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        vaultErrorEnvelope("invalid_argument", "validate_params", e.message ?: "invalid fields selection"),
                    ),
                )
            }
            // This tool cannot prompt for biometric verification, so locked
            // entries are skipped whole (never partially stripped: a partial
            // envelope re-imported later would overwrite the locked fields).
            val lockFilter = dropBiometricLockedForExport(fieldSelected)
            val selectedQuads = lockFilter.exportable
            val skippedNote = biometricSkippedNote(lockFilter.skippedNames) + undecryptableNote
            if (selectedQuads.isEmpty()) {
                listOf(UIMessagePart.Text(emptyExportMessage(entries.isEmpty(), skippedNote)))
            } else {
                val ttlHours = (params.jsonObjectOrNull?.optInt("ttl_hours") ?: VaultExportCleanup.defaultTtlHours()).coerceIn(0, 24 * 365)
                val expiresAtMs = if (ttlHours > 0) System.currentTimeMillis() + ttlHours * 3_600_000L else null
                val expiresLabel = expiresAtMs?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "never"
                val exportFormat = exportParams0?.optString("format")?.trim()?.lowercase().orEmpty()
                val script = buildVaultExportScript(
                    format = exportFormat,
                    expiresLabel = expiresLabel,
                    quads = selectedQuads,
                    passphrase = resolveExportPassphrase(repository, sessionManager, exportParams0),
                ) ?: return@Tool listOf(
                    UIMessagePart.Text(
                        vaultErrorEnvelope(
                            "invalid_argument",
                            "validate_params",
                            "format must be script, or encrypted with passphrase_credential_name naming an authorized vault credential",
                        ),
                    ),
                )
                val wsRepository =
                    runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
                        ?: return@Tool listOf(UIMessagePart.Text("❌ Workspace unavailable"))
                val exportParams = params.jsonObjectOrNull ?: kotlinx.serialization.json.JsonObject(emptyMap())
                val destination =
                    resolveVaultExportDestination(wsRepository, exportParams, vaultExportDefaultRelativePath(exportFormat))
                        .getOrElse { e -> return@Tool listOf(UIMessagePart.Text("❌ ${e.message ?: "Cannot resolve workspace"}")) }
                val target = destination.target
                val path = destination.path
                val writeResult = runCatching {
                    writeVaultExportFile(target.id, path, script) { id, absolutePath, content, overwrite, mode ->
                        wsRepository.writeAbsoluteText(id, absolutePath, content, overwrite, mode)
                    }
                }.onFailure { AppLog.w("VaultTools", "Failed to write load-creds-export.sh", it) }
                if (writeResult.isFailure) {
                    val reason = writeResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                    return@Tool listOf(
                        UIMessagePart.Text(
                            "❌ Failed to write the workspace file" + (reason?.let { ": $it" } ?: ""),
                        ),
                    )
                }
                VaultExportCleanup.registerIfTtl(
                    target.id,
                    vaultExportDefaultRelativePath(exportFormat),
                    ttlHours,
                    expiresAtMs,
                )
                selectedQuads.forEach { q -> repository.logAccess(q.name, "ai-tool", "export_loadcreds") }
                val footer = vaultExportFooter(exportFormat)
                listOf(
                    UIMessagePart.Text(
                        (if (undecryptableNames.isEmpty()) "✅ Exported " else "⚠️ Partially exported ") +
                            "${selectedQuads.size} credentials to $path\n" +
                            "Target: ${vaultTargetNote(target, path)}\n" +
                            "expires_at: $expiresLabel" + skippedNote + "\n" + footer,
                    ),
                )
            }
        }
    },
)


/**
 * 值指纹比对（不见值）：仅用于提示。指纹算不出时不判同值
 * （null == null 会把不同值误判为相同）。
 */
private fun sameValueByFingerprint(
    repository: CredentialVaultRepository,
    sourceValue: String?,
    targetValue: String?,
): Boolean {
    if (sourceValue == null || targetValue == null) return false
    val sourceFp = repository.fingerprint(sourceValue) ?: return false
    val targetFp = repository.fingerprint(targetValue) ?: return false
    return sourceFp == targetFp
}

/**
 * 合并两条凭证：把 [source] 的引用全部指向 [target]，然后删除 [source]。
 *
 * 典型场景：同一密钥被重复录入两条（如 `X_TOKEN` 与 `X_TOKEN_1`）。
 * 先比对**值指纹**（不见值）报告二者是否一致，再统一引用指向并删除多余条目——
 * 这样既不会留下悬空引用，也不会因为"看起来一样"而误删不同内容。
 */
@Suppress("TooGenericExceptionCaught") // 引用同步横跨DataStore与Room，任何失败时都必须保留源凭证。
fun vaultCredentialMergeTool(
    repository: CredentialVaultRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository,
    telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences,
    context: android.content.Context? = null,
): Tool = Tool(
    name = "vault_credential_merge",
    description =
        "Merge one credential into another: repoint every configuration reference from `source` " +
            "to `target`, then delete `source`. Value fingerprints are compared first (values are never " +
            "returned) so you can report whether the two entries actually hold the same secret. " +
            "Use to clean up duplicates without leaving dangling references.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put("source", buildJsonObject { put("type", "string"); put("description", "Credential to remove (its references get repointed)") })
                    put("target", buildJsonObject { put("type", "string"); put("description", "Credential to keep") })
                },
            required = listOf("source", "target"),
        )
    },
    needsApproval = { true },
    execute = { params ->
        if (context != null && !VaultSessionManager(context).hasActiveAuthorization()) {
            return@Tool listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool"))
        }
        val source = params.jsonObjectOrNull?.optString("source")?.trim().orEmpty()
        val target = params.jsonObjectOrNull?.optString("target")?.trim().orEmpty()
        if (source.isEmpty() || target.isEmpty()) {
            return@Tool listOf(UIMessagePart.Text("❌ Both source and target are required"))
        }
        if (source == target) {
            return@Tool listOf(UIMessagePart.Text("❌ source and target are the same, nothing to merge"))
        }
        // 名字级收敛：合并会解密两条凭证的值做指纹比对并删除源条目——受限会话只能合
        // 并白名单内的凭证；无 context 时沿用旧口径（本工具的授权门本身就是 context 非空才生效）。
        if (context != null) {
            val sessionManager = VaultSessionManager(context)
            val denied = listOf(source, target).firstOrNull { !sessionManager.hasActiveAuthorization(it) }
            if (denied != null) {
                return@Tool listOf(UIMessagePart.Text("❌ Not authorized: session is not authorized for credential $denied"))
            }
        }
        val sourceEntry = repository.getByName(source)
        val targetEntry = repository.getByName(target)
        mergeBlockReason(source, sourceEntry?.metaJson, target, targetEntry?.metaJson)?.let { reason ->
            return@Tool listOf(UIMessagePart.Text("❌ $reason"))
        }
        // Non-null past the guard above.
        val sourceRow = requireNotNull(sourceEntry) { "source credential vanished during merge" }
        val targetRow = requireNotNull(targetEntry) { "target credential vanished during merge" }

        // 值指纹比对（不见值）：仅用于提示，是否合并由调用方决定
        val sourceValue = repository.decryptStoredValue(sourceRow)
        val targetValue = repository.decryptStoredValue(targetRow)
        val sameValue = sameValueByFingerprint(repository, sourceValue, targetValue)

        val synced =
            try {
                VaultReferenceSync.renameEverywhere(
                    settingsStore = settingsStore,
                    sshHostRepository = sshHostRepository,
                    telegramBotPreferences = telegramBotPreferences,
                    oldName = source,
                    newName = target,
                )
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        "⚠️ Reference sync failed; source credential \"$source\" is kept and references may be partially updated. Please verify and retry. Reason: ${error.message ?: error::class.simpleName}",
                    ),
                )
            }
        // Reference sync is not atomic with the vault: either entry may have
        // been trashed or removed meanwhile. Re-check before deleting the
        // source; on failure keep the source and try to point references back.
        val freshSource = repository.getByName(source)
        val freshTarget = repository.getByName(target)
        val lateBlock = mergeBlockReason(source, freshSource?.metaJson, target, freshTarget?.metaJson)
        if (lateBlock != null) {
            val rolledBack = runCatching {
                VaultReferenceSync.renameEverywhere(
                    settingsStore = settingsStore,
                    sshHostRepository = sshHostRepository,
                    telegramBotPreferences = telegramBotPreferences,
                    oldName = target,
                    newName = source,
                )
            }.getOrNull()
            return@Tool listOf(
                UIMessagePart.Text(
                    "⚠️ Merge aborted before deleting the source: $lateBlock. " +
                        if (rolledBack != null) {
                            "References were pointed back to $source ($rolledBack updated); verify and retry."
                        } else {
                            "Reference rollback also failed; references may partially point to $target. " +
                                "Source $source is kept; verify references manually."
                        },
                ),
            )
        }
        repository.delete(requireNotNull(freshSource) { "source credential vanished during merge" })
        repository.logAccess(source, "ai-tool", "merge_from")
        repository.logAccess(target, "ai-tool", "merge_into")

        listOf(
            UIMessagePart.Text(
                "✅ Merged: $source → $target\n" +
                    "Value comparison: " + if (sameValue) "identical content (same fingerprint)" else "⚠ The contents **differ**; kept $target as you specified" + "\n" +
                    "Reference sync: updated $synced config reference(s)\n" +
                    "(values are not readable/writable; restore from a .vault backup to roll back)",
            ),
        )
    },
)


/**
 * 目标名已被占用时，能否把它当成“上次改名部分同步留下的副本”继续做完。
 *
 * 判定顺序（尽量不解密）：
 * 1. 两边都已是具体类型且不同 → false：这是两条用途不同的凭证，覆盖会把 SSH 私钥当 API key 用。
 *    只有一边是空类型时不算冲突——空只是“未分类”（历史数据或副本还没回填），不代表另一种用途。
 * 2. 两边 `value_fp`（设备密钥 HMAC，见 [CredentialMeta]）相同 → true，同一份值，不解密。
 * 3. 其余解一次明文：值相同且非空 → true；空值、取不到、不同 → false。
 *    空值证明不了“同一条”（两条空占位会被误并），一律不续做。
 */
internal suspend fun resumableRenameTarget(
    source: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
    target: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
    decrypt: suspend (me.rerere.rikkahub.data.db.entity.VaultCredentialEntity) -> String?,
): Boolean {
    if (hasTypeConflict(source, target)) return false
    val sourceFp = CredentialMeta.decode(source.metaJson)["value_fp"]
    val targetFp = CredentialMeta.decode(target.metaJson)["value_fp"]
    if (sourceFp != null && sourceFp == targetFp) return true
    val sourceValue = readValueOrNull(source, decrypt) ?: return false
    val targetValue = readValueOrNull(target, decrypt) ?: return false
    if (sourceValue.isEmpty() || targetValue.isEmpty()) return false
    return sourceValue == targetValue
}

/** 两边都已是具体类型且不同 = 用途冲突；空类型只是“未分类”，不算冲突。 */
internal fun hasTypeConflict(
    source: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
    target: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
): Boolean = source.type.isNotBlank() && target.type.isNotBlank() && source.type != target.type

/**
 * 拒绝续做时给调用方一个能照着做的原因；[resumableRenameTarget] 通过（或只是值不同）时返回 null。
 *
 * 类型冲突和“值不同”得分开说：前者能靠对齐类型解决，后者只能换名字——混成一句
 * “another credential” 用户和模型都不知道下一步该做什么。
 */
internal fun renameResumeBlockReason(
    source: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
    target: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
): String? =
    if (hasTypeConflict(source, target)) {
        "the target name is held by a credential of a different type (${source.type} vs ${target.type}); align the types or pick another name"
    } else {
        null
    }

/**
 * 新建写入前的同名拦截判定。
 *
 * 目标名已存在时新建必须拦下，不能静默覆盖旧凭证的值/描述/类型；
 * 同名编辑（只改同一条的值/描述/分组）不在此列，目标就是它自己。
 * 改名到已存在的名字走改名分支的判定（见 [resumableRenameTarget]），不在这里。
 */
internal fun shouldBlockCreateForExistingName(oldName: String?, targetExists: Boolean): Boolean =
    oldName == null && targetExists

/** 解密单个条目；解密失败返回 null，取消照常上抛（不能被当成“取不到值”吞掉）。 */
private suspend fun readValueOrNull(
    entry: me.rerere.rikkahub.data.db.entity.VaultCredentialEntity,
    decrypt: suspend (me.rerere.rikkahub.data.db.entity.VaultCredentialEntity) -> String?,
): String? {
    val result = runCatching { decrypt(entry) }
    val error = result.exceptionOrNull()
    if (error is kotlinx.coroutines.CancellationException) throw error
    if (error != null) {
        AppLog.w("VaultTools", "Cannot read a credential value while checking rename resume", error)
    }
    return result.getOrNull()
}

/**
 * 改名（含**引用同步**）的公共入口——规范化助手共用，实际改名走仓库统一方法。
 *
 * 顺序有意为之：先建新名（含原密文）→ 同步引用 → 再删旧名；
 * 同步失败时**不删**新名（renameEverywhere 可能已改过一部分引用，删了会让它们悬空），
 * 新旧两条都保留，由调用方按“部分同步”上报；源凭证一直保留，
 * 引用没被改过的一律仍指向它。
 *
 * @return 同步更新的配置引用处数
 */
suspend fun renameCredentialWithRefs(
    repository: CredentialVaultRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository,
    telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences,
    oldName: String,
    newName: String,
): Int {
    // 统一走仓库改名：全字段保留、目标占用查同值续做、解密失败中止且不删源条目。
    val outcome = repository.renameEntry(oldName, newName) {
        VaultReferenceSync.renameEverywhere(
            settingsStore,
            sshHostRepository,
            telegramBotPreferences,
            oldName,
            newName,
        )
    }
    return when (outcome) {
        is VaultRenameOutcome.Renamed -> {
            repository.logAccess(oldName, "ai-tool", "rename_from")
            repository.logAccess(newName, "ai-tool", "rename_to")
            outcome.syncedRefs
        }
        VaultRenameOutcome.SameName -> 0
        VaultRenameOutcome.SourceMissing -> error("Source credential no longer exists: $oldName")
        VaultRenameOutcome.InvalidName -> error("Target name is invalid: $newName")
        is VaultRenameOutcome.TargetExists -> error(
            "Target credential already exists: " +
                if (outcome.typeConflict) {
                    "the target name is held by a credential of a different type; align the types or pick another name"
                } else {
                    "the stored value differs or cannot be compared"
                } + ": $newName",
        )
        VaultRenameOutcome.DecryptFailed ->
            error("Cannot decrypt $oldName; rename aborted and the source entry is kept")
        is VaultRenameOutcome.PartialSync ->
            error("Reference sync failed (${outcome.message}); both entries are kept")
    }
}

/** 受限会话下改名：源名与目标名都必须在白名单内，否则返回第一个未授权的名字，无则 null。 */
private suspend fun deniedRenameName(
    sessionManager: VaultSessionManager?,
    oldName: String,
    newName: String,
): String? {
    if (sessionManager == null) return null
    return listOf(oldName, newName).firstOrNull { !sessionManager.hasActiveAuthorization(it) }
}

/**
 * 目标名已被占用时的处理：返回 null 表示可以继续改名，否则返回失败原因。
 *
 * 目标名已存在时，只有确认是上次“部分同步”留下的同值副本才续做；源条目没了、
 * 或目标是另一条无关凭证时都不能动，原因由调用方记 skipped，不静默。
 */
private suspend fun occupiedTargetFailure(
    repository: CredentialVaultRepository,
    old: String,
    new: String,
): String? {
    val occupiedTarget = repository.getByName(new) ?: return null
    val sourceEntry = repository.getByName(old)
        ?: return "$old → $new: source credential no longer exists"
    if (!resumableRenameTarget(sourceEntry, occupiedTarget) { repository.decryptStoredValue(it) }) {
        val reason = renameResumeBlockReason(sourceEntry, occupiedTarget) ?: "the stored value differs or cannot be compared"
        return "$old → $new: $reason; nothing was changed"
    }
    return null
}

/**
 * 命名规范化：把不符合命名约定的存量名字改成合规形式（并同步引用）。
 *
 * 背景：历史数据里常有小写、连字符、空格甚至中文的名字；手工逐条改既慢又容易漏掉引用。
 * 默认 **dry_run**：先列出"现名 → 建议名"，确认后再执行。
 */
@Suppress("TooGenericExceptionCaught") // 逐项规范化时跨存储失败必须保留源凭证并继续后续项目。
fun vaultCredentialNormalizeTool(
    repository: CredentialVaultRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository,
    telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences,
    context: android.content.Context? = null,
): Tool = Tool(
    name = "vault_credential_normalize_names",
    description =
        "Normalize legacy credential names into the required UPPER_SNAKE form (and rewrite references). " +
            "Defaults to dry_run=true which only LISTS suggested renames; pass dry_run=false to apply. " +
            "Renames are applied only when the suggested name is free — conflicting ones are reported and skipped. " +
            "Values are never read out.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put(
                        "dry_run",
                        buildJsonObject {
                            put("type", "boolean")
                            put("description", "true (default) = only list suggestions; false = apply renames")
                        },
                    )
                },
        )
    },
    execute = { params ->
        val dryRun = params.jsonObjectOrNull?.optString("dry_run")?.toBooleanStrictOrNull() ?: true
        val entries = repository.getAll()
        val taken = entries.map { it.name }.toMutableSet()

        data class Plan(val old: String, val new: String, val conflict: Boolean)
        val plans = mutableListOf<Plan>()
        entries.forEach { entry ->
            val suggested = CredentialVaultRepository.normalizeName(entry.name)
            if (suggested != entry.name) {
                // 目标名是否已被占用（含本轮已分配的建议名）
                val conflict = suggested in taken
                plans += Plan(entry.name, suggested, conflict)
                taken += suggested
            }
        }

        if (plans.isEmpty()) {
            return@Tool listOf(UIMessagePart.Text("✅ All credential names follow the rules, nothing to adjust"))
        }

        if (dryRun) {
            val body = buildString {
                appendLine("Would adjust ${plans.size} entries (dry_run, not executed):")
                plans.forEach { p ->
                    appendLine("- ${p.old} → ${p.new}" + if (p.conflict) "  ⚠ The target name may already be taken; it will be skipped on execution" else "")
                }
                append("Once confirmed, run with dry_run=false (config references are synced automatically).")
            }
            return@Tool listOf(UIMessagePart.Text(body))
        }
        if (context != null && !VaultSessionManager(context).hasActiveAuthorization()) {
            return@Tool listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then run with dry_run=false"))
        }

        var done = 0
        var skipped = 0
        var syncedTotal = 0
        val failures = mutableListOf<String>()
        // 有 context 时才做名字级收敛（本工具的授权门本身就是 context 非空才生效）。
        val sessionManager = context?.let { VaultSessionManager(it) }
        plans.forEach { p ->
            // 源名与目标名都要在白名单内——否则受限会话能把任意条目改名成白名单内的
            // 名字再用它；跳过的条目进 failures，不静默。
            val denied = deniedRenameName(sessionManager, p.old, p.new)
            if (denied != null) {
                skipped++
                failures += "${p.old} → ${p.new}: session is not authorized for credential $denied"
                return@forEach
            }
            // 目标名已存在：是上次“部分同步”留下的同值副本就续做（引用同步幂等，改完删旧条目），
            // 否则明示占用原因——原来这里静默跳过，用户只看到 skipped 数字，不知道发生了什么。
            occupiedTargetFailure(repository, p.old, p.new)?.let { reason ->
                skipped++
                failures += reason
                return@forEach
            }
            try {
                val synced = renameCredentialWithRefs(repository, settingsStore, sshHostRepository, telegramBotPreferences, p.old, p.new)
                done++
                syncedTotal += synced
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Exception) {
                skipped++
                failures += "${p.old} → ${p.new}: sync failed (${error.message ?: error::class.simpleName}); both the old and the new entry are kept because references may be partially updated"
            }
        }
        listOf(
            UIMessagePart.Text(
                buildString {
                    append("✅ Normalized $done entries (skipped/failed $skipped)\nReference sync: updated $syncedTotal config reference(s) in total")
                    if (failures.isNotEmpty()) {
                        appendLine("\nFailed items:")
                        failures.forEach { appendLine("- $it") }
                        append("Failed renames kept both entries (the new name may already be referenced); check the references, then retry.")
                    }
                },
            ),
        )
    },
)

/** 从工作区 load-creds.sh 导入（解析含公钥/描述/分组），供 AI 全流程维护凭证库。 */
fun vaultImportLoadCredsTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_import_loadcreds",
    description =
        "Import credentials from a load-creds.sh style script already written in the workspace " +
            "(e.g. /workspace/tmp/load-creds-export.sh or a user-provided script). Parses group headers, " +
            "description comments, SSH public key comments and export lines, then upserts into the vault " +
            "(blank value on existing entry keeps the old secret; blank public key keeps the old key). " +
            "Returns how many entries were imported/updated.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "Workspace path of the script, default /workspace/tmp/load-creds-export.sh") })
                put("workspace", buildJsonObject { put("type", "string"); put("description", "Target workspace label (name#id-prefix, from workspace_list) or full id; a plain name is not accepted; default = first local workspace") })
                put("confirm", buildJsonObject { put("type", "boolean"); put("description", "Set true to confirm a remote (SSH) workspace as the source or destination for plaintext credentials. Required when workspace names an SSH workspace; ignored for local workspaces. Default false (remote targets are refused without it).") })
                put("dry_run", buildJsonObject { put("type", "boolean"); put("description", "Preview only: report new / same-value / different-value overwrites by fingerprint without importing. Recommended before a real import. Default false.") })
            },
            required = emptyList(),
        )
    },
    needsApproval = { params -> params.jsonObjectOrNull?.optBoolean("dry_run") != true },
    execute = { params ->
        val sessionManager = VaultSessionManager(context)
        // 导入会覆盖文件里任意同名条目，是整库级操作：限名会话不放行，须不限名会话。
        if (!sessionManager.hasUnrestrictedAuthorization()) {
            listOf(UIMessagePart.Text("❌ Not authorized: importing needs an unrestricted vault authorization (a name-restricted session cannot overwrite entries), then call this tool"))
        } else {
            val path = params.jsonObjectOrNull?.optString("path")?.ifBlank { null } ?: "/workspace/tmp/load-creds-export.sh"
            val wsRepository =
                runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
                    ?: return@Tool listOf(UIMessagePart.Text("❌ Workspace unavailable"))
            val target =
                resolveVaultWorkspace(wsRepository, params.jsonObjectOrNull?.optString("workspace"))
                    .getOrElse { e -> return@Tool listOf(UIMessagePart.Text("❌ ${e.message ?: "Cannot resolve workspace"}")) }
            // 远程目标二次确认：显式指向 SSH 工作区时必须传 confirm=true。
            remoteTargetNeedsConfirm(target, params.jsonObjectOrNull?.optBoolean("confirm") ?: false)
                ?.let { reason -> return@Tool listOf(UIMessagePart.Text("❌ $reason")) }
            val content =
                runCatching {
                    val buf = java.io.ByteArrayOutputStream()
                    wsRepository.exportAbsoluteFile(target.id, path, buf)
                    buf.toString(Charsets.UTF_8.name())
                }.getOrNull()
            if (content == null) {
                listOf(UIMessagePart.Text("❌ Failed to read file: $path"))
            } else {
                val parsed = CredentialImporter.parse(content)
                if (parsed.isEmpty()) {
                    listOf(UIMessagePart.Text("❌ No entries parsed (does the format match load-creds.sh?)"))
                } else {
                    if (params.jsonObjectOrNull?.optBoolean("dry_run") == true) {
                        return@Tool listOf(UIMessagePart.Text(buildImportPreview(parsed, repository)))
                    }
                    val result = repository.importEntries(parsed)
                    parsed.forEach { p -> repository.logAccess(p.name, "ai-tool", "import_loadcreds") }
                    listOf(
                        UIMessagePart.Text(
                            buildString {
                                append("✅ Imported/updated ${result.imported} credentials (parsed ${parsed.size})")
                                if (result.skipped > 0) append("; skipped ${result.skipped} (invalid name or value)")
                                if (result.overwrittenDifferentValue.isNotEmpty()) {
                                    append("\n⚠ The following entries had the same name but different values and were overwritten by the imported content:")
                                    result.overwrittenDifferentValue.forEach { append("\n- " + it) }
                                }
                            },
                        ),
                    )
                }
            }
        }
    },
)

/** 凭证库与 load-creds.sh 文件核对（哈希比对，AI 不见值明文）。 */
fun vaultCompareLoadCredsTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_compare_loadcreds",
    description =
        "Compare the vault against a load-creds.sh style file in the workspace (default " +
            "/workspace/tmp/load-creds.sh). Reports: names only in vault / only in file / in both; " +
            "for shared names, value equality is checked via SHA-256 hash (the AI only sees 'same' or " +
            "'different', never the plaintext value); description/group/public-key differences are shown " +
            "as plaintext (public keys are public). Use before import/export to know what changed; " +
            "the fix direction (file-wins or vault-wins) must be decided by the user since values are " +
            "never revealed.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "Workspace path of the script, default /workspace/tmp/load-creds.sh") })
                put("workspace", buildJsonObject { put("type", "string"); put("description", "Target workspace label (name#id-prefix, from workspace_list) or full id; a plain name is not accepted; default = first local workspace") })
                put("confirm", buildJsonObject { put("type", "boolean"); put("description", "Set true to confirm a remote (SSH) workspace as the source or destination for plaintext credentials. Required when workspace names an SSH workspace; ignored for local workspaces. Default false (remote targets are refused without it).") })
            },
            required = emptyList(),
        )
    },
    execute = { params ->
        val sessionManager = VaultSessionManager(context)
        if (!sessionManager.hasActiveAuthorization()) {
            listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool"))
        } else {
            val path = params.jsonObjectOrNull?.optString("path")?.ifBlank { null } ?: "/workspace/tmp/load-creds.sh"
            val wsRepository =
                runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
                    ?: return@Tool listOf(UIMessagePart.Text("❌ Workspace unavailable"))
            val target =
                resolveVaultWorkspace(wsRepository, params.jsonObjectOrNull?.optString("workspace"))
                    .getOrElse { e -> return@Tool listOf(UIMessagePart.Text("❌ ${e.message ?: "Cannot resolve workspace"}")) }
            // 远程目标二次确认：显式指向 SSH 工作区时必须传 confirm=true。
            remoteTargetNeedsConfirm(target, params.jsonObjectOrNull?.optBoolean("confirm") ?: false)
                ?.let { reason -> return@Tool listOf(UIMessagePart.Text("❌ $reason")) }
            val content =
                runCatching {
                    val buf = java.io.ByteArrayOutputStream()
                    wsRepository.exportAbsoluteFile(target.id, path, buf)
                    buf.toString(Charsets.UTF_8.name())
                }.getOrNull()
            if (content == null) {
                listOf(UIMessagePart.Text("❌ Failed to read file: $path (upload it first, or generate it with vault_export_loadcreds)"))
            } else {
                val fileEntries = CredentialImporter.parse(content).associateBy { it.name }
                if (fileEntries.isEmpty()) {
                    listOf(UIMessagePart.Text("❌ No entries parsed from the file (does the format match load-creds.sh?)"))
                } else {
                    // 名字级收敛：比对只覆盖白名单内的条目——否则用文件里的猜测值比对任意
                    // 条目的哈希，就能当预言机逐个试出低熵值。白名单外的条目在报告里
                    // 表现为"只在文件里"，不泄露它在库里、也不泄露值是否相同。
                    val vaultEntries = repository.getAll()
                        .filter { sessionManager.hasActiveAuthorization(it.name) }
                        .associateBy { it.name }
                    listOf(UIMessagePart.Text(buildVaultCompareReport(path, fileEntries, vaultEntries, repository)))
                }
            }
        }
    },
)

private suspend fun buildVaultCompareReport(
    path: String,
    fileEntries: Map<String, CredentialImporter.ParsedEntry>,
    vaultEntries: Map<String, me.rerere.rikkahub.data.db.entity.VaultCredentialEntity>,
    repository: CredentialVaultRepository,
): String {
    val sha = java.security.MessageDigest.getInstance("SHA-256")
    fun hash(s: String): String =
        java.util.Base64.getEncoder().encodeToString(sha.digest(s.encodeToByteArray()))
    suspend fun vaultValueHash(name: String): String? =
        vaultEntries[name]?.let { repository.decryptStoredValue(it) }?.let { hash(it) }

    val onlyVault = vaultEntries.keys - fileEntries.keys
    val onlyFile = fileEntries.keys - vaultEntries.keys
    val shared = vaultEntries.keys intersect fileEntries.keys

    val sameValues = mutableListOf<String>()
    val diffValues = mutableListOf<String>()
    val diffMeta = mutableListOf<String>()
    for (name in shared.sorted()) {
        val fe = fileEntries.getValue(name)
        val ve = vaultEntries.getValue(name)
        if (hash(fe.value) == vaultValueHash(name)) {
            sameValues += name
        } else {
            diffValues += "$name (different value)"
        }
        val metaDiff = listOfNotNull(
            "Description".takeIf { fe.description != ve.description },
            "Group".takeIf { fe.group != ve.grp },
            "Public key".takeIf { fe.publicKey != ve.publicKey },
        )
        if (metaDiff.isNotEmpty()) diffMeta += "$name（${metaDiff.joinToString("/")}）"
    }

    return buildString {
        append("Reconciliation report (vault ↔ $path)\n")
        append("File entries ${fileEntries.size} | vault entries ${vaultEntries.size}\n")
        if (onlyVault.isNotEmpty()) append("🔹 Only in vault (${onlyVault.size}): ${onlyVault.sorted().joinToString(", ")}\n")
        if (onlyFile.isNotEmpty()) append("🔹 Only in file (${onlyFile.size}): ${onlyFile.sorted().joinToString(", ")}\n")
        append("✅ Values match (${sameValues.size}): ${sameValues.take(30).joinToString(", ")}${if (sameValues.size > 30) "…" else ""}\n")
        if (diffValues.isNotEmpty()) append("⚠️ Values differ (${diffValues.size}): ${diffValues.joinToString("; ")}\n")
        if (diffMeta.isNotEmpty()) append("ℹ️ Metadata differs (${diffMeta.size}): ${diffMeta.joinToString("; ")}\n")
        if (onlyVault.isEmpty() && onlyFile.isEmpty() && diffValues.isEmpty()) {
            append("🎉 All values match.")
            if (diffMeta.isEmpty()) append("Descriptions, groups, and public keys match too.")
        } else {
            append("\nWhich side wins needs user confirmation: file wins → vault_import_loadcreds; vault wins → vault_export_loadcreds to overwrite the file.")
        }
    }
}

/** Import preview classification without revealing values. */
internal enum class ImportPreviewKind { NEW, SAME_VALUE, DIFFERENT_VALUE, BLANK_KEEPS_OLD }

internal fun classifyImportPreview(
    exists: Boolean,
    importedBlank: Boolean,
    sameFingerprint: Boolean,
): ImportPreviewKind = when {
    !exists -> ImportPreviewKind.NEW
    importedBlank -> ImportPreviewKind.BLANK_KEEPS_OLD
    sameFingerprint -> ImportPreviewKind.SAME_VALUE
    else -> ImportPreviewKind.DIFFERENT_VALUE
}

/**
 * Parse `NAME:field1,field2;NAME2:*` export field selection.
 * A null set means all fields of that credential.
 */
internal fun parseExportFieldSelection(spec: String?): Map<String, Set<String>?> {
    val text = spec?.trim().orEmpty()
    if (text.isEmpty()) return emptyMap()
    return text.split(';').map { it.trim() }.filter { it.isNotEmpty() }.associate { part ->
        val name = part.substringBefore(':').trim()
        val fields = part.substringAfter(':', "").trim()
        if (name.isEmpty() || fields.isEmpty()) {
            throw VaultTypedException(
                "fields selection must look like NAME:field1,field2;NAME2:*",
            )
        }
        name to if (fields == "*") {
            null
        } else {
            fields.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
    }
}

/** Result of the biometric-lock export filter: exportable quads + skipped names. */
internal data class ExportLockFilter(
    val exportable: List<VaultExporter.Quad>,
    val skippedNames: List<String>,
)

/**
 * Drop entries carrying an entry lock or any field lock from a tool export.
 * Whole-entry skip (not field stripping) keeps re-import safe: a partial
 * envelope would be authoritative on import and silently drop the locked
 * fields. Metadata summary keys decide; values are never inspected here.
 */
internal fun dropBiometricLockedForExport(quads: List<VaultExporter.Quad>): ExportLockFilter {
    val skipped = quads.filter { vaultEntryHasBiometricLock(it.metaJson) }
    return ExportLockFilter(
        exportable = quads - skipped.toSet(),
        skippedNames = skipped.map { it.name },
    )
}

/** Apply export field selection; unlisted credentials export in full. */
internal fun applyExportFieldSelection(
    quads: List<VaultExporter.Quad>,
    spec: String?,
    includeMain: Boolean,
): List<VaultExporter.Quad> {
    val selection = parseExportFieldSelection(spec)
    if (selection.isEmpty()) return quads
    val known = quads.map { it.name }.toSet()
    val unknownNames = selection.keys - known
    if (unknownNames.isNotEmpty()) {
        throw VaultTypedException(
            "fields selection names unknown credential(s): " +
                unknownNames.sorted().joinToString(", "),
        )
    }
    return quads.map { quad ->
        if (quad.name !in selection) {
            quad
        } else {
            quad.copy(
                plaintext = VaultMultiValue.select(
                    quad.plaintext, includeMain, selection[quad.name],
                ),
            )
        }
    }
}

/** Imported secret field names in order (envelope fields or multi-fields). */
internal fun importFieldNames(entry: CredentialImporter.ParsedEntry): List<String> {
    val parsed = VaultMultiValue.parseOrNull(entry.value) ?: return emptyList()
    if (parsed.fields.isNotEmpty()) return parsed.fieldNames
    if (CredentialType.normalize(entry.type) == CredentialType.MULTI) {
        return runCatching { VaultMultiField.parseFields(parsed.main).keys.toList() }
            .getOrDefault(emptyList())
    }
    return emptyList()
}

private suspend fun buildImportPreview(
    parsed: List<CredentialImporter.ParsedEntry>,
    repository: CredentialVaultRepository,
): String {
    val groups = mutableMapOf<ImportPreviewKind, MutableList<String>>()
    for (entry in parsed) {
        val existing = repository.getByName(entry.name)
        val same = existing != null && sameValueByFingerprint(
            repository,
            entry.value,
            repository.decryptStoredValue(existing),
        )
        val kind = classifyImportPreview(existing != null, entry.value.isBlank(), same)
        groups.getOrPut(kind) { mutableListOf() } += entry.name
    }
    return buildString {
        append("Import preview (dry_run, nothing imported): parsed ${parsed.size}\n")
        append("New (${groups[ImportPreviewKind.NEW]?.size ?: 0}): ")
        append(groups[ImportPreviewKind.NEW].orEmpty().joinToString(", ")).append("\n")
        append("Same value (${groups[ImportPreviewKind.SAME_VALUE]?.size ?: 0}): ")
        append(groups[ImportPreviewKind.SAME_VALUE].orEmpty().joinToString(", ")).append("\n")
        append("Blank keeps old (${groups[ImportPreviewKind.BLANK_KEEPS_OLD]?.size ?: 0}): ")
        append(groups[ImportPreviewKind.BLANK_KEEPS_OLD].orEmpty().joinToString(", ")).append("\n")
        append("Different value, would overwrite (${groups[ImportPreviewKind.DIFFERENT_VALUE]?.size ?: 0}): ")
        append(groups[ImportPreviewKind.DIFFERENT_VALUE].orEmpty().joinToString(", "))
        val fieldLines = parsed.mapNotNull { entry ->
            val names = importFieldNames(entry)
            if (names.isEmpty()) null else "${entry.name}: ${names.joinToString(", ")}"
        }
        if (fieldLines.isNotEmpty()) {
            append("\nField mapping (names only, in order):\n")
            append(fieldLines.joinToString("\n"))
        }
        append("\nValues compared by fingerprint only. Re-run without dry_run to import.")
    }
}

/** Export passphrase from a named authorized credential; never from a raw parameter. */
private suspend fun resolveExportPassphrase(
    repository: CredentialVaultRepository,
    sessionManager: VaultSessionManager,
    params: kotlinx.serialization.json.JsonObject?,
): String? {
    val passName = params?.optString("passphrase_credential_name")?.trim().orEmpty()
    if (passName.isEmpty()) return null
    val entry = repository.getByName(passName) ?: return null
    if (!sessionManager.hasActiveAuthorization(entry.name)) return null
    // 回收站 / 单条生物识别锁的条目不作导出口令来源（本路径弹不了验证窗，明确失败）。
    if (isVaultEntryTrashed(entry.metaJson)) return null
    if (isVaultEntryBiometricLocked(entry.metaJson)) return null
    return repository.decryptValue(entry)?.takeIf { it.isNotBlank() }
}

/** Build export content; null = invalid format/passphrase combination. */
internal fun buildVaultExportScript(
    format: String,
    expiresLabel: String,
    quads: List<VaultExporter.Quad>,
    passphrase: String?,
): String? = when (format) {
    "", "script" -> "# expires_at: $expiresLabel\n" + VaultExporter.toLoadCreds(quads)
    "encrypted" -> passphrase?.let { VaultExporter.exportWithGroups(it, quads) }
    else -> null
}

/** Encrypted exports default to a .json path so a plaintext suffix never mislabels a .vault payload. */
internal fun vaultExportDefaultRelativePath(format: String): String =
    if (format == "encrypted") "tmp/load-creds-export.vault.json" else "tmp/load-creds-export.sh"
