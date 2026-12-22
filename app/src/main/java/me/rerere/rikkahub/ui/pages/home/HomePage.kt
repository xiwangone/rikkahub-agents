package me.rerere.rikkahub.ui.pages.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Archive02
import me.rerere.hugeicons.stroke.BubbleChat
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.chat.ConversationListItem
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.toMessageTimeString
import org.koin.androidx.compose.koinViewModel
import java.time.ZoneId

/**
 * IM mode home: a whole-account conversation list and an assistant grid,
 * switched by a bottom bar. Chats open above this page, so Back returns here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomePage() {
    val vm: HomeVM = koinViewModel()
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var showAssistantPicker by remember { mutableStateOf(false) }

    fun newChat(assistant: Assistant) {
        navigateToChatPage(navController, assistantId = assistant.id)
    }

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(24.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { navController.navigate(Screen.MessageSearch) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = HugeIcons.Search01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.chat_page_search_chats),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Spacer(Modifier.width(4.dp))
                androidx.compose.material3.IconButton(
                    onClick = { navigateToChatPage(navController, temporary = true) },
                ) {
                    Icon(
                        imageVector = HugeIcons.ViewOff,
                        contentDescription = stringResource(R.string.temporary_chat_action),
                    )
                }
                androidx.compose.material3.IconButton(
                    onClick = { navController.navigate(Screen.ArchivedConversations) },
                ) {
                    Icon(
                        imageVector = HugeIcons.Archive02,
                        contentDescription = stringResource(R.string.archive_page_title),
                    )
                }
                Spacer(Modifier.width(4.dp))
                UIAvatar(
                    name = settings.displaySetting.userNickname,
                    value = settings.displaySetting.userAvatar,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable { navController.navigate(Screen.Setting) },
                )
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(HugeIcons.BubbleChat, contentDescription = null) },
                    label = { Text(stringResource(R.string.home_tab_chats)) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(HugeIcons.LookTop, contentDescription = null) },
                    label = { Text(stringResource(R.string.home_tab_assistants)) },
                )
            }
        },
        floatingActionButton = {
            if (tab == 0) {
                FloatingActionButton(
                    onClick = {
                        val assistants = settings.assistants
                        if (assistants.size == 1) {
                            newChat(assistants.first())
                        } else {
                            showAssistantPicker = true
                        }
                    },
                ) {
                    Icon(
                        imageVector = HugeIcons.MessageAdd01,
                        contentDescription = stringResource(R.string.chat_page_new_chat),
                    )
                }
            }
        },
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
        ) {
            if (tab == 0) {
                HomeConversationsTab(vm = vm, settings = settings)
            } else {
                HomeAssistantsTab(
                    settings = settings,
                    onAssistantClick = { newChat(it) },
                    onAssistantLongClick = {
                        navController.navigate(Screen.AssistantDetail(id = it.id.toString()))
                    },
                    onManageClick = { navController.navigate(Screen.Assistant) },
                )
            }
        }
    }

    if (showAssistantPicker) {
        ModalBottomSheet(onDismissRequest = { showAssistantPicker = false }) {
            Text(
                text = stringResource(R.string.home_new_chat_pick_assistant),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            val ordered = remember(settings) {
                settings.assistants.sortedByDescending { it.id == settings.assistantId }
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(ordered.size) { index ->
                    val assistant = ordered[index]
                    ListItem(
                        headlineContent = {
                            Text(
                                text = assistant.name.ifBlank {
                                    stringResource(R.string.assistant_page_default_assistant)
                                },
                                fontWeight = if (assistant.id == settings.assistantId) {
                                    FontWeight.Bold
                                } else {
                                    FontWeight.Normal
                                },
                            )
                        },
                        leadingContent = {
                            UIAvatar(
                                name = assistant.name,
                                value = assistant.avatar,
                                modifier = Modifier.size(40.dp),
                            )
                        },
                        modifier = Modifier.clickable {
                            showAssistantPicker = false
                            newChat(assistant)
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeConversationsTab(vm: HomeVM, settings: Settings) {
    val navController = LocalNavController.current
    val conversations = vm.conversations.collectAsLazyPagingItems()
    val jobs by vm.conversationJobs.collectAsStateWithLifecycle()
    var menuFor by remember { mutableStateOf<Conversation?>(null) }
    var renameFor by remember { mutableStateOf<Conversation?>(null) }
    var deleteFor by remember { mutableStateOf<Conversation?>(null) }

    if (conversations.itemCount == 0 && conversations.loadState.refresh is LoadState.NotLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.home_empty_conversations),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(
            count = conversations.itemCount,
            key = conversations.itemKey { item ->
                when (item) {
                    is ConversationListItem.Item -> "conv-${item.conversation.id}"
                    is ConversationListItem.DateHeader -> "date-${item.date}"
                    ConversationListItem.PinnedHeader -> "pinned"
                    ConversationListItem.SubAgentHeader -> "sub-agent"
                }
            },
        ) { index ->
            when (val item = conversations[index]) {
                is ConversationListItem.DateHeader -> HomeSectionHeader(item.label)
                ConversationListItem.PinnedHeader ->
                    HomeSectionHeader(stringResource(R.string.pinned_chats))
                ConversationListItem.SubAgentHeader -> Unit
                is ConversationListItem.Item -> {
                    val conversation = item.conversation
                    val assistant = settings.assistants.firstOrNull { it.id == conversation.assistantId }
                    val generating = jobs[conversation.id] != null
                    Box {
                        ListItem(
                            headlineContent = {
                                Text(
                                    text = conversation.title.ifBlank {
                                        stringResource(R.string.chat_page_new_chat)
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = if (generating) {
                                        stringResource(R.string.home_generating)
                                    } else {
                                        val assistantName = assistant?.name?.ifBlank {
                                            stringResource(R.string.assistant_page_default_assistant)
                                        } ?: stringResource(R.string.assistant_page_default_assistant)
                                        if (conversation.preview.isBlank()) {
                                            assistantName
                                        } else {
                                            stringResource(
                                                R.string.home_preview_format,
                                                assistantName,
                                                conversation.preview,
                                            )
                                        }
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (generating) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            },
                            leadingContent = {
                                UIAvatar(
                                    name = assistant?.name.orEmpty(),
                                    value = assistant?.avatar
                                        ?: Avatar.Dummy,
                                    loading = generating,
                                    modifier = Modifier.size(44.dp),
                                )
                            },
                            trailingContent = {
                                Text(
                                    text = conversation.updateAt
                                        .atZone(ZoneId.systemDefault())
                                        .toLocalDateTime()
                                        .toMessageTimeString(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier = Modifier.combinedClickable(
                                onClick = { navigateToChatPage(navController, conversation.id) },
                                onLongClick = { menuFor = conversation },
                            ),
                        )
                        DropdownMenu(
                            expanded = menuFor?.id == conversation.id,
                            onDismissRequest = { menuFor = null },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        stringResource(
                                            if (conversation.isPinned) {
                                                R.string.unpin_chat
                                            } else {
                                                R.string.pin_chat
                                            },
                                        ),
                                    )
                                },
                                onClick = {
                                    menuFor = null
                                    vm.togglePinned(conversation)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_page_rename)) },
                                onClick = {
                                    menuFor = null
                                    renameFor = conversation
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_page_regenerate_title)) },
                                onClick = {
                                    menuFor = null
                                    vm.regenerateTitle(conversation)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.archive_action_archive)) },
                                onClick = {
                                    menuFor = null
                                    vm.archiveConversation(conversation)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_page_delete)) },
                                onClick = {
                                    menuFor = null
                                    deleteFor = conversation
                                },
                            )
                        }
                    }
                }
                null -> Unit
            }
        }
    }

    renameFor?.let { conversation ->
        var title by remember(conversation.id) { mutableStateOf(conversation.title) }
        AlertDialog(
            onDismissRequest = { renameFor = null },
            title = { Text(stringResource(R.string.chat_page_rename)) },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.renameConversation(conversation, title)
                        renameFor = null
                    },
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameFor = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            },
        )
    }
    deleteFor?.let { conversation ->
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text(stringResource(R.string.chat_page_delete)) },
            text = { Text(conversation.title) },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteConversation(conversation)
                        deleteFor = null
                    },
                ) {
                    Text(stringResource(R.string.chat_page_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteFor = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            },
        )
    }
}

@Composable
private fun HomeSectionHeader(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeAssistantsTab(
    settings: Settings,
    onAssistantClick: (Assistant) -> Unit,
    onAssistantLongClick: (Assistant) -> Unit,
    onManageClick: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.home_tab_assistants),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onManageClick) {
                Text(stringResource(R.string.home_manage_assistants))
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 88.dp),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(settings.assistants, key = { it.id.toString() }) { assistant ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .combinedClickable(
                            onClick = { onAssistantClick(assistant) },
                            onLongClick = { onAssistantLongClick(assistant) },
                        )
                        .padding(vertical = 8.dp),
                ) {
                    UIAvatar(
                        name = assistant.name,
                        value = assistant.avatar,
                        modifier = Modifier.size(56.dp),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = assistant.name.ifBlank {
                            stringResource(R.string.assistant_page_default_assistant)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (assistant.id == settings.assistantId) {
                            FontWeight.Bold
                        } else {
                            FontWeight.Normal
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}
