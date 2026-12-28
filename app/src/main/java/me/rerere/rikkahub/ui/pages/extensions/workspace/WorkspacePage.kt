package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.CloudServer
import me.rerere.hugeicons.stroke.FolderCode
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.ui.components.ai.ExtensionEmptyState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.workspace.sandbox.SandboxConfig
import me.rerere.workspace.sandbox.SandboxProviderType
import me.rerere.workspace.sandbox.requireSandboxEndpoint
import org.koin.androidx.compose.koinViewModel

@Composable
fun WorkspacePage(
    vm: WorkspaceVM = koinViewModel(),
    openCreate: Boolean = false,
) {
    val navController = LocalNavController.current
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var showSandboxDialog by rememberSaveable { mutableStateOf(false) }
    // 从工作区选择器点「新建」进来时直接弹出类型选择，不用再找右下角的 + 号。
    var showTypePicker by rememberSaveable { mutableStateOf(openCreate) }
    var editTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }
    var showGlobalAgentsDialog by remember { mutableStateOf(false) }
    var globalAgentsRefreshKey by remember { mutableStateOf(0) }
    val ctx = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：Composable 作用域内用 context.getString 会被 lint 判为配置变化后取到过期值。
    val resources = LocalResources.current
    val globalAgentsBytes = remember(globalAgentsRefreshKey) {
        val f = globalAgentsMdFile(ctx)
        if (f.isFile) f.length().toInt() else 0
    }

    val toaster = LocalToaster.current
    val deleteFailure by vm.deleteFailure.collectAsStateWithLifecycle()
    var forceDeleteTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }
    LaunchedEffect(deleteFailure) {
        deleteFailure?.let { failure ->
            if (failure.canForceDelete) {
                // 沙箱会话终止失败、记录已保留：给「仍然删除」入口，
                // 不只弹一个失败提示就把用户晾在原地。
                forceDeleteTarget = workspaces.firstOrNull { it.id == failure.workspaceId }
            } else {
                toaster.show(
                    message = resources.getString(
                        R.string.workspace_page_delete_failed,
                        failure.workspaceName,
                    ),
                    type = ToastType.Error,
                )
            }
            vm.dismissDeleteFailure()
        }
    }
    val createFailure by vm.createFailure.collectAsStateWithLifecycle()
    LaunchedEffect(createFailure) {
        createFailure?.let {
            toaster.show(
                message = resources.getString(R.string.workspace_sandbox_create_failed, it),
                type = ToastType.Error,
            )
            vm.dismissCreateFailure()
        }
    }
    val credentialNames by vm.credentialNames.collectAsStateWithLifecycle()
    LaunchedEffect(showSandboxDialog) {
        if (showSandboxDialog) vm.refreshCredentialNames()
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.workspace_page_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showTypePicker = true }) {
                Icon(
                    HugeIcons.Add01,
                    contentDescription = stringResource(R.string.accessibility_add_workspace),
                )
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "global_agents_md") {
                Card(
                    onClick = { showGlobalAgentsDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.workspace_global_agents_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = if (globalAgentsBytes > 0) {
                                    stringResource(
                                        R.string.workspace_global_agents_desc_size,
                                        formatAgentsByteSize(globalAgentsBytes),
                                    )
                                } else {
                                    stringResource(R.string.workspace_global_agents_desc_empty)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (workspaces.isEmpty()) {
                item {
                    ExtensionEmptyState(
                        message = stringResource(R.string.workspace_page_empty),
                        description = stringResource(R.string.workspace_page_empty_desc),
                        icon = HugeIcons.FolderCode,
                    )
                }
            }

            items(workspaces, key = { it.id }) { workspace ->
                WorkspaceCard(
                    workspace = workspace,
                    onRename = { editTarget = workspace },
                    onEditSsh = { navController.navigate(Screen.WorkspaceSshEditor(workspace.id)) },
                    onDelete = { deleteTarget = workspace },
                    onOpen = { navController.navigate(Screen.WorkspaceDetail(workspace.id)) },
                )
            }
        }
    }

    if (showGlobalAgentsDialog) {
        GlobalAgentsMdDialog(
            onDismiss = { showGlobalAgentsDialog = false },
            onSaved = { globalAgentsRefreshKey++ },
        )
    }

    if (showTypePicker) {
        AlertDialog(
            onDismissRequest = { showTypePicker = false },
            title = { Text(stringResource(R.string.workspace_type_dialog_title)) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    WorkspaceTypeOption(
                        icon = HugeIcons.FolderCode,
                        title = stringResource(R.string.workspace_type_local),
                        description = stringResource(R.string.workspace_type_local_desc),
                        onClick = {
                            showTypePicker = false
                            showAddDialog = true
                        },
                    )
                    WorkspaceTypeOption(
                        icon = HugeIcons.CloudServer,
                        title = stringResource(R.string.workspace_type_ssh),
                        description = stringResource(R.string.workspace_type_ssh_desc),
                        onClick = {
                            showTypePicker = false
                            navController.navigate(Screen.WorkspaceSshEditor())
                        },
                    )
                    WorkspaceTypeOption(
                        icon = HugeIcons.CloudServer,
                        title = stringResource(R.string.workspace_type_sandbox),
                        description = stringResource(R.string.workspace_type_sandbox_desc),
                        onClick = {
                            showTypePicker = false
                            showSandboxDialog = true
                        },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showTypePicker = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (showAddDialog) {
        EditWorkspaceDialog(
            title = stringResource(R.string.workspace_page_create),
            initialName = "",
            existingNames = workspaces.map { it.name.trim() }.toSet(),
            onDismiss = { showAddDialog = false },
            onConfirm = { name ->
                vm.create(name)
                showAddDialog = false
            },
        )
    }

    if (showSandboxDialog) {
        CreateSandboxDialog(
            sshWorkspaces = workspaces.filter { it.isSsh() },
            credentialNames = credentialNames,
            existingNames = workspaces.map { it.name.trim() }.toSet(),
            onDismiss = { showSandboxDialog = false },
            onConfirmSelfHosted = { name, sourceId, config ->
                vm.createSandbox(name, sourceId, config)
                showSandboxDialog = false
            },
            onConfirmCloud = { name, config ->
                vm.createCloudSandbox(name, config)
                showSandboxDialog = false
            },
        )
    }

    editTarget?.let { workspace ->
        EditWorkspaceDialog(
            title = stringResource(R.string.workspace_page_rename),
            initialName = workspace.name,
            existingNames = workspaces.filter { it.id != workspace.id }.map { it.name.trim() }.toSet(),
            onDismiss = { editTarget = null },
            onConfirm = { name ->
                vm.rename(workspace, name)
                editTarget = null
            },
        )
    }

    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.workspace_page_delete),
        confirmText = stringResource(R.string.common_delete),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            deleteTarget?.let { vm.delete(it) }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
    ) {
        Text(stringResource(R.string.workspace_page_delete_confirm))
    }

    RikkaConfirmDialog(
        show = forceDeleteTarget != null,
        title = stringResource(R.string.workspace_sandbox_delete_force_title),
        confirmText = stringResource(R.string.workspace_sandbox_delete_force_confirm),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            forceDeleteTarget?.let { vm.delete(it, force = true) }
            forceDeleteTarget = null
        },
        onDismiss = { forceDeleteTarget = null },
    ) {
        Text(stringResource(R.string.workspace_sandbox_delete_force_body))
    }
}

@Composable
private fun WorkspaceTypeOption(
    icon: ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(description, style = MaterialTheme.typography.bodySmall) },
        leadingContent = { CardGroupIcon(icon) },
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    )
}

