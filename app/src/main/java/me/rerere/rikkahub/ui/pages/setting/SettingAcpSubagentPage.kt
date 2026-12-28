package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CloudServer
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.acpConfigComplete
import me.rerere.rikkahub.data.ai.tools.local.acpConfigReady
import me.rerere.rikkahub.data.ai.tools.local.withAcpSubagentHostDeleted
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.SelectTextField
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.UiSpacing
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

/**
 * Keep the enabled flag consistent with the configuration: enabling requires
 * a chosen saved host and a non-blank command, and clearing either one while
 * enabled switches the feature back off instead of leaving a broken "on".
 */
internal fun Settings.withAcpSubagentConfig(
    enabled: Boolean = acpSubagentEnabled,
    hostName: String = acpSubagentHostName,
    command: String = acpSubagentCommand,
    cwd: String = acpSubagentCwd,
    model: String = acpSubagentModel,
): Settings = copy(
    acpSubagentEnabled = enabled && acpConfigComplete(hostName, command),
    acpSubagentHostName = hostName,
    acpSubagentCommand = command,
    acpSubagentCwd = cwd,
    acpSubagentModel = model,
)

/** Adds or removes the ACP sub-agent option from an assistant's local-tool list. */
private fun List<LocalToolOption>.withAcpSubagent(enabled: Boolean): List<LocalToolOption> =
    if (enabled) {
        if (LocalToolOption.AcpSubagent in this) this else this + LocalToolOption.AcpSubagent
    } else {
        this - LocalToolOption.AcpSubagent
    }

