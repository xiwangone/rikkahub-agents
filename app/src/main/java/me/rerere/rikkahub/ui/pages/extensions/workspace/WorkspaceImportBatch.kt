package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream

/** 待导入的一个文件：[openStream] 延迟到轮到它时才打开，避免一次持有全部流。 */
class WorkspaceImportSource(
    val name: String,
    val openStream: () -> InputStream?,
)

/** 批量导入中单个文件的失败原因，汇总后逐行展示。 */
data class WorkspaceImportFailure(
    val name: String,
    val reason: String,
)

/** 批量导入结果：成功数、失败明细，以及是否被用户取消（已导入的文件保留）。 */
data class WorkspaceImportOutcome(
    val imported: Int,
    val failures: List<WorkspaceImportFailure>,
    val cancelled: Boolean = false,
)

/** 批量导入进度：[done] 为已处理数，[currentName] 为正在处理的文件名。 */
data class WorkspaceImportProgress(
    val done: Int,
    val total: Int,
    val currentName: String,
)

/** Runs the batch import on IO; catches the withContext cancellation boundary and returns the latest stable outcome. */
internal suspend fun runWorkspaceImportBatchOnIo(
    sources: List<WorkspaceImportSource>,
    openFailedReason: String,
    onProgress: (WorkspaceImportProgress) -> Unit,
    importOne: suspend (name: String, stream: InputStream) -> Unit,
): WorkspaceImportOutcome {
    var latestOutcome = WorkspaceImportOutcome(imported = 0, failures = emptyList())
    return try {
        withContext(Dispatchers.IO) {
            runWorkspaceImportBatch(
                sources = sources,
                openFailedReason = openFailedReason,
                onProgress = onProgress,
                onOutcome = { latestOutcome = it },
                importOne = importOne,
            )
        }
    } catch (cancelled: CancellationException) {
        latestOutcome.copy(cancelled = true)
    }
}

/**
 * 顺序导入 [sources]：单个文件打不开或导入失败只记入失败明细，不中断其余文件；
 * 取消时停在当前文件之后，已成功的不回滚，调用方按 [WorkspaceImportOutcome.cancelled] 提示。
 * [importOne] 负责把流写入目标位置，本函数负责关流。
 */
internal suspend fun runWorkspaceImportBatch(
    sources: List<WorkspaceImportSource>,
    openFailedReason: String,
    onProgress: (WorkspaceImportProgress) -> Unit,
    onOutcome: (WorkspaceImportOutcome) -> Unit = {},
    importOne: suspend (name: String, stream: InputStream) -> Unit,
): WorkspaceImportOutcome {
    var imported = 0
    val failures = mutableListOf<WorkspaceImportFailure>()
    fun outcome(cancelled: Boolean = false) = WorkspaceImportOutcome(imported, failures.toList(), cancelled)

    // Keep the last stable result available to the caller if cancellation is rethrown
    // by withContext while returning from this function.
    onOutcome(outcome())
    for ((index, source) in sources.withIndex()) {
        if (runCatching { currentCoroutineContext().ensureActive() }.exceptionOrNull() is CancellationException) {
            return outcome(cancelled = true).also(onOutcome)
        }
        onProgress(WorkspaceImportProgress(done = index, total = sources.size, currentName = source.name))
        when (val step = importSingleSource(source, openFailedReason, importOne)) {
            ImportStep.Success -> imported++
            ImportStep.Cancelled -> return outcome(cancelled = true).also(onOutcome)
            is ImportStep.Failed -> failures += WorkspaceImportFailure(source.name, step.reason)
        }
        onOutcome(outcome())
        onProgress(WorkspaceImportProgress(done = index + 1, total = sources.size, currentName = source.name))
    }
    return outcome().also(onOutcome)
}

private sealed interface ImportStep {
    data object Success : ImportStep
    data object Cancelled : ImportStep
    data class Failed(val reason: String) : ImportStep
}

/** 导入单个文件：取消单独成态，其余失败只带回原因文本，不向上抛。 */
private suspend fun importSingleSource(
    source: WorkspaceImportSource,
    openFailedReason: String,
    importOne: suspend (name: String, stream: InputStream) -> Unit,
): ImportStep {
    val opened = runCatching { source.openStream() }
    opened.exceptionOrNull()?.let { return it.toImportStep() }
    val stream = opened.getOrNull() ?: return ImportStep.Failed(openFailedReason)
    val result = runCatching { stream.use { importOne(source.name, it) } }
    return result.exceptionOrNull()?.toImportStep() ?: ImportStep.Success
}

private fun Throwable.toImportStep(): ImportStep =
    if (this is CancellationException) {
        ImportStep.Cancelled
    } else {
        ImportStep.Failed(message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName)
    }
