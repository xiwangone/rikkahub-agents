package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.AgyBindState
import me.rerere.rikkahub.data.ai.tools.local.AgyLoginHandle
import me.rerere.rikkahub.data.ai.tools.local.AgyUsageBucket
import me.rerere.rikkahub.data.ai.tools.local.agyChannelFor
import me.rerere.rikkahub.data.ai.tools.local.agyLoginFormUnsupported
import me.rerere.rikkahub.data.ai.tools.local.agyChannelKey
import me.rerere.rikkahub.data.ai.tools.local.agyCwdLooksValid
import me.rerere.rikkahub.data.ai.tools.local.agyMcpConfigSnippet
import me.rerere.rikkahub.data.ai.tools.local.agyTurboFor
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.workspace.WorkspaceManager
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject

private const val AGY_BIND_TIMEOUT_MS = 10 * 60 * 1000L
private const val AGY_INSTALL_COMMAND =
    "curl -fsSL https://antigravity.google/cli/install.sh | bash"

/**
 * agy sign-in binding card for the selected host. State is measured live on
 * the host every time; nothing about the account is stored in the app. The
 * client entry opens the ACP client page for the same host.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgyBindSection(hostName: String, onOpenClient: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val repo: SshHostRepository = koinInject()
    val vaultRepo: CredentialVaultRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val workspaceManager: WorkspaceManager = koinInject()
    val workspaceRepository: WorkspaceRepository = koinInject()
    val settings = LocalSettings.current
    var showTurboConfirm by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val client = remember(
        context, repo, vaultRepo, settings.agyChannel, hostName,
        settings.agySandboxRoot, settings.agyDirectHost,
        settings.agyDirectPort, settings.agyDirectTokenRef,
    ) {
        agyChannelFor(
            me.rerere.rikkahub.data.ai.tools.local.AgyChannelConfig(
            channel = settings.agyChannel,
            sshHostName = hostName,
            sandboxRoot = settings.agySandboxRoot,
            directHost = settings.agyDirectHost,
            directPort = settings.agyDirectPort,
            directTokenRef = settings.agyDirectTokenRef,
            context = context.applicationContext,
            repo = repo,
            vaultRepository = vaultRepo,
            workspaceManager = workspaceManager,
            workspaceRepository = workspaceRepository,
        )
        )
    }
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    // Everything that identifies the probe target. Switching channel, host
    // or direct endpoint must drop the previous target's signed-in/failed
    // state and quota instead of showing them for the new target.
    val targetKey = listOf(
        settings.agyChannel, hostName, settings.agySandboxRoot,
        settings.agyDirectHost, settings.agyDirectPort, settings.agyDirectTokenRef,
    )
    val currentTargetKey by rememberUpdatedState(targetKey)
    val latestClient by rememberUpdatedState(client)
    val latestSettings by rememberUpdatedState(settings)
    var state by remember { mutableStateOf<AgyBindState>(AgyBindState.Unknown) }
    var loginHandle by remember { mutableStateOf<AgyLoginHandle?>(null) }
    var loginFallbackUsed by remember { mutableStateOf(false) }
    var showRebindConfirm by remember { mutableStateOf(false) }
    var lastTargetKey by remember { mutableStateOf(targetKey) }
    var probeGeneration by remember { mutableStateOf(0) }
    var pendingCommit by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            val active = loginHandle
            loginHandle = null
            if (active != null) {
                kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    runCatching { active.cancel() }
                }
            }
        }
    }
    var usageBuckets by remember { mutableStateOf<List<AgyUsageBucket>?>(null) }
    var usageError by remember { mutableStateOf<String?>(null) }
    var usageLoading by remember { mutableStateOf(false) }

    // Reset target-bound state when the user switches target, without replacing
    // the MutableState instances mid-probe when focus-loss commits a field.
    LaunchedEffect(targetKey) {
        if (targetKey != lastTargetKey) {
            lastTargetKey = targetKey
            if (!pendingCommit) {
                probeGeneration++
                state = AgyBindState.Unknown
            }
            usageBuckets = null
            usageError = null
            usageLoading = false
        }
    }

    fun refreshUsage() {
        val probedKey = currentTargetKey
        val probedClient = latestClient
        usageLoading = true
        scope.launch {
            runCatching { probedClient.usageBuckets() }
                .onSuccess { buckets ->
                    if (currentTargetKey == probedKey) {
                        usageBuckets = buckets
                        usageError = null
                    }
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    if (currentTargetKey == probedKey) {
                        usageError = e.message ?: e.javaClass.simpleName
                    }
                }
            if (currentTargetKey == probedKey) {
                usageLoading = false
            }
        }
    }

    fun refresh() {
        // Commit any deferred-field draft first (focus loss), then probe
        // with the latest settings/client so a just-typed direct host is
        // not silently probed at its old value.
        val gen = ++probeGeneration
        pendingCommit = true
        focusManager.clearFocus()
        if (latestSettings.agyChannel == "ssh" && hostName.isBlank()) {
            pendingCommit = false
            state = AgyBindState.Unknown
            return
        }
        state = AgyBindState.Checking
        scope.launch {
            try {
                delay(300)
                if (probeGeneration != gen) return@launch
                pendingCommit = false
                val probedKey = currentTargetKey
                val probedClient = latestClient
                if (latestSettings.agyChannel == "ssh" && hostName.isBlank()) {
                    state = AgyBindState.Unknown
                    return@launch
                }
                // A dead cached SSH session surfaces here; land in the failed
                // state with a recheck button instead of crashing settings.
                val result = runCatching { probedClient.probeBindState() }
                    .getOrElse { e ->
                        if (e is CancellationException) throw e
                        AgyBindState.Failed(e.message ?: e.javaClass.simpleName)
                    }
                // A slow probe for the previous target must not overwrite the
                // state of the target the user has since switched to.
                if (probeGeneration == gen && currentTargetKey == probedKey) {
                    state = result
                }
            } finally {
                if (probeGeneration == gen) pendingCommit = false
            }
        }
    }

    // Entering settings must not probe the host unasked: only auto-connect
    // when the user opted in. Otherwise show the last known state and let
    // Recheck connect manually.
    LaunchedEffect(hostName, settings.agyChannel, settings.agyDirectHost, settings.agyAutoConnect) {
        if (settings.agyAutoConnect) refresh()
    }

    fun startBind() {
        pendingCommit = true
        focusManager.clearFocus()
        loginFallbackUsed = false
        scope.launch {
            try {
                delay(300)
                pendingCommit = false
                val probedKey = currentTargetKey
                runCatching { latestClient.startLogin() }
                    .onSuccess { loginHandle = it }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        if (currentTargetKey == probedKey) {
                            state = AgyBindState.Failed(e.message ?: e.javaClass.simpleName)
                        }
                    }
            } finally {
                pendingCommit = false
            }
        }
    }

    CardGroup(
        modifier = Modifier.fillMaxWidth(),
        title = { Text(stringResource(R.string.agy_bind_title)) },
    ) {
        formItem(
            leadingContent = { CardGroupIcon(HugeIcons.Robot01) },
            headlineContent = { Text(stringResource(R.string.agy_bind_desc)) },
            supportingContent = {
                Text(
                    when (val s = state) {
                        AgyBindState.Unknown ->
                            stringResource(R.string.agy_status_not_connected)
                        AgyBindState.Checking -> stringResource(R.string.agy_status_checking)
                        is AgyBindState.NotInstalled ->
                            stringResource(R.string.agy_status_not_installed)
                        is AgyBindState.SignedOut ->
                            stringResource(R.string.agy_status_signed_out)
                        is AgyBindState.SignedIn -> stringResource(
                            R.string.agy_status_signed_in,
                            s.maskedEmail ?: s.version ?: "",
                        )
                        is AgyBindState.Failed ->
                            stringResource(R.string.agy_status_failed, s.message)
                    },
                )
            },
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    "ssh" to R.string.agy_channel_ssh,
                    "sandbox" to R.string.agy_channel_sandbox,
                    "direct" to R.string.agy_channel_direct,
                ).forEach { (value, labelRes) ->
                    if (settings.agyChannel == value) {
                        Button(onClick = {}) {
                            Text(stringResource(labelRes), maxLines = 2)
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    settingsStore.update { it.copy(agyChannel = value) }
                                }
                            },
                        ) { Text(stringResource(labelRes), maxLines = 2) }
                    }
                }
            }
            if (settings.agyChannel == "direct") {
                DeferredTextField(
                    value = settings.agyDirectHost,
                    onCommit = { text ->
                        val host = text.trim()
                        if (host.isEmpty()) false else {
                            scope.launch { settingsStore.update { it.copy(agyDirectHost = host) } }
                            true
                        }
                    },
                    label = { Text(stringResource(R.string.agy_direct_host)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                DeferredTextField(
                    value = settings.agyDirectPort.toString(),
                    onCommit = { text ->
                        val port = text.toIntOrNull()
                        if (port == null || port !in 1..65535) false else {
                            scope.launch { settingsStore.update { it.copy(agyDirectPort = port) } }
                            true
                        }
                    },
                    label = { Text(stringResource(R.string.agy_direct_port)) },
                    singleLine = true,
                    inputFilter = { it.filter(Char::isDigit) },
                    modifier = Modifier.fillMaxWidth(),
                )
                DeferredTextField(
                    value = settings.agyDirectTokenRef,
                    onCommit = { text ->
                        scope.launch {
                            settingsStore.update { it.copy(agyDirectTokenRef = text.trim()) }
                        }
                        true
                    },
                    label = { Text(stringResource(R.string.agy_direct_token_ref)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.agy_direct_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state is AgyBindState.NotInstalled) {
                Text(
                    text = stringResource(R.string.agy_install_hint, AGY_INSTALL_COMMAND),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (state) {
                    is AgyBindState.SignedIn -> {
                        Button(onClick = { focusManager.clearFocus(); onOpenClient() }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.agy_open_client))
                        }
                        OutlinedButton(
                            onClick = { showRebindConfirm = true },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.agy_rebind_button))
                        }
                    }
                    AgyBindState.Checking -> {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                    else -> {
                        // The primary action follows the measured state:
                        // unchecked/not-installed/failed lead with checking,
                        // only a signed-out host leads with sign-in.
                        if (agyBindPrimaryAction(state) == AgyBindPrimaryAction.SignIn) {
                            Button(
                                onClick = { startBind() },
                                enabled = loginHandle == null,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.agy_bind_button))
                            }
                            OutlinedButton(onClick = { refresh() }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.agy_status_recheck))
                            }
                        } else {
                            // Not connected yet: a plain Connect button is
                            // the primary action, recheck stays secondary.
                            Button(onClick = { refresh() }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.agy_connect_button))
                            }
                            OutlinedButton(onClick = { refresh() }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.agy_status_recheck))
                            }
                        }
                    }
                }
            }
            Text(
                text = stringResource(R.string.agy_bind_credential_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.agy_auto_connect_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = settings.agyAutoConnect,
                    onCheckedChange = { wanted ->
                        scope.launch {
                            settingsStore.update { it.copy(agyAutoConnect = wanted) }
                            if (wanted) refresh()
                        }
                    },
                )
            }
            Text(
                text = stringResource(R.string.agy_auto_connect_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.agy_turbo_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = agyTurboFor(
                        settings.agyTurboByChannel,
                        settings.agyTurboEnabled,
                        agyChannelKey(
                            settings.agyChannel, hostName, settings.agySandboxRoot,
                            settings.agyDirectHost, settings.agyDirectPort,
                        ),
                    ),
                    onCheckedChange = { wanted ->
                        // Enabling Turbo skips every permission prompt:
                        // one explicit confirmation against a stray tap.
                        // Disabling stays immediate.
                        if (wanted) {
                            showTurboConfirm = true
                        } else {
                            val key = agyChannelKey(
                                settings.agyChannel, hostName, settings.agySandboxRoot,
                                settings.agyDirectHost, settings.agyDirectPort,
                            )
                            scope.launch {
                                settingsStore.update {
                                    it.copy(agyTurboByChannel = it.agyTurboByChannel + (key to false))
                                }
                            }
                        }
                    },
                )
            }
            Text(
                text = stringResource(R.string.agy_turbo_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.agy_turbo_channel_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (showTurboConfirm) {
                AlertDialog(
                    onDismissRequest = { showTurboConfirm = false },
                    title = { Text(stringResource(R.string.agy_turbo_title)) },
                    text = { Text(stringResource(R.string.agy_turbo_desc)) },
                    confirmButton = {
                        TextButton(onClick = {
                            showTurboConfirm = false
                            val key = agyChannelKey(
                                settings.agyChannel, hostName, settings.agySandboxRoot,
                                settings.agyDirectHost, settings.agyDirectPort,
                            )
                            scope.launch {
                                settingsStore.update {
                                    it.copy(agyTurboByChannel = it.agyTurboByChannel + (key to true))
                                }
                            }
                        }) { Text(stringResource(R.string.confirm)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showTurboConfirm = false }) {
                            Text(stringResource(R.string.agy_bind_cancel))
                        }
                    },
                )
            }
            Text(
                text = stringResource(R.string.agy_default_mode_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Select(
                options = listOf("", "default", "accept-edits", "plan"),
                selectedOption = settings.agyDefaultMode,
                onOptionSelected = { wanted ->
                    scope.launch {
                        settingsStore.update { it.copy(agyDefaultMode = wanted) }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                optionToString = { mode ->
                    when (mode) {
                        "default" -> stringResource(R.string.agy_option_mode_default)
                        "accept-edits" -> stringResource(R.string.agy_option_mode_accept_edits)
                        "plan" -> stringResource(R.string.agy_option_mode_plan)
                        else -> stringResource(R.string.agy_default_mode_agent)
                    }
                },
            )
            Text(
                text = stringResource(R.string.agy_default_mode_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DeferredTextField(
                value = settings.agyDefaultModel,
                onCommit = { text ->
                    scope.launch {
                        settingsStore.update { it.copy(agyDefaultModel = text.trim()) }
                    }
                    true
                },
                label = { Text(stringResource(R.string.agy_default_model_title)) },
                supportingText = { Text(stringResource(R.string.agy_default_model_desc)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            DeferredTextField(
                value = settings.agyDefaultCwd,
                onCommit = { text ->
                    if (!agyCwdLooksValid(text)) {
                        toaster.show(resources.getString(R.string.agy_default_cwd_invalid))
                        false
                    } else {
                        scope.launch {
                            settingsStore.update { it.copy(agyDefaultCwd = text.trim()) }
                        }
                        true
                    }
                },
                label = { Text(stringResource(R.string.agy_default_cwd_title)) },
                supportingText = { Text(stringResource(R.string.agy_default_cwd_desc)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.agy_reconnect_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.agy_reconnect_attempts),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Select(
                        options = listOf(0, 1, 2, 3, 5, 10),
                        selectedOption = settings.agyReconnectMaxAttempts,
                        onOptionSelected = { wanted ->
                            scope.launch {
                                settingsStore.update {
                                    it.copy(agyReconnectMaxAttempts = wanted)
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        optionToString = { attempts ->
                            if (attempts == 0) {
                                stringResource(R.string.agy_reconnect_off)
                            } else {
                                attempts.toString()
                            }
                        },
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.agy_reconnect_base_delay),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Select(
                        options = listOf(1, 2, 5, 10, 30),
                        selectedOption = settings.agyReconnectBaseDelaySeconds,
                        onOptionSelected = { wanted ->
                            scope.launch {
                                settingsStore.update {
                                    it.copy(agyReconnectBaseDelaySeconds = wanted)
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        optionToString = { seconds -> seconds.toString() + "s" },
                    )
                }
            }
            Text(
                text = stringResource(R.string.agy_reconnect_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.agy_usage_refresh_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Select(
                options = listOf(0, 1, 5, 15, 30, 60),
                selectedOption = settings.agyUsageRefreshMinutes,
                onOptionSelected = { wanted ->
                    scope.launch {
                        settingsStore.update { it.copy(agyUsageRefreshMinutes = wanted) }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                optionToString = { minutes ->
                    if (minutes == 0) {
                        stringResource(R.string.agy_reconnect_off)
                    } else {
                        stringResource(R.string.agy_usage_refresh_minutes, minutes)
                    }
                },
            )
            Text(
                text = stringResource(R.string.agy_usage_refresh_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.agy_mcp_mount_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = settings.agyMcpMountEnabled,
                    onCheckedChange = { wanted ->
                        scope.launch {
                            settingsStore.update { it.copy(agyMcpMountEnabled = wanted) }
                        }
                    },
                )
            }
            Text(
                text = stringResource(R.string.agy_mcp_mount_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (settings.agyMcpMountEnabled) {
                Text(
                    text = stringResource(
                        R.string.agy_mcp_config_hint,
                        agyMcpConfigSnippet("http://127.0.0.1:<port>/mcp"),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.agy_usage_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedButton(onClick = { refreshUsage() }, enabled = !usageLoading) {
                    Text(stringResource(R.string.agy_usage_refresh))
                }
            }
            when {
                usageLoading -> CircularProgressIndicator(modifier = Modifier.size(24.dp))
                usageError != null -> Text(
                    text = stringResource(R.string.agy_usage_failed, usageError.orEmpty()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                usageBuckets != null && usageBuckets.orEmpty().isEmpty() -> Text(
                    text = stringResource(R.string.agy_usage_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> usageBuckets.orEmpty().forEach { bucket ->
                    val percent = bucket.remainingFraction
                        ?.let { (it * 100).toInt().toString() } ?: "-"
                    Text(
                        text = stringResource(
                            R.string.agy_usage_remaining,
                            bucket.group, bucket.name, percent,
                        ) + (bucket.resetTime?.let {
                            " · " + stringResource(R.string.agy_usage_reset, agyFormatResetTime(it))
                        } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    if (showRebindConfirm) {
        AlertDialog(
            onDismissRequest = { showRebindConfirm = false },
            title = { Text(stringResource(R.string.agy_rebind_confirm_title)) },
            text = { Text(stringResource(R.string.agy_rebind_confirm_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    showRebindConfirm = false
                    startBind()
                }) { Text(stringResource(R.string.agy_rebind_button)) }
            },
            dismissButton = {
                TextButton(onClick = { showRebindConfirm = false }) {
                    Text(stringResource(R.string.agy_bind_cancel))
                }
            },
        )
    }

    loginHandle?.let { handle ->
        AgyLoginDialog(
            handle = handle,
            onDismiss = { success ->
                loginHandle = null
                if (success) {
                    toaster.show(resources.getString(R.string.agy_bind_success))
                }
                refresh()
            },
            onUnsupportedForm = {
                // Older CLI builds reject `acp --login`; retry once with the
                // plain no-browser sign-in form, never looping infinitely.
                if (loginFallbackUsed) {
                    loginHandle = null
                    state = AgyBindState.Failed("login command is not supported by remote agy")
                } else {
                    loginFallbackUsed = true
                    loginHandle = null
                    scope.launch {
                        runCatching { latestClient.startLoginFallback() }
                            .onSuccess { loginHandle = it }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                state = AgyBindState.Failed(
                                    e.message ?: e.javaClass.simpleName,
                                )
                            }
                    }
                }
            },
        )
    }
}

/**
 * Sign-in dialog: QR code and browser button for the login URL, then a
 * password-style field for the authorization code. The code is forwarded to
 * the agent process and cleared from state immediately after submission.
 */
