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
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.readBoundedSkillText
import java.io.File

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
) : ViewModel() {
    private val _tree = MutableStateFlow<List<SkillFileNode>>(emptyList())
    val tree = _tree.asStateFlow()
    private val _readOnly = MutableStateFlow(false)
    val readOnly = _readOnly.asStateFlow()

    private var skillName = ""

    fun init(name: String) {
        if (skillName == name) return
        skillName = name
        _readOnly.value = skillManager.isBuiltinSkillName(name)
        loadFiles()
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
            if (relativePath == "SKILL.md") {
                val name = SkillFrontmatterParser.parse(content)["name"]
                if (name != skillName) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(R.string.skill_detail_name_immutable, skillName))
                    }
                    return@launch
                }
            }
            val success = skillManager.saveSkillFile(skillName, relativePath, content)
            loadFiles()
            withContext(Dispatchers.Main) {
                onResult(if (success) null else context.getString(R.string.skill_detail_save_failed))
            }
        }
    }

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