@Composable
private fun WorkspaceCard(
    workspace: WorkspaceEntity,
    onRename: () -> Unit,
    onEditSsh: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
) {
    Surface(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CardGroupIcon(
                if (workspace.isSsh() || workspace.isSandbox()) {
                    HugeIcons.CloudServer
                } else {
                    HugeIcons.FolderCode
                }
            )
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = workspace.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = workspace.statusLabel(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ItemActionMenu(
                actions =
                    buildList {
                        add(
                            ItemAction(
                                text = stringResource(R.string.common_rename),
                                icon = HugeIcons.Edit01,
                                onClick = onRename,
                            ),
                        )
                        if (workspace.isSsh() ||
                            (workspace.isSandbox() && workspace.sshSettings() != null)
                        ) {
                            add(
                                ItemAction(
                                    text = stringResource(R.string.workspace_ssh_edit_connection),
                                    icon = HugeIcons.CloudServer,
                                    onClick = onEditSsh,
                                ),
                            )
                        }
                        add(
                            ItemAction(
                                text = stringResource(R.string.common_delete),
                                icon = HugeIcons.Delete01,
                                destructive = true,
                                onClick = onDelete,
                            ),
                        )
                    },
            )
        }
    }
}

@Composable
private fun EditWorkspaceDialog(
    title: String,
    initialName: String,
    existingNames: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    val trimmedName = name.trim()
    val isDuplicate = trimmedName.isNotEmpty() && trimmedName in existingNames

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.workspace_page_name)) },
                isError = isDuplicate,
                supportingText =
                    if (isDuplicate) {
                        { Text(stringResource(R.string.workspace_page_name_duplicate)) }
                    } else {
                        null
                    },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(trimmedName) },
                enabled = trimmedName.isNotEmpty() && !isDuplicate,
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/**
 * 创建沙箱工作区：四档可选——自托管（选已有 SSH 工作区作宿主）、
 * E2B、千问、自定义兼容端点。云档计费（按运行时长）与数据边界
 * （文件/命令进第三方云）文案明示；apiKeyRef 只从凭证库条目里选，
 * 不手填明文 key；公网端口与凭证注入两个开关默认关。
 */
