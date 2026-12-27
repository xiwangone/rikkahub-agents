package me.rerere.rikkahub.data.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunDao
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.ConversationCompactionDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.FolderDAO
import me.rerere.rikkahub.data.db.dao.GenMediaDAO
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.ScheduledJobDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.dao.SshHostPlatformDao
import me.rerere.rikkahub.data.db.dao.TelegramChatDao
import me.rerere.rikkahub.data.db.dao.TranslationHistoryDao
import me.rerere.rikkahub.data.db.dao.VaultAuditLogDao
import me.rerere.rikkahub.data.db.dao.CompressedArchiveDao
import me.rerere.rikkahub.data.db.dao.VaultCredentialDao
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.ConversationCompactionEntity
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.FolderEntity
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity
import me.rerere.rikkahub.data.db.entity.CompressedArchiveEntity
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.db.dao.MediaCreationDAO
import me.rerere.rikkahub.data.db.entity.MediaCreationNodeEntity
import me.rerere.rikkahub.data.db.entity.MediaCreationRecordEntity
import me.rerere.rikkahub.data.db.entity.MediaCreationSessionEntity
import me.rerere.rikkahub.data.db.migrations.Migration_16_17
import me.rerere.rikkahub.data.db.migrations.Migration_20_21
import me.rerere.rikkahub.data.db.migrations.Migration_21_22
import me.rerere.rikkahub.data.db.migrations.Migration_22_23
import me.rerere.rikkahub.data.db.migrations.Migration_8_9
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity

