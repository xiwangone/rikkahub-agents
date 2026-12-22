package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tools
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.data.ai.tools.SurfaceTier
import me.rerere.rikkahub.data.ai.tools.registry.ToolIndex
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionCategory
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionItem
import me.rerere.rikkahub.ui.components.ai.completion.ChatCompletionList
import me.rerere.rikkahub.ui.hooks.ChatInputState

@Composable
internal fun CompletionPopup(
    completionList: ChatCompletionList,
    onCategorySelected: (ChatCompletionCategory) -> Unit,
    selectedIndex: Int = 0,
    onItemClick: (ChatCompletionItem) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(selectedIndex, completionList.items.size) {
        if (completionList.items.isNotEmpty()) listState.animateScrollToItem(selectedIndex.coerceIn(completionList.items.indices))
    }
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
        shape = RoundedCornerShape(18.dp),
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            if (completionList.showCategories) Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ChatCompletionCategory.entries.forEach { category ->
                    val label = when (category) {
                        ChatCompletionCategory.FILES -> stringResource(R.string.chat_at_category_files)
                        ChatCompletionCategory.ASSISTANTS -> stringResource(R.string.chat_at_category_assistants)
                        ChatCompletionCategory.MODELS -> stringResource(R.string.chat_at_category_models)
                        ChatCompletionCategory.TOOLS -> stringResource(R.string.chat_at_category_tools)
                        ChatCompletionCategory.CREDENTIALS -> stringResource(R.string.chat_at_category_credentials)
                    }
                    FilterChip(selected = completionList.category == category, onClick = { onCategorySelected(category) }, label = { Text(label, maxLines = 1) })
                }
            }
            if (completionList.showCategories && completionList.category == ChatCompletionCategory.CREDENTIALS) {
                Text(text = stringResource(R.string.chat_at_credential_reference_hint), modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().heightIn(max = 232.dp)) {
                itemsIndexed(completionList.items, key = { _, item -> "${item.label}:${item.insertText}:${item.actionKey.orEmpty()}:${item.commandId.orEmpty()}" }) { index, item ->
                    Surface(onClick = { onItemClick(item) }, modifier = Modifier.fillMaxWidth(), color = if (index == selectedIndex) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent) {
                        Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            item.icon?.let { Icon(imageVector = it, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary) }
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(text = item.label, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                item.detail?.let { Text(text = it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                }
            }
            if (completionList.showCategories && completionList.items.isEmpty()) {
                Text(text = stringResource(R.string.chat_at_empty), modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun ChatInputState.applyCompletion(
    replacementRange: TextRange,
    item: ChatCompletionItem,
) {
    val textLength = textContent.text.length
    val start = replacementRange.min.coerceIn(0, textLength)
    val end = replacementRange.max.coerceIn(start, textLength)
    textContent.edit {
        replace(start, end, item.insertText)
        selection = TextRange(start + item.insertText.length)
    }
}

@Composable
internal fun QuickMessageButton(
    quickMessages: List<QuickMessage>,
    state: ChatInputState,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(onClick = {
        expanded = !expanded
    }) {
        Icon(HugeIcons.Zap, null)
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier =
                Modifier
                    .widthIn(min = 200.dp, max = 360.dp),
        ) {
            quickMessages.forEach { quickMessage ->
                Surface(
                    onClick = {
                        state.appendText(quickMessage.content)
                        expanded = false
                    },
                    color = Color.Transparent,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                    ) {
                        Text(
                            text = quickMessage.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = quickMessage.content,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun FullScreenEditor(
    state: ChatInputState,
    onDone: () -> Unit,
) {
    BasicAlertDialog(
        onDismissRequest = {
            onDone()
        },
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .imePadding(),
            verticalArrangement = Arrangement.Bottom,
        ) {
            Surface(
                modifier =
                    Modifier
                        .widthIn(max = 800.dp)
                        .fillMaxHeight(0.75f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
            ) {
                Column(
                    modifier =
                        Modifier
                            .padding(8.dp)
                            .fillMaxSize(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row {
                        TextButton(onClick = {
                            onDone()
                        }) {
                            Text(stringResource(R.string.chat_page_save))
                        }
                    }
                    TextField(
                        state = state.textContent,
                        modifier =
                            Modifier
                                .padding(bottom = 2.dp)
                                .fillMaxSize(),
                        shape = RoundedCornerShape(32.dp),
                        placeholder = {
                            Text(stringResource(R.string.chat_input_placeholder))
                        },
keyboardOptions =
                            KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                            ),
                        colors =
                            TextFieldDefaults.colors().copy(
                                unfocusedIndicatorColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                            ),
                    )
                }
            }
        }
    }
}

private val toolEntriesByRegVia: Map<String, List<ToolIndex.Entry>> by lazy {
    ToolIndex.entries.groupBy { it.registeredVia }
}

private val workspaceToolEntries: List<ToolIndex.Entry> by lazy {
    ToolIndex.entries.filter { it.registeredVia.startsWith("ChatToolFactory.workspace") }
}

private val memoryToolEntries: List<ToolIndex.Entry> by lazy {
    ToolIndex.entries.filter { it.registeredVia.startsWith("ChatToolFactory.memory") }
}

internal fun estimateAssistantToolSurface(
    assistant: Assistant,
    trimmingEnabled: Boolean,
): Pair<Int, Int> {
    var totalCount = assistant.mcpServers.size * 4
    var indexedTokens = 0
    fun accumulate(entries: List<ToolIndex.Entry>) {
        totalCount += entries.size
        for (entry in entries) {
            indexedTokens +=
                if (!trimmingEnabled) {
                    115
                } else {
                    when (entry.tier) {
                        SurfaceTier.HOT -> 115
                        SurfaceTier.WARM -> 55
                        SurfaceTier.COLD -> 24
                    }
                }
        }
    }
    for (option in assistant.localTools) {
        val key = "LocalToolOption.${option.javaClass.simpleName}"
        toolEntriesByRegVia[key]?.let(::accumulate)
    }
    if (assistant.workspaceId != null) accumulate(workspaceToolEntries)
    if (assistant.enableMemory) accumulate(memoryToolEntries)
    if (totalCount == 0) return 0 to 0
    val totalTokens = indexedTokens + (assistant.mcpServers.size * 4 * 120)
    return totalCount to totalTokens
}

@Composable
internal fun AgentQuickActionsButton(
    state: ChatInputState,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ActionIconButton(
            onClick = { expanded = !expanded },
        ) {
            Icon(
                imageVector = HugeIcons.Tools,
                contentDescription = stringResource(R.string.chat_input_agent_quick_actions),
                // 24.dp：与输入框那排（搜索/思考/模型标）统一规格
                modifier = Modifier.size(24.dp),
            )
        }
        if (expanded) {
            val actions =
                listOf(
                    stringResource(R.string.chat_input_agent_action_device_title) to
                        stringResource(R.string.chat_input_agent_action_device_prompt),
                    stringResource(R.string.chat_input_agent_action_subagent_title) to
                        stringResource(R.string.chat_input_agent_action_subagent_prompt),
                    stringResource(R.string.chat_input_agent_action_workspace_title) to
                        stringResource(R.string.chat_input_agent_action_workspace_prompt),
                    stringResource(R.string.chat_input_agent_action_surface_title) to
                        stringResource(R.string.chat_input_agent_action_surface_prompt),
                )
            DropdownMenu(
                expanded = true,
                onDismissRequest = { expanded = false },
                modifier = Modifier.widthIn(min = 220.dp, max = 360.dp),
            ) {
                actions.forEach { (title, prompt) ->
                Surface(
                    onClick = {
                        state.appendText(prompt)
                        expanded = false
                    },
                    color = Color.Transparent,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        }
    }
}