/**
 * ACP sub-agent settings: enable switch, saved-host connection choice (or a
 * new saved host through the existing host editor), remote command, default
 * working directory and model. The connection itself is a saved SSH host;
 * this page stores only its name plus the agent launch settings.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingAcpSubagentPage() {
    val settingsStore: SettingsStore = koinInject()
    val sshHostRepository: SshHostRepository = koinInject()
    val vaultRepo: me.rerere.rikkahub.data.vault.CredentialVaultRepository = koinInject()
    val settings = LocalSettings.current
    val navigator = LocalNavController.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val loadFailedFormat = stringResource(R.string.setting_ssh_hosts_load_failed)
    val saveFailedFormat = stringResource(R.string.ssh_hosts_save_failed)

    var hosts by remember { mutableStateOf<List<SshHostEntity>>(emptyList()) }
    var hostsLoaded by remember { mutableStateOf(false) }
    var showNewHost by remember { mutableStateOf(false) }

    fun reloadHosts() {
        scope.launch {
            runCatching { sshHostRepository.getAll() }
                .onSuccess {
                    hosts = it
                    hostsLoaded = true
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    AppLog.w("AcpSubagentPage", "failed to load saved hosts: ${e.message}")
                    toaster.show(loadFailedFormat.format(e.message ?: e.javaClass.simpleName))
                }
        }
    }

    LaunchedEffect(Unit) { reloadHosts() }

    // A selected host that no longer exists (deleted elsewhere, or a restore
    // that changed the host list) clears the selection instead of leaving a
    // stale binding a same-name host could silently revive. A failed
    // settings write is shown, not swallowed.
    LaunchedEffect(hostsLoaded, hosts, settings.acpSubagentHostName) {
        val selectedHost = settings.acpSubagentHostName
        if (hostsLoaded && selectedHost.isNotBlank() && hosts.none { it.name == selectedHost }) {
            runCatching {
                settingsStore.update { current ->
                    current.withAcpSubagentHostDeleted(selectedHost)
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w("AcpSubagentPage", "failed to clear stale ACP host: ${e.message}")
                toaster.show(saveFailedFormat.format(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    // Until the host list has loaded, fall back to the non-empty check so the
    // page does not flash an unconfigured state; once loaded, readiness also
    // requires the selected host to still exist.
    val configured = if (hostsLoaded) {
        acpConfigReady(
            settings.acpSubagentHostName,
            settings.acpSubagentCommand,
            hosts.map { it.name },
        )
    } else {
        acpConfigComplete(settings.acpSubagentHostName, settings.acpSubagentCommand)
    }
    val selectedHostKnown = !hostsLoaded || hosts.any { it.name == settings.acpSubagentHostName }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_acp_subagent_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            item {
                CardGroup(
                    modifier = Modifier.fillMaxWidth(),
                    title = { Text(stringResource(R.string.setting_acp_subagent_switch)) },
                ) {
                    switchItem(
                        checked = settings.acpSubagentEnabled,
                        // Not configured yet: the switch cannot turn on. It
                        // stays operable while on so it can always turn off.
                        enabled = configured || settings.acpSubagentEnabled,
                        onCheckedChange = { wanted ->
                            scope.launch {
                                settingsStore.update { s -> s.withAcpSubagentConfig(enabled = wanted) }
                            }
                        },
                        leadingContent = { CardGroupIcon(HugeIcons.Robot01) },
                        headlineContent = { Text(stringResource(R.string.setting_acp_subagent_switch_desc)) },
                        supportingContent = {
                            Text(
                                if (configured) {
                                    stringResource(R.string.setting_acp_subagent_switch_ready)
                                } else {
                                    stringResource(R.string.setting_acp_subagent_not_configured)
                                },
                            )
                        },
                    )
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.fillMaxWidth(),
                    title = { Text(stringResource(R.string.setting_acp_subagent_connection)) },
                ) {
                    formItem(
                        leadingContent = { CardGroupIcon(HugeIcons.CloudServer) },
                        headlineContent = { Text(stringResource(R.string.setting_acp_subagent_host)) },
                        supportingContent = {
                            Text(
                                when {
                                    hosts.isEmpty() ->
                                        stringResource(R.string.setting_acp_subagent_no_hosts)
                                    settings.acpSubagentHostName.isNotBlank() && !selectedHostKnown ->
                                        stringResource(
                                            R.string.setting_acp_subagent_host_missing,
                                            settings.acpSubagentHostName,
                                        )
                                    else -> stringResource(R.string.setting_acp_subagent_host_desc)
                                },
                            )
                        },
                    ) {
                        SelectTextField(
                            value = settings.acpSubagentHostName,
                            options = hosts,
                            onOptionSelected = { host ->
                                scope.launch {
                                    settingsStore.update { s ->
                                        s.withAcpSubagentConfig(hostName = host.name)
                                    }
                                }
                            },
                            readOnly = true,
                            label = { Text(stringResource(R.string.setting_acp_subagent_host)) },
                            placeholder = { Text(stringResource(R.string.setting_acp_subagent_host_placeholder)) },
                            optionToString = { host ->
                                if (host.displayTitle() == host.name) {
                                    host.name
                                } else {
                                    "${host.displayTitle()} (${host.name})"
                                }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedButton(
                            onClick = { showNewHost = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.setting_acp_subagent_new_host))
                        }
                    }
                }
            }

            item {
                AgyBindSection(
                    hostName = settings.acpSubagentHostName,
                    onOpenClient = {
                        navigator.navigate(Screen.AgyClient(settings.acpSubagentHostName))
                    },
                )
            }

            item {
                CardGroup(
                    modifier = Modifier.fillMaxWidth(),
                    title = { Text(stringResource(R.string.setting_acp_subagent_agent)) },
                ) {
                    formItem(
                        leadingContent = { CardGroupIcon(HugeIcons.ComputerTerminal01) },
                        headlineContent = { Text(stringResource(R.string.setting_acp_subagent_command)) },
                        supportingContent = { Text(stringResource(R.string.setting_acp_subagent_command_desc)) },
                    ) {
                        DeferredTextField(
                            value = settings.acpSubagentCommand,
                            onCommit = { text ->
                                scope.launch {
                                    settingsStore.update { s -> s.withAcpSubagentConfig(command = text) }
                                }
                                true
                            },
                            transform = { it.trim() },
                            label = { Text(stringResource(R.string.setting_acp_subagent_command)) },
                            placeholder = { Text(stringResource(R.string.setting_acp_subagent_command_placeholder)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        DeferredTextField(
                            value = settings.acpSubagentCwd,
                            onCommit = { text ->
                                scope.launch {
                                    settingsStore.update { s -> s.withAcpSubagentConfig(cwd = text) }
                                }
                                true
                            },
                            transform = { it.trim() },
                            label = { Text(stringResource(R.string.setting_acp_subagent_cwd)) },
                            supportingText = { Text(stringResource(R.string.setting_acp_subagent_cwd_desc)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        DeferredTextField(
                            value = settings.acpSubagentModel,
                            onCommit = { text ->
                                scope.launch {
                                    settingsStore.update { s -> s.withAcpSubagentConfig(model = text) }
                                }
                                true
                            },
                            transform = { it.trim() },
                            label = { Text(stringResource(R.string.setting_acp_subagent_model)) },
                            supportingText = { Text(stringResource(R.string.setting_acp_subagent_model_desc)) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                    }
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.fillMaxWidth(),
                    title = { Text(stringResource(R.string.setting_acp_subagent_assistants)) },
                ) {
                    switchItem(
                        checked = settings.assistants.isNotEmpty() && settings.assistants.all {
                            LocalToolOption.AcpSubagent in it.localTools
                        },
                        enabled = settings.assistants.isNotEmpty(),
                        onCheckedChange = { wanted ->
                            scope.launch {
                                settingsStore.update { s ->
                                    s.copy(
                                        assistants = s.assistants.map { a ->
                                            a.copy(localTools = a.localTools.withAcpSubagent(wanted))
                                        },
                                    )
                                }
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.setting_acp_subagent_assistants_all)) },
                        supportingContent = {
                            // The master switch reads off unless every
                            // assistant is on; say so when only some are.
                            val enabledCount = settings.assistants.count {
                                LocalToolOption.AcpSubagent in it.localTools
                            }
                            Text(
                                if (enabledCount in 1 until settings.assistants.size) {
                                    stringResource(
                                        R.string.setting_acp_subagent_assistants_partial,
                                        enabledCount,
                                        settings.assistants.size,
                                    )
                                } else {
                                    stringResource(R.string.setting_acp_subagent_assistants_desc)
                                },
                            )
                        },
                    )
                    settings.assistants.forEach { assistant ->
                        switchItem(
                            checked = LocalToolOption.AcpSubagent in assistant.localTools,
                            onCheckedChange = { wanted ->
                                scope.launch {
                                    settingsStore.update { s ->
                                        s.copy(
                                            assistants = s.assistants.map { a ->
                                                if (a.id == assistant.id) {
                                                    a.copy(localTools = a.localTools.withAcpSubagent(wanted))
                                                } else {
                                                    a
                                                }
                                            },
                                        )
                                    }
                                }
                            },
                            headlineContent = { Text(assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }) },
                        )
                    }
                }
            }

            item {
                Text(
                    text = stringResource(R.string.setting_acp_subagent_setup_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }

    if (showNewHost) {
        // New connection: the existing saved-host editor and repository, so
        // credentials, jump hosts and host-key handling stay in one place.
        SshHostEditDialog(
            initial = null,
            vaultRepo = vaultRepo,
            savedHosts = hosts,
            onDismiss = { showNewHost = false },
            onSave = { entity ->
                scope.launch {
                    runCatching { sshHostRepository.upsert(entity) }
                        .onSuccess {
                            showNewHost = false
                            reloadHosts()
                            settingsStore.update { s ->
                                s.withAcpSubagentConfig(hostName = entity.name)
                            }
                        }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            AppLog.w("AcpSubagentPage", "failed to save SSH host: ${e.message}")
                            toaster.show(saveFailedFormat.format(e.message ?: e.javaClass.simpleName))
                        }
                }
            },
        )
    }
}