@Composable
private fun AgyLoginDialog(
    handle: AgyLoginHandle,
    onDismiss: (Boolean) -> Unit,
    onUnsupportedForm: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val loginUrl by handle.loginUrl.collectAsState()
    val exitCode by handle.exitCode.collectAsState()
    var code by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var timedOut by remember { mutableStateOf(false) }
    var remainingSeconds by remember { mutableStateOf(AGY_BIND_TIMEOUT_MS / 1000) }

    DisposableEffect(handle) {
        onDispose { /* Handle lifetime is owned by the caller callbacks. */ }
    }

    // Overall binding budget; expiry cancels the remote login process.
    LaunchedEffect(handle) {
        val deadline = System.currentTimeMillis() + AGY_BIND_TIMEOUT_MS
        while (handle.exitCode.value == null) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) {
                timedOut = true
                runCatching { handle.cancel() }
                break
            }
            remainingSeconds = (left + 999) / 1000
            delay(500)
        }
    }

    LaunchedEffect(exitCode) {
        val codeValue = exitCode ?: return@LaunchedEffect
        if (codeValue == 0) {
            runCatching { handle.close() }
            onDismiss(true)
        } else if (loginUrl == null &&
            agyLoginFormUnsupported(handle.stderrTail() + handle.outputTail.value)
        ) {
            runCatching { handle.cancel() }
            onUnsupportedForm()
        }
    }

    AlertDialog(
        onDismissRequest = {
            runCatching { handle.cancel() }
            onDismiss(false)
        },
        title = { Text(stringResource(R.string.agy_bind_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                val url = loginUrl
                when {
                    timedOut -> Text(stringResource(R.string.agy_bind_timeout))
                    exitCode != null && exitCode != 0 -> Text(
                        stringResource(
                            R.string.agy_bind_failed,
                            handle.stderrTail().ifBlank { "exit $exitCode" },
                        ),
                    )
                    url == null -> {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.agy_bind_waiting_url))
                    }
                    else -> {
                        Text(stringResource(R.string.agy_bind_scan_hint))
                        Text(
                            text = stringResource(
                                R.string.agy_bind_expires_in,
                                remainingSeconds / 60,
                                remainingSeconds % 60,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        QrCodeImage(url)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                                    )
                                }.onFailure { e ->
                                    submitError = e.message ?: e.javaClass.simpleName
                                }
                            }) { Text(stringResource(R.string.agy_bind_open_browser)) }
                            OutlinedButton(onClick = {
                                val clipboard = context.getSystemService(
                                    Context.CLIPBOARD_SERVICE,
                                ) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText(url, url))
                            }) { Text(stringResource(R.string.agy_bind_copy_link)) }
                        }
                        OutlinedTextField(
                            value = code,
                            onValueChange = {
                                code = it
                                submitError = null
                            },
                            label = { Text(stringResource(R.string.agy_bind_code_label)) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            enabled = !submitted,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        submitError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (submitted) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                                Text(stringResource(R.string.agy_bind_verifying))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (loginUrl != null && exitCode == null && !timedOut) {
                TextButton(
                    enabled = code.isNotBlank() && !submitted,
                    onClick = {
                        val pasted = code
                        code = ""
                        submitted = true
                        submitError = null
                        scope.launch {
                            runCatching { handle.submitCode(pasted) }
                                .onFailure { e ->
                                    if (e is CancellationException) throw e
                                    submitted = false
                                    submitError = e.message ?: e.javaClass.simpleName
                                }
                        }
                    },
                ) { Text(stringResource(R.string.agy_bind_code_submit)) }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                runCatching { handle.cancel() }
                onDismiss(false)
            }) { Text(stringResource(R.string.agy_bind_cancel)) }
        },
    )
}

