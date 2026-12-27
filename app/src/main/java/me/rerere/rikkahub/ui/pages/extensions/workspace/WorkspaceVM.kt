package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.SandboxTerminationException
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.sandbox.SandboxConfig

/**
 * 删除失败的待提示记录：带时间戳，同一工作区连续两次删除失败也能各弹一次提示。
 * [canForceDelete] 为真表示沙箱会话终止失败、记录已保留，UI 给「仍然删除」入口。
 */
data class WorkspaceDeleteFailure(
    val workspaceName: String,
    val atMillis: Long,
    val workspaceId: String? = null,
    val canForceDelete: Boolean = false,
)

class WorkspaceVM(
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
) : ViewModel() {
    val workspaces =
        repository
            .listFlow()
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    private val _deleteFailure = MutableStateFlow<WorkspaceDeleteFailure?>(null)

    /** 最近一次删除失败（null = 无待提示失败），页面弹提示后清零。 */
    val deleteFailure = _deleteFailure.asStateFlow()

    fun dismissDeleteFailure() {
        _deleteFailure.value = null
    }

    fun create(name: String) {
        viewModelScope.launch {
            runCatching { repository.create(name) }
        }
    }

    fun createSandbox(name: String, sourceWorkspaceId: String, config: SandboxConfig) {
        viewModelScope.launch {
            runCatching {
                repository.createSandboxSelfHosted(name, sourceWorkspaceId, config)
            }
                .onFailure { failure ->
                    _createFailure.value = failure.message ?: failure.toString()
                }
        }
    }

    /** 创建外部云沙箱（E2B / 千问 / 自定义）：失败明示，不静默吞掉。 */
    fun createCloudSandbox(name: String, config: SandboxConfig) {
        viewModelScope.launch {
            runCatching { repository.createSandboxCloud(name, config) }
                .onFailure { failure ->
                    _createFailure.value = failure.message ?: failure.toString()
                }
        }
    }

    private val _createFailure = MutableStateFlow<String?>(null)

    /** 最近一次创建沙箱失败原因（null = 无待提示失败），页面弹提示后清零。 */
    val createFailure = _createFailure.asStateFlow()

    fun dismissCreateFailure() {
        _createFailure.value = null
    }

    private val _credentialNames = MutableStateFlow<List<String>>(emptyList())

    /** 凭证库条目名（只回名字），供创建云沙箱时选择 apiKeyRef，不手填明文 key。 */
    val credentialNames = _credentialNames.asStateFlow()

    fun refreshCredentialNames() {
        viewModelScope.launch {
            _credentialNames.value = runCatching { repository.sandboxCredentialNames() }
                .getOrDefault(emptyList())
        }
    }

    fun rename(
        workspace: WorkspaceEntity,
        name: String,
    ) {
        viewModelScope.launch {
            runCatching { repository.rename(workspace.id, name) }
        }
    }

    fun delete(workspace: WorkspaceEntity, force: Boolean = false) {
        viewModelScope.launch {
            terminalSessionManager.closeWorkspace(workspace.root)
            // 沙箱会话终止失败会抛错明示（记录保留）：UI 给「仍然删除」入口，
            // force 删除时服务侧可能残留会话继续计费，文案已明示。
            val result = runCatching { repository.delete(workspace.id, force = force) }
            val deleted = result.getOrDefault(false)
            if (!deleted) {
                _deleteFailure.value = WorkspaceDeleteFailure(
                    workspaceName = workspace.name,
                    atMillis = System.currentTimeMillis(),
                    workspaceId = workspace.id,
                    canForceDelete = result.exceptionOrNull() is SandboxTerminationException,
                )
            }
        }
    }
}
