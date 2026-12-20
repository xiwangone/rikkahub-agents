package me.rerere.rikkahub.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ExternalToolApprovals
import me.rerere.rikkahub.service.handleToolApproval
import org.koin.compose.koinInject

private const val EXPIRY_SWEEP_MS = 30_000L

/**
 * Shows queued external tool-approval requests one at a time. A request is
 * applied only when the user confirms here; rejecting drops the request and
 * leaves the tool call pending in the conversation.
 */
@Composable
fun ExternalToolApprovalHost() {
    val chatService: ChatService = koinInject()
    val queue = ExternalToolApprovals.queue
    val requests by queue.pending.collectAsStateWithLifecycle()

    LaunchedEffect(requests.isNotEmpty()) {
        while (requests.isNotEmpty()) {
            delay(EXPIRY_SWEEP_MS)
            queue.pruneExpired()
        }
    }

    val current = requests.firstOrNull() ?: return
    val scopeLabel = stringResource(
        when (current.scope) {
            ChatService.ApprovalScope.Once -> R.string.external_tool_approval_scope_once
            ChatService.ApprovalScope.ChatScope -> R.string.external_tool_approval_scope_chat
            ChatService.ApprovalScope.Always -> R.string.external_tool_approval_scope_always
        },
    )
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.external_tool_approval_title)) },
        text = {
            Text(
                stringResource(
                    R.string.external_tool_approval_message,
                    current.source,
                    current.toolName,
                    scopeLabel,
                ),
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    queue.take(current.id)?.let { request ->
                        chatService.handleToolApproval(
                            conversationId = request.conversationId,
                            toolCallId = request.toolCallId,
                            approved = request.answer == null,
                            reason = request.reason,
                            answer = request.answer,
                            scope = request.scope,
                            toolName = request.toolName,
                        )
                    }
                },
            ) {
                Text(stringResource(R.string.external_tool_approval_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = { queue.discard(current.id) }) {
                Text(stringResource(R.string.external_tool_approval_reject))
            }
        },
    )
}
