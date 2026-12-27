package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.repository.MemoryImportPlan
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "AssistantDetailVM"

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    val mcpServerConfigs =
        settingsStore
            .settingsFlow
            .map { settings ->
                settings.mcpServers
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = settingsStore.settingsFlow.value.mcpServers,
            )

    val assistant: StateFlow<Assistant> =
        settingsStore
            .settingsFlow
            .map { settings ->
                settings.assistants.find { it.id == assistantId } ?: Assistant(id = assistantId)
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue =
                    settingsStore.settingsFlow.value.assistants.find { it.id == assistantId }
                        ?: Assistant(id = assistantId),
            )

    val memories =
        assistant
            .flatMapLatest { currentAssistant ->
                if (currentAssistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemoriesFlow()
                } else {
                    memoryRepository.getMemoriesOfAssistantFlow(assistantId.toString())
                }
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = emptyList(),
            )

    val providers =
        settingsStore
            .settingsFlow
            .map { settings ->
                settings.providers
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = settingsStore.settingsFlow.value.providers,
            )

    val tags =
        settingsStore
            .settingsFlow
            .map { settings ->
                settings.assistantTags
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = settingsStore.settingsFlow.value.assistantTags,
            )

    val workspaces: StateFlow<List<WorkspaceEntity>> =
        workspaceRepository
            .listFlow()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = emptyList(),
            )

    fun updateTags(
        tagIds: List<Uuid>,
        tags: List<Tag>,
    ) {
        viewModelScope.launch {
            settingsStore.update { current ->
                val validTagIds = tags.map { it.id }.toSet()
                val updatedAssistants =
                    current.assistants.map { existing ->
                        val updated =
                            if (existing.id == assistantId) {
                                existing.copy(tags = tagIds.toList())
                            } else {
                                existing
                            }
                        val validTags = updated.tags.filter { it in validTagIds }
                        if (validTags == updated.tags) updated else updated.copy(tags = validTags)
                    }
                val usedTagIds = updatedAssistants.flatMap { it.tags }.toSet()
                current.copy(
                    assistants = updatedAssistants,
                    assistantTags = tags.filter { it.id in usedTagIds },
                )
            }
            AppLog.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
        }
    }

    fun cleanupUnusedTags() {
        viewModelScope.launch {
            settingsStore.update { current ->
                val validTagIds = current.assistantTags.map { it.id }.toSet()
                val cleanedAssistants =
                    current.assistants.map { assistant ->
                        val validTags = assistant.tags.filter { it in validTagIds }
                        if (validTags == assistant.tags) assistant else assistant.copy(tags = validTags)
                    }
                val usedTagIds = cleanedAssistants.flatMap { it.tags }.toSet()
                val cleanedTags = current.assistantTags.filter { it.id in usedTagIds }

                if (cleanedAssistants == current.assistants && cleanedTags == current.assistantTags) {
                    current
                } else {
                    current.copy(assistants = cleanedAssistants, assistantTags = cleanedTags)
                }
            }
        }
    }

    fun update(assistant: Assistant) {
        viewModelScope.launch {
            settingsStore.update { current ->
                current.copy(
                    assistants = current.assistants.map {
                        if (it.id == assistant.id) {
                            checkAvatarDelete(old = it, new = assistant) // 删除旧头像
                            checkBackgroundDelete(old = it, new = assistant) // 删除旧背景
                            assistant
                        } else it
                    },
                )
            }
        }
    }

    /**
     * Atomic transform-based update for the active assistant. Use this for any rapid
     * mutator (per-tool toggles, per-skill toggles, per-MCP toggles) where two taps in
     * quick succession would otherwise both snapshot the SAME stale Assistant from
     * `assistant.value` — last writer winning would silently drop the earlier toggle.
     *
     * The transform runs INSIDE [SettingsStore.update]'s mutex so concurrent calls
     * serialise; each transform sees the result of the previous one. Avatar / background
     * cleanup runs against the genuinely-prior assistant (read inside the lock).
     */
    fun updateAssistant(transform: (Assistant) -> Assistant) {
        viewModelScope.launch {
            settingsStore.update { current ->
                val prior =
                    current.assistants.firstOrNull { it.id == assistantId }
                        ?: return@update current
                val next = transform(prior)
                checkAvatarDelete(old = prior, new = next)
                checkBackgroundDelete(old = prior, new = next)
                current.copy(
                    assistants =
                        current.assistants.map {
                            if (it.id == assistantId) next else it
                        },
                )
            }
        }
    }

    /**
     * One-shot import of another assistant's tool configuration into this assistant.
     * Source is read inside the settings mutex so the copy is consistent. After the
     * import the two assistants are fully independent (no live sync).
     */
    fun importToolConfigFrom(
        sourceId: String,
        includeMcp: Boolean,
        includeSkills: Boolean,
        includeWebSearch: Boolean,
    ) {
        viewModelScope.launch {
            val sourceUuid = runCatching { Uuid.parse(sourceId) }.getOrNull() ?: return@launch
            settingsStore.update { current ->
                val source =
                    current.assistants.firstOrNull { it.id == sourceUuid }
                        ?: return@update current
                val target =
                    current.assistants.firstOrNull { it.id == assistantId }
                        ?: return@update current
                val next =
                    target.copy(
                        localTools = source.localTools,
                        // 工具详略/范围同属「工具配置」：此前漏复制，导入后名单不会跟过来
                        extraColdTools = source.extraColdTools,
                        onlyTools = source.onlyTools,
                        toolOutputCompactTools = source.toolOutputCompactTools,
                        toolOutputDigestTools = source.toolOutputDigestTools,
                        toolOutputDigestKeywords = source.toolOutputDigestKeywords,
                        mcpServers = if (includeMcp) source.mcpServers else target.mcpServers,
                        enabledSkills = if (includeSkills) source.enabledSkills else target.enabledSkills,
                        enableWebSearch = if (includeWebSearch) source.enableWebSearch else target.enableWebSearch,
                    )
                current.copy(
                    assistants =
                        current.assistants.map {
                            if (it.id == assistantId) next else it
                        },
                )
            }
        }
    }

    fun addMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            val memoryAssistantId = memoryScopeId()
            memoryRepository.addMemory(
                assistantId = memoryAssistantId,
                content = memory.content,
                tier = memory.tier,
            )
        }
    }

    fun updateMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            val memoryAssistantId = memoryScopeId()
            runCatching {
                memoryRepository.updateContent(
                    assistantId = memoryAssistantId,
                    id = memory.id,
                    content = memory.content,
                    tier = memory.tier,
                )
            }.onFailure {
                if (it is CancellationException) throw it
                // The record may have been deleted (e.g. by the memory tool) between opening
                // the editor and saving; don't crash the VM scope, the update is moot.
                AppLog.e(TAG, "Failed to update memory #${memory.id}", it)
            }
        }
    }

    fun deleteMemory(memory: AssistantMemory) {
        viewModelScope.launch {
            val memoryAssistantId = memoryScopeId()
            runCatching {
                memoryRepository.deleteMemory(memoryAssistantId, memory.id)
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "Failed to delete memory #${memory.id}", it)
            }
        }
    }

    /** 当前记忆库 scope：开启全局记忆时读写全局库，否则读写本助手库。 */
    private fun memoryScopeId(): String =
        if (assistant.value.useGlobalMemory) {
            MemoryRepository.GLOBAL_MEMORY_ID
        } else {
            assistantId.toString()
        }

    /** 导出当前记忆库为明文 JSON；失败回调 null，调用方明示。 */
    fun exportMemories(onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val text = runCatching { memoryRepository.exportMemoriesJson(memoryScopeId()) }
                .onFailure {
                    if (it is CancellationException) throw it
                    AppLog.e(TAG, "Failed to export memories", it)
                }
                .getOrNull()
            onResult(text)
        }
    }

    /** 解析导入文件生成合并计划供预览确认；文件损坏回调 null。 */
    fun previewMemoryImport(jsonText: String, onResult: (MemoryImportPlan?) -> Unit) {
        viewModelScope.launch {
            val plan = runCatching { memoryRepository.planMemoryImport(memoryScopeId(), jsonText) }
                .onFailure {
                    if (it is CancellationException) throw it
                    AppLog.e(TAG, "Failed to preview memory import", it)
                }
                .getOrNull()
                ?.getOrNull()
            onResult(plan)
        }
    }

    /** 落库已确认的导入计划，回调实际新增条数；失败回调 null。 */
    fun applyMemoryImport(plan: MemoryImportPlan, onResult: (Int?) -> Unit) {
        viewModelScope.launch {
            val added = runCatching { memoryRepository.applyMemoryImport(memoryScopeId(), plan) }
                .onFailure {
                    if (it is CancellationException) throw it
                    AppLog.e(TAG, "Failed to apply memory import", it)
                }
                .getOrNull()
            onResult(added)
        }
    }

    fun checkAvatarDelete(
        old: Assistant,
        new: Assistant,
    ) {
        if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
            filesManager.deleteChatFiles(listOf(old.avatar.url.toUri()))
        }
    }

    @Suppress("TooGenericExceptionCaught") // URI conversion and file-provider cleanup expose AndroidX/runtime failures; cleanup must remain best-effort.
    fun checkBackgroundDelete(
        old: Assistant,
        new: Assistant,
    ) {
        val oldBackground = old.background
        val newBackground = new.background

        if (oldBackground != null && oldBackground != newBackground) {
            try {
                val oldUri = oldBackground.toUri()
                if (oldUri.scheme == "content" || oldUri.scheme == "file") {
                    filesManager.deleteChatFiles(listOf(oldUri))
                }
            } catch (e: RuntimeException) {
                AppLog.w(TAG, "Failed to delete background file: $oldBackground", e)
            }
        }
    }
}