@Database(
    entities = [
        ConversationEntity::class,
        ConversationCompactionEntity::class,
        MemoryEntity::class,
        GenMediaEntity::class,
        MessageNodeEntity::class,
        ManagedFileEntity::class,
        FavoriteEntity::class,
        ScheduledJobEntity::class,
        ScheduledJobRunEntity::class,
        SshHostEntity::class,
        TelegramChatEntity::class,
        WorkflowEntity::class,
        WorkflowRunEntity::class,
        AgentRun::class,
        WorkspaceEntity::class,
        FolderEntity::class,
        VaultCredentialEntity::class,
        VaultAuditLogEntity::class,
        CompressedArchiveEntity::class,
        TranslationHistoryEntity::class,
        MediaCreationSessionEntity::class,
        MediaCreationNodeEntity::class,
        MediaCreationRecordEntity::class,
    ],
    version = AppDatabase.VERSION,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 7, to = 8),
        AutoMigration(from = 8, to = 9, spec = Migration_8_9::class),
        AutoMigration(from = 9, to = 10),
        AutoMigration(from = 10, to = 11),
        AutoMigration(from = 12, to = 13),
        AutoMigration(from = 16, to = 17, spec = Migration_16_17::class),
        AutoMigration(from = 17, to = 18),
        AutoMigration(from = 18, to = 19),
        AutoMigration(from = 19, to = 20),
        AutoMigration(from = 20, to = 21, spec = Migration_20_21::class),
        AutoMigration(from = 21, to = 22, spec = Migration_21_22::class),
        AutoMigration(from = 22, to = 23, spec = Migration_22_23::class),
        // v25: 2.2.6 added conversation-level custom_system_prompt / mode_injection_ids
        // / lorebook_ids columns (all carry defaultValue, so a plain auto-migration suffices).
        AutoMigration(from = 24, to = 25),
        // v26: the 2.3.1 merge brings the workspaces table (WorkspaceEntity). Existing
        // existing users never had it, so Room auto-creates the table on this step.
        AutoMigration(from = 25, to = 26),
        // v27: 2.4.x added conversation folders (FolderEntity -> conversation_folder
        // table) plus a folder_id column on ConversationEntity (defaultValue ""). Both are pure
        // additions; numbered v24 externally, folded into this app's version space here.
        AutoMigration(from = 26, to = 27),
        // v28+v29+v30: 密钥库凭证表（VaultCredentialEntity -> vault_credentials）、
        // 密钥使用审计表（VaultAuditLogEntity -> vault_audit_log）与压缩历史归档
        // （CompressedArchiveEntity -> compressed_archives）。v28 已随 Release 2.45.5
        // 发布过（Vault MVP），真实设备存在 v28 数据库；v29 新增 vault_audit_log
        // （28→29 由手写 Migration_28_29 处理）；v30 新增 compressed_archives
        // （29→30 由手写 Migration_29_30 处理）。此处 27→32 一步自动迁移服务于仍
        // 停留在 v27 的用户（纯新增表/加列，Room 对比 27/32 schema 推断即可），三条路径
        // 并存，Room 按设备当前版本自动选择。
        // 注意：27→31 改为 27→32——version=32 后 31 不再是最终版本，AutoMigration 终点
        // 非最终版需要 31.json（从未导出），故一步到 32（tier 列纯新增可自动推断）。
        AutoMigration(from = 27, to = 32),
        // v32: 记忆分层——memoryentity 加 tier 列（手写 Migration_31_32 覆盖 v31→v32 路径）
        // v33: 子代理自选模型 + 上下文压缩归档（手写 Migration_32_33 覆盖）
        // v34: 密钥库 SSH 公钥字段（手写 Migration_33_34 覆盖；纯加列默认空串可自动迁移）
        AutoMigration(from = 33, to = 34),
        // v35: ssh_hosts fallback/jump 字段（手写 Migration_34_35 覆盖；纯加列默认空可自动迁移）
        AutoMigration(from = 34, to = 35),
        AutoMigration(from = 35, to = 36),
        // v37: 工作区 Shell 兼容模式（workspaces 表新增 shell_compatibility_mode，带默认值可自动迁移）
        AutoMigration(from = 36, to = 37),
        // v38: 密钥库凭据类型字段（vault_credentials 新增 type，带默认值可自动迁移；
        // 旧数据落在空串 = 未分类，下次保存/导入时按名称与结构自动补全）
        AutoMigration(from = 37, to = 38),
        AutoMigration(from = 38, to = 39),
        AutoMigration(from = 39, to = 40),
        // v41: 凭证明文元数据列（vault_credentials 新增 metaJson，带默认值可自动迁移；
        // 只放非敏感字段，键白名单见 CredentialMeta）
        AutoMigration(from = 40, to = 41),
        // v42: 审计归属维度（vault_audit_log 加 conversationId/modelId/assistantId/source 可空列，
        // 只记 id 不记内容；纯加列可自动迁移）
        AutoMigration(from = 41, to = 42),
        // v43: 审计聚合（加 count / lastTsMs 两列，供机械取用“去重 + 计次”；纯加列+默认值可自动迁移）
        AutoMigration(from = 42, to = 43),
        // v44: 工作区画像标签（workspaces 表新增 tags，JSON 数组带默认值 "[]" 可自动迁移）
        AutoMigration(from = 43, to = 44),
        // v47: 远程工作区（workspaces 表新增 type 带默认值 "LOCAL" 与可空的 ssh_config，
        // 纯加列可自动迁移；ssh_config 只存连接参数与凭证库条目名，不含凭据明文）
        AutoMigration(from = 46, to = 47),
        // v48: ssh_hosts 新增 platform（默认 "AUTO"）与 allow_host_key_rotation
        // （默认 0）两列，纯加列带默认值可自动迁移
        AutoMigration(from = 47, to = 48),
        // v49: workspaces 表新增 storage_mounts（挂载进 Rootfs 的共享存储目录，
        // WorkspaceStorageMount 列表的 JSON，默认 "[]"），纯加列带默认值可自动迁移
        AutoMigration(from = 48, to = 49),
        // v50: ssh_hosts 新增 certificate / vaultCertificateRef / proxyCommand
        // 三列（可空，无默认值），纯加列可自动迁移
        AutoMigration(from = 49, to = 50),
        // v51: message_node 补 (conversation_id, node_index) 复合唯一索引——同会话同
        // nodeIndex 至多一行，DAO 的 REPLACE 插入因此按节点去重（深挖-B1）
        // v51 手写 Migration_50_51（不用 AutoMigration）：存量可能已有重复行，
        // 先去重再建唯一索引；自动迁移没有建索引前的去重步骤，直接建索引会在
        // 重复行上失败、库打不开。
        // v52: ssh_hosts 新增 title（自定义显示标题）/ fallbackAddressesJson
        // （备用拨号地址）/ lastConnectedAtMs / lastConnectedAddress /
        // lastConnectionOk（最近一次连接尝试）五列，全部可空、纯加列可自动迁移
        AutoMigration(from = 51, to = 52),
        // v53: ssh_hosts 身份从用户可改的 name 换成稳定 id（id 作主键、name 唯一
        // 索引）。主键变更 + 存量行逐行生成 id，自动迁移推断不了，
        // 由手写 Migration_52_53 重建表完成。
        // v54: conversationentity adds preview (last-message summary for list
        // rows), non-null with an empty default; pure column addition, and
        // existing rows are not backfilled -- the next save fills it in.
        AutoMigration(from = 53, to = 54),
        // v55: conversationentity adds is_archived (non-null with default 0) for conversation archiving.
        AutoMigration(from = 54, to = 55),
        // v56: workspaces adds sandbox_config / sandbox_id (both nullable, no
        // default) for sandbox workspaces; pure column addition, existing rows
        // keep null and need no data migration.
        AutoMigration(from = 55, to = 56),
    ]
)
@TypeConverters(TokenUsageConverter::class)
abstract class AppDatabase : RoomDatabase() {
    companion object { const val VERSION = 56 }
    abstract fun conversationDao(): ConversationDAO

