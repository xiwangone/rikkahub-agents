package me.rerere.rikkahub.ui.pages.agy

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.AcpClientItem
import me.rerere.rikkahub.data.ai.tools.local.AcpClientItemFolder
import me.rerere.rikkahub.data.ai.tools.local.AcpPermissionOption
import me.rerere.rikkahub.data.ai.tools.local.AcpSessionSummary
import me.rerere.rikkahub.data.ai.tools.local.AgyClientEvent
import me.rerere.rikkahub.data.ai.tools.local.AgyClientSession
import me.rerere.rikkahub.data.ai.tools.local.agyChannelFor
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.rikkahub.data.ai.tools.local.acpCancelParams
import me.rerere.rikkahub.data.ai.tools.local.acpPermissionOptions
import me.rerere.rikkahub.data.ai.tools.local.acpPermissionSummary
import me.rerere.rikkahub.data.ai.tools.local.acpParseSessionList
import me.rerere.rikkahub.data.ai.tools.local.acpSessionListParams
import me.rerere.rikkahub.data.ai.tools.local.acpSessionLoadParams
import me.rerere.rikkahub.data.ai.tools.local.acpSessionNewParams
import me.rerere.rikkahub.data.ai.tools.local.AgyBindState
import me.rerere.rikkahub.data.ai.tools.local.AgyMcpHttpServer
import me.rerere.rikkahub.data.ai.tools.local.AgyMcpToolProvider
import me.rerere.rikkahub.data.ai.tools.local.agyMcpServersEntry
import me.rerere.rikkahub.data.ai.tools.local.AcpSessionOption
import me.rerere.rikkahub.data.ai.tools.local.AcpSlashCommand
import me.rerere.rikkahub.data.ai.tools.local.acpAvailableModes
import me.rerere.rikkahub.data.ai.tools.local.acpAvailableModels
import me.rerere.rikkahub.data.ai.tools.local.acpCurrentModelId
import me.rerere.rikkahub.data.ai.tools.local.acpPromptUsageLine
import me.rerere.rikkahub.data.ai.tools.local.acpCurrentModeId
import me.rerere.rikkahub.data.ai.tools.local.acpSessionPromptParams
import me.rerere.rikkahub.data.ai.tools.local.acpSetModeParams
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.ui.components.richtext.DiffView
import me.rerere.rikkahub.ui.components.richtext.MarkdownNew
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

private const val AGY_PERMISSION_CHANNEL_ID = "agy_permission"
private const val AGY_PERMISSION_NOTIFICATION_ID = 49301

private data class PendingPermission(
    val requestId: JsonElement,
    val params: JsonObject,
    val options: List<AcpPermissionOption>,
)