@Composable
private fun CreateSandboxDialog(
    sshWorkspaces: List<WorkspaceEntity>,
    credentialNames: List<String>,
    existingNames: Set<String>,
    onDismiss: () -> Unit,
    onConfirmSelfHosted: (String, String, SandboxConfig) -> Unit,
    onConfirmCloud: (String, SandboxConfig) -> Unit,
) {
    var provider by rememberSaveable { mutableStateOf(SandboxProviderType.SELF_HOSTED) }
    var name by rememberSaveable { mutableStateOf("") }
    var sourceId by rememberSaveable { mutableStateOf<String?>(null) }
    var endpoint by rememberSaveable { mutableStateOf("") }
    var template by rememberSaveable { mutableStateOf("") }
    var apiKeyName by rememberSaveable { mutableStateOf<String?>(null) }
    var allowPublicTraffic by rememberSaveable { mutableStateOf(false) }
    var credentialInjection by rememberSaveable { mutableStateOf(false) }
    var idleMinutes by rememberSaveable { mutableStateOf("5") }
    var publicHostBase by rememberSaveable { mutableStateOf("") }
    var step by rememberSaveable { mutableStateOf(0) }
    val trimmedName = name.trim()
    val isDuplicate = trimmedName.isNotEmpty() && trimmedName in existingNames
    val selectedHostId = sourceId ?: sshWorkspaces.firstOrNull()?.id
    val selectedKeyName = apiKeyName ?: credentialNames.firstOrNull()
    val endpointError = if (endpoint.isNotBlank()) {
        runCatching { requireSandboxEndpoint(endpoint) }.exceptionOrNull()?.message
    } else {
        null
    }
    val idleSeconds = (idleMinutes.toIntOrNull() ?: -1) * 60
    val cloudValid = selectedKeyName != null &&
        endpointError == null &&
        idleSeconds in 0..SandboxConfig.MAX_IDLE_TIMEOUT_SECONDS &&
        (provider != SandboxProviderType.CUSTOM || endpoint.isNotBlank()) &&
        (provider != SandboxProviderType.QWEN || template.isNotBlank())
    val canConfirm = trimmedName.isNotEmpty() && !isDuplicate && when (provider) {
        SandboxProviderType.SELF_HOSTED -> selectedHostId != null &&
            idleSeconds in 0..SandboxConfig.MAX_IDLE_TIMEOUT_SECONDS
        else -> cloudValid
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(R.string.workspace_sandbox_create_title) + " · " +
                    stringResource(
                        when (step) {
                            0 -> R.string.workspace_sandbox_step_provider
                            1 -> R.string.workspace_sandbox_step_config
                            else -> R.string.workspace_sandbox_step_confirm
                        },
                    ),
            )
        },
        text = {
            // 内容限高滚动，弹窗尺寸与其它 AlertDialog 一致，按钮固定在底部不被内容顶出。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (step == 0) {
                SandboxProviderOption(
                    label = stringResource(R.string.workspace_sandbox_provider_self_hosted),
                    selected = provider == SandboxProviderType.SELF_HOSTED,
                    onClick = { provider = SandboxProviderType.SELF_HOSTED },
                )
                SandboxProviderOption(
                    label = stringResource(R.string.workspace_sandbox_provider_e2b),
                    selected = provider == SandboxProviderType.E2B,
                    onClick = { provider = SandboxProviderType.E2B },
                )
                SandboxProviderOption(
                    label = stringResource(R.string.workspace_sandbox_provider_qwen),
                    selected = provider == SandboxProviderType.QWEN,
                    onClick = { provider = SandboxProviderType.QWEN },
                )
                SandboxProviderOption(
                    label = stringResource(R.string.workspace_sandbox_provider_custom),
                    selected = provider == SandboxProviderType.CUSTOM,
                    onClick = { provider = SandboxProviderType.CUSTOM },
                )
                Text(
                    text = stringResource(
                        if (provider == SandboxProviderType.SELF_HOSTED) {
                            R.string.workspace_sandbox_boundary
                        } else {
                            R.string.workspace_sandbox_cloud_boundary
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                }
                if (step == 1) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_page_name)) },
                    isError = isDuplicate,
                    supportingText = if (isDuplicate) {
                        { Text(stringResource(R.string.workspace_page_name_duplicate)) }
                    } else {
                        null
                    },
                    singleLine = true,
                )
                if (provider == SandboxProviderType.SELF_HOSTED) {
                    if (sshWorkspaces.isEmpty()) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_no_host),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_host_label),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        sshWorkspaces.forEach { host ->
                            SandboxProviderOption(
                                label = host.name,
                                selected = selectedHostId == host.id,
                                onClick = { sourceId = host.id },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = idleMinutes,
                        onValueChange = { idleMinutes = it.filter { ch -> ch.isDigit() } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_sandbox_idle_label)) },
                        singleLine = true,
                    )
                    SandboxSwitchRow(
                        label = stringResource(R.string.workspace_sandbox_public_traffic),
                        description = stringResource(
                            R.string.workspace_sandbox_public_traffic_hot_desc,
                        ),
                        checked = allowPublicTraffic,
                        onCheckedChange = { allowPublicTraffic = it },
                    )
                    OutlinedTextField(
                        value = publicHostBase,
                        onValueChange = { publicHostBase = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                stringResource(
                                    R.string.workspace_sandbox_public_host_base_label,
                                ),
                            )
                        },
                        supportingText = {
                            Text(
                                stringResource(
                                    R.string.workspace_sandbox_public_host_base_hint,
                                ),
                            )
                        },
                        singleLine = true,
                    )
                } else {
                    if (provider == SandboxProviderType.QWEN) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_qwen_template_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = template,
                        onValueChange = { template = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_sandbox_template_label)) },
                        supportingText = {
                            Text(stringResource(R.string.workspace_sandbox_template_optional_hint))
                        },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = endpoint,
                        onValueChange = { endpoint = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_sandbox_endpoint_label)) },
                        isError = endpointError != null,
                        supportingText = {
                            Text(
                                endpointError
                                    ?: stringResource(R.string.workspace_sandbox_endpoint_hint),
                            )
                        },
                        singleLine = true,
                    )
                    Text(
                        text = stringResource(R.string.workspace_sandbox_api_key_label),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    if (credentialNames.isEmpty()) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_api_key_empty),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        credentialNames.forEach { credentialName ->
                            SandboxProviderOption(
                                label = credentialName,
                                selected = selectedKeyName == credentialName,
                                onClick = { apiKeyName = credentialName },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = idleMinutes,
                        onValueChange = { idleMinutes = it.filter { ch -> ch.isDigit() } },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_sandbox_idle_label)) },
                        singleLine = true,
                    )
                    SandboxSwitchRow(
                        label = stringResource(R.string.workspace_sandbox_public_traffic),
                        description = stringResource(
                            R.string.workspace_sandbox_public_traffic_desc,
                        ),
                        checked = allowPublicTraffic,
                        onCheckedChange = { allowPublicTraffic = it },
                    )
                    SandboxSwitchRow(
                        label = stringResource(R.string.workspace_sandbox_credential_injection),
                        description = stringResource(
                            R.string.workspace_sandbox_credential_injection_desc,
                        ),
                        checked = credentialInjection,
                        onCheckedChange = { credentialInjection = it },
                    )
                }
                }
                if (step == 2) {
                    Text(
                        text = stringResource(
                            R.string.workspace_sandbox_summary,
                            trimmedName,
                            provider.name,
                            idleMinutes,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(
                            if (provider == SandboxProviderType.SELF_HOSTED) {
                                R.string.workspace_sandbox_boundary
                            } else {
                                R.string.workspace_sandbox_cloud_boundary
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (allowPublicTraffic) {
                        Text(
                            text = stringResource(
                                R.string.workspace_sandbox_public_traffic_on,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (step < 2) {
                        step += 1
                        return@TextButton
                    }
                    when (provider) {
                        SandboxProviderType.SELF_HOSTED ->
                            selectedHostId?.let { hostId ->
                                onConfirmSelfHosted(
                                    trimmedName,
                                    hostId,
                                    SandboxConfig(
                                        providerType = SandboxProviderType.SELF_HOSTED,
                                        idleTimeoutSeconds = idleSeconds.coerceAtLeast(0),
                                        allowPublicTraffic = allowPublicTraffic,
                                        publicHostBase = publicHostBase.trim()
                                            .takeIf { it.isNotEmpty() },
                                    ),
                                )
                            }

                        else -> selectedKeyName?.let { keyName ->
                            onConfirmCloud(
                                trimmedName,
                                SandboxConfig(
                                    providerType = provider,
                                    endpoint = endpoint.trim().ifBlank { null },
                                    template = template.trim().ifBlank { null },
                                    idleTimeoutSeconds = idleSeconds.coerceAtLeast(0),
                                    allowPublicTraffic = allowPublicTraffic,
                                    apiKeyRef = "$$" + keyName,
                                    credentialInjectionAllowed = credentialInjection,
                                ),
                            )
                        }
                    }
                },
                enabled = if (step == 0) true else canConfirm,
            ) {
                Text(
                    stringResource(
                        if (step < 2) {
                            R.string.workspace_sandbox_next
                        } else {
                            R.string.workspace_sandbox_create_confirm
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = { if (step > 0) step -= 1 else onDismiss() },
            ) {
                Text(
                    stringResource(
                        if (step > 0) {
                            R.string.workspace_sandbox_back
                        } else {
                            R.string.common_cancel
                        },
                    ),
                )
            }
        },
    )
}

@Composable
private fun SandboxProviderOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun SandboxSwitchRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
