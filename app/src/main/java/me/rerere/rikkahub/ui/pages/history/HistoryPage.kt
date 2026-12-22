package me.rerere.rikkahub.ui.pages.history

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Archive02
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.SwipeToDelete
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel

@Composable
fun HistoryPage(vm: HistoryVM = koinViewModel()) {
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var showDeleteAllDialog by remember { mutableStateOf(false) }

    val conversations by vm.conversations.collectAsStateWithLifecycle()
    val assistant by vm.assistant.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.history_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    IconButton(
                        onClick = {
                            navController.navigate(Screen.MessageSearch)
                        },
                    ) {
                        Icon(
                            HugeIcons.GlobalSearch,
                            contentDescription = stringResource(R.string.history_page_search_messages),
                        )
                    }
                    IconButton(
                        onClick = {
                            navController.navigate(Screen.ArchivedConversations)
                        },
                    ) {
                        Icon(
                            HugeIcons.Archive02,
                            contentDescription = stringResource(R.string.archive_page_title),
                        )
                    }
                    IconButton(
                        onClick = {
                            showDeleteAllDialog = true
                        },
                    ) {
                        Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.history_page_delete_all))
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        if (assistant != null && conversations.isEmpty()) {
            HistoryEmptyState(
                modifier = Modifier.fillMaxSize().padding(contentPadding),
            )
        } else {
            val snackMessageDeleted = stringResource(R.string.history_page_conversation_deleted)
            val snackMessageArchived = stringResource(R.string.archive_conversation_archived)
            val snackMessageUndo = stringResource(R.string.history_page_undo)
            LazyColumn(
                contentPadding = contentPadding + PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(conversations, key = { _, item -> item.id }) { index, conversation ->
                    SwipeableConversationItem(
                        conversation = conversation,
                        shape = cardGroupItemShape(index, conversations.size),
                        onClick = {
                            navigateToChatPage(navController, conversation.id)
                        },
                        onDelete = {
                            scope.launch {
                                // 先获取完整的对话数据（包含 messageNodes），用于撤销恢复
                                val fullConversation = vm.getFullConversation(conversation.id) ?: conversation
                                vm.deleteConversation(conversation)
                                val result =
                                    snackbarHostState.showSnackbar(
                                        message = snackMessageDeleted,
                                        actionLabel = snackMessageUndo,
                                        withDismissAction = true,
                                    )
                                if (result == SnackbarResult.ActionPerformed) {
                                    vm.restoreConversation(fullConversation)
                                }
                            }
                        },
                        onTogglePin = { vm.togglePinStatus(conversation.id) },
                        onArchive = {
                            scope.launch {
                                vm.archiveConversation(conversation.id)
                                val result =
                                    snackbarHostState.showSnackbar(
                                        message = snackMessageArchived,
                                        actionLabel = snackMessageUndo,
                                        withDismissAction = true,
                                    )
                                if (result == SnackbarResult.ActionPerformed) {
                                    vm.unarchiveConversation(conversation.id)
                                }
                            }
                        },
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .animateItem(),
                    )
                }
            }
        }
    }

    if (showDeleteAllDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteAllDialog = false },
            title = { Text(stringResource(R.string.history_page_delete_all_conversations)) },
            text = { Text(stringResource(R.string.history_page_delete_all_confirmation)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteAllConversations()
                        showDeleteAllDialog = false
                    },
                ) {
                    Text(stringResource(R.string.history_page_delete))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteAllDialog = false },
                ) {
                    Text(stringResource(R.string.history_page_cancel))
                }
            },
        )
    }
}

@Composable
private fun HistoryEmptyState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            modifier = Modifier.size(72.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = HugeIcons.TransactionHistory,
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
        Text(
            text = stringResource(R.string.history_page_empty_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.history_page_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SwipeableConversationItem(
    conversation: Conversation,
    shape: Shape,
    modifier: Modifier = Modifier,
    onDelete: () -> Unit = {},
    onTogglePin: () -> Unit = {},
    onArchive: () -> Unit = {},
    onClick: () -> Unit = {},
) {
    SwipeToDelete(
        onDelete = onDelete,
        modifier = modifier,
        shape = shape,
    ) {
        ConversationItem(
            conversation = conversation,
            shape = shape,
            onTogglePin = onTogglePin,
            onArchive = onArchive,
            onClick = onClick,
        )
    }
}

@Composable
private fun ConversationItem(
    conversation: Conversation,
    shape: Shape,
    modifier: Modifier = Modifier,
    onTogglePin: () -> Unit = {},
    onArchive: () -> Unit = {},
    onClick: () -> Unit = {},
) {
    Surface(
        onClick = onClick,
        color = CustomColors.listItemColors.containerColor,
        shape = shape,
        modifier = modifier,
    ) {
        ListItem(
            colors = CustomColors.listItemColors,
            headlineContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (conversation.isPinned) {
                        Icon(
                            imageVector = HugeIcons.Pin,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text =
                            conversation.title
                                .ifBlank { stringResource(R.string.history_page_new_conversation) }
                                .trim(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            },
            supportingContent = {
                Text(conversation.createAt.toLocalDateTime())
            },
            trailingContent = {
                Row {
                    IconButton(onClick = onArchive) {
                        Icon(
                            HugeIcons.Archive02,
                            contentDescription = stringResource(R.string.archive_action_archive),
                        )
                    }
                    IconButton(
                        onClick = onTogglePin,
                    ) {
                    Icon(
                        if (conversation.isPinned) HugeIcons.PinOff else HugeIcons.Pin,
                        contentDescription =
                            if (conversation.isPinned) {
                                stringResource(R.string.history_page_unpin)
                            } else {
                                stringResource(
                                    R.string.history_page_pin,
                                )
                            },
                    )
                    }
                }
            },
        )
    }
}
