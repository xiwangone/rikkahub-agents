package me.rerere.rikkahub.ui.pages.home

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.generateTitle
import me.rerere.rikkahub.ui.pages.chat.ConversationListItem
import me.rerere.rikkahub.ui.pages.chat.withConversationHeaders
import me.rerere.rikkahub.utils.toLocalString
import java.time.LocalDate
import kotlin.uuid.Uuid

class HomeVM(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
) : ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    private val sortByCreatedAt: Flow<Boolean> =
        settingsStore.settingsFlow
            .map { it.displaySetting.sortConversationsByCreatedAt }
            .distinctUntilChanged()

    /** Whole-account list; sub-agent runs are excluded by the query itself. */
    val conversations: Flow<PagingData<ConversationListItem>> =
        sortByCreatedAt.flatMapLatest { sort ->
            conversationRepo.getAllConversationsPaging(sort).map { pagingData ->
                pagingData.withConversationHeaders(
                    sortByCreatedAt = sort,
                    includeSubAgentHeader = false,
                    dateLabel = { date -> getDateLabel(date) },
                )
            }
        }.cachedIn(viewModelScope)

    val conversationJobs: StateFlow<Map<Uuid, Job?>> =
        chatService.getConversationJobs()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    fun renameConversation(conversation: Conversation, title: String) {
        val trimmed = title.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            // 列表对象是轻量会话（无节点），只能走元数据更新，不能整对象保存
            chatService.renameConversation(conversation.id, trimmed)
        }
    }

    fun regenerateTitle(conversation: Conversation) {
        viewModelScope.launch {
            chatService.generateTitle(conversation.id, conversation, force = true)
        }
    }

    fun togglePinned(conversation: Conversation) {
        viewModelScope.launch {
            conversationRepo.togglePinStatus(conversation.id)
        }
    }

    fun archiveConversation(conversation: Conversation) {
        viewModelScope.launch {
            chatService.setConversationArchived(conversation.id, isArchived = true)
        }
    }

    fun deleteConversation(conversation: Conversation) {
        viewModelScope.launch {
            chatService.deleteConversation(conversation.id)
        }
    }

    private fun getDateLabel(date: LocalDate): String {
        val today = LocalDate.now()
        return when (date) {
            today -> context.getString(R.string.chat_page_today)
            today.minusDays(1) -> context.getString(R.string.chat_page_yesterday)
            else -> date.toLocalString(date.year != today.year)
        }
    }
}
