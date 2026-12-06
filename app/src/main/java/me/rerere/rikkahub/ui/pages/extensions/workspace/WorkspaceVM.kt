package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository

/** 删除失败的待提示记录：带时间戳，同一工作区连续两次删除失败也能各弹一次提示。 */
data class WorkspaceDeleteFailure(val workspaceName: String, val atMillis: Long)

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

    fun rename(
        workspace: WorkspaceEntity,
        name: String,
    ) {
        viewModelScope.launch {
            runCatching { repository.rename(workspace.id, name) }
        }
    }

    fun delete(workspace: WorkspaceEntity) {
        viewModelScope.launch {
            terminalSessionManager.closeWorkspace(workspace.root)
            val deleted = repository.delete(workspace.id)
            if (!deleted) {
                _deleteFailure.value = WorkspaceDeleteFailure(workspace.name, System.currentTimeMillis())
            }
        }
    }
}
