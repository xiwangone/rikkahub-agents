package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.diagnoseFailure
import me.rerere.rikkahub.data.chatgpt.ChatGPTAccountEntry
import me.rerere.rikkahub.data.chatgpt.ChatGPTAccountRepository
import me.rerere.rikkahub.data.chatgpt.ChatGPTOAuthManager
import me.rerere.rikkahub.data.chatgpt.ChatGPTOAuthStatus
import me.rerere.rikkahub.data.chatgpt.ChatGPTSiwc
import me.rerere.rikkahub.data.chatgpt.chatGPTRegistrationLabel
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject

private const val TAG = "ChatGPTProviderConfigure"

/**
 * ChatGPT subscription detail page. Sign-in runs through this provider's
 * own registration store, separate from the Codex account pool: stored
 * registrations are listed most recently used first, each with its own
 * continue action, plus a different-account action that registers a new
 * client. Usage is managed in ChatGPT settings, not queried here.
 */
@Composable
fun ChatGPTProviderConfigure(
    provider: ProviderSetting.ChatGPT,
    onEdit: (ProviderSetting.ChatGPT) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val repository: ChatGPTAccountRepository = koinInject()
    val oauthManager: ChatGPTOAuthManager = koinInject()
    val codexRepository: CodexAccountRepository = koinInject()
    val providerManager: ProviderManager = koinInject()
    val toaster = LocalToaster.current
    val entries by repository.entries.collectAsStateWithLifecycle()
    val codexAccounts by codexRepository.accounts.collectAsStateWithLifecycle()
    val oauthStatus by oauthManager.status.collectAsStateWithLifecycle()
    val signedInCount = entries.count { it.credential != null }
    val canEnable = signedInCount > 0
    // Accounts from the previous shared login remain in the Codex pool and
    // keep working there; this page must say plainly that ChatGPT needs a
    // fresh sign-in instead of silently having no usable account.
    val showReloginNotice = codexAccounts.isNotEmpty() && !canEnable

    LaunchedEffect(oauthStatus) {
        when (val status = oauthStatus) {
            is ChatGPTOAuthStatus.Success -> {
                if (status.providerId != provider.id) return@LaunchedEffect
                val outcome = applyOAuthModelRefresh(
                    existing = provider.models,
                    result = runCatching {
                        providerManager.getProviderByType(provider).listModels(provider)
                    },
                    merge = ::mergeCodexModels,
                )
                outcome.error?.let { error ->
                    if (error is CancellationException) throw error
                    // Sign-in itself succeeded; a failed model refresh must
                    // not be silent or the provider looks enabled with no
                    // models and no explanation.
                    AppLog.e(TAG, "ChatGPT sign-in succeeded but listModels failed", error)
                    toaster.show(
                        resources.getString(
                            R.string.setting_provider_page_refresh_catalog_failed,
                            diagnoseFailure(context, error).label,
                        ),
                        type = ToastType.Error,
                    )
                }
                onEdit(provider.copy(enabled = true, models = outcome.models))
                oauthManager.consumeResult()
            }

            is ChatGPTOAuthStatus.Error -> {
                if (status.providerId != provider.id) return@LaunchedEffect
                toaster.show(status.message, type = ToastType.Error)
                oauthManager.consumeResult()
            }

            is ChatGPTOAuthStatus.Waiting, ChatGPTOAuthStatus.Idle -> Unit
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
            ) {
                Text(
                    text = stringResource(R.string.chatgpt_provider_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (showReloginNotice) {
                    Text(
                        text = stringResource(R.string.chatgpt_relogin_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (entries.isEmpty()) {
                    Button(
                        onClick = { oauthManager.startLogin(provider.id) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.chatgpt_continue_with_chatgpt))
                    }
                }
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(ChatGPTSiwc.USAGE_SETTINGS_URL),
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.chatgpt_manage_usage))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.chatgpt_enable),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!canEnable) {
                    Text(
                        text = stringResource(R.string.codex_sign_in_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Switch(
                checked = provider.enabled,
                onCheckedChange = { onEdit(provider.copy(enabled = it)) },
                enabled = provider.enabled || canEnable,
            )
        }

        Text(
            text = stringResource(R.string.codex_accounts_count, entries.size),
            style = MaterialTheme.typography.titleMedium,
        )

        if (entries.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Text(
                    text = stringResource(R.string.chatgpt_no_accounts),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            entries.forEach { entry ->
                ChatGPTRegistrationCard(
                    entry = entry,
                    label = chatGPTRegistrationLabel(entry, entries),
                    onContinue = {
                        oauthManager.startLogin(
                            provider.id,
                            entry.registration.clientId,
                        )
                    },
                    onSignOut = {
                        scope.launch {
                            val revoked = repository.logout(
                                entry.registration.clientId,
                            )
                            if (!revoked) {
                                toaster.show(
                                    resources.getString(
                                        R.string.chatgpt_session_not_revoked,
                                    ),
                                    type = ToastType.Error,
                                )
                            }
                            if (repository.entries.value.none {
                                    it.credential != null
                                } && provider.enabled
                            ) {
                                onEdit(provider.copy(enabled = false))
                            }
                        }
                    },
                )
            }
            OutlinedButton(
                onClick = { oauthManager.startLogin(provider.id) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.chatgpt_other_account))
            }
        }
    }
}

@Composable
private fun ChatGPTRegistrationCard(
    entry: ChatGPTAccountEntry,
    label: String,
    onContinue: () -> Unit,
    onSignOut: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
        ) {
            Text(label, style = MaterialTheme.typography.titleMedium)
            entry.registration.email
                ?.takeIf { it.isNotBlank() && it != label }
                ?.let { email ->
                    Text(
                        email,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            when {
                entry.credential != null -> Text(
                    text = stringResource(R.string.chatgpt_signed_in),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )

                entry.registration.subject != null &&
                    !entry.registration.planUsageGranted -> Text(
                    text = stringResource(R.string.chatgpt_plan_not_granted),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (entry.credential != null) {
                    TextButton(onClick = onSignOut) {
                        Text(
                            stringResource(R.string.chatgpt_sign_out),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Button(onClick = onContinue) {
                    Text(stringResource(R.string.chatgpt_continue_with_chatgpt))
                }
            }
        }
    }
}
