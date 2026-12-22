package me.rerere.rikkahub.ui.pages.extensions.skills

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.skills.SkillBatchCheckEntry
import me.rerere.rikkahub.skills.SkillBatchCheckOutcome
import me.rerere.rikkahub.skills.SkillBatchCheckSummary
import me.rerere.rikkahub.skills.SkillSourceStore
import me.rerere.rikkahub.skills.skillBatchCheckEntry
import me.rerere.rikkahub.skills.summarizeSkillBatchCheck

/**
 * Batch update-check progress/result for the list page dialog. [summary] is set
 * when the batch finishes; [noRemoteSkills] when there was nothing to check.
 */
data class SkillBatchCheckState(
    val running: Boolean = false,
    val currentIndex: Int = 0,
    val total: Int = 0,
    val currentName: String = "",
    val summary: SkillBatchCheckSummary? = null,
    val noRemoteSkills: Boolean = false,
)

/**
 * Checks every remote-origin skill one by one. Each check is the same read-only
 * comparison as the detail page (badge fields persist, files never overwrite);
 * a failure is recorded with its reason and the batch continues. [onSkillChecked]
 * runs after each skill so list badges update as results land.
 */
class SkillBatchCheckController(
    private val originStore: SkillSourceStore,
    private val skillNames: () -> List<String>,
    private val onSkillChecked: () -> Unit,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(SkillBatchCheckState())
    val state = _state.asStateFlow()

    fun checkAllUpdates() {
        if (_state.value.running) return
        scope.launch(Dispatchers.IO) {
            val remoteNames = skillNames().filter { originStore.readMeta(it).isRemote }
            if (remoteNames.isEmpty()) {
                _state.value = SkillBatchCheckState(noRemoteSkills = true)
                return@launch
            }
            val entries = mutableListOf<SkillBatchCheckEntry>()
            remoteNames.forEachIndexed { index, name ->
                _state.value = SkillBatchCheckState(
                    running = true,
                    currentIndex = index + 1,
                    total = remoteNames.size,
                    currentName = name,
                )
                val entry = runCatching {
                    skillBatchCheckEntry(name, originStore.checkUpdate(name))
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    SkillBatchCheckEntry(
                        skillName = name,
                        outcome = SkillBatchCheckOutcome.FAILED,
                        failureDetail = e.message ?: e.javaClass.simpleName,
                    )
                }
                entries += entry
                onSkillChecked()
            }
            _state.value = SkillBatchCheckState(summary = summarizeSkillBatchCheck(entries))
        }
    }

    /** Re-read origin records (badge state included) off the main thread. */
    fun refreshOriginsAsync() {
        scope.launch(Dispatchers.IO) { onSkillChecked() }
    }

    fun dismiss() {
        if (_state.value.running) return
        _state.value = SkillBatchCheckState()
    }
}
