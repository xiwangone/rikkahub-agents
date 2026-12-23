package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.data.vault.CredentialImporter
import java.io.File

/** 文件里没有迁移包清单（不是迁移包，或清单损坏无法解析）。 */
class NotMigrationPackageException :
    IllegalStateException("Not a migration package: no readable migration manifest found")

/**
 * 清单版本与本机不兼容：[packageVersion] 为包里声明的版本，
 * [minSupportedVersion]..[maxSupportedVersion] 为本机支持的范围。
 */
class MigrationManifestVersionException(
    val packageVersion: Int,
    val minSupportedVersion: Int,
    val maxSupportedVersion: Int,
) : IllegalStateException(
    "Migration package manifest version $packageVersion is not supported " +
        "(supported: $minSupportedVersion..$maxSupportedVersion)",
)

/**
 * 迁移包导入结果（供 UI **如实**报告已暂存、待下次启动写回的范围）。
 * 写回尚未发生：凭证数是按最终选择过滤后的待应用数，不是已恢复数。
 */
data class MigrationImportResult(
    val credentialsImported: Int,
    /** 恢复阶段无法逐条比对（新库尚未安装），恒为 0；保留字段兼容既有 UI。 */
    val credentialsSkipped: Int,
    /** 同上：同名覆盖需在启动期写回时才知道，恢复阶段不预判。 */
    val credentialsOverwritten: List<String>,
    val providersRestored: Boolean,
    /** 清单里本机不认识、已忽略的项名。 */
    val unknownItems: List<String> = emptyList(),
    /** 实际暂存结果（数据库/文件/逻辑段/跳过数）。 */
    val outcome: RestoreOutcome? = null,
)

/** 迁移条目 → 凭证库导入条目（纯映射，便于单测）。 */
internal fun MigrationCredential.toParsedEntry(): CredentialImporter.ParsedEntry =
    CredentialImporter.ParsedEntry(
        name = name,
        value = value,
        description = description,
        group = group,
        publicKey = publicKey.orEmpty(),
        type = type,
        metaJson = metaJson.orEmpty(),
    )

/**
 * 导入迁移包（全量覆盖）：
 * ① 校验清单（不是迁移包 / 版本不兼容 → 直接失败，不半途改数据）；
 * ② 交给 `WebDavSync.restoreFromLocalFile`：覆盖前由恢复漏斗统一生成本机快照
 *    （失败即中止），会话库/设置/文件挂起，`migration/` 逻辑段也挂起；
 * ④ 下次启动安装新库、Room 打开后，由 `PendingLogicalApply` 用本机 Keystore 重新加密写回。
 *
 * 顺序有意如此：现在**不能**直接写库 —— 新库要等下次启动才安装，提前写入会被挂起的新库覆盖，
 * 这正是旧版「迁移包恢复后凭证全空」的根因。
 */