    abstract fun conversationCompactionDao(): ConversationCompactionDAO

    abstract fun memoryDao(): MemoryDAO

    abstract fun genMediaDao(): GenMediaDAO

    abstract fun messageNodeDao(): MessageNodeDAO

    abstract fun managedFileDao(): ManagedFileDAO

    abstract fun favoriteDao(): FavoriteDAO

    abstract fun scheduledJobDao(): ScheduledJobDao

    abstract fun scheduledJobRunDao(): ScheduledJobRunDao

    abstract fun sshHostDao(): SshHostDao

    abstract fun sshHostPlatformDao(): SshHostPlatformDao

    abstract fun telegramChatDao(): TelegramChatDao

    abstract fun workflowDao(): WorkflowDao

    abstract fun workflowRunDao(): WorkflowRunDao

    abstract fun agentRunDao(): AgentRunDao

    abstract fun workspaceDao(): WorkspaceDAO

    abstract fun folderDao(): FolderDAO

    abstract fun vaultCredentialDao(): VaultCredentialDao

    abstract fun vaultAuditLogDao(): VaultAuditLogDao

    abstract fun compressedArchiveDao(): CompressedArchiveDao

    abstract fun translationHistoryDao(): TranslationHistoryDao

    abstract fun mediaCreationDao(): MediaCreationDAO
}

object TokenUsageConverter {
    @TypeConverter
    fun fromTokenUsage(usage: TokenUsage?): String {
        return JsonInstant.encodeToString(usage)
    }

    @TypeConverter
    fun toTokenUsage(usage: String): TokenUsage? {
        // One corrupt cell must not throw inside Room's cursor mapping and kill every
        // query touching this column — treat it as "no usage recorded".
        return runCatching { JsonInstant.decodeFromString<TokenUsage?>(usage) }
            .onFailure { me.rerere.rikkahub.data.log.AppLog.w("TokenUsageConverter", "Failed to decode TokenUsage column", it) }
            .getOrNull()
    }
}
