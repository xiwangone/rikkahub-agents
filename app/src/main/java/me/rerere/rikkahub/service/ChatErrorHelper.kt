package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.rikkahub.data.ai.FailureKind
import me.rerere.rikkahub.data.ai.ProviderUnavailableException
import me.rerere.rikkahub.data.ai.classifyFailureKind
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

/**
 * 聊天错误管理。
 *
 * 从 ChatService 提取：addError / dismissError / clearAllErrors。
 */
internal class ChatErrorHelper {
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        autoDismiss: Boolean = true,
    ) {
        if (error is CancellationException) return
        // 本地供应商解析失败归为「模型不存在」——在调用方判定，避免抬高 classifyFailureKind 的圈复杂度。
        val kind =
            if (error is ProviderUnavailableException) {
                FailureKind.MODEL_NOT_FOUND
            } else {
                classifyFailureKind(error, error.message.orEmpty()).takeIf { it != FailureKind.UNKNOWN }
            }
        // 模型已不可用（供应商被删/改名）→ 自动带上「重新选择模型」入口，
        // 不依赖每个上报点都记得传 solution（发送 / 重生成 / 定时任务 都可能命中）。
        val effectiveSolution =
            solution
                ?: when (error) {
                    is ProviderUnavailableException -> ChatErrorSolution.SelectModel
                    else -> null
                }
        val newError =
            ChatError(
                title = title,
                error = error,
                conversationId = conversationId,
                solution = effectiveSolution,
                kind = kind,
                autoDismiss = autoDismiss,
            )
        _errors.update { existing ->
            // 不会自动消失的错误每个对话只留最新一条，免得每轮自动压缩都失败时越堆越多
            val withoutStalePersistent =
                if (!autoDismiss) {
                    existing.filterNot { !it.autoDismiss && it.conversationId == conversationId }
                } else {
                    existing
                }
            val filtered =
                if (!title.isNullOrBlank()) {
                    withoutStalePersistent.filterNot { prev ->
                        prev.conversationId == conversationId &&
                            prev.title == title &&
                            prev.error.message == error.message
                    }
                } else {
                    withoutStalePersistent
                }
            filtered + newError
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    /** 清掉在这个对话里显示的错误，其他对话的留着 */
    fun clearErrorsForConversation(conversationId: Uuid) {
        _errors.update { list ->
            list.filterNot { it.isVisibleIn(conversationId) }
        }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    /** 清掉该对话持久错误（上次压缩失败的卡片），重新压缩时调用；其他错误不动。 */
    fun clearPersistentErrors(conversationId: Uuid) {
        _errors.update { list ->
            list.filterNot { !it.autoDismiss && it.conversationId == conversationId }
        }
    }
}

internal fun List<ChatError>.forConversation(conversationId: Uuid): List<ChatError> =
    filter { it.isVisibleIn(conversationId) }