/** QR bitmap for one URL, generated locally with the bundled zxing core. */
@Composable
private fun QrCodeImage(content: String) {
    var bitmap by remember(content) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(content) {
        bitmap = withContext(Dispatchers.Default) {
            runCatching {
                val size = 640
                val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
                for (x in 0 until size) {
                    for (y in 0 until size) {
                        bmp.setPixel(
                            x,
                            y,
                            if (matrix[x, y]) android.graphics.Color.BLACK
                            else android.graphics.Color.WHITE,
                        )
                    }
                }
                bmp
            }.getOrNull()
        }
    }
    bitmap?.let {
        Image(
            bitmap = it.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier
                .size(220.dp)
                .padding(4.dp),
        )
    }
}

/**
 * Quota reset instant for display: ISO-8601 input rendered in the device
 * time zone; unparseable values pass through unchanged.
 */
internal fun agyFormatResetTime(
    raw: String,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    currentYear: Int = java.time.ZonedDateTime.now(zone).year,
): String = runCatching {
    val at = java.time.Instant.parse(raw).atZone(zone)
    val pattern = if (at.year == currentYear) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm"
    at.format(java.time.format.DateTimeFormatter.ofPattern(pattern))
}.getOrDefault(raw)

/** Primary button for a measured bind state; signed-in opens the client. */
internal enum class AgyBindPrimaryAction { Check, SignIn, OpenClient }

internal fun agyBindPrimaryAction(state: AgyBindState): AgyBindPrimaryAction = when (state) {
    is AgyBindState.SignedOut -> AgyBindPrimaryAction.SignIn
    is AgyBindState.SignedIn -> AgyBindPrimaryAction.OpenClient
    else -> AgyBindPrimaryAction.Check
}
