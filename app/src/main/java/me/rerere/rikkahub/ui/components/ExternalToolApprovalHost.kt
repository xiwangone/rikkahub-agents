package me.rerere.rikkahub.ui.components

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ExternalToolApprovals
import me.rerere.rikkahub.service.externalApprovalInputDigest
import me.rerere.rikkahub.service.handleToolApproval
import me.rerere.rikkahub.service.pendingToolSnapshot
import org.koin.compose.koinInject

private const val EXPIRY_SWEEP_MS = 30_000L

/**
 * Shows queued external tool-approval requests one at a time, including
 * the pending call's actual arguments and any answer to submit, so two
 * requests for the same tool with different targets do not read alike.
 * A request is applied only when the user confirms here and the pending
 * call still matches the snapshot captured when it was queued;
 * rejecting drops the request and leaves the tool call pending.
 */
@Composable
fun ExternalToolApprovalHost() {
    val chatService: ChatService = koinInject()
    val queue = ExternalToolApprovals.queue
    val requests by queue.pending.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val changedMessage = stringResource(R.string.external_tool_approval_changed)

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
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    stringResource(
                        R.string.external_tool_approval_message,
                        current.source,
                        current.toolName,
                        scopeLabel,
                    ),
                )
                Text(
                    stringResource(
                        R.string.external_tool_approval_conversation,
                        current.conversationId.toString(),
                    ),
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (current.argumentsSummary.isNotBlank()) {
                    Text(
                        stringResource(
                            R.string.external_tool_approval_arguments,
                            current.argumentsSummary,
                        ),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                current.answer?.let { answer ->
                    Text(
                        stringResource(R.string.external_tool_approval_answer, answer),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (current.reason.isNotBlank()) {
                    Text(
                        stringResource(R.string.external_tool_approval_reason, current.reason),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val request = queue.take(current.id) ?: return@TextButton
                    scope.launch {
                        // Apply only to the exact call shown above: if it
                        // was decided meanwhile or its arguments no longer
                        // match the queued snapshot, drop the request
                        // visibly instead of approving something else.
                        val snapshot = runCatching {
                            chatService.pendingToolSnapshot(
                                request.conversationId,
                                request.toolCallId,
                            )
                        }.getOrNull()
                        val matches = snapshot != null &&
                            snapshot.toolName == request.toolName &&
                            (request.inputDigest == null ||
                                externalApprovalInputDigest(snapshot.input) == request.inputDigest)
                        if (!matches) {
                            Toast.makeText(context, changedMessage, Toast.LENGTH_LONG).show()
                            return@launch
                        }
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
