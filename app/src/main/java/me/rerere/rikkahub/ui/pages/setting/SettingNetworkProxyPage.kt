package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Router
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.network.resolveProxyPasswordForAuth
import me.rerere.rikkahub.data.network.toProxyOrNull
import okhttp3.Credentials
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.DraftState
import me.rerere.rikkahub.ui.components.setting.canTestProxyUrl
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.ui.components.vault.SecretRefFieldState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.ui.theme.UiSpacing
import okhttp3.OkHttpClient
import okhttp3.Request
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.io.IOException
import java.util.concurrent.TimeUnit
import androidx.compose.material3.TopAppBar

private const val PROXY_TEST_URL = "https://www.google.com/generate_204"

/** 代理弹窗草稿：URL + 认证（打开弹窗时从已保存值同步初始化，取消即丢弃）。 */
internal data class ProxyDraft(
    val url: String = "",
    val username: String = "",
    val password: String = "",
) {
    companion object {
        fun from(net: NetworkSetting) = ProxyDraft(net.proxyUrl, net.proxyUsername, net.proxyPassword)
    }
}

@Composable
fun SettingNetworkProxyPage(vm: SettingVM = koinViewModel()) {
    val httpClient = koinInject<OkHttpClient>()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val net = settings.networkSetting
    var proxyUrl by remember(net.proxyUrl) {
        mutableStateOf(net.proxyUrl)
    }
    var proxyUsername by remember(net.proxyUsername) {
        mutableStateOf(net.proxyUsername)
    }
    var proxyPassword by remember(net.proxyPassword) {
        mutableStateOf(net.proxyPassword)
    }
    val proxyDraft = remember { DraftState(ProxyDraft.from(net)) }
    // 口令字段打字只改本地草稿、失焦才写回：确认/测连前先同步提交草稿，
    // 否则直接点确认时读到的仍是旧值（口令静默丢失）。
    val secretState = remember { SecretRefFieldState() }
    var proxyPasswordVisible by remember { mutableStateOf(false) }
    var proxyDialogVisible by remember { mutableStateOf(false) }
    val proxyUrlInvalid = proxyDraft.draft.url.isNotBlank() && !canTestProxyUrl(proxyDraft.draft.url)
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    var proxyTesting by remember { mutableStateOf(false) }

    fun loadProxyDrafts() {
        proxyDraft.load(ProxyDraft(proxyUrl, proxyUsername, proxyPassword))
        proxyPasswordVisible = false
    }

    fun saveProxy() {
        val saved = proxyDraft.save()
        vm.updateSettings { current ->
            current.copy(
                networkSetting = current.networkSetting.copy(
                    proxyUrl = saved.url,
                    proxyUsername = saved.username,
                    proxyPassword = saved.password,
                ),
            )
        }
    }

    fun resetProxy() {
        proxyDraft.edit(ProxyDraft())
    }

    fun testProxy(urlToTest: String = proxyUrl, usernameToTest: String = proxyUsername, passwordToTest: String = proxyPassword) {
        val proxy = urlToTest.toProxyOrNull() ?: return
        if (proxyTesting) return
        proxyTesting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val resolvedPwd = resolveProxyPasswordForAuth(passwordToTest).orEmpty()
                    val testBuilder = httpClient.newBuilder()
                        .proxy(proxy)
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(10, TimeUnit.SECONDS)
                        .callTimeout(15, TimeUnit.SECONDS)
                    if (usernameToTest.isNotBlank() || resolvedPwd.isNotBlank()) {
                        val credential = Credentials.basic(usernameToTest, resolvedPwd)
                        testBuilder.proxyAuthenticator { _, response ->
                            if (response.request.header("Proxy-Authorization") != null) null
                            else response.request.newBuilder().header("Proxy-Authorization", credential).build()
                        }
                    }
                    val testClient = testBuilder.build()
                    testClient.newCall(
                        Request.Builder()
                            .url(PROXY_TEST_URL)
                            .head()
                            .build()
                    ).execute().use { response ->
                        if (response.code != 204) {
                            throw IOException("HTTP ${response.code} ${response.message}")
                        }
                    }
                }
            }
            result.onSuccess {
                toaster.show(
                    resources.getString(R.string.backup_page_connection_success),
                    type = ToastType.Success,
                )
            }.onFailure { error ->
                toaster.show(
                    resources.getString(
                        R.string.backup_page_connection_failed,
                        error.message.orEmpty(),
                    ),
                    type = ToastType.Error,
                )
            }
            proxyTesting = false
        }
    }

    if (proxyDialogVisible) {
        AlertDialog(
            onDismissRequest = {
                proxyDraft.discard()
                proxyDialogVisible = false
            },
            modifier = Modifier.imePadding(),
            title = {
                Text(stringResource(R.string.setting_page_preferences_network_proxy))
            },
            text = {
                ScrollableDialogContent {
                    SettingTextField(
                        value = proxyDraft.draft.url,
                        onValueChange = { newValue -> proxyDraft.edit { it.copy(url = newValue) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(stringResource(R.string.setting_page_preferences_network_proxy))
                        },
                        placeholder = { Text("http://127.0.0.1:7890") },
                        supportingText = {
                            Text(
                                stringResource(
                                    if (proxyUrlInvalid) {
                                        R.string.setting_page_preferences_network_proxy_invalid
                                    } else {
                                        R.string.setting_page_preferences_network_proxy_desc
                                    }
                                )
                            )
                        },
                        isError = proxyUrlInvalid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                    )
                    SettingTextField(
                        value = proxyDraft.draft.username,
                        onValueChange = { newValue -> proxyDraft.edit { it.copy(username = newValue) } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.backup_page_username)) },
                        singleLine = true,
                    )
                    SecretRefField(
                        value = proxyDraft.draft.password,
                        onValueChange = { newValue -> proxyDraft.edit { it.copy(password = newValue) } },
                        label = stringResource(R.string.backup_page_password),
                        nameHint = "PROXY_PASSWORD",
                        singleLine = true,
                        state = secretState,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = {
                                secretState.commitAll()
                                testProxy(proxyDraft.draft.url, proxyDraft.draft.username, proxyDraft.draft.password)
                            },
                            enabled = canTestProxyUrl(proxyDraft.draft.url) && !proxyTesting,
                        ) {
                            if (proxyTesting) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Text(stringResource(R.string.setting_provider_page_test))
                            }
                        }
                        TextButton(
                            onClick = ::resetProxy,
                            enabled = proxyDraft.draft.url.isNotEmpty() ||
                                proxyDraft.draft.username.isNotEmpty() ||
                                proxyDraft.draft.password.isNotEmpty(),
                        ) {
                            Text(stringResource(R.string.setting_model_page_reset_to_default))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        secretState.commitAll()
                        saveProxy()
                        proxyDialogVisible = false
                    },
                    enabled = !proxyUrlInvalid,
                ) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        proxyDraft.discard()
                        proxyDialogVisible = false
                    },
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_preferences_network_proxy)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = {
                        Text(stringResource(R.string.setting_page_preferences_network_proxy))
                    },
                ) {
                    item(
                        onClick = {
                            loadProxyDrafts()
                            proxyDialogVisible = true
                        },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Router,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_config))
                        },
                        supportingContent = {
                            Text(
                                if (proxyUrl.isBlank()) {
                                    stringResource(
                                        R.string.setting_page_preferences_network_proxy_desc
                                    )
                                } else {
                                    proxyUrl
                                }
                            )
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_provider_page_test_connection))
                        },
                        trailingContent = {
                            TextButton(
                                onClick = ::testProxy,
                                enabled = canTestProxyUrl(proxyUrl) && !proxyTesting,
                            ) {
                                if (proxyTesting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Text(stringResource(R.string.setting_provider_page_test))
                                }
                            }
                        },
                    )
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_proxy_resolved_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_proxy_resolved_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = net.allowProxyResolvedFetchHosts,
                                onCheckedChange = { value ->
                                    vm.updateSettings { current ->
                                        current.copy(
                                            networkSetting = current.networkSetting.copy(
                                                allowProxyResolvedFetchHosts = value,
                                            ),
                                        )
                                    }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_https_downgrade_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_https_downgrade_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = net.allowHttpsDowngradeRedirects,
                                onCheckedChange = { value ->
                                    vm.updateSettings { current ->
                                        current.copy(
                                            networkSetting = current.networkSetting.copy(
                                                allowHttpsDowngradeRedirects = value,
                                            ),
                                        )
                                    }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_dedicated_main_value_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_dedicated_main_value_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = net.allowDedicatedMainValueInTemplates,
                                onCheckedChange = { value ->
                                    vm.updateSettings { current ->
                                        current.copy(
                                            networkSetting = current.networkSetting.copy(
                                                allowDedicatedMainValueInTemplates = value,
                                            ),
                                        )
                                    }
                                },
                            )
                        },
                    )
                    item(
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_benchmarking_literal_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_benchmarking_literal_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = net.allowBenchmarkingLiteralTargets,
                                onCheckedChange = { value ->
                                    vm.updateSettings { current ->
                                        current.copy(
                                            networkSetting = current.networkSetting.copy(
                                                allowBenchmarkingLiteralTargets = value,
                                            ),
                                        )
                                    }
                                },
                            )
                        },
                    )
                }
            }
        }
    }
}