/**
 * ACP client page: the app is only the interface. The agent process runs
 * unmodified on the selected host with its own loop, tools and context;
 * events render with the app's message components without changing their
 * semantics, and permission options are presented exactly as offered.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgyClientPage(hostName: String) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val repo: SshHostRepository = koinInject()
    val vaultRepo: CredentialVaultRepository = koinInject()
    val memoryRepo: MemoryRepository = koinInject()
    val workspaceManager: WorkspaceManager = koinInject()
    val workspaceRepository: WorkspaceRepository = koinInject()
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val listState = rememberLazyListState()

    val folder = remember { AcpClientItemFolder() }
    val items = remember { mutableStateListOf<AcpClientItem>() }
    var session by remember { mutableStateOf<AgyClientSession?>(null) }
    var sessionId by remember { mutableStateOf<String?>(null) }
    var cwd by remember { mutableStateOf(settings.acpSubagentCwd.trim()) }
    var sessions by remember { mutableStateOf<List<AcpSessionSummary>>(emptyList()) }
    var showSessions by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var input by remember { mutableStateOf("") }
    var pendingPermission by remember { mutableStateOf<PendingPermission?>(null) }
    var availableModes by remember { mutableStateOf<List<AcpSessionOption>>(emptyList()) }
    var currentMode by remember { mutableStateOf<String?>(null) }
    var availableModels by remember { mutableStateOf<List<AcpSessionOption>>(emptyList()) }
    var currentModel by remember { mutableStateOf<String?>(null) }
    var slashCommands by remember { mutableStateOf<List<AcpSlashCommand>>(emptyList()) }
    var usageLine by remember { mutableStateOf<String?>(null) }
    var mcpServer by remember { mutableStateOf<AgyMcpHttpServer?>(null) }
    var mcpServers by remember {
        mutableStateOf<kotlinx.serialization.json.JsonArray>(
            kotlinx.serialization.json.JsonArray(emptyList()),
        )
    }

    fun refreshItems() {
        items.clear()
        items.addAll(folder.snapshot())
        // Agent-reported metadata wins over local guesses.
        folder.currentModeId?.let { currentMode = it }
        folder.currentModelId?.let { currentModel = it }
        if (folder.availableCommands.isNotEmpty()) {
            slashCommands = folder.availableCommands
        }
        folder.lastUsageLine?.let { usageLine = it }
    }

    fun applySessionOptions(result: JsonObject) {
        availableModes = acpAvailableModes(result)
        currentMode = acpCurrentModeId(result) ?: currentMode
        availableModels = acpAvailableModels(result)
        currentModel = acpCurrentModelId(result) ?: currentModel
    }

    fun cancelPermissionNotification() {
        NotificationUtil.cancel(context, AGY_PERMISSION_NOTIFICATION_ID)
    }

    fun notifyPermission(summary: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (manager.getNotificationChannel(AGY_PERMISSION_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    AGY_PERMISSION_CHANNEL_ID,
                    resources.getString(R.string.agy_notification_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }
        val openIntent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(RouteActivity.EXTRA_OPEN_AGY_CLIENT, true)
            putExtra(RouteActivity.EXTRA_AGY_CLIENT_HOST, hostName)
        }
        NotificationUtil.notify(context, AGY_PERMISSION_CHANNEL_ID, AGY_PERMISSION_NOTIFICATION_ID) {
            title = resources.getString(R.string.agy_notification_permission_title)
            content = summary
            autoCancel = true
            useBigTextStyle = true
            contentIntent = PendingIntent.getActivity(
                context,
                AGY_PERMISSION_NOTIFICATION_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }

    suspend fun connect() {
        connecting = true
        errorText = null
        val client = agyChannelFor(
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
        try {
            // Precheck sign-in by exit code before starting the agent, so a
            // signed-out host fails here with a clear state instead of
            // hanging inside authenticate.
            when (val bind = client.probeBindState()) {
                is AgyBindState.SignedIn -> Unit
                is AgyBindState.NotInstalled ->
                    throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                        bind.detail.ifBlank { "agent not installed" },
                    )
                is AgyBindState.Failed ->
                    throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                        bind.message,
                    )
                else -> throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                    "not signed in; bind first in ACP settings",
                )
            }
            if (cwd.isBlank()) cwd = client.remoteHome()
            // MCP mount (opt-in): start the app endpoint for this session
            // only. Direct channel needs LAN reachability; SSH and sandbox
            // stay on loopback (reverse forward / shared namespace).
            val mount = if (settings.agyMcpMountEnabled) {
                runCatching {
                    AgyMcpHttpServer(
                        AgyMcpToolProvider(memoryRepo, vaultRepo),
                        bindAllInterfaces = settings.agyChannel == "direct",
                    ).also { it.start() }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    folder.addNotice(
                        resources.getString(R.string.agy_mcp_mount_failed, e.message ?: ""),
                    )
                }.getOrNull()
            } else {
                null
            }
            mcpServer = mount
            val opened = client.openClientSession(
                settings.acpSubagentCommand.trim().ifBlank { "agy acp --process-per-session" },
                mount?.port,
            )
            if (mount != null) {
                val url = when {
                    settings.agyChannel == "direct" ->
                        agyMcpLanUrl(mount.port)
                    opened.mcpRemotePort != null ->
                        "http://127.0.0.1:" + opened.mcpRemotePort + "/mcp"
                    else -> null
                }
                if (url != null) {
                    mcpServers = kotlinx.serialization.json.JsonArray(
                        listOf(agyMcpServersEntry(url, mount.token)),
                    )
                    folder.addNotice(resources.getString(R.string.agy_mcp_mounted))
                } else {
                    folder.addNotice(
                        resources.getString(R.string.agy_mcp_mount_failed, "channel"),
                    )
                    mount.close()
                    mcpServer = null
                }
                refreshItems()
            }
            session = opened
            scope.launch {
                opened.events.collect { event ->
                    when (event) {
                        is AgyClientEvent.SessionUpdate -> {
                            folder.onSessionUpdate(event.params)
                            refreshItems()
                        }
                        is AgyClientEvent.PermissionRequest -> {
                            pendingPermission = PendingPermission(
                                event.requestId,
                                event.params,
                                acpPermissionOptions(event.params),
                            )
                            notifyPermission(acpPermissionSummary(event.params, null))
                        }
                        is AgyClientEvent.AgentExited -> {
                            errorText = event.detail.ifBlank { "agent exited" }
                            busy = false
                        }
                    }
                }
            }
            opened.initializeAndAuthenticate()
            val listResult = runCatching {
                opened.request("session/list", acpSessionListParams(null))
            }.getOrNull()
            if (listResult != null) sessions = acpParseSessionList(listResult)
            val newResult = opened.request("session/new", acpSessionNewParams(cwd, mcpServers))
            sessionId = newResult["sessionId"]?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
            opened.activeSessionId = sessionId
            applySessionOptions(newResult)
            settings.acpSubagentModel.trim().takeIf { it.isNotBlank() }?.let { model ->
                sessionId?.let { id ->
                    runCatching {
                        opened.request(
                            "session/set_model",
                            me.rerere.rikkahub.data.ai.tools.local.acpSetModelParams(id, model),
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
            AppLog.w("AgyClientPage", "connect failed: ${e.message}")
            errorText = e.message ?: e.javaClass.simpleName
        } catch (e: java.io.IOException) {
            AppLog.w("AgyClientPage", "connect failed: ${e.message}")
            errorText = e.message ?: e.javaClass.simpleName
        } finally {
            connecting = false
        }
    }

    LaunchedEffect(hostName) { connect() }
    DisposableEffect(Unit) {
        onDispose {
            session?.close()
            mcpServer?.close()
        }
    }
    LaunchedEffect(items.size) {
        if (items.isNotEmpty()) listState.animateScrollToItem(items.lastIndex)
    }

    fun sendPrompt() {
        val text = input.trim()
        val active = session ?: return
        val id = sessionId ?: return
        if (text.isEmpty() || busy) return
        input = ""
        folder.addLocalUserText(text)
        refreshItems()
        busy = true
        scope.launch {
            try {
                val result = active.request(
                    "session/prompt", acpSessionPromptParams(id, text),
                )
                acpPromptUsageLine(result)?.let { line ->
                    folder.addNotice(line)
                    refreshItems()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: java.io.IOException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } finally {
                busy = false
            }
        }
    }

    fun loadSession(summary: AcpSessionSummary) {
        val active = session ?: return
        showSessions = false
        busy = true
        scope.launch {
            try {
                val loadCwd = summary.cwd ?: cwd
                val oldId = sessionId
                if (oldId != null && oldId != summary.sessionId) {
                    active.closeSession(oldId)
                }
                // Replay must not mix into the previous conversation.
                folder.clear()
                refreshItems()
                val result = active.request(
                    "session/load",
                    acpSessionLoadParams(summary.sessionId, loadCwd, mcpServers),
                )
                sessionId = summary.sessionId
                active.activeSessionId = summary.sessionId
                applySessionOptions(result)
                cwd = loadCwd
                refreshItems()
                result["sessionId"] // replay arrives as session/update events
            } catch (e: CancellationException) {
                throw e
            } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: java.io.IOException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } finally {
                busy = false
            }
        }
    }

    fun newSession() {
        val active = session ?: return
        busy = true
        scope.launch {
            try {
                sessionId?.let { active.closeSession(it) }
                folder.clear()
                refreshItems()
                val result = active.request("session/new", acpSessionNewParams(cwd, mcpServers))
                sessionId = (result["sessionId"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.content
                active.activeSessionId = sessionId
                applySessionOptions(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: java.io.IOException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } finally {
                busy = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.agy_client_title, hostName))
                },
                navigationIcon = { BackButton() },
                actions = {
                    TextButton(onClick = { showSessions = true }, enabled = session != null) {
                        Text(stringResource(R.string.agy_client_sessions))
                    }
                    TextButton(onClick = { newSession() }, enabled = session != null && !busy) {
                        Text(stringResource(R.string.agy_client_new_session))
                    }
                    TextButton(
                        onClick = {
                            input = "/usage"
                            sendPrompt()
                        },
                        enabled = session != null && !busy,
                    ) {
                        Text(stringResource(R.string.agy_client_usage))
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding + PaddingValues(16.dp))
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                connecting -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.agy_client_connecting))
                }
                errorText != null && session == null -> {
                    Text(
                        stringResource(R.string.agy_client_disconnected, errorText.orEmpty()),
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(onClick = { scope.launch { connect() } }) {
                        Text(stringResource(R.string.agy_status_recheck))
                    }
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(items, key = { it.key }) { item ->
                    AgyClientItemView(item)
                }
            }
            usageLine?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (slashCommands.isNotEmpty() && !busy) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    slashCommands.take(4).forEach { command ->
                        OutlinedButton(
                            onClick = { input = "/" + command.name + " " },
                            modifier = Modifier.weight(1f),
                        ) { Text("/" + command.name) }
                    }
                }
            }
            if (busy) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator()
                    OutlinedButton(onClick = {
                        val active = session
                        val id = sessionId
                        if (active != null && id != null) {
                            scope.launch {
                                runCatching {
                                    active.notify("session/cancel", acpCancelParams(id))
                                }
                            }
                        }
                    }) { Text(stringResource(R.string.agy_client_cancel_turn)) }
                }
            }
            if (availableModes.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    availableModes.forEach { mode ->
                        if (mode.id == currentMode) {
                            Button(onClick = {}, modifier = Modifier.weight(1f)) {
                                Text(mode.name)
                            }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    val active = session
                                    val id = sessionId
                                    if (active != null && id != null) {
                                        scope.launch {
                                            runCatching {
                                                active.request(
                                                    "session/set_mode",
                                                    acpSetModeParams(id, mode.id),
                                                )
                                                currentMode = mode.id
                                            }.onFailure { e ->
                                                if (e is CancellationException) throw e
                                                folder.addNotice(
                                                    e.message ?: e.javaClass.simpleName,
                                                )
                                                refreshItems()
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text(mode.name) }
                        }
                    }
                }
            }
            if (availableModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    availableModels.take(4).forEach { model ->
                        if (model.id == currentModel) {
                            Button(onClick = {}, modifier = Modifier.weight(1f)) {
                                Text(model.name)
                            }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    val active = session
                                    val id = sessionId
                                    if (active != null && id != null) {
                                        scope.launch {
                                            runCatching {
                                                active.request(
                                                    "session/set_model",
                                                    me.rerere.rikkahub.data.ai.tools.local
                                                        .acpSetModelParams(id, model.id),
                                                )
                                                currentModel = model.id
                                            }.onFailure { e ->
                                                if (e is CancellationException) throw e
                                                folder.addNotice(
                                                    e.message ?: e.javaClass.simpleName,
                                                )
                                                refreshItems()
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text(model.name) }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(stringResource(R.string.agy_client_input_hint)) },
                    enabled = session != null && sessionId != null,
                    modifier = Modifier.weight(1f),
                    maxLines = 6,
                )
                Button(
                    onClick = { sendPrompt() },
                    enabled = input.isNotBlank() && !busy && sessionId != null,
                ) { Text(stringResource(R.string.agy_client_send)) }
            }
        }
    }

    if (showSessions) {
        AlertDialog(
            onDismissRequest = { showSessions = false },
            title = { Text(stringResource(R.string.agy_client_sessions)) },
            text = {
                if (sessions.isEmpty()) {
                    Text(stringResource(R.string.agy_client_no_sessions))
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(sessions, key = { it.sessionId }) { summary ->
                            TextButton(
                                onClick = { loadSession(summary) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Text(summary.title ?: summary.sessionId)
                                    Text(
                                        listOfNotNull(summary.cwd, summary.updatedAt)
                                            .joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showSessions = false }) {
                    Text(stringResource(R.string.agy_bind_cancel))
                }
            },
        )
    }

    pendingPermission?.let { pending ->
        AlertDialog(
            onDismissRequest = {
                // Dismissing is a refusal, never an implicit grant.
                val active = session
                pendingPermission = null
                cancelPermissionNotification()
                if (active != null) {
                    scope.launch {
                        runCatching { active.replyPermission(pending.requestId, null) }
                    }
                }
            },
            title = { Text(stringResource(R.string.agy_client_permission_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(acpPermissionSummary(pending.params, null))
                    Text(
                        stringResource(R.string.agy_client_permission_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Column {
                    pending.options.forEach { option ->
                        TextButton(onClick = {
                            val active = session
                            pendingPermission = null
                            cancelPermissionNotification()
                            if (active != null) {
                                scope.launch {
                                    runCatching {
                                        active.replyPermission(pending.requestId, option.optionId)
                                    }
                                }
                            }
                        }) { Text(option.name) }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val active = session
                    pendingPermission = null
                    cancelPermissionNotification()
                    if (active != null) {
                        scope.launch {
                            runCatching { active.replyPermission(pending.requestId, null) }
                        }
                    }
                }) { Text(stringResource(R.string.agy_bind_cancel)) }
            },
        )
    }
}

/** Render one folded ACP item with the app's own components. */
@Composable
private fun AgyClientItemView(item: AcpClientItem) {
    when (item) {
        is AcpClientItem.UserText -> Box(modifier = Modifier.fillMaxWidth()) {
            Card(modifier = Modifier.align(Alignment.CenterEnd).padding(start = 48.dp)) {
                Text(item.text, modifier = Modifier.padding(12.dp))
            }
        }
        is AcpClientItem.AgentText -> MarkdownNew(
            content = item.text,
            modifier = Modifier.fillMaxWidth(),
        )
        is AcpClientItem.ThoughtText -> Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    stringResource(R.string.agy_client_thought),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    item.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        is AcpClientItem.ToolCall -> Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(item.title, style = MaterialTheme.typography.titleSmall)
                val meta = listOfNotNull(item.kind, item.status).joinToString(" · ")
                if (meta.isNotEmpty()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item.rawInput?.let {
                    Text(
                        it.take(2000),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                if (item.locations.isNotEmpty()) {
                    Text(
                        item.locations.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                item.diffText?.let { DiffView(diff = it) }
                item.contentText?.let {
                    Text(
                        it.take(4000),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                item.rawOutput?.let {
                    Text(
                        it.take(4000),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
        is AcpClientItem.Plan -> Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(R.string.agy_client_plan),
                    style = MaterialTheme.typography.labelMedium,
                )
                item.entries.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
        is AcpClientItem.Notice -> Text(
            item.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Phone LAN IPv4 URL for the direct channel MCP endpoint, when present. */
private fun agyMcpLanUrl(port: Int): String? {
    val interfaces = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
    }.getOrDefault(emptyList())
    val address = interfaces.asSequence()
        .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        .flatMap { it.inetAddresses.toList().asSequence() }
        .firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }
        ?: return null
    return "http://" + address.hostAddress + ":" + port + "/mcp"
}
