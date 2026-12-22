package me.rerere.rikkahub.ui.pages.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

private const val TAG = "ArchivedConversationsVM"

class ArchivedConversationsVM(
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
) : ViewModel() {

    val archivedConversations =
        conversationRepo
            .getArchivedConversations()
            .catch {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "Failed to observe archived conversations", it)
            }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun unarchiveConversation(conversationId: Uuid) {
        viewModelScope.launch {
            chatService.setConversationArchived(conversationId, isArchived = false)
        }
    }

    fun archiveConversation(conversationId: Uuid) {
        viewModelScope.launch {
            chatService.setConversationArchived(conversationId, isArchived = true)
        }
    }

    fun deleteConversation(conversation: Conversation) {
        viewModelScope.launch {
            chatService.deleteConversation(conversation.id)
        }
    }

    fun restoreConversation(conversation: Conversation) {
        viewModelScope.launch {
            conversationRepo.insertConversation(conversation)
        }
    }

    suspend fun getFullConversation(conversationId: Uuid): Conversation? =
        conversationRepo.getConversationById(conversationId)
}
