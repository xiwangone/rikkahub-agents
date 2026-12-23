package me.rerere.rikkahub.ui.pages.setting

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.testTagsAsResourceId
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.qa.QaBuildPolicy
import me.rerere.rikkahub.qa.QaReminder
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.network.CleartextApprovalStore
import me.rerere.rikkahub.data.network.cleartextApprovalDisplay
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.LocalMcpServerService
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.ConfirmDialogState
import me.rerere.rikkahub.ui.components.setting.request
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject
import androidx.compose.material3.TopAppBar

/**
 * Lists every tool the user has granted "Always Allow" to (across the whole app, persistent
 * to disk) and lets them revoke individual entries or all of them at once.
 *
 * Also surfaces the "I AM STUPID" YOLO toggle: when enabled, every tool call auto-approves
 * across every conversation and every surface. HARDLINE patterns (rm -rf /, mkfs, …) still
 * block; nothing else does. Behind a confirm dialog because flipping it on is a live
 * foot-gun and the user should own the choice deliberately.
 *
 * "Allow for this chat" grants are NOT shown here — they live in process memory only and
 * vanish on /new or app restart. There's no useful surface for them in Settings.
 */
@Composable
fun SettingToolApprovalsPage() {
    val prefs: ToolApprovalPreferences = koinInject()
    val cleartextStore: CleartextApprovalStore = koinInject()
    val cleartextAlways by cleartextStore.alwaysApprovedFlow
        .collectAsStateWithLifecycle(initialValue = emptySet())
    val cleartextSession by cleartextStore.sessionApproved.collectAsStateWithLifecycle()
    val settingsStore: SettingsStore = koinInject()
    val granted by prefs.alwaysAllowFlow.collectAsStateWithLifecycle(initialValue = emptySet())
    val yolo by prefs.globalYoloFlow.collectAsStateWithLifecycle(initialValue = false)
    val unattendedMode by prefs.unattendedModeFlow.collectAsStateWithLifecycle(
        initialValue = ToolApprovalPreferences.MODE_YOLO,
    )
    val taskScopes by me.rerere.rikkahub.data.ai.tools.TaskAuthorization.scopesFlow
        .collectAsStateWithLifecycle()
    var taskTemplates by remember {
        mutableStateOf(me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates.all())
    }
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle(
        initialValue = settingsStore.settingsFlow.value,
    )
    val mcpServerEnabled = settings.localMcpServerEnabled
    val aiAutomationEnabled = settings.aiAutomationModeEnabled
    val isTestBuild = QaBuildPolicy.isTestBuild(LocalContext.current)
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val scope = rememberCoroutineScope()

    var pendingYoloEnable by remember { mutableStateOf(false) }
    var pendingAiAutomationEnable by remember { mutableStateOf(false) }
    val pendingRevoke = remember { ConfirmDialogState<String>() }
    val pendingCleartextRevoke = remember { ConfirmDialogState<String>() }
    val pendingRevokeAll = remember { ConfirmDialogState<Unit>() }
    if (pendingYoloEnable) {
        @OptIn(ExperimentalComposeUiApi::class)
        AlertDialog(
            onDismissRequest = { pendingYoloEnable = false },
            modifier = Modifier.semantics { testTagsAsResourceId = true },
            title = {
                Text(
                    text = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_title),
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingYoloEnable = false
                        scope.launch { prefs.setYolo(true) }
                    },
                    modifier = Modifier.testTag("dialog_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_yolo_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingYoloEnable = false },
                    modifier = Modifier.testTag("dialog_cancel"),
                ) {
                    Text(stringResource(R.string.setting_page_tool_approvals_yolo_dialog_cancel))
                }
            },
        )
    }

    if (pendingAiAutomationEnable) {
        @OptIn(ExperimentalComposeUiApi::class)
        AlertDialog(
            onDismissRequest = { pendingAiAutomationEnable = false },
            modifier = Modifier.semantics { testTagsAsResourceId = true },
            containerColor = MaterialTheme.colorScheme.errorContainer,
            title = {
                Text(
                    text = stringResource(R.string.setting_page_ai_automation_dialog_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.error,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.setting_page_ai_automation_dialog_body),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingAiAutomationEnable = false
                        // 用户刚手动确认开启，本次进程内不再紧接着连弹第二次提醒；下次冷启动照常重弹
                        QaReminder.dismissReleaseReminder()
                        AppLog.i("QaBridge", "ai automation mode -> true (user confirmed)")
                        scope.launch {
                            settingsStore.update { it.copy(aiAutomationModeEnabled = true) }
                        }
                    },
                    modifier = Modifier.testTag("dialog_confirm"),
                ) {
                    Text(
                        text = stringResource(R.string.setting_page_ai_automation_dialog_confirm),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingAiAutomationEnable = false },
                    modifier = Modifier.testTag("dialog_cancel"),
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    RikkaConfirmDialog(
        show = pendingRevoke.isShowing,
        title = stringResource(R.string.setting_page_tool_approvals_revoke_confirm_title),
        confirmText = stringResource(R.string.setting_page_tool_approvals_revoke),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val target = pendingRevoke.confirm()
            if (target != null) {
                scope.launch { prefs.revoke(target) }
            }
        },
        onDismiss = { pendingRevoke.dismiss() },
    ) {
        Text(stringResource(R.string.setting_page_tool_approvals_revoke_confirm_message, pendingRevoke.pending.orEmpty()))
    }

    RikkaConfirmDialog(
        show = pendingCleartextRevoke.isShowing,
        title = stringResource(R.string.setting_page_tool_approvals_revoke_confirm_title),
        confirmText = stringResource(R.string.setting_page_tool_approvals_revoke),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val target = pendingCleartextRevoke.confirm()
            if (target != null) {
                scope.launch { cleartextStore.revokeAlways(target) }
            }
        },
        onDismiss = { pendingCleartextRevoke.dismiss() },
    ) {
        Text(
            stringResource(
                R.string.setting_page_tool_approvals_revoke_confirm_message,
                cleartextApprovalDisplay(pendingCleartextRevoke.pending.orEmpty()),
            ),
        )
    }

    RikkaConfirmDialog(
        show = pendingRevokeAll.isShowing,
        title = stringResource(R.string.setting_page_tool_approvals_revoke_all_confirm_title),
        confirmText = stringResource(R.string.setting_page_tool_approvals_revoke_all),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            pendingRevokeAll.confirm()
            scope.launch { prefs.revokeAll() }
        },
        onDismiss = { pendingRevokeAll.dismiss() },
    ) {
        Text(stringResource(R.string.setting_page_tool_approvals_revoke_all_confirm_message, granted.size))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_tool_approvals)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            // YOLO toggle. Top of the page so the user always sees its state when they
            // come here. Background goes red when the toggle is on so it's visually
            // unmistakable that approvals are off.
            item {
                val containerColor =
                    if (yolo) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                val onContainer =
                    if (yolo) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(containerColor)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                    ) {
                        Text(
                            text = stringResource(R.string.setting_page_tool_approvals_yolo_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = onContainer,
                        )
                        Text(
                            text =
                                stringResource(
                                    if (yolo) {
                                        R.string.setting_page_tool_approvals_yolo_on
                                    } else {
                                        R.string.setting_page_tool_approvals_yolo_off
                                    },
                                ),
                            style = MaterialTheme.typography.bodySmall,
                            color = onContainer,
                        )
                    }
                    val yoloDesc = stringResource(R.string.setting_page_tool_approvals_yolo_title)
                    Switch(
                        checked = yolo,
                        modifier = Modifier.testTag("tool_approvals_yolo_switch").semantics { contentDescription = yoloDesc },
                        onCheckedChange = { wantOn ->
                            if (wantOn) {
                                pendingYoloEnable = true
                            } else {
                                scope.launch { prefs.setYolo(false) }
                            }
                        },
                        colors =
                            if (yolo) {
                                SwitchDefaults.colors(
                                    checkedThumbColor = MaterialTheme.colorScheme.error,
                                    checkedTrackColor = MaterialTheme.colorScheme.error.copy(alpha = 0.3f),
                                )
                            } else {
                                SwitchDefaults.colors()
                            },
                    )
                }
            }

            // Unattended authorisation mode: YOLO stays exactly as it was;
            // task-scoped authorisation is an additional opt-in. Default is
            // the current behaviour, so nothing changes until the user picks
            // the task-scope mode here.
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                ) {
                    Text(
                        text = stringResource(
                            R.string.setting_page_tool_approvals_unattended_title,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    listOf(
                        ToolApprovalPreferences.MODE_YOLO to
                            (R.string.setting_page_tool_approvals_mode_yolo to
                                R.string.setting_page_tool_approvals_mode_yolo_desc),
                        ToolApprovalPreferences.MODE_TASK_SCOPE to
                            (R.string.setting_page_tool_approvals_mode_task to
                                R.string.setting_page_tool_approvals_mode_task_desc),
                    ).forEach { (mode, labels) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    scope.launch { prefs.setUnattendedMode(mode) }
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = unattendedMode == mode,
                                onClick = {
                                    scope.launch { prefs.setUnattendedMode(mode) }
                                },
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                            ) {
                                Text(
                                    text = stringResource(labels.first),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(labels.second),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (taskScopes.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.setting_page_tool_approvals_task_scopes_active,
                                taskScopes.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (taskTemplates.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.setting_page_tool_approvals_task_templates_title,
                            ),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        taskTemplates.forEach { template ->
                            Column(
                                verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                            ) {
                                Text(
                                    text = template.ownerKey + " · " +
                                        template.toolNames.sorted().joinToString(", "),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = stringResource(
                                        if (template.confirmed) {
                                            R.string.setting_page_tool_approvals_task_template_confirmed
                                        } else {
                                            R.string.setting_page_tool_approvals_task_template_pending
                                        },
                                    ) + " · " + template.lifetimeMinutes + " min" +
                                        (template.maxUses?.let { " · max $it" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (template.includesShell) {
                                    Text(
                                        text = stringResource(
                                            R.string.setting_page_tool_approvals_task_shell_warning,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                                ) {
                                    if (!template.confirmed) {
                                        TextButton(onClick = {
                                            me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates
                                                .setConfirmed(template.ownerKey, true)
                                            taskTemplates =
                                                me.rerere.rikkahub.data.ai.tools
                                                    .TaskAuthTemplates.all()
                                        }) {
                                            Text(
                                                stringResource(
                                                    R.string
                                                        .setting_page_tool_approvals_task_template_confirm,
                                                ),
                                            )
                                        }
                                    }
                                    TextButton(onClick = {
                                        me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates
                                            .remove(template.ownerKey)
                                        taskTemplates =
                                            me.rerere.rikkahub.data.ai.tools
                                                .TaskAuthTemplates.all()
                                    }) {
                                        Text(
                                            stringResource(
                                                R.string
                                                    .setting_page_tool_approvals_task_template_revoke,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Local MCP Server toggle: exposes device tools to Backend via
            // 127.0.0.1:8788 (Streamable HTTP). Toggling on starts the foreground
            // service immediately; toggling off stops it and persists the switch.
            item {
                val context = LocalContext.current
                val onContainer = MaterialTheme.colorScheme.onSurfaceVariant
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                    ) {
                        Text(
                            text = stringResource(R.string.tool_approvals_mcp_local_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = onContainer,
                        )
                        Text(
                            text =
                                if (mcpServerEnabled) {
                                    stringResource(R.string.tool_approvals_mcp_running)
                                } else {
                                    stringResource(R.string.tool_approvals_mcp_stopped)
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = onContainer,
                        )
                    }
                    Switch(
                        checked = mcpServerEnabled,
                        onCheckedChange = { wantOn ->
                            if (wantOn) {
                                scope.launch {
                                    settingsStore.update { it.copy(localMcpServerEnabled = true) }
                                }
                                context.startForegroundService(
                                    Intent(context, LocalMcpServerService::class.java).apply {
                                        action = LocalMcpServerService.ACTION_START
                                    },
                                )
                            } else {
                                scope.launch {
                                    settingsStore.update { it.copy(localMcpServerEnabled = false) }
                                }
                                context.startService(
                                    Intent(context, LocalMcpServerService::class.java).apply {
                                        action = LocalMcpServerService.ACTION_STOP
                                    },
                                )
                            }
                        },
                    )
                }
            }

            // AI Automation Mode (Experimental): unlocks QaBridgeProvider writes and YAO_QA_EVENT
            // for trusted ADB shell callers on release builds. Test builds enable this automatically.
            item {
                val effectiveOn = isTestBuild || aiAutomationEnabled
                val containerColor =
                    if (effectiveOn) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                val onContainer =
                    if (effectiveOn) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(containerColor)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                    ) {
                        Text(
                            text = stringResource(R.string.setting_page_ai_automation_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = onContainer,
                        )
                        Text(
                            text =
                                stringResource(
                                    when {
                                        isTestBuild -> R.string.setting_page_ai_automation_test_build
                                        aiAutomationEnabled -> R.string.setting_page_ai_automation_on
                                        else -> R.string.setting_page_ai_automation_off
                                    },
                                ),
                            style = MaterialTheme.typography.bodySmall,
                            color = onContainer,
                        )
                    }
                    val aiAutoDesc = stringResource(R.string.setting_page_ai_automation_title)
                    Switch(
                        checked = effectiveOn,
                        enabled = !isTestBuild,
                        modifier = Modifier.testTag("tool_approvals_ai_automation_switch").semantics { contentDescription = aiAutoDesc },
                        onCheckedChange = { wantOn ->
                            if (wantOn) {
                                pendingAiAutomationEnable = true
                            } else {
                                QaReminder.resetReleaseReminder()
                                AppLog.i("QaBridge", "ai automation mode -> false (user)")
                                scope.launch {
                                    settingsStore.update { it.copy(aiAutomationModeEnabled = false) }
                                }
                            }
                        },
                        colors =
                            if (effectiveOn) {
                                SwitchDefaults.colors(
                                    checkedThumbColor = MaterialTheme.colorScheme.error,
                                    checkedTrackColor = MaterialTheme.colorScheme.error.copy(alpha = 0.3f),
                                )
                            } else {
                                SwitchDefaults.colors()
                            },
                    )
                }
            }

            item {
                Text(
                    text = stringResource(R.string.setting_page_tool_approvals_header),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (granted.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.setting_page_tool_approvals_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else {
                item {
                    CardGroup(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                    ) {
                        granted.sorted().forEach { toolName ->
                            item(
                                headlineContent = { Text(toolName) },
                                trailingContent = {
                                    IconButton(onClick = { pendingRevoke.request(toolName) }) {
                                        Icon(
                                            imageVector = HugeIcons.Cancel01,
                                            contentDescription =
                                                stringResource(
                                                    R.string.setting_page_tool_approvals_revoke,
                                                ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                item {
                    TextButton(
                        onClick = { pendingRevokeAll.request() },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) {
                        Text(stringResource(R.string.setting_page_tool_approvals_revoke_all))
                    }
                }
            }
            // Approved plain-http hosts: permanent grants are revocable here;
            // session grants are listed so the current risk state is visible
            // in one place, and end with the app process.
            item {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                ) {
                    Text(
                        text = stringResource(R.string.setting_cleartext_approved_header),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.setting_cleartext_approved_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (cleartextAlways.isEmpty() && cleartextSession.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.setting_cleartext_approved_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else {
                item {
                    CardGroup(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                    ) {
                        cleartextAlways.sorted().forEach { host ->
                            item(
                                headlineContent = { Text(cleartextApprovalDisplay(host)) },
                                supportingContent = {
                                    Text(stringResource(R.string.setting_cleartext_approved_always))
                                },
                                trailingContent = {
                                    IconButton(onClick = { pendingCleartextRevoke.request(host) }) {
                                        Icon(
                                            imageVector = HugeIcons.Cancel01,
                                            contentDescription =
                                                stringResource(
                                                    R.string.setting_page_tool_approvals_revoke,
                                                ),
                                        )
                                    }
                                },
                            )
                        }
                        cleartextSession.sorted().forEach { host ->
                            item(
                                headlineContent = { Text(cleartextApprovalDisplay(host)) },
                                supportingContent = {
                                    Text(stringResource(R.string.setting_cleartext_approved_session))
                                },
                            )
                        }
                    }
                }
                if (cleartextAlways.isNotEmpty()) {
                    item {
                        TextButton(
                            onClick = { scope.launch { cleartextStore.revokeAllAlways() } },
                            modifier = Modifier.padding(horizontal = 16.dp),
                        ) {
                            Text(stringResource(R.string.setting_page_tool_approvals_revoke_all))
                        }
                    }
                }
            }
        }
    }
}
