package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Internet
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.hugeicons.stroke.Route01
import me.rerere.hugeicons.stroke.Router
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.network.HTTP_PROTOCOL_MODE_PREFERENCE
import me.rerere.rikkahub.data.network.HttpProtocolMode
import me.rerere.rikkahub.data.network.HttpProtocolObservations
import me.rerere.rikkahub.data.network.protocolLabel
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceString
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.androidx.compose.koinViewModel
import kotlin.math.roundToInt
import androidx.compose.material3.TopAppBar

@Composable
fun SettingPreferencesNetworkPage(vm: SettingVM = koinViewModel()) {
    val nav = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val net = settings.networkSetting
    val defaultUserAgent = "RikkaHub-Agents-Android/${BuildConfig.VERSION_NAME}"
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var httpProtocolModeValue by rememberSharedPreferenceString(
        HTTP_PROTOCOL_MODE_PREFERENCE,
        HttpProtocolMode.AUTO.storageValue,
    )
    val httpProtocolMode = HttpProtocolMode.fromStorageValue(httpProtocolModeValue)
    val protocolObservations by HttpProtocolObservations.observations.collectAsStateWithLifecycle()

    fun updateUserAgent(value: String) {
        vm.updateSettings { current ->
            current.copy(
                networkSetting = current.networkSetting.copy(userAgent = value),
            )
        }
    }

    /** 自动重试开关：取反读最新持久值，快速连点不写错末态。 */
    fun toggleAutoRetry() {
        vm.updateSettings { current -> current.copy(enableAutoRetry = !current.enableAutoRetry) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_preferences_network)) },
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
                        Text(stringResource(R.string.setting_page_preferences_network_auto_retry))
                    },
                ) {
                    item(
                        onClick = { toggleAutoRetry() },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Refresh,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_auto_retry_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = settings.enableAutoRetry,
                                onCheckedChange = { toggleAutoRetry() },
                            )
                        },
                    )
                    if (settings.enableAutoRetry) {
                        var retryDraft by remember(settings.responseStreamMaxRetries) {
                            mutableStateOf(settings.responseStreamMaxRetries)
                        }
                        item(
                            headlineContent = {
                                Text(
                                    stringResource(
                                        R.string.setting_page_preferences_network_auto_retry_count_desc,
                                        retryDraft,
                                    )
                                )
                            },
                            trailingContent = {
                                Slider(
                                    value = retryDraft.toFloat(),
                                    onValueChange = { v ->
                                        retryDraft = v.roundToInt()
                                    },
                                    onValueChangeFinished = {
                                        val target = retryDraft
                                        vm.updateSettings { current -> current.copy(responseStreamMaxRetries = target) }
                                    },
                                    valueRange = 0f..10f,
                                    steps = 9,
                                    modifier = Modifier.width(180.dp),
                                )
                            },
                        )
                    }
                }
            }
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = {
                        Text(stringResource(R.string.setting_page_preferences_network_http_protocol))
                    },
                ) {
                    item(
                        onClick = { httpProtocolModeValue = HttpProtocolMode.AUTO.storageValue },
                        leadingContent = {
                            RadioButton(
                                selected = httpProtocolMode == HttpProtocolMode.AUTO,
                                onClick = { httpProtocolModeValue = HttpProtocolMode.AUTO.storageValue },
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_http_protocol_auto))
                        },
                        supportingContent = {
                            Text(
                                stringResource(
                                    R.string.setting_page_preferences_network_http_protocol_auto_desc,
                                ),
                            )
                        },
                    )
                    item(
                        onClick = { httpProtocolModeValue = HttpProtocolMode.HTTP_1_1.storageValue },
                        leadingContent = {
                            RadioButton(
                                selected = httpProtocolMode == HttpProtocolMode.HTTP_1_1,
                                onClick = { httpProtocolModeValue = HttpProtocolMode.HTTP_1_1.storageValue },
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_force_http1))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_force_http1_desc))
                        },
                    )
                    item(
                        headlineContent = {
                            Text(
                                stringResource(
                                    R.string.setting_page_preferences_network_http_protocol_observations,
                                ),
                            )
                        },
                        supportingContent = {
                            if (protocolObservations.isEmpty()) {
                                Text(
                                    stringResource(
                                        R.string
                                            .setting_page_preferences_network_http_protocol_observations_empty,
                                    ),
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                                    protocolObservations.take(MAX_PROTOCOL_OBSERVATIONS_SHOWN).forEach { obs ->
                                        val altSvcNote =
                                            if (obs.altSvcHttp3) {
                                                " · " + stringResource(
                                                    R.string
                                                        .setting_page_preferences_network_http_protocol_alt_svc_h3,
                                                )
                                            } else {
                                                ""
                                            }
                                        val failureNote =
                                            if (obs.http2FailureCount > 0) {
                                                " · " + stringResource(
                                                    R.string
                                                        .setting_page_preferences_network_http_protocol_h2_failures,
                                                    obs.http2FailureCount,
                                                )
                                            } else {
                                                ""
                                            }
                                        Text("${obs.host} — ${protocolLabel(obs.protocol)}$altSvcNote$failureNote")
                                    }
                                }
                            }
                        },
                    )
                }
            }
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = {
                        Text(stringResource(R.string.setting_page_preferences_network_user_agent))
                    },
                ) {
                    item(
                        headlineContent = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.End,
                                verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                            ) {
                                DeferredTextField(
                                    value = net.userAgent,
                                    onCommit = { updateUserAgent(it); true },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = {
                                        Text(stringResource(R.string.setting_page_preferences_network_user_agent))
                                    },
                                    placeholder = { Text(defaultUserAgent) },
                                    supportingText = {
                                        Text(
                                            stringResource(
                                                R.string.setting_page_preferences_network_user_agent_desc,
                                                defaultUserAgent,
                                            )
                                        )
                                    },
                                    singleLine = true,
                                )
                                TextButton(
                                    onClick = { updateUserAgent("") },
                                    enabled = net.userAgent.isNotEmpty(),
                                ) {
                                    Text(stringResource(R.string.setting_model_page_reset_to_default))
                                }
                            }
                        },
                    )
                }
            }
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                    item(
                        onClick = { nav.navigate(Screen.SettingNetworkRouting) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Route01,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_routing))
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingNetworkProxy) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Router,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_proxy))
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingNetworkDns) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Shield01,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_dns_title))
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingNetworkHostOverrides) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.ServerStack01,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_preferences_network_host_overrides))
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                    item(
                        onClick = { nav.navigate(Screen.SettingNetworkTunnel) },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Internet,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.tunnel_enable_title))
                        },
                        trailingContent = {
                            Icon(HugeIcons.ArrowRight01, contentDescription = null)
                        },
                    )
                }
            }
        }
    }
}

private const val MAX_PROTOCOL_OBSERVATIONS_SHOWN = 8
