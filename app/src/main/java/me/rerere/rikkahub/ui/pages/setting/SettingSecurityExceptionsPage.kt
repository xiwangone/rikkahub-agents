package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.UiSpacing
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/**
 * 安全例外总览：全仓默认关闭的出站/注入放宽开关集中列在一处，便于一次看全、
 * 看清各自风险描述，再决定要不要放开。各项在各自的设置页也能找到（就近入口），
 * 这里只是聚合入口；开关本体仍读写 networkSetting 的同一字段。
 */
@Composable
fun SettingSecurityExceptionsPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val net = settings.networkSetting
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_security_exceptions)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            item {
                Text(
                    text = stringResource(R.string.setting_security_exceptions_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text(stringResource(R.string.setting_page_security_exceptions)) },
                ) {
                    switchItem(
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
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_proxy_resolved_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_proxy_resolved_desc))
                        },
                    )
                    switchItem(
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
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_https_downgrade_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_https_downgrade_desc))
                        },
                    )
                    switchItem(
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
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_benchmarking_literal_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_benchmarking_literal_desc))
                        },
                    )
                    switchItem(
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
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_dedicated_main_value_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_dedicated_main_value_desc))
                        },
                    )
                    switchItem(
                        checked = net.allowBrowserPrivateTargets,
                        onCheckedChange = { value ->
                            me.rerere.rikkahub.browser.BrowserController.allowPrivateTargets = value
                            vm.updateSettings { current ->
                                current.copy(
                                    networkSetting = current.networkSetting.copy(
                                        allowBrowserPrivateTargets = value,
                                    ),
                                )
                            }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_network_allow_browser_private_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_network_allow_browser_private_desc))
                        },
                    )
                }
            }
        }
    }
}
