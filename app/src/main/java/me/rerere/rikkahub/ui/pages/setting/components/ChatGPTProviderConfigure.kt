package me.rerere.rikkahub.ui.pages.setting.components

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
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexOAuthManager
import me.rerere.rikkahub.data.codex.CodexOAuthStatus
import me.rerere.rikkahub.data.codex.CodexTokenStatus
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject

private const val TAG = "ChatGPTProviderConfigure"

/**
 * ChatGPT subscription detail page. It shares the Codex backend and the same
 * ChatGPT account OAuth login as the Codex provider, so the account card and
 * the model merge logic are reused from
 * [CodexProviderConfigure]; this page only differs in copy and in telling
 * the OAuth manager to deep-link back to this provider after login.
 */
@Composable
fun ChatGPTProviderConfigure(
    provider: ProviderSetting.ChatGPT,
    onEdit: (ProviderSetting.ChatGPT) -> Unit,
) {
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：Composable 作用域内用 context.getString 会被 lint 判为配置变化后取到过期值。
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val repository: CodexAccountRepository = koinInject()
    val oauthManager: CodexOAuthManager = koinInject()
    val providerManager: ProviderManager = koinInject()
    val toaster = LocalToaster.current
    val accounts by repository.accounts.collectAsStateWithLifecycle()
    val oauthStatus by oauthManager.status.collectAsStateWithLifecycle()
    // 与 Codex 页一致：token 已失效的账号不算可用
    val canEnable = accounts.any { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID }

    LaunchedEffect(oauthStatus) {
        when (val status = oauthStatus) {
            is CodexOAuthStatus.Success -> {
                // 按归属消费：本页只处理自己发起的登录（startLogin 传了本页 provider id），
                // Codex 页发起的（returnProviderId 为 null）由那边消费，避免共享状态流
                // 被先到一方置 Idle 后另一方错过。
                if (status.returnProviderId != provider.id) return@LaunchedEffect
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
                    // 否则用户看到提供商已启用却没有任何模型可用，也不知道为什么。
                    AppLog.e(TAG, "OAuth login succeeded but listModels failed", error)
                    toaster.show(
                        resources.getString(
                            R.string.setting_provider_page_refresh_catalog_failed,
                            diagnoseFailure(context, error).label,
                        ),
                        type = ToastType.Error,
                    )
                }
                val merged = outcome.models
                onEdit(provider.copy(enabled = true, models = merged))
                oauthManager.consumeResult()
            }

            is CodexOAuthStatus.Error -> {
                if (status.returnProviderId != provider.id) return@LaunchedEffect
                toaster.show(status.message, type = ToastType.Error)
                oauthManager.consumeResult()
            }

            CodexOAuthStatus.Waiting, CodexOAuthStatus.Idle -> Unit
        }
    }

    // 账号多了会超出一屏：根 Column 自己滚动并留边距（外层 pager 页不滚动、无 padding）
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors =
                CardDefaults.cardColors(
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
                Button(
                    onClick = { oauthManager.startLogin(provider.id) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.codex_sign_in))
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
                    text = stringResource(R.string.chatgpt_no_accounts),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            accounts.forEach { account ->
                CodexAccountCard(
                    account = account,
                    removeTitle = stringResource(R.string.chatgpt_remove_account_title),
                    onEnabledChange = { enabled ->
                        scope.launch { repository.setEnabled(account.id, enabled) }
                    },
                    onRefresh = {
                        scope.launch {
                            runCatching { repository.refreshAccount(account.id) }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    toaster.show(
                                        it.message ?: resources.getString(
                                            R.string.codex_refresh_failed,
                                        ),
                                        type = ToastType.Error,
                                    )
                                }
                        }
                    },
                    onReauthenticate = { oauthManager.startLogin(provider.id) },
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
