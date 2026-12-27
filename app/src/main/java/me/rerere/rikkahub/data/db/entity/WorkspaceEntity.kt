package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.Workspace
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceCapabilities
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshWorkspaceBackend
import java.io.File
import me.rerere.rikkahub.data.log.AppLog

@Entity(
    tableName = "workspaces",
    indices = [
        Index(value = ["root"], unique = true),
        Index(value = ["updated_at"]),
    ],
)
data class WorkspaceEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("name")
    val name: String,
    @ColumnInfo("root")
    val root: String,
    @ColumnInfo("shell_status")
    val shellStatus: String = WorkspaceShellStatus.DISABLED.name,
    @ColumnInfo("created_at")
    val createdAt: Long,
    @ColumnInfo("updated_at")
    val updatedAt: Long,
    @ColumnInfo("last_access_at")
    val lastAccessAt: Long? = null,
    // 工具审批的用户覆盖项 (toolName -> needsApproval)，未覆盖的工具沿用默认值
    @ColumnInfo("tool_approvals", defaultValue = "{}")
    val toolApprovals: String = "{}",
    @ColumnInfo("shell_compatibility_mode", defaultValue = "0")
    val shellCompatibilityMode: Boolean = false,
    // 工作区画像标签（JSON 数组；阶段 3 任务路由的匹配键，见规划文档）
    @ColumnInfo("tags", defaultValue = "[]")
    val tags: String = "[]",
    @ColumnInfo("type", defaultValue = "LOCAL")
    val type: String = WorkspaceType.LOCAL.name,
    // SSH 工作区的连接配置 (SshWorkspaceSettings 的 JSON)；凭据只存凭证库条目名，本地工作区为 null
    @ColumnInfo("ssh_config")
    val sshConfig: String? = null,
    // 挂载进 Rootfs 的共享存储目录 (WorkspaceStorageMount 列表的 JSON), 只对本地工作区生效
    @ColumnInfo("storage_mounts", defaultValue = "[]")
    val storageMounts: String = "[]",
) {
    fun isSsh(): Boolean = type == WorkspaceType.SSH.name

    /**
     * 模型用来指代这个工作区的标识：`name#id前8位`。
     *
     * 只用名称的话，工作区改名或删除后名称可被另一个工作区复用，历史消息里
     * 的旧调用与等待审批的调用会静默落到另一台机器上。label 把名称与 id
     * 前缀绑在一起：对不上就明确报错，不执行。
     */
    fun label(): String = "$name#${id.take(WORKSPACE_LABEL_ID_LENGTH)}"

    /** [requested] 是否为本工作区的 label（名称大小写不敏感，前缀须与 id 对上）。 */
    fun matchesLabel(requested: String): Boolean {
        val hashIndex = requested.lastIndexOf('#')
        if (hashIndex <= 0) return false
        val namePart = requested.substring(0, hashIndex)
        val prefixPart = requested.substring(hashIndex + 1)
        if (prefixPart.length != minOf(WORKSPACE_LABEL_ID_LENGTH, id.length)) return false
        return name.equals(namePart, ignoreCase = true) &&
            id.startsWith(prefixPart, ignoreCase = true)
    }

    fun capabilities(): WorkspaceCapabilities =
        runCatching { WorkspaceType.valueOf(type) }.getOrDefault(WorkspaceType.LOCAL).capabilities

    fun sshSettings(): SshWorkspaceSettings? = sshConfig?.let { config ->
        runCatching { JsonInstant.decodeFromString<SshWorkspaceSettings>(config) }.getOrNull()
    }

    /** 工作区文件目录在执行环境内的绝对路径, 不需要连接即可得到, 供界面展示；SSH 配置解析失败时返回 null（调用方显示占位），不回退根目录。 */
    fun workspaceDir(): String? =
        if (isSsh()) {
            sshSettings()?.let { SshWorkspaceBackend.layoutOf(it.remoteDir).workspaceDir }
        } else {
            WorkspaceManager.ROOTFS_WORKSPACE_DIR
        }

    fun storageMountList(): List<WorkspaceStorageMount> {
        if (storageMounts.isBlank()) return emptyList()
        return runCatching {
            JsonInstant.decodeFromString<List<WorkspaceStorageMount>>(storageMounts)
        }.getOrElse { e ->
            // 不静默吞：配置损坏时用户会看到"我配的挂载没了"，必须留痕才能定位
            AppLog.w("WorkspaceEntity", "storage_mounts decode failed, treating as empty: ${e.message}")
            emptyList()
        }
    }

    /** 叠加在全局挂载表之后的工作区自有挂载; 共享存储目录在 Rootfs 内挂到同一路径 */
    fun extraBindMounts(): List<WorkspaceBindMount> =
        if (!capabilities().rootfs) {
            emptyList()
        } else {
            storageMountList().map { mount ->
                WorkspaceBindMount(source = File(mount.path), target = mount.path, writable = mount.writable)
            }
        }

    fun supportsTerminal(): Boolean =
        capabilities().terminal && shellStatus != WorkspaceShellStatus.DISABLED.name
    fun toolApprovalOverrides(): Map<String, Boolean> = runCatching {
        JsonInstant.decodeFromString<Map<String, Boolean>>(toolApprovals)
    }.getOrDefault(emptyMap())

    fun workspaceTags(): List<String> = runCatching {
        JsonInstant.decodeFromString<List<String>>(tags)
    }.getOrDefault(emptyList())

    fun toWorkspace(): Workspace = Workspace(
        id = id,
        name = name,
        root = root,
        shellStatus = runCatching { WorkspaceShellStatus.valueOf(shellStatus) }
            .getOrDefault(WorkspaceShellStatus.DISABLED),
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastAccessAt = lastAccessAt,
    )
}

/** label 中 id 前缀的长度，见 [WorkspaceEntity.label]。 */
const val WORKSPACE_LABEL_ID_LENGTH = 8
