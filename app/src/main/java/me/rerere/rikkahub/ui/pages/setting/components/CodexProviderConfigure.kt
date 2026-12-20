package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.diagnoseFailure
import me.rerere.rikkahub.data.codex.CodexAccount
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexOAuthManager
import me.rerere.rikkahub.data.codex.CodexOAuthStatus
import me.rerere.rikkahub.data.codex.CodexTokenStatus
import me.rerere.rikkahub.data.codex.CodexUsageWindow
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private const val TAG = "CodexProviderConfigure"

@Composable
fun CodexProviderConfigure(
    provider: ProviderSetting.Codex,
    onEdit: (ProviderSetting.Codex) -> Unit,
) {
    val repository = koinInject<CodexAccountRepository>()
    val oauthManager = koinInject<CodexOAuthManager>()
    val providerManager = koinInject<ProviderManager>()
    val accounts by repository.accounts.collectAsStateWithLifecycle()
    val oauthStatus by oauthManager.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：避免 lint 的 LocalContextGetResourceValueCall
    val resources = LocalResources.current
    val canEnable = accounts.any { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID }

    LaunchedEffect(oauthStatus) {
        when (val status = oauthStatus) {
            is CodexOAuthStatus.Success -> {
                // 按归属消费：本页只处理 Codex 页发起的登录（returnProviderId 为 null），
                // ChatGPT 页发起的由那边消费，避免共享状态流被先到一方置 Idle 后另一方错过。
                if (status.returnProviderId != null) return@LaunchedEffect
                val outcome = applyOAuthModelRefresh(
                    existing = provider.models,
                    result = runCatching {
                        providerManager.getProviderByType(provider).listModels(provider)
                    },
                    merge = ::mergeCodexModels,
                )
                outcome.error?.let { error ->
                    if (error is CancellationException) throw error
                    // 登录本身已成功，模型列表拉取失败不能静默吞掉：记日志 + 弹错，
                    // 否则用户看到"登录成功"却没有任何模型可用，也不知道为什么。
                    AppLog.e(TAG, "OAuth login succeeded but listModels failed", error)
                    toaster.show(
                        resources.getString(
                            R.string.setting_provider_page_refresh_catalog_failed,
                            diagnoseFailure(context, error).label,
                        ),
                        type = ToastType.Error,
                    )
                }
                onEdit(provider.copy(models = outcome.models))
                toaster.show(
                    resources.getString(R.string.codex_oauth_success),
                    type = ToastType.Success,
                )
                oauthManager.consumeResult()
            }

            is CodexOAuthStatus.Error -> {
                if (status.returnProviderId != null) return@LaunchedEffect
                toaster.show(status.message, type = ToastType.Error)
                oauthManager.consumeResult()
            }

            else -> {
                Unit
            }
        }
    }

    // 账号多了会超出一屏：根 Column 自己滚动（外层 pager 页不滚动；padding 原本就在这里，不重复加）
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
    ) {
        Text(
            text = provider.name,
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            text = stringResource(R.string.codex_provider_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = oauthManager::startLogin,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.codex_sign_in))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.codex_enable),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text =
                        if (canEnable) {
                            stringResource(R.string.codex_round_robin_description)
                        } else {
                            stringResource(R.string.codex_sign_in_required)
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = provider.enabled,
                onCheckedChange = { onEdit(provider.copy(enabled = it)) },
                enabled = provider.enabled || canEnable,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.codex_accounts_count, accounts.size),
                style = MaterialTheme.typography.titleMedium,
            )
            OutlinedButton(
                onClick = {
                    scope.launch {
                        repository.refreshAll()
                    }
                },
                enabled = accounts.isNotEmpty(),
            ) {
                Text(stringResource(R.string.codex_check_status))
            }
        }

        if (accounts.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors =
                    CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
            ) {
                Text(
                    text = stringResource(R.string.codex_no_accounts),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            accounts.forEach { account ->
                CodexAccountCard(
                    account = account,
                    removeTitle = stringResource(R.string.codex_remove_account_title),
                    onEnabledChange = { enabled ->
                        scope.launch { repository.setEnabled(account.id, enabled) }
                    },
                    onRefresh = {
                        scope.launch {
                            runCatching { repository.refreshAccount(account.id) }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    toaster.show(
                                        it.message ?: context.getString(
                                            R.string.codex_refresh_failed,
                                        ),
                                        type = ToastType.Error,
                                    )
                                }
                        }
                    },
                    onReauthenticate = oauthManager::startLogin,
                    onDelete = {
                        scope.launch {
                            repository.delete(account.id)
                            if (repository.accounts.value.isEmpty() && provider.enabled) {
                                onEdit(provider.copy(enabled = false))
                            }
                        }
                    },
                )
            }
        }
    }
}

