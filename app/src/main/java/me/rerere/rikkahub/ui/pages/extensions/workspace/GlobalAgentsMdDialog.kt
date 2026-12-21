package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.readUtf8Bounded
import java.io.File

private const val GLOBAL_AGENTS_FILE_NAME = "AGENTS.md"
private const val MAX_GLOBAL_AGENTS_BYTES = 64 * 1024

internal fun globalAgentsMdFile(context: Context): File = File(context.filesDir, GLOBAL_AGENTS_FILE_NAME)

/** 已生成过模板的标记文件（存在即不再生成，用户删掉模板后不会被复活）。 */
private const val AGENTS_TEMPLATE_MARKER = ".agents-template-seeded"

/**
 * 首次启动落一份 AGENTS.md 模板（内容见 assets/agents-template.md）。
 *
 * 用文件而不是固定注入文本：用户能编辑、能删，语义与后续手动维护一致。
 * 两个跳过条件：已有内容（不覆盖用户写的）、标记文件存在（尊重用户故意删除）。
 */
internal fun seedGlobalAgentsTemplateIfNeeded(context: Context) {
    val target = globalAgentsMdFile(context)
    val marker = File(context.filesDir, AGENTS_TEMPLATE_MARKER)
    if (marker.isFile) return
    // 已有内容不再生成；但也要落标记 —— 否则用户之后清空/删除，启动时又会被重新种上
    if (target.isFile && target.length() > 0) {
        runCatching { marker.writeText("seeded") }
        return
    }
    runCatching {
        context.assets.open("agents-template.md").use { target.writeBytes(it.readBytes()) }
        marker.writeText("seeded")
        AppLog.i("Workspace", "AGENTS.md 默认模板已生成（可编辑或删除）")
    }.onFailure {
        AppLog.w("Workspace", "AGENTS.md 模板写入失败", it)
    }
}

internal fun formatAgentsByteSize(bytes: Int): String =
    if (bytes < 1024) "$bytes B" else String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)

@Composable
internal fun GlobalAgentsMdDialog(
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val ctx = LocalContext.current
    // 资源查询走 LocalResources: 配置/语言变化后仍取当前值 (LocalContext 快照可能过期)
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val file = remember(ctx) { globalAgentsMdFile(ctx) }
    var draft by remember(file) { mutableStateOf("") }
    // 读盘是异步的: 加载完成前用户可能已经开始编辑或导入, 不能用旧内容盖掉
    var touched by remember(file) { mutableStateOf(false) }
    // 读取失败时不能把空内容当成"文件本来就是空的": 用户点确认会把原文件删掉/覆盖。
    // 这里单独标记，界面提示并暂停保存，直到用户重新加载或改用导入。
    var loadFailed by remember(file) { mutableStateOf(false) }
    LaunchedEffect(file) {
        val loaded =
            withContext(Dispatchers.IO) {
                runCatching {
                    if (file.isFile) {
                        file.inputStream().use { it.readUtf8Bounded(MAX_GLOBAL_AGENTS_BYTES.toLong(), "AGENTS.md") }
                    } else {
                        ""
                    }
                }
            }
        loaded
            .onSuccess { if (!touched) draft = it }
            .onFailure {
                if (it is CancellationException) throw it
                loadFailed = true
            }
    }
    val byteCount = remember(draft) { draft.toByteArray(Charsets.UTF_8).size }
    val overLimit = byteCount > MAX_GLOBAL_AGENTS_BYTES

    val savedMsg = stringResource(R.string.workspace_global_agents_saved)
    val tooLargeMsg = stringResource(R.string.workspace_global_agents_too_large)
    val loadFailedMsg = stringResource(R.string.workspace_global_agents_load_failed)

    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    runCatching {
                        ctx.contentResolver.openInputStream(uri)?.use {
                            it.readUtf8Bounded(MAX_GLOBAL_AGENTS_BYTES.toLong(), "AGENTS.md")
                        } ?: error("empty stream")
                    }
                }
                loaded
                    .onSuccess { imported ->
                        draft = imported
                        touched = true
                        loadFailed = false
                    }
                    .onFailure {
                        if (it is CancellationException) throw it
                        toaster.show(
                            resources.getString(R.string.workspace_global_agents_io_failed, it.message ?: ""),
                            type = ToastType.Error,
                        )
                    }
            }
        }

    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(draft.toByteArray(Charsets.UTF_8))
                } ?: error("empty stream")
            }.onFailure {
                if (it is CancellationException) throw it
                toaster.show(
                    resources.getString(R.string.workspace_global_agents_io_failed, it.message ?: ""),
                    type = ToastType.Error,
                )
            }
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_global_agents_title)) },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.workspace_global_agents_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (loadFailed) {
                    Text(
                        text = loadFailedMsg,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { importLauncher.launch(arrayOf("text/*", "application/octet-stream")) }) {
                            Text(stringResource(R.string.workspace_global_agents_import))
                        }
                        TextButton(onClick = { exportLauncher.launch(GLOBAL_AGENTS_FILE_NAME) }) {
                            Text(stringResource(R.string.workspace_global_agents_export))
                        }
                    }
                    Text(
                        text = "${formatAgentsByteSize(byteCount)} / 64 KB",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (overLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        touched = true
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 240.dp)
                            .verticalScroll(rememberScrollState()),
                    maxLines = 12,
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (draft.isNotEmpty()) {
                    TextButton(onClick = {
                        draft = ""
                        touched = true
                    }) {
                        Text(stringResource(R.string.mcp_page_clear))
                    }
                }
                TextButton(
                    onClick = {
                        if (overLimit) {
                            toaster.show(tooLargeMsg)
                            return@TextButton
                        }
                        // 原文件没读出来且用户没动过内容：此时 blank 不代表"清空"，
                        // 直接保存会把原文件删掉（blank 分支），所以阻断并提示。
                        if (loadFailed && !touched) {
                            toaster.show(loadFailedMsg, type = ToastType.Error)
                            return@TextButton
                        }
                        val text = draft
                        scope.launch {
                            val result =
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        if (text.isBlank()) {
                                            if (file.exists()) file.delete()
                                        } else {
                                            file.writeText(text)
                                        }
                                    }
                                }
                            result
                                .onSuccess {
                                    toaster.show(savedMsg, type = ToastType.Success)
                                    onSaved()
                                    onDismiss()
                                }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    toaster.show(
                                        resources.getString(R.string.workspace_global_agents_io_failed, it.message ?: ""),
                                        type = ToastType.Error,
                                    )
                                }
                        }
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
