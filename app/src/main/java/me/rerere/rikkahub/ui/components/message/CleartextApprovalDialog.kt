package me.rerere.rikkahub.ui.components.message

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.network.CleartextApprovalManager
import me.rerere.rikkahub.data.network.CleartextApprovalScope
import me.rerere.rikkahub.data.network.cleartextApprovalDisplay
import me.rerere.rikkahub.data.network.cleartextApprovalKey

/**
 * Root-level cleartext approval card. Rendered once from the activity
 * root so a request from any surface (provider call, tool, sync,
 * externally triggered work) is decided in the app UI with the same
 * button row as tool approvals. Dismissing the card is a denial.
 */
@Composable
fun CleartextApprovalDialog() {
    val request by CleartextApprovalManager.pending.collectAsStateWithLifecycle()
    val pending = request ?: return
    AlertDialog(
        onDismissRequest = { CleartextApprovalManager.resolve(pending, null) },
        title = {
            Text(
                text = stringResource(R.string.cleartext_approval_title),
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Text(
                text = stringResource(
                    R.string.cleartext_approval_body,
                    cleartextApprovalDisplay(
                        cleartextApprovalKey(pending.host, pending.port),
                    ),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            ApprovalDecisionRow(
                inFlight = false,
                chatScopeLabel = stringResource(R.string.cleartext_approval_session),
                onDecision = { decision ->
                    CleartextApprovalManager.resolve(
                        pending,
                        when (decision) {
                            ApprovalDecision.Once -> CleartextApprovalScope.ONCE
                            ApprovalDecision.ChatScope -> CleartextApprovalScope.SESSION
                            ApprovalDecision.Always -> CleartextApprovalScope.ALWAYS
                            ApprovalDecision.Deny -> null
                        },
                    )
                },
            )
        },
        dismissButton = {},
    )
}