internal fun mergeCodexModels(
    existing: List<Model>,
    refreshed: List<Model>,
): List<Model> {
    val refreshedByModelId = refreshed.associateBy(Model::modelId)
    val merged =
        existing.map { model ->
            refreshedByModelId[model.modelId]?.let { refreshedModel ->
                model.copy(
                    inputModalities = refreshedModel.inputModalities,
                    outputModalities = refreshedModel.outputModalities,
                    abilities = refreshedModel.abilities,
                )
            } ?: model
        }
    val existingModelIds = existing.mapTo(mutableSetOf(), Model::modelId)
    return merged + refreshed.filterNot { it.modelId in existingModelIds }
}

/**
 * Shared by the Codex and ChatGPT subscription pages: both show the same
 * ChatGPT account, so only the delete dialog title differs per provider.
 */
@Composable
internal fun CodexAccountCard(
    account: CodexAccount,
    onEnabledChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onReauthenticate: () -> Unit,
    onDelete: () -> Unit,
    removeTitle: String,
) {
    var showDeleteConfirmation by remember { mutableStateOf(false) }

    if (showDeleteConfirmation) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmation = false },
            title = { Text(removeTitle) },
            text = { Text(stringResource(R.string.codex_remove_account_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirmation = false
                        onDelete()
                    },
                ) {
                    Text(
                        stringResource(R.string.codex_remove),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmation = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.name, style = MaterialTheme.typography.titleMedium)
                    if (account.email.isNotBlank()) {
                        Text(
                            account.email,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Switch(
                    checked = account.enabled,
                    onCheckedChange = onEnabledChange,
                )
            }

            Text(
                text =
                    when (account.tokenStatus) {
                        CodexTokenStatus.AVAILABLE -> stringResource(R.string.codex_token_available)
                        CodexTokenStatus.EXPIRED -> stringResource(R.string.codex_token_expired)
                        CodexTokenStatus.INVALID -> stringResource(R.string.codex_token_unavailable)
                        CodexTokenStatus.UNKNOWN -> stringResource(R.string.codex_token_not_checked)
                    },
                style = MaterialTheme.typography.labelMedium,
                color =
                    when (account.tokenStatus) {
                        CodexTokenStatus.AVAILABLE -> MaterialTheme.colorScheme.primary
                        CodexTokenStatus.INVALID, CodexTokenStatus.EXPIRED -> MaterialTheme.colorScheme.error
                        CodexTokenStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )

            account.usage?.primary?.let {
                CodexUsageRow(
                    window = it,
                    fallbackName = stringResource(R.string.codex_five_hour_limit),
                )
            }
            account.usage?.secondary?.let {
                CodexUsageRow(
                    window = it,
                    fallbackName = stringResource(R.string.codex_weekly_limit),
                )
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onRefresh) {
                    Text(stringResource(R.string.codex_refresh))
                }
                TextButton(onClick = onReauthenticate) {
                    Text(stringResource(R.string.codex_reauthenticate))
                }
                TextButton(onClick = { showDeleteConfirmation = true }) {
                    Text(
                        stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CodexUsageRow(
    window: CodexUsageWindow,
    fallbackName: String,
) {
    val remaining = (100.0 - window.usedPercent).coerceIn(0.0, 100.0)
    val name =
        when (window.windowMinutes) {
            300L -> stringResource(R.string.codex_five_hour_limit)
            10_080L -> stringResource(R.string.codex_weekly_limit)
            43_200L -> stringResource(R.string.codex_monthly_limit)
            null -> fallbackName
            else -> stringResource(R.string.codex_minute_limit, window.windowMinutes)
        }
    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.codex_percent_remaining, remaining.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        LinearProgressIndicator(
            progress = { (remaining / 100.0).toFloat() },
            modifier = Modifier.fillMaxWidth(),
        )
        window.resetsAt?.let { epochSeconds ->
            Text(
                text =
                    stringResource(
                        R.string.codex_resets_at,
                        RESET_FORMAT.format(Instant.ofEpochSecond(epochSeconds)),
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

internal val RESET_FORMAT: DateTimeFormatter =
    DateTimeFormatter
        .ofPattern("yyyy-MM-dd HH:mm")
        .withZone(ZoneId.systemDefault())