class MigrationImporter(
    private val webDavSync: WebDavSync,
    private val backupEncryptionManager: BackupEncryptionManager,
) {
    /** 只读 zip 条目名即可判断"是不是迁移包" —— 供 UI 在动手前给出准确提示。 */
    fun looksLikeMigrationPackage(file: File): Boolean =
        MigrationPackage.looksLikeMigrationPackage(listZipEntryNames(file))

    suspend fun import(
        config: WebDavConfig,
        file: File,
        password: String? = null,
    ): MigrationImportResult {
        val plainZip =
            try {
                backupEncryptionManager.maybeDecrypt(file, password = password)
            } catch (e: BackupCorruptException) {
                // 结构损坏与口令无关：直接失败，不要转成"需输口令"。
                throw e
            } catch (e: IllegalStateException) {
                throw BackupNeedsPasswordException(
                    message = e.message ?: "Backup is encrypted",
                    encFile = file,
                    cause = e,
                )
            } catch (e: IllegalArgumentException) {
                throw BackupNeedsPasswordException(
                    message = e.message ?: "Backup is encrypted",
                    encFile = file,
                    cause = e,
                )
            }
        try {
            // “文件不对”与“版本不兼容”分开报：前者没有可读清单，后者清单可读但版本超出本机支持范围。
            val jsonBudget = BackupJsonBudget()
            val manifestRaw =
                readTextEntry(
                    plainZip,
                    "${MigrationPackage.DIR}/${MigrationPackage.MANIFEST_NAME}",
                    jsonBudget,
                )
            if (manifestRaw.isNullOrBlank()) throw NotMigrationPackageException()
            val declaredVersion =
                runCatching { manifestJson.decodeFromString<MigrationManifest>(manifestRaw).version }.getOrNull()
            if (declaredVersion != null && declaredVersion !in 1..MigrationPackage.CURRENT_VERSION) {
                throw MigrationManifestVersionException(
                    packageVersion = declaredVersion,
                    minSupportedVersion = 1,
                    maxSupportedVersion = MigrationPackage.CURRENT_VERSION,
                )
            }
            val manifest =
                MigrationPackage.parseManifest(manifestRaw)
                    ?: throw NotMigrationPackageException()

            // 迁移 JSON 共用同一总预算，并在修改恢复目标前读完，超限包不应先覆盖用户数据。
            val credentials =
                readTextEntry(
                    plainZip,
                    "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
                    jsonBudget,
                )
                    ?.let { raw -> MigrationPackage.parseCredentials(raw) }
                    ?: emptyList()
            val providers =
                readTextEntry(
                    plainZip,
                    "${MigrationPackage.DIR}/${MigrationPackage.PROVIDERS_NAME}",
                    jsonBudget,
                ) != null

            // 覆盖恢复范围以清单为准。清单项全部不认识时终止并列出未知项，
            // 不把未知范围扩大成 DATABASE+SETTINGS；只有清单为空的旧包
            // （无 items 字段的早期形态）才用兼容默认值。
            val items =
                manifest.items.mapNotNull { name ->
                    runCatching { WebDavConfig.BackupItem.valueOf(name) }.getOrNull()
                }
            val unknownItems = manifest.items.filter { name ->
                runCatching { WebDavConfig.BackupItem.valueOf(name) }.getOrNull() == null
            }
            if (manifest.items.isNotEmpty() && items.isEmpty()) {
                throw IllegalStateException(
                    "Migration package declares no recognized items: ${unknownItems.joinToString()}",
                )
            }
            val scope =
                config.copy(
                    items =
                        items.ifEmpty {
                            listOf(WebDavConfig.BackupItem.DATABASE, WebDavConfig.BackupItem.SETTINGS)
                        },
                )
            val outcome = webDavSync.restoreFromLocalFile(plainZip, scope, password = password)

            // 待应用统计按最终选择过滤：未选凭证域时不报包内凭证数，
            // 未选提供商/设置时不报已恢复。真正的写回在下次启动。
            val selectedNames = scope.items.map { it.name }.toSet()
            val credentialsStaged = if (
                LogicalDomains.shouldRestoreEntry(
                    "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
                    selectedNames,
                )
            ) {
                credentials.size
            } else {
                0
            }
            val providersStaged = providers && LogicalDomains.shouldRestoreEntry(
                "${MigrationPackage.DIR}/${MigrationPackage.PROVIDERS_NAME}",
                selectedNames,
            )
            return MigrationImportResult(
                credentialsImported = credentialsStaged,
                credentialsSkipped = 0,
                credentialsOverwritten = emptyList(),
                providersRestored = providersStaged,
                unknownItems = unknownItems,
                outcome = outcome,
            )
        } finally {
            if (plainZip.absolutePath != file.absolutePath && plainZip.exists()) plainZip.delete()
        }
    }

    private companion object {
        /** 只读清单版本号：未知字段忽略，与导出侧的解析口径一致。 */
        val manifestJson = Json { ignoreUnknownKeys = true }
    }
}
