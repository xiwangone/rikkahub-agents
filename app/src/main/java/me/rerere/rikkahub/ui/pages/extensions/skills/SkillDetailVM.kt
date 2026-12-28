package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.duplicateSkill
import me.rerere.rikkahub.data.files.renameSkill
import me.rerere.rikkahub.data.ai.tools.registry.ToolIndex
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.readBoundedSkillText
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.ai.completion.localToolOptionForRegisteredVia
import me.rerere.rikkahub.ui.components.setting.SkillMdValidation
import me.rerere.rikkahub.ui.components.setting.validateSkillMd
import me.rerere.rikkahub.skills.SkillOriginMeta
import me.rerere.rikkahub.skills.SkillOriginType
import me.rerere.rikkahub.skills.SkillSourceStore
import me.rerere.rikkahub.skills.recordDerived
import me.rerere.rikkahub.skills.unbindRemoteSource
import me.rerere.rikkahub.skills.SkillExportResult
import me.rerere.rikkahub.skills.SkillExporter
import me.rerere.rikkahub.skills.SkillUpdateCheck
import me.rerere.rikkahub.skills.js.SkillSecretInputProblem
import me.rerere.rikkahub.skills.js.SkillSecretsStore
import me.rerere.rikkahub.skills.js.ambiguousLegacyBodiesForSkill
import me.rerere.rikkahub.skills.js.validateSkillSecretInput
import java.io.File
import java.io.OutputStream

data class SkillFile(
    val file: File,
    val relativePath: String,
)

sealed class SkillFileNode {
    data class FileNode(
        val skillFile: SkillFile,
    ) : SkillFileNode()

    data class DirNode(
        val name: String,
        val relativePath: String,
        val children: List<SkillFileNode>,
    ) : SkillFileNode()
}

