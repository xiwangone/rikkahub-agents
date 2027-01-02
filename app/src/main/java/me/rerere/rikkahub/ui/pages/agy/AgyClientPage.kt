package me.rerere.rikkahub.ui.pages.agy

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.AcpClientItem
import me.rerere.rikkahub.data.ai.tools.local.AcpClientItemFolder
import me.rerere.rikkahub.data.ai.tools.local.AcpPermissionOption
import me.rerere.rikkahub.data.ai.tools.local.AcpSessionSummary
import me.rerere.rikkahub.data.ai.tools.local.AgyClientEvent
import me.rerere.rikkahub.data.ai.tools.local.AgyClientSession
import me.rerere.rikkahub.data.ai.tools.local.AgyChannel
import me.rerere.rikkahub.data.ai.tools.local.agyChannelFor
import me.rerere.rikkahub.data.ai.tools.local.agyChannelKey
import me.rerere.rikkahub.data.ai.tools.local.agyCwdLooksValid
import me.rerere.rikkahub.data.ai.tools.local.agyResolveDefaultModeId
import me.rerere.rikkahub.data.ai.tools.local.agyTurboFor
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.rikkahub.data.ai.tools.local.acpCancelParams
import me.rerere.rikkahub.data.ai.tools.local.acpCommandWithTurbo
import me.rerere.rikkahub.data.ai.tools.local.acpPermissionOptions
import me.rerere.rikkahub.data.ai.tools.local.acpKnownOptionLabelKey
import me.rerere.rikkahub.data.ai.tools.local.acpKnownSlashCommandKey
import me.rerere.rikkahub.data.ai.tools.local.acpPermissionSummary
import me.rerere.rikkahub.data.ai.tools.local.acpPermissionDetail
import me.rerere.rikkahub.data.ai.tools.local.AcpUsageLabels
import me.rerere.rikkahub.data.ai.tools.local.acpGroupModels
import me.rerere.rikkahub.data.ai.tools.local.acpLocalizeUsageText
import me.rerere.rikkahub.data.ai.tools.local.acpModelTier
import me.rerere.rikkahub.data.ai.tools.local.acpRenderMessages
import me.rerere.rikkahub.data.ai.tools.local.acpUnescapeDisplayText
import me.rerere.rikkahub.data.ai.tools.local.acpParseSessionList
import me.rerere.rikkahub.data.ai.tools.local.acpReconnectDelayMillis
import me.rerere.rikkahub.data.ai.tools.local.acpSessionListParams
import me.rerere.rikkahub.data.ai.tools.local.acpSessionLoadParams
import me.rerere.rikkahub.data.ai.tools.local.acpSessionNewParams
import me.rerere.rikkahub.data.ai.tools.local.AgyBindState
import me.rerere.rikkahub.data.ai.tools.local.AgyMcpHttpServer
import me.rerere.rikkahub.data.ai.tools.local.AgyMcpToolProvider
import me.rerere.rikkahub.data.ai.tools.local.agyMcpServersEntry
import me.rerere.rikkahub.data.ai.tools.local.AcpSessionOption
import me.rerere.rikkahub.data.ai.tools.local.AcpSlashCommand
import me.rerere.rikkahub.data.ai.tools.local.AcpUsageSummary
import me.rerere.rikkahub.data.ai.tools.local.acpAvailableModes
import me.rerere.rikkahub.data.ai.tools.local.acpAvailableModels
import me.rerere.rikkahub.data.ai.tools.local.acpCurrentModelId
import me.rerere.rikkahub.data.ai.tools.local.acpFormatUsageSummary
import me.rerere.rikkahub.data.ai.tools.local.acpModelTierKey
import me.rerere.rikkahub.data.ai.tools.local.acpUsageSummary
import me.rerere.rikkahub.data.ai.tools.local.acpCurrentModeId
import me.rerere.rikkahub.data.ai.tools.local.acpSessionPromptParams
import me.rerere.rikkahub.data.ai.tools.local.acpSetModeParams
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.ui.components.message.MessagePartsBlock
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
    var showTerminalUnavailable by remember { mutableStateOf(false) }
    var showTerminal by remember { mutableStateOf(false) }
    var showTopMenu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val listState = rememberLazyListState()

    val folder = remember { AcpClientItemFolder() }
    val items = remember { mutableStateListOf<AcpClientItem>() }
    var session by remember { mutableStateOf<AgyClientSession?>(null) }
    var sessionId by remember { mutableStateOf<String?>(null) }
    var cwd by remember {
        mutableStateOf(
            settings.agyDefaultCwd.trim().ifBlank { settings.acpSubagentCwd.trim() },
        )
    }
    var channelClient by remember { mutableStateOf<AgyChannel?>(null) }
    var sessions by remember { mutableStateOf<List<AcpSessionSummary>>(emptyList()) }
    var showSessions by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(true) }
    var reconnectAttempt by remember { mutableStateOf(0) }
    var disconnected by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var input by remember { mutableStateOf("") }
    val pendingPermissions = remember { mutableStateListOf<PendingPermission>() }
    var connectGeneration by remember { mutableStateOf(0) }
    var eventsJob by remember { mutableStateOf<Job?>(null) }
    var reconnectJob by remember { mutableStateOf<Job?>(null) }
    var stabilityResetJob by remember { mutableStateOf<Job?>(null) }
    var availableModes by remember { mutableStateOf<List<AcpSessionOption>>(emptyList()) }
    var currentMode by remember { mutableStateOf<String?>(null) }
    var availableModels by remember { mutableStateOf<List<AcpSessionOption>>(emptyList()) }
    var currentModel by remember { mutableStateOf<String?>(null) }
    var slashCommands by remember { mutableStateOf<List<AcpSlashCommand>>(emptyList()) }
    var usageSummary by remember { mutableStateOf<AcpUsageSummary?>(null) }
    var quotaLine by remember { mutableStateOf<String?>(null) }
    val usageLabels = AcpUsageLabels(
        session = stringResource(R.string.agy_usage_session),
        quota = stringResource(R.string.agy_usage_quota),
        context = stringResource(R.string.agy_usage_context),
        totalTokens = stringResource(R.string.agy_usage_total),
        geminiModels = stringResource(R.string.agy_usage_gemini),
        claudeGptModels = stringResource(R.string.agy_usage_cg),
        weeklyRemaining = stringResource(R.string.agy_usage_weekly),
        fiveHourRemaining = stringResource(R.string.agy_usage_five),
        resets = stringResource(R.string.agy_usage_resets),
        input = stringResource(R.string.agy_usage_input),
        output = stringResource(R.string.agy_usage_output),
        thinking = stringResource(R.string.agy_usage_thinking),
        cache = stringResource(R.string.agy_usage_cache),
        totalShort = stringResource(R.string.agy_usage_total_short),
    )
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
        folder.lastUsage?.let { usageSummary = it }
    }

    fun applySessionOptions(result: JsonObject) {
        availableModes = acpAvailableModes(result)
        currentMode = acpCurrentModeId(result) ?: currentMode
        availableModels = acpAvailableModels(result)
        currentModel = acpCurrentModelId(result) ?: currentModel
    }

    /**
     * Apply the configured default mode/model to a fresh session. A value
     * the agent does not offer is reported in the conversation, never
     * silently dropped or sent blindly.
     */
    suspend fun applySessionDefaults(opened: AgyClientSession, id: String?) {
        if (id == null) return
        val wantedMode = settings.agyDefaultMode.trim()
        if (wantedMode.isNotBlank()) {
            val resolved = agyResolveDefaultModeId(availableModes.map { it.id }, wantedMode)
            if (resolved == null) {
                folder.addNotice(
                    resources.getString(R.string.agy_default_mode_unavailable, wantedMode),
                )
            } else if (resolved != currentMode) {
                runCatching {
                    opened.request("session/set_mode", acpSetModeParams(id, resolved))
                    currentMode = resolved
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    folder.addNotice(e.message ?: e.javaClass.simpleName)
                }
            }
        }
        val wantedModel = settings.agyDefaultModel.trim()
            .ifBlank { settings.acpSubagentModel.trim() }
        if (wantedModel.isNotBlank()) {
            if (availableModels.isNotEmpty() &&
                availableModels.none { it.id == wantedModel }
            ) {
                folder.addNotice(
                    resources.getString(R.string.agy_default_model_unavailable, wantedModel),
                )
            } else if (wantedModel != currentModel) {
                runCatching {
                    opened.request(
                        "session/set_model",
                        me.rerere.rikkahub.data.ai.tools.local
                            .acpSetModelParams(id, wantedModel),
                    )
                    currentModel = wantedModel
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    folder.addNotice(e.message ?: e.javaClass.simpleName)
                }
            }
        }
        refreshItems()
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

    suspend fun connect(resumeSessionId: String? = null) {
        // Generation guard: a newer connect (channel switch, manual
        // retry) supersedes this one. Stale attempts close what they
        // opened and never touch shared state, so parallel connects
        // cannot leak sessions or cross-wire channels.
        val generation = ++connectGeneration
        fun stale() = generation != connectGeneration
        connecting = true
        errorText = null
        // Tear down the previous session first: its event collector,
        // MCP endpoint and pending permissions belong to the old target.
        val previousSession = session
        val previousMcpServer = mcpServer
        eventsJob?.cancel()
        eventsJob = null
        stabilityResetJob?.cancel()
        stabilityResetJob = null
        session = null
        mcpServer = null
        mcpServers = kotlinx.serialization.json.JsonArray(emptyList())
        if (!settings.agyMcpMountEnabled && previousMcpServer != null) {
            // The opt-out is a live revocation: close the already-advertised endpoint
            // before starting a replacement agent session without mcpServers.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { previousMcpServer.close() }
                    .onFailure { error ->
                        android.util.Log.w("AgyClientPage", "failed to close disabled MCP mount", error)
                    }
            }
            closeAgyResourcesAsync(previousSession, null)
        } else {
            closeAgyResourcesAsync(previousSession, previousMcpServer)
        }
        pendingPermissions.clear()
        cancelPermissionNotification()
        var openedRef: AgyClientSession? = null
        var mountRef: AgyMcpHttpServer? = null
        try {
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
        // Precheck sign-in by exit code before starting the agent, so a
        // signed-out host fails here with a clear state instead of
        // hanging inside authenticate.
        when (val bind = client.probeBindState()) {
            is AgyBindState.SignedIn -> Unit
            is AgyBindState.NotInstalled ->
                throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                    bind.detail.ifBlank { resources.getString(R.string.agy_client_not_installed) },
                )
            is AgyBindState.Failed ->
                throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                    bind.message,
                )
            else -> throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                resources.getString(R.string.agy_client_not_signed_in),
            )
        }
        if (stale()) return
        channelClient = client
        if (!agyCwdLooksValid(cwd)) {
            throw me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException(
                resources.getString(R.string.agy_default_cwd_invalid),
            )
        }
        if (cwd.isBlank()) cwd = client.remoteHome()
        if (stale()) return
        // MCP mount (opt-in): start the app endpoint for this session
        // only. Direct channel binds the concrete LAN/tailnet address
        // the agent will dial; SSH and sandbox stay on loopback
        // (reverse forward / shared namespace).
        val directAddress = if (settings.agyChannel == "direct") {
            agyMcpLanAddress()
        } else {
            null
        }
        val mount = if (settings.agyMcpMountEnabled) {
            if (settings.agyChannel == "direct" && directAddress == null) {
                folder.addNotice(
                    resources.getString(
                        R.string.agy_mcp_mount_failed,
                        resources.getString(R.string.agy_client_channel),
                    ),
                )
                refreshItems()
                null
            } else {
                runCatching {
                    AgyMcpHttpServer(
                        AgyMcpToolProvider(memoryRepo, vaultRepo),
                        bindAddress = directAddress
                            ?: java.net.InetAddress.getByName("127.0.0.1"),
                    ).also { it.start() }
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    folder.addNotice(
                        resources.getString(R.string.agy_mcp_mount_failed, e.message ?: ""),
                    )
                }.getOrNull()
            }
        } else {
            null
        }
        mountRef = mount
        mcpServer = mount
        val opened = client.openClientSession(
            acpCommandWithTurbo(
                settings.acpSubagentCommand.trim().ifBlank { "agy acp --process-per-session" },
                agyTurboFor(
                    settings.agyTurboByChannel,
                    settings.agyTurboEnabled,
                    agyChannelKey(
                        settings.agyChannel, hostName, settings.agySandboxRoot,
                        settings.agyDirectHost, settings.agyDirectPort,
                    ),
                ),
            ),
            mount?.port,
        )
        openedRef = opened
        if (stale()) {
            closeAgyResourcesAsync(opened, mount)
            return
        }
        if (mount != null) {
            val url = when {
                settings.agyChannel == "direct" && directAddress != null ->
                    "http://" + directAddress.hostAddress + ":" + mount.port + "/mcp"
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
                    resources.getString(R.string.agy_mcp_mount_failed, resources.getString(R.string.agy_client_channel)),
                )
                closeAgyResourcesAsync(null, mount)
                mountRef = null
                mcpServer = null
            }
            refreshItems()
        }
        session = opened
        eventsJob = scope.launch {
            opened.events.collect { event ->
                // Events from a superseded session must not mutate the
                // current conversation or trigger a competing reconnect.
                if (session !== opened) return@collect
                try {
                when (event) {
                    is AgyClientEvent.SessionUpdate -> {
                        folder.onSessionUpdate(event.params)
                        refreshItems()
                    }
                    is AgyClientEvent.PermissionRequest -> {
                        // Queue instead of overwriting: an unanswered
                        // request would hang the agent turn forever.
                        pendingPermissions.add(
                            PendingPermission(
                                event.requestId,
                                event.params,
                                acpPermissionOptions(event.params),
                            ),
                        )
                        notifyPermission(acpPermissionSummary(event.params, null))
                    }
                    is AgyClientEvent.AgentExited -> {
                        errorText = event.detail.ifBlank { resources.getString(R.string.agy_client_agent_exited) }
                        busy = false
                        disconnected = true
                        val resumeId = sessionId
                        session = null
                        closeAgyResourcesAsync(null, mcpServer)
                        mcpServer = null
                        mcpServers = kotlinx.serialization.json.JsonArray(emptyList())
                        pendingPermissions.clear()
                        cancelPermissionNotification()
                        // Keep the conversation alive across a dropped
                        // channel: bounded backoff, then manual retry.
                        // One loop only, however many exit events arrive.
                        if (reconnectJob?.isActive != true) {
                            reconnectJob = scope.launch {
                                while (true) {
                                    val nextAttempt = reconnectAttempt + 1
                                    val wait = acpReconnectDelayMillis(
                                        nextAttempt,
                                        settings.agyReconnectMaxAttempts,
                                        settings.agyReconnectBaseDelaySeconds,
                                    ) ?: break
                                    reconnectAttempt = nextAttempt
                                    delay(wait)
                                    connect(resumeId)
                                    if (!disconnected) break
                                }
                            }
                        }
                    }
                }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    AppLog.w("AgyClientPage", "event failed: ${e.message}")
                    errorText = e.message ?: e.javaClass.simpleName
                    busy = false
                }
            }
        }
        opened.initializeAndAuthenticate()
        if (stale()) {
            closeAgyResourcesAsync(opened, mountRef)
            return
        }
        val listResult = runCatching {
            opened.request("session/list", acpSessionListParams(null))
        }.getOrNull()
        if (listResult != null) sessions = acpParseSessionList(listResult)
        // Reconnect restores the same conversation via session/load so
        // history replays into the existing list; if the remote session
        // expired or cannot be reloaded, fall back to a fresh session.
        var resumed = false
        val newResult = if (resumeSessionId != null) {
            val loaded = runCatching {
                opened.request(
                    "session/load",
                    acpSessionLoadParams(resumeSessionId, cwd, mcpServers),
                )
            }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w("AgyClientPage", "session/load failed, falling back to session/new: ${e.message}")
            }.getOrNull()
            if (loaded != null) {
                resumed = true
                loaded
            } else {
                opened.request("session/new", acpSessionNewParams(cwd, mcpServers))
            }
        } else {
            opened.request("session/new", acpSessionNewParams(cwd, mcpServers))
        }
        if (stale()) {
            closeAgyResourcesAsync(opened, mountRef)
            return
        }
        sessionId = if (resumed) {
            resumeSessionId
        } else {
            newResult["sessionId"]?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
        }
        opened.activeSessionId = sessionId
        applySessionOptions(newResult)
        disconnected = false
        // Only reset reconnect backoff once the session stays healthy, so a
        // crash-looping remote agent does not spin without backoff.
        stabilityResetJob?.cancel()
        stabilityResetJob = scope.launch {
            delay(15_000)
            if (!stale() && !disconnected) reconnectAttempt = 0
        }
        if (!resumed) applySessionDefaults(opened, sessionId)
        } catch (e: CancellationException) {
            closeAgyResourcesAsync(openedRef, mountRef)
            throw e
        } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
            AppLog.w("AgyClientPage", "connect failed: ${e.message}")
            if (!stale()) {
                errorText = e.message ?: e.javaClass.simpleName
                disconnected = true
            }
            closeAgyResourcesAsync(openedRef, mountRef)
            if (session === openedRef) session = null
            if (mcpServer === mountRef) mcpServer = null
        } catch (e: java.io.IOException) {
            AppLog.w("AgyClientPage", "connect failed: ${e.message}")
            if (!stale()) {
                errorText = e.message ?: e.javaClass.simpleName
                disconnected = true
            }
            closeAgyResourcesAsync(openedRef, mountRef)
            if (session === openedRef) session = null
            if (mcpServer === mountRef) mcpServer = null
        } catch (e: IllegalStateException) {
            // Agent exited between open and session setup.
            AppLog.w("AgyClientPage", "connect failed: ${e.message}")
            if (!stale()) {
                errorText = e.message ?: e.javaClass.simpleName
                disconnected = true
            }
            closeAgyResourcesAsync(openedRef, mountRef)
            if (session === openedRef) session = null
            if (mcpServer === mountRef) mcpServer = null
        } finally {
            if (!stale()) connecting = false
        }
    }

    // 换通道 / 换直连端点必须重连并清空旧目标状态，否则旧对话会残留在新目标页面。
    val targetKey = listOf(
        settings.agyChannel, hostName, settings.agySandboxRoot,
        settings.agyDirectHost, settings.agyDirectPort, settings.agyDirectTokenRef,
        settings.agyMcpMountEnabled,
    )
    LaunchedEffect(targetKey) {
        reconnectJob?.cancel()
        reconnectJob = null
        stabilityResetJob?.cancel()
        stabilityResetJob = null
        reconnectAttempt = 0
        sessionId = null
        sessions = emptyList()
        quotaLine = null
        folder.clear()
        refreshItems()
        connect()
    }
    DisposableEffect(Unit) {
        onDispose {
            connectGeneration++
            eventsJob?.cancel()
            reconnectJob?.cancel()
            stabilityResetJob?.cancel()
            closeAgyResourcesAsync(session, mcpServer)
        }
    }
    LaunchedEffect(items.size) {
        // Items can shrink (session switch) between the size change and
        // the scroll; an out-of-range index must not crash the page.
        val target = items.lastIndex
        if (target >= 0) {
            runCatching { listState.animateScrollToItem(target) }
                .onFailure { e -> if (e is CancellationException) throw e }
        }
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
                acpUsageSummary(result)?.let { summary ->
                    folder.addNotice(acpFormatUsageSummary(summary, usageLabels))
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
            } catch (e: IllegalStateException) {
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } finally {
                busy = false
            }
        }
    }

    fun loadSession(summary: AcpSessionSummary) {
        val active = session ?: return
        if (busy) return
        showSessions = false
        busy = true
        val backup = folder.backup()
        val previousId = sessionId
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
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                refreshItems()
                throw e
            } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: java.io.IOException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: IllegalStateException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } finally {
                busy = false
            }
        }
    }

    fun newSession() {
        val active = session ?: return
        if (busy) return
        busy = true
        val backup = folder.backup()
        val previousId = sessionId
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
                applySessionDefaults(active, sessionId)
            } catch (e: CancellationException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                refreshItems()
                throw e
            } catch (e: me.rerere.rikkahub.data.ai.tools.local.AgyRemoteException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: java.io.IOException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } catch (e: IllegalStateException) {
                folder.restore(backup)
                sessionId = previousId
                active.activeSessionId = previousId
                folder.addNotice(e.message ?: e.javaClass.simpleName)
                refreshItems()
            } finally {
                busy = false
            }
        }
    }

    // Quota auto-refresh (opt-in): poll the channel usage endpoint on the
    // configured interval and show it in the usage line. A failure is
    // shown in the same line instead of failing silently.
    LaunchedEffect(settings.agyUsageRefreshMinutes, session) {
        val minutes = settings.agyUsageRefreshMinutes
        if (minutes <= 0 || session == null) return@LaunchedEffect
        while (true) {
            delay(minutes * 60_000L)
            val client = channelClient ?: break
            if (session == null) break
            if (busy) continue
            runCatching { client.usageBuckets() }
                .onSuccess { buckets ->
                    if (buckets.isEmpty()) {
                        quotaLine = resources.getString(R.string.agy_usage_empty)
                    } else {
                        quotaLine = buckets.joinToString(" · ") { bucket ->
                            val percent = bucket.remainingFraction
                                ?.let { (it * 100).toInt().toString() } ?: "-"
                            resources.getString(
                                R.string.agy_usage_remaining,
                                bucket.group, bucket.name, percent,
                            )
                        }
                    }
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    quotaLine = resources.getString(
                        R.string.agy_usage_failed,
                        e.message ?: e.javaClass.simpleName,
                    )
                }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            stringResource(R.string.agy_client_title, hostName),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        // Persistent Turbo indicator: permission prompts
                        // are skipped this session, never silently.
                        if (agyTurboFor(
                                settings.agyTurboByChannel,
                                settings.agyTurboEnabled,
                                agyChannelKey(
                                    settings.agyChannel, hostName,
                                    settings.agySandboxRoot,
                                    settings.agyDirectHost, settings.agyDirectPort,
                                ),
                            )
                        ) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.errorContainer,
                            ) {
                                Text(
                                    stringResource(R.string.agy_turbo_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(
                                        horizontal = 6.dp, vertical = 2.dp,
                                    ),
                                )
                            }
                        }
                    }
                },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(
                        onClick = { newSession() },
                        enabled = session != null && !busy,
                    ) {
                        Icon(
                            HugeIcons.Add01,
                            contentDescription = stringResource(
                                R.string.agy_client_new_session_full,
                            ),
                        )
                    }
                    IconButton(
                        onClick = {
                            if (settings.agyChannel == "ssh" && hostName.isNotBlank()) {
                                showTerminal = true
                            } else {
                                showTerminalUnavailable = true
                            }
                        },
                    ) {
                        Icon(
                            HugeIcons.ComputerTerminal01,
                            contentDescription = stringResource(
                                R.string.workspace_detail_terminal,
                            ),
                        )
                    }
                    Box {
                        IconButton(onClick = { showTopMenu = true }) {
                            Icon(
                                HugeIcons.MoreVertical,
                                contentDescription = stringResource(R.string.more_options),
                            )
                        }
                        DropdownMenu(
                            expanded = showTopMenu,
                            onDismissRequest = { showTopMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.agy_client_sessions)) },
                                enabled = session != null,
                                onClick = { showTopMenu = false; showSessions = true },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.agy_client_usage)) },
                                enabled = session != null && !busy,
                                onClick = {
                                    showTopMenu = false
                                    input = "/usage"
                                    sendPrompt()
                                },
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        bottomBar = {
            // Opaque bottom panel like the chat page: controls and input
            // sit on the page background, messages never show through.
            Column(
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.background)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
            usageSummary?.let { summary ->
                Text(
                    text = acpFormatUsageSummary(summary, usageLabels),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            quotaLine?.let { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (slashCommands.isNotEmpty() && !busy) {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    slashCommands.forEach { command ->
                        OutlinedButton(
                            onClick = { input = "/" + command.name + " " },
                        ) {
                            Text(acpSlashCommandLabel(command.name), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
            if (busy) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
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
                    modifier = Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    availableModes.forEach { mode ->
                        if (mode.id == currentMode) {
                            Button(onClick = {}) {
                                Text(acpOptionLabel(mode.id, mode.name), maxLines = 1, softWrap = false)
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
                            ) { Text(acpOptionLabel(mode.id, mode.name), maxLines = 1, softWrap = false) }
                        }
                    }
                }
            }
            if (availableModels.isNotEmpty()) {
                var modelMenuOpen by remember { mutableStateOf(false) }
                val currentModelName = availableModels
                    .firstOrNull { it.id == currentModel }?.name ?: currentModel.orEmpty()
                Box {
                    OutlinedButton(onClick = { modelMenuOpen = true }) {
                        Text(
                            acpLocalizedModelName(currentModelName),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    DropdownMenu(
                        expanded = modelMenuOpen,
                        onDismissRequest = { modelMenuOpen = false },
                        modifier = Modifier.heightIn(max = 420.dp),
                    ) {
                        acpGroupModels(availableModels).forEach { (base, options) ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        base,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                    )
                                },
                                onClick = {},
                                enabled = false,
                            )
                            options.forEach { model ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            (if (model.id == currentModel) "✓ " else "    ") +
                                                (acpModelTier(model.name)?.let { acpModelTierLabel(it) } ?: model.name),
                                            maxLines = 1,
                                        )
                                    },
                                    onClick = {
                                        modelMenuOpen = false
                                        if (model.id != currentModel) {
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
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
            // Same container form as the chat page input: rounded surface,
            // borderless field, circular send button.
            Surface(
                shape = MaterialTheme.shapes.largeIncreased,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    TextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text(stringResource(R.string.agy_client_input_hint)) },
                        enabled = session != null && sessionId != null,
                        modifier = Modifier.weight(1f),
                        maxLines = 6,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            disabledIndicatorColor = Color.Transparent,
                        ),
                    )
                    IconButton(
                        onClick = { sendPrompt() },
                        enabled = input.isNotBlank() && !busy && sessionId != null,
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor =
                                MaterialTheme.colorScheme.surfaceContainerHigh,
                            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowUp02,
                            contentDescription = stringResource(R.string.agy_client_send),
                        )
                    }
                }
            }
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            when {
                connecting -> Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        if (reconnectAttempt > 0) {
                            stringResource(R.string.agy_client_reconnecting, reconnectAttempt)
                        } else {
                            stringResource(R.string.agy_client_connecting)
                        },
                    )
                }
                errorText != null && session == null -> {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            if (reconnectAttempt > 0 && connecting) {
                                stringResource(
                                    R.string.agy_client_reconnecting,
                                    reconnectAttempt,
                                )
                            } else {
                                stringResource(
                                    R.string.agy_client_disconnected,
                                    errorText.orEmpty(),
                                )
                            },
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            onClick = {
                                reconnectJob?.cancel()
                                reconnectAttempt = 0
                                scope.launch { connect(sessionId) }
                            },
                            enabled = !connecting,
                        ) {
                            Text(stringResource(R.string.agy_client_reconnect))
                        }
                    }
                }
            }
            val truncatedNotice = stringResource(R.string.agy_client_output_truncated)
            val rendered = acpRenderMessages(items, truncatedNotice).map { message ->
                message.copy(
                    parts = message.parts.map { part ->
                        if (part is me.rerere.ai.ui.UIMessagePart.Text) {
                            part.copy(text = acpLocalizeUsageText(part.text, usageLabels))
                        } else {
                            part
                        }
                    },
                )
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(rendered, key = { it.key }) { message ->
                    MessagePartsBlock(
                        assistant = null,
                        role = message.role,
                        model = null,
                        parts = message.parts,
                        annotations = emptyList(),
                        loading = busy,
                    )
                }
            }
        }
    }

    if (showTerminal) {
        // Terminal as an in-page layer: the client page stays composed
        // underneath, so closing the terminal returns to the live ACP
        // session instead of disposing it and reconnecting.
        BackHandler { showTerminal = false }
        Box(
            modifier = Modifier.fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
        ) {
            me.rerere.rikkahub.ui.pages.setting.SshTerminalPage(
                hostName = hostName,
                initialCwd = cwd.ifBlank { null },
                onBack = { showTerminal = false },
            )
        }
    }
    if (showTerminalUnavailable) {
        AlertDialog(
            onDismissRequest = { showTerminalUnavailable = false },
            title = { Text(stringResource(R.string.workspace_detail_terminal)) },
            text = { Text(stringResource(R.string.agy_client_terminal_unavailable)) },
            confirmButton = {
                TextButton(onClick = { showTerminalUnavailable = false }) {
                    Text(stringResource(R.string.confirm))
                }
            },
        )
    }
    if (showSessions) {
        AlertDialog(
            onDismissRequest = { showSessions = false },
            title = { Text(stringResource(R.string.agy_client_sessions)) },
            text = {
                Column {
                TextButton(
                    onClick = {
                        showSessions = false
                        newSession()
                    },
                    enabled = session != null && !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.agy_client_new_session_full))
                }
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

    pendingPermissions.firstOrNull()?.let { pending ->
        AlertDialog(
            onDismissRequest = {
                // Dismissing is a refusal, never an implicit grant.
                val active = session
                pendingPermissions.remove(pending)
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
                    // Full command, scrollable: approval must never be
                    // blind because the summary truncated at 100 chars.
                    Column(
                        modifier = Modifier.heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(acpUnescapeDisplayText(acpPermissionDetail(pending.params)))
                    }
                    Text(
                        stringResource(R.string.agy_client_permission_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    pending.options.forEach { option ->
                        val label = acpOptionLabel(option.optionId, option.name, option.kind)
                        val labelKey = acpKnownOptionLabelKey(
                            option.optionId, option.name, option.kind,
                        )
                        val onPick = {
                            val active = session
                            pendingPermissions.remove(pending)
                            cancelPermissionNotification()
                            if (active != null) {
                                scope.launch {
                                    runCatching {
                                        active.replyPermission(pending.requestId, option.optionId)
                                    }
                                }
                            }
                        }
                        val buttonModifier = Modifier.fillMaxWidth().height(44.dp)
                        val compactPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        when {
                            labelKey == "deny" || labelKey == "reject_once" ||
                                labelKey == "reject_always" -> TextButton(
                                onClick = onPick,
                                contentPadding = compactPadding,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                                modifier = buttonModifier,
                            ) {
                                Text(
                                    label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            labelKey == "allow" || labelKey == "allow_once" -> Button(
                                onClick = onPick,
                                contentPadding = compactPadding,
                                modifier = buttonModifier,
                            ) {
                                Text(
                                    label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            else -> FilledTonalButton(
                                onClick = onPick,
                                contentPadding = compactPadding,
                                modifier = buttonModifier,
                            ) {
                                Text(
                                    label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val active = session
                    pendingPermissions.remove(pending)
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

/**
 * Localized label for a well-known agent option; unknown options keep the
 * agent's own wording. Display only: the protocol value sent back is the
 * original id, unchanged.
 */
@Composable
private fun acpOptionLabel(id: String?, name: String, kind: String? = null): String =
    when (acpKnownOptionLabelKey(id, name, kind)) {
        "mode_default" -> stringResource(R.string.agy_option_mode_default)
        "mode_accept_edits" -> stringResource(R.string.agy_option_mode_accept_edits)
        "mode_plan" -> stringResource(R.string.agy_option_mode_plan)
        "mode_auto" -> stringResource(R.string.agy_option_mode_auto)
        "mode_bypass_permissions" -> stringResource(R.string.agy_option_mode_bypass_permissions)
        "mode_dont_ask" -> stringResource(R.string.agy_option_mode_dont_ask)
        "mode_yolo" -> stringResource(R.string.agy_option_mode_yolo)
        "allow" -> stringResource(R.string.agy_option_allow)
        "allow_once" -> stringResource(R.string.agy_option_allow_once)
        "allow_always" -> stringResource(R.string.agy_option_allow_always)
        "deny" -> stringResource(R.string.agy_option_deny)
        "reject_once" -> stringResource(R.string.agy_option_reject_once)
        "reject_always" -> stringResource(R.string.agy_option_reject_always)
        else -> name
    }

/** Phone LAN/tailnet IPv4 address for the direct MCP endpoint, when present. */
private fun agyMcpLanAddress(): java.net.InetAddress? {
    val interfaces = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
    }.getOrDefault(emptyList())
    return interfaces.asSequence()
        .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        .flatMap { it.inetAddresses.toList().asSequence() }
        .firstOrNull { addr ->
            addr is java.net.Inet4Address &&
                (addr.isSiteLocalAddress || isTailnetAddress(addr))
        }
}

/** 100.64.0.0/10 tailnet range, not site-local per InetAddress. */
private fun isTailnetAddress(addr: java.net.InetAddress): Boolean {
    val bytes = addr.address
    if (bytes.size != 4) return false
    val first = bytes[0].toInt() and 0xFF
    val second = bytes[1].toInt() and 0xFF
    return first == 100 && second in 64..127
}

/**
 * Localized chip label for a well-known slash command; unknown commands
 * keep the agent's own "/name". Display only: tapping still fills the
 * original command text.
 */
@Composable
private fun acpSlashCommandLabel(name: String): String =
    when (acpKnownSlashCommandKey(name)) {
        "goal" -> stringResource(R.string.agy_cmd_goal)
        "compact" -> stringResource(R.string.agy_cmd_compact)
        "schedule" -> stringResource(R.string.agy_cmd_schedule)
        "background" -> stringResource(R.string.agy_cmd_background)
        "usage" -> stringResource(R.string.agy_cmd_usage)
        "clear" -> stringResource(R.string.agy_cmd_clear)
        "help" -> stringResource(R.string.agy_cmd_help)
        "resume" -> stringResource(R.string.agy_cmd_resume)
        "model" -> stringResource(R.string.agy_cmd_model)
        "mode" -> stringResource(R.string.agy_cmd_mode)
        "status" -> stringResource(R.string.agy_cmd_status)
        "context" -> stringResource(R.string.agy_cmd_context)
        "memory" -> stringResource(R.string.agy_cmd_memory)
        "review" -> stringResource(R.string.agy_cmd_review)
        "new" -> stringResource(R.string.agy_cmd_new)
        "exit" -> stringResource(R.string.agy_cmd_exit)
        "browser" -> stringResource(R.string.agy_cmd_browser)
        "permissions" -> stringResource(R.string.agy_cmd_permissions)
        "agents" -> stringResource(R.string.agy_cmd_agents)
        "settings" -> stringResource(R.string.agy_cmd_settings)
        "login" -> stringResource(R.string.agy_cmd_login)
        "logout" -> stringResource(R.string.agy_cmd_logout)
        "plan" -> stringResource(R.string.agy_cmd_plan)
        "grillme" -> stringResource(R.string.agy_cmd_grillme)
        "boost" -> stringResource(R.string.agy_cmd_boost)
        "teamwork" -> stringResource(R.string.agy_cmd_teamwork)
        "learn" -> stringResource(R.string.agy_cmd_learn)
        "agycustomizations" -> stringResource(R.string.agy_cmd_agy_customizations)
        "antigravityguide" -> stringResource(R.string.agy_cmd_antigravity_guide)
        "runworkflow" -> stringResource(R.string.agy_cmd_run_workflow)
        "swarm" -> stringResource(R.string.agy_cmd_swarm)
        else -> "/" + name
    }

/** Localized model tier suffix; unknown tiers keep the agent's wording. */
@Composable
private fun acpModelTierLabel(tier: String): String =
    when (acpModelTierKey(tier)) {
        "tier_low" -> stringResource(R.string.agy_tier_low)
        "tier_medium" -> stringResource(R.string.agy_tier_medium)
        "tier_high" -> stringResource(R.string.agy_tier_high)
        "tier_xhigh" -> stringResource(R.string.agy_tier_xhigh)
        "tier_max" -> stringResource(R.string.agy_tier_max)
        else -> tier
    }

/** Model display name with a localized tier suffix; base name untouched. */
@Composable
private fun acpLocalizedModelName(name: String): String {
    val tier = acpModelTier(name) ?: return name
    val base = name.substringBefore(" (").trim()
    return base + " (" + acpModelTierLabel(tier) + ")"
}

/** Close an ACP session and its MCP server off the main thread to avoid NetworkOnMainThreadException. */
private fun closeAgyResourcesAsync(
    session: AgyClientSession?,
    mcpServer: AgyMcpHttpServer?,
) {
    if (session == null && mcpServer == null) return
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        runCatching { session?.close() }
        runCatching { mcpServer?.close() }
    }
}
