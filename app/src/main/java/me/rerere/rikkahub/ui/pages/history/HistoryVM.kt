package me.rerere.rikkahub.ui.pages.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "HistoryVM"

class HistoryVM(
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val chatService: ChatService,
) : ViewModel() {
    val assistant =
        settingsStore.settingsFlow
            .map { it.getCurrentAssistant() }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                settingsStore.settingsFlow.value.getCurrentAssistant(),
            )

    val conversations =
        assistant
            .flatMapLatest { assistant ->
                conversationRepo.getConversationsOfAssistant(assistant?.id ?: Uuid.random())
            }.catch {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "Error: ${it.message}")
            }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun deleteConversation(conversation: Conversation) {
        viewModelScope.launch {
            // 统一走 ChatService：停生成、清内存会话与草稿后再删库，防流式写回复活。
            chatService.deleteConversation(conversation.id)
        }
    }

    fun deleteAllConversations() {
        val assistant = assistant.value ?: return
        viewModelScope.launch {
            chatService.deleteConversationsOfAssistant(assistant.id)
        }
    }

    fun togglePinStatus(conversationId: Uuid) {
        viewModelScope.launch {
            conversationRepo.togglePinStatus(conversationId)
        }
    }

    fun archiveConversation(conversationId: Uuid) {
        viewModelScope.launch {
            chatService.setConversationArchived(conversationId, isArchived = true)
        }
    }

    fun unarchiveConversation(conversationId: Uuid) {
        viewModelScope.launch {
            chatService.setConversationArchived(conversationId, isArchived = false)
        }
    }

    fun getPinnedConversations(): Flow<List<Conversation>> = conversationRepo.getPinnedConversations()

    fun restoreConversation(conversation: Conversation) {
        viewModelScope.launch {
            conversationRepo.insertConversation(conversation)
        }
    }

    suspend fun getFullConversation(conversationId: Uuid): Conversation? =
        conversationRepo.getConversationById(conversationId)
}