class SkillDetailVM(
    private val context: Context,
    private val skillManager: SkillManager,
    private val settingsStore: SettingsStore,
    private val secretsStore: SkillSecretsStore,
) : ViewModel() {
    private val _tree = MutableStateFlow<List<SkillFileNode>>(emptyList())
    val tree = _tree.asStateFlow()
    private val _readOnly = MutableStateFlow(false)
    val readOnly = _readOnly.asStateFlow()

    private val originStore = SkillSourceStore(skillManager)

    private val _origin = MutableStateFlow(SkillOriginMeta())
    val origin = _origin.asStateFlow()

    private val _localModified = MutableStateFlow(false)
    val localModified = _localModified.asStateFlow()

    private val _hasBackup = MutableStateFlow(false)
    val hasBackup = _hasBackup.asStateFlow()

    private val _declaredTools = MutableStateFlow<List<String>>(emptyList())
    val declaredTools = _declaredTools.asStateFlow()

    /** Tool names enabled for the current assistant, for declared-tool state labels. */
    private val _enabledToolNames = MutableStateFlow<Set<String>>(emptySet())
    val enabledToolNames = _enabledToolNames.asStateFlow()

    private val _checkingUpdate = MutableStateFlow(false)
    val checkingUpdate = _checkingUpdate.asStateFlow()

    private val _updateCheck = MutableStateFlow<SkillUpdateCheck?>(null)
    val updateCheck = _updateCheck.asStateFlow()

    /** For a DERIVED skill: its source skill currently carries an update badge. */
    private val _derivedSourceHasUpdate = MutableStateFlow(false)
    val derivedSourceHasUpdate = _derivedSourceHasUpdate.asStateFlow()

    /** For a DERIVED skill: the named source skill is no longer installed. */
    private val _derivedSourceMissing = MutableStateFlow(false)
    val derivedSourceMissing = _derivedSourceMissing.asStateFlow()

    /** JS secret names bound to this skill; values are never exposed to the UI. */
    private val _secretNames = MutableStateFlow<List<String>>(emptyList())
    val secretNames = _secretNames.asStateFlow()

    /**
     * Legacy secret records that may belong to this skill but cannot be
     * attributed safely; they read as absent until re-bound, so the detail
     * page warns with this count next to the add-secret entry.
     */
    private val _ambiguousSecretCount = MutableStateFlow(0)
    val ambiguousSecretCount = _ambiguousSecretCount.asStateFlow()

    private var skillName = ""

    fun init(name: String) {
        if (skillName == name) return
        skillName = name
        _readOnly.value = skillManager.isBuiltinSkillName(name)
        loadFiles()
        refreshSecrets()
        refreshOrigin(autoCheck = true)
    }

    fun refreshSecrets() {
        viewModelScope.launch(Dispatchers.IO) {
            _secretNames.value = secretsStore.listForSkill(skillName)
            _ambiguousSecretCount.value = ambiguousLegacyBodiesForSkill(
                secretsStore.ambiguousLegacyEntries(),
                skillName,
            ).size
        }
    }

    /**
     * Add or replace one JS secret. The value goes straight into encrypted
     * storage; the callback only reports the validation/storage outcome.
     */
    fun saveSecret(
        name: String,
        value: String,
        isNew: Boolean,
        onResult: (SkillSecretInputProblem, Boolean) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val problem = validateSkillSecretInput(
                name = name,
                value = value,
                existingNames = secretsStore.listForSkill(skillName),
                isNew = isNew,
            )
            var stored = false
            if (problem == SkillSecretInputProblem.OK) {
                stored = runCatching {
                    secretsStore.set(skillName, name.trim(), value)
                }.isSuccess
                if (stored) refreshSecrets()
            }
            withContext(Dispatchers.Main) { onResult(problem, stored) }
        }
    }

    fun removeSecret(name: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val removed = runCatching { secretsStore.remove(skillName, name) }.isSuccess
            if (removed) refreshSecrets()
            withContext(Dispatchers.Main) { onResult(removed) }
        }
    }

    /**
     * Write this skill as a zip to [out] (a user-picked document stream).
     * Internal state and JS secrets are excluded by [SkillExporter]; the
     * result carries the excluded hidden paths so the success message can
     * name their count instead of dropping them silently. Null on failure.
     */
    fun exportSkill(out: OutputStream, onResult: (SkillExportResult?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = skillManager.getSkillDir(skillName)
            val result = dir?.let {
                SkillExporter.exportSkillZip(it, skillName, out).getOrNull()
            }
            runCatching { out.close() }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    fun refreshOrigin(autoCheck: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            val meta = originStore.readMeta(skillName)
            _origin.value = meta
            _localModified.value = originStore.isLocallyModified(skillName, meta)
            _hasBackup.value = originStore.hasBackup(skillName)
            _declaredTools.value = originStore.declaredTools(skillName)
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.assistants.firstOrNull { it.id == settings.assistantId }
                ?: settings.assistants.firstOrNull()
            _enabledToolNames.value = assistant?.let { enabledToolNamesFor(it) } ?: emptySet()
            val derivedSource = originStore.derivedSourceMeta(meta)
            _derivedSourceHasUpdate.value = derivedSource?.hasUpdateBadge == true
            _derivedSourceMissing.value = meta.type == SkillOriginType.DERIVED &&
                (meta.derivedFromName != null || meta.derivedFromId != null) &&
                derivedSource == null
            if (autoCheck && meta.isRemote && meta.autoUpdate) {
                checkUpdate()
            }
        }
    }

    fun checkUpdate() {
        if (_checkingUpdate.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _checkingUpdate.value = true
            try {
                _updateCheck.value = originStore.checkUpdate(skillName)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: java.io.IOException) {
                // A failed check must surface as a failure state, not vanish into
                // the finally block leaving the previous preview on screen.
                _updateCheck.value = SkillUpdateCheck.Failed(
                    "check_failed",
                    e.message ?: "update check failed",
                )
            } catch (e: IllegalStateException) {
                _updateCheck.value = SkillUpdateCheck.Failed(
                    "check_failed",
                    e.message ?: "update check failed",
                )
            } finally {
                _checkingUpdate.value = false
                // The check persisted badge fields; re-read so the card reflects them.
                refreshOrigin()
            }
        }
    }

    fun dismissUpdateCheck() {
        _updateCheck.value = null
    }

    fun applyUpdate(onResult: (Boolean) -> Unit) {
        val available = _updateCheck.value as? SkillUpdateCheck.Available ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val ok = originStore.applyUpdate(skillName, available)
            if (ok) _updateCheck.value = null
            loadFiles()
            refreshOrigin()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    fun rollback(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = originStore.rollback(skillName)
            loadFiles()
            refreshOrigin()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    fun bindSource(url: String, onResult: (Boolean) -> Unit) {
        // Re-binding invalidates any preview fetched from the previous source.
        _updateCheck.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val ok = originStore.bindRemoteSource(skillName, url.trim(), "user")
            refreshOrigin()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    fun unbindSource(onResult: (Boolean) -> Unit) {
        // Unbinding invalidates any preview fetched from the removed source.
        _updateCheck.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val ok = originStore.unbindRemoteSource(skillName, "user")
            refreshOrigin()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    fun markLocalCreated(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = originStore.markLocalCreated(skillName, "user")
            refreshOrigin()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    fun setAutoUpdate(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            originStore.setAutoUpdate(skillName, enabled)
            refreshOrigin()
        }
    }

    fun loadFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = skillManager.getSkillDir(skillName) ?: return@launch
            _tree.value = buildTree(dir, dir)
        }
    }

    private fun buildTree(
        root: File,
        dir: File,
    ): List<SkillFileNode> {
        val items = dir.listFiles()?.toList() ?: return emptyList()
        val files =
            items
                // 隐藏内部哨兵文件（.seeded / .core-bundled-hash / .user-overridden），
                // 用户可见/可误删它们会破坏种入与覆盖安装保护逻辑
                .filter { it.isFile && !it.name.startsWith(".") }
                .sortedWith(compareBy({ it.name != "SKILL.md" }, { it.name }))
                .map { f -> SkillFileNode.FileNode(SkillFile(f, f.relativeTo(root).path)) }
        val dirs =
            items
                .filter { it.isDirectory }
                .sortedBy { it.name }
                .map { d -> SkillFileNode.DirNode(d.name, d.relativeTo(root).path, buildTree(root, d)) }
        return dirs + files
    }

    suspend fun readFile(skillFile: SkillFile): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                readBoundedSkillText(skillFile.file, SkillManager.MAX_SKILL_FILE_BYTES)
                    ?: error("Skill file exceeds the ${SkillManager.MAX_SKILL_FILE_BYTES / 1024} KiB limit")
            }
        }

    // Returns null on success, error message on failure
    fun saveFile(
        relativePath: String,
        content: String,
        onResult: (String?) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_readOnly.value) {
                withContext(Dispatchers.Main) { onResult(context.getString(R.string.skill_detail_builtin_read_only)) }
                return@launch
            }
            if (content.toByteArray(Charsets.UTF_8).size > SkillManager.MAX_SKILL_FILE_BYTES) {
                withContext(Dispatchers.Main) {
                    onResult(
                        context.getString(
                            R.string.skill_detail_file_too_large,
                            (SkillManager.MAX_SKILL_FILE_BYTES / 1024).toInt(),
                        )
                    )
                }
                return@launch
            }
            if (relativePath == "SKILL.md") {
                val errorRes = when (validateSkillMd(content, skillName)) {
                    SkillMdValidation.OK -> null
                    SkillMdValidation.NAME_MISMATCH -> R.string.skill_detail_name_immutable
                    SkillMdValidation.DESCRIPTION_MISSING -> R.string.skill_detail_description_required
                    SkillMdValidation.FRONTMATTER_INVALID -> R.string.skill_detail_frontmatter_invalid
                }
                if (errorRes != null) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(errorRes, skillName))
                    }
                    return@launch
                }
            }
            val success = skillManager.saveSkillFile(skillName, relativePath, content)
            if (success) originStore.touchEditor(skillName, "user")
            loadFiles()
            refreshOrigin()
            withContext(Dispatchers.Main) {
                onResult(if (success) null else context.getString(R.string.skill_detail_save_failed))
            }
        }
    }

    /** Rename this skill; the callback receives the trimmed new name on success. */
    fun renameSkill(
        newName: String,
        onResult: (me.rerere.rikkahub.skills.SkillRenameResult, String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = if (_readOnly.value) {
                me.rerere.rikkahub.skills.SkillRenameResult.Failed
            } else {
                skillManager.renameSkill(skillName, newName)
            }
            withContext(Dispatchers.Main) { onResult(result, newName.trim()) }
        }
    }

    /**
     * Copy this skill (builtins included) under [newName] and record it as
     * derived from the source. JS secrets are not copied. When the origin
     * record cannot be written the copy is removed again, so a half-recorded
     * copy never lingers as an unknown-origin skill.
     */
    fun duplicateSkill(
        newName: String,
        onResult: (me.rerere.rikkahub.skills.SkillRenameResult, String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val targetName = newName.trim()
            var result = skillManager.duplicateSkill(skillName, targetName)
            if (result is me.rerere.rikkahub.skills.SkillRenameResult.Success &&
                !originStore.recordDerived(targetName, skillName, "user")
            ) {
                skillManager.deleteSkill(targetName)
                result = me.rerere.rikkahub.skills.SkillRenameResult.Failed
            }
            withContext(Dispatchers.Main) { onResult(result, targetName) }
        }
    }

    /** Suggested free name for the copy dialog, e.g. "<name>-copy". */
    fun suggestedCopyName(): String =
        me.rerere.rikkahub.skills.suggestedCopyName(
            skillName,
            skillManager.listSkills().map { it.name },
        )

    fun deleteFile(
        skillFile: SkillFile,
        onResult: (Boolean) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_readOnly.value) {
                withContext(Dispatchers.Main) { onResult(false) }
                return@launch
            }
            val success = skillManager.deleteSkillFile(skillName, skillFile.relativePath)
            if (success) loadFiles()
            withContext(Dispatchers.Main) { onResult(success) }
        }
    }
}

/**
 * Tool names the assistant can actually call, mirroring the @-menu enablement
 * rules: LocalToolOption-backed tools follow the assistant switches, memory
 * and web search follow their toggles, workspace/skill tools follow the
 * workspace binding and enabled skills.
 */
internal fun enabledToolNamesFor(assistant: Assistant): Set<String> =
    ToolIndex.entries.asSequence()
        .filter { entry ->
            val option = localToolOptionForRegisteredVia(entry.registeredVia)
            when {
                option != null -> option in assistant.localTools
                entry.registeredVia.startsWith("ChatToolFactory.memoryToolsIfEnabled") ->
                    assistant.enableMemory
                entry.registeredVia.startsWith("ChatToolFactory.createSearchTools") ->
                    assistant.enableWebSearch
                entry.registeredVia.startsWith("ChatToolFactory.workspaceAndSkillTools") ->
                    assistant.workspaceId != null || assistant.enabledSkills.isNotEmpty()
                else -> false
            }
        }
        .map { it.toolName }
        .toSet()
