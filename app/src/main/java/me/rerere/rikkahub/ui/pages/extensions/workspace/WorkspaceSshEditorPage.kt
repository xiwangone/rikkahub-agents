package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.SelectTextField
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.ui.components.vault.SecretRefFieldState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.workspace.ssh.MAX_FALLBACK_ADDRESSES
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.parseFallbackAddressText
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

/**
 * 新建 / 编辑 SSH 工作区。凭证位填**凭证库条目引用**（`$$NAME` 或从选择器挑一条）
 * 或一次性明文（与库里已有条目同名的裸名按引用算），明文不落这张表、也不落库；
 * 首次连接确认主机密钥指纹，指纹变了会拒绝并要求重新确认。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceSshEditorPage(id: String? = null) {
    val navController = LocalNavController.current
    val vm: WorkspaceSshEditorVM = koinViewModel(parameters = { parametersOf(id) })
    val state by vm.state.collectAsStateWithLifecycle()
    val draft = state.draft
    // 凭据字段打字只改本地草稿、失焦才写回：保存/测连前先同步提交全部草稿，
    // 否则直接点保存时读到的仍是旧值（口令静默丢失）。
    val secretState = remember { SecretRefFieldState() }
    val sshHostRepository: SshHostRepository = koinInject()
    var showImport by remember { mutableStateOf(false) }
    var importHosts by remember { mutableStateOf<List<SshHostEntity>>(emptyList()) }
    LaunchedEffect(showImport) {
        if (showImport) {
            importHosts = runCatching { sshHostRepository.getAll() }.getOrDefault(emptyList())
        }
    }

    /**
     * 从已保存的 SSH 主机带入连接参数。
     * 只搬凭证库引用（`$$名`）：工作区不存明文，明文密码/私钥需要用户导入后重新选凭证。
     */
    fun importFromHost(h: SshHostEntity) {
        vm.setHost(h.host)
        vm.setPort(h.port.toString())
        vm.setUsername(h.user)
        vm.updateDropProbe { it.copy(platform = SshPlatform.fromPreference(h.platform)) }
        vm.setJumpHost(h.jumpHost.orEmpty())
        // 备用地址一起带入：同一台机器、同一套凭据，只换条路拨号。
        // 备用地址文本行没有专用 setter：改地址影响连接，走 updateDropProbe 作废已有探测。
        vm.updateDropProbe { draft ->
            draft.copy(fallbackAddressTexts = h.fallbackAddresses().map { a -> a.displayAddress(h.port) })
        }
        val keyRef =
            h.vaultCredentialRef?.trim()?.takeIf { it.isNotBlank() }
                ?: h.privateKey?.trim()?.takeIf { it.startsWith("\$\$") }?.removePrefix("\$\$")?.trim()
        if (!keyRef.isNullOrBlank()) {
            vm.setAuthType(SshAuthType.PRIVATE_KEY)
            vm.setPrivateKeyRef("\$\$" + keyRef)
            vm.setPassphraseRef(h.passphrase?.trim().orEmpty())
        } else {
            vm.setAuthType(SshAuthType.PASSWORD)
            val pw = h.password?.trim().orEmpty()
            vm.setPasswordRef(if (pw.startsWith("\$\$")) pw else "")
        }
        showImport = false
    }
    val clipboard = LocalClipboardManager.current
    var showSaveAnyway by remember { mutableStateOf(false) }
    val nameDuplicate = draft.name.isNotBlank() && draft.name.trim() in state.knownNames
    val blockers = vm.submitBlockers()
    val canSubmit = blockers.isEmpty()

    LaunchedEffect(state.saved) {
        if (state.saved) {
            vm.acknowledgeSaved()
            navController.popBackStack()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (vm.isNew) R.string.workspace_ssh_editor_title_create
                            else R.string.workspace_ssh_editor_title_edit,
                        ),
                    )
                },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_ssh_editor_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { showImport = true },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(HugeIcons.FileImport, contentDescription = null)
                Text(
                    stringResource(R.string.workspace_ssh_import_from_host),
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
            OutlinedTextField(
                value = draft.name,
                onValueChange = vm::setName,
                label = { Text(stringResource(R.string.workspace_page_name)) },
                singleLine = true,
                enabled = !state.busy,
                isError = nameDuplicate || WorkspaceSshEditorVM.SubmitBlocker.NAME_BLANK in blockers,
                supportingText = {
                    if (nameDuplicate) {
                        Text(stringResource(R.string.workspace_page_name_duplicate))
                    } else if (WorkspaceSshEditorVM.SubmitBlocker.NAME_BLANK in blockers) {
                        Text(stringResource(R.string.workspace_ssh_name_required))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.host,
                onValueChange = vm::setHost,
                label = { Text(stringResource(R.string.workspace_ssh_host)) },
                placeholder = { Text(stringResource(R.string.workspace_ssh_host_placeholder)) },
                singleLine = true,
                enabled = !state.busy,
                isError = WorkspaceSshEditorVM.SubmitBlocker.HOST_BLANK in blockers,
                supportingText = {
                    if (WorkspaceSshEditorVM.SubmitBlocker.HOST_BLANK in blockers) {
                        Text(stringResource(R.string.workspace_ssh_host_required))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.portInput,
                    onValueChange = vm::setPort,
                    label = { Text(stringResource(R.string.workspace_ssh_port)) },
                    singleLine = true,
                    enabled = !state.busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = WorkspaceSshEditorVM.SubmitBlocker.PORT_INVALID in blockers,
                    supportingText = {
                        if (WorkspaceSshEditorVM.SubmitBlocker.PORT_INVALID in blockers) {
                            Text(stringResource(R.string.workspace_ssh_port_invalid))
                        }
                    },
                    modifier = Modifier.weight(0.3f),
                )
                OutlinedTextField(
                    value = draft.username,
                    onValueChange = vm::setUsername,
                    label = { Text(stringResource(R.string.workspace_ssh_username)) },
                    singleLine = true,
                    enabled = !state.busy,
                    isError = WorkspaceSshEditorVM.SubmitBlocker.USERNAME_BLANK in blockers,
                    supportingText = {
                        if (WorkspaceSshEditorVM.SubmitBlocker.USERNAME_BLANK in blockers) {
                            Text(stringResource(R.string.workspace_ssh_username_required))
                        }
                    },
                    modifier = Modifier.weight(0.7f),
                )
            }
            // 备用地址：主地址不通时按顺序逐个试（同一台机器、同一套凭据，只换条路拨号）。
            // 端口缺省取主端口；支持 IPv6（`[ipv6]` / `[ipv6]:port` / 裸 IPv6 字面量）。
            Text(
                text = stringResource(R.string.setting_ssh_host_fallback_addresses),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.setting_ssh_host_fallback_addresses_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            draft.fallbackAddressTexts.forEachIndexed { index, text ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { newValue ->
                            vm.updateDropProbe { draft ->
                                draft.copy(
                                    fallbackAddressTexts = draft.fallbackAddressTexts.toMutableList().also { it[index] = newValue },
                                )
                            }
                        },
                        label = { Text(stringResource(R.string.setting_ssh_host_fallback_address)) },
                        singleLine = true,
                        enabled = !state.busy,
                        isError = text.isNotBlank() && parseFallbackAddressText(text) == null,
                        supportingText = {
                            if (text.isNotBlank() && parseFallbackAddressText(text) == null) {
                                Text(stringResource(R.string.setting_ssh_host_fallback_address_invalid))
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            vm.updateDropProbe { draft ->
                                draft.copy(
                                    fallbackAddressTexts = draft.fallbackAddressTexts.toMutableList().also {
                                        if (index > 0) {
                                            val prev = it[index - 1]
                                            it[index - 1] = it[index]
                                            it[index] = prev
                                        }
                                    },
                                )
                            }
                        },
                        enabled = !state.busy && index > 0,
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowUp01,
                            contentDescription = stringResource(R.string.setting_ssh_host_fallback_address_move_up),
                        )
                    }
                    IconButton(
                        onClick = {
                            vm.updateDropProbe { draft ->
                                draft.copy(
                                    fallbackAddressTexts = draft.fallbackAddressTexts.toMutableList().also {
                                        if (index < it.size - 1) {
                                            val next = it[index + 1]
                                            it[index + 1] = it[index]
                                            it[index] = next
                                        }
                                    },
                                )
                            }
                        },
                        enabled = !state.busy && index < draft.fallbackAddressTexts.size - 1,
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowDown01,
                            contentDescription = stringResource(R.string.setting_ssh_host_fallback_address_move_down),
                        )
                    }
                    IconButton(
                        onClick = {
                            vm.updateDropProbe { draft ->
                                draft.copy(
                                    fallbackAddressTexts = draft.fallbackAddressTexts.toMutableList().also { it.removeAt(index) },
                                )
                            }
                        },
                        enabled = !state.busy,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = stringResource(R.string.common_delete),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            if (draft.fallbackAddressTexts.size < MAX_FALLBACK_ADDRESSES) {
                OutlinedButton(
                    onClick = { vm.updateDropProbe { draft -> draft.copy(fallbackAddressTexts = draft.fallbackAddressTexts + "") } },
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(HugeIcons.Add01, contentDescription = null)
                    Text(
                        stringResource(R.string.setting_ssh_host_fallback_address_add),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.setting_ssh_host_fallback_address_max, MAX_FALLBACK_ADDRESSES),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                // 目标主机只提供口令/私钥两项：NONE 是跳板解析在运行时推导的，不进编辑页。
                listOf(
                    SshAuthType.PASSWORD to R.string.workspace_ssh_auth_password,
                    SshAuthType.PRIVATE_KEY to R.string.workspace_ssh_auth_private_key,
                ).forEachIndexed { index, (type, labelRes) ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                        selected = draft.authType == type,
                        enabled = !state.busy,
                        onClick = { vm.setAuthType(type) },
                    ) {
                        Text(
                            stringResource(labelRes),
                        )
                    }
                }
            }
            val credentialDesc = stringResource(R.string.workspace_ssh_credential_desc)
            when (draft.authType) {
                SshAuthType.PASSWORD -> SecretRefField(
                    value = draft.passwordRef,
                    onValueChange = vm::setPasswordRef,
                    label = stringResource(R.string.workspace_ssh_password_ref),
                    description = credentialDesc,
                    nameHint = "SSH_PASSWORD",
                    typeHint = CredentialType.BASIC_AUTH,
                    singleLine = true,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                    state = secretState,
                )

                SshAuthType.PRIVATE_KEY -> {
                    SecretRefField(
                        value = draft.privateKeyRef,
                        onValueChange = vm::setPrivateKeyRef,
                        label = stringResource(R.string.workspace_ssh_private_key_ref),
                        description = credentialDesc,
                        nameHint = "SSH_KEY",
                        typeHint = CredentialType.SSH_KEY,
                        singleLine = false,
                        maxLines = 3,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                        state = secretState,
                    )
                    SecretRefField(
                        value = draft.passphraseRef,
                        onValueChange = vm::setPassphraseRef,
                        label = stringResource(R.string.workspace_ssh_passphrase_ref),
                        // 留空是“沿用”而不是“清除”：清空后正好在这个位置说明，避免保存后又变回原引用的困惑
                        description = if (draft.passphraseRef.isBlank()) {
                            credentialDesc + "\n" + stringResource(R.string.workspace_ssh_passphrase_keep_hint)
                        } else {
                            credentialDesc
                        },
                        nameHint = "SSH_PASSPHRASE",
                        typeHint = CredentialType.BASIC_AUTH,
                        singleLine = true,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                        state = secretState,
                    )
                }

                // NONE 不进编辑页，此分支只为穷举。
                SshAuthType.NONE -> Unit
            }
            if (WorkspaceSshEditorVM.SubmitBlocker.CREDENTIAL_MISSING in blockers) {
                Text(
                    text = stringResource(R.string.workspace_ssh_credential_required),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            OutlinedTextField(
                value = draft.remoteDir,
                onValueChange = vm::setRemoteDir,
                label = { Text(stringResource(R.string.workspace_ssh_remote_dir)) },
                singleLine = true,
                enabled = !state.busy,
                supportingText = { Text(stringResource(R.string.workspace_ssh_remote_dir_desc)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = stringResource(R.string.setting_ssh_platform_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SshPlatform.entries.forEachIndexed { index, platformOption ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = SshPlatform.entries.size),
                        selected = draft.platform == platformOption,
                        enabled = !state.busy,
                        onClick = { vm.updateDropProbe { it.copy(platform = platformOption) } },
                    ) {
                        Text(stringResource(workspaceSshPlatformLabelRes(platformOption)))
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SelectionContainer(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = draft.hostKey?.let { key ->
                            stringResource(R.string.workspace_ssh_host_key_trusted, key.type, key.fingerprint)
                        } ?: stringResource(R.string.workspace_ssh_host_key_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (draft.hostKey == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
                val trustedKey = draft.hostKey
                if (trustedKey != null) {
                    IconButton(
                        onClick = {
                            clipboard.setText(AnnotatedString("${trustedKey.type} ${trustedKey.fingerprint}"))
                        },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Copy01,
                            contentDescription = stringResource(R.string.workspace_ssh_host_key_copy),
                        )
                    }
                    // 换机/重装后想重新确认指纹：直接清掉已信任的那条
                    IconButton(onClick = vm::clearHostKey) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.workspace_ssh_host_key_clear),
                        )
                    }
                }
            }

            // 跳板机按名引用已保存主机：下拉选已保存的，也可手动输名。
            // 选/改名都会清掉已信任的跳板机密钥，下次探测时重新确认。
            SelectTextField(
                value = draft.jumpHost,
                options = state.savedHosts,
                onOptionSelected = { host -> vm.setJumpHost(host.name) },
                onValueChange = vm::setJumpHost,
                label = { Text(stringResource(R.string.workspace_ssh_jump_host)) },
                optionToString = { "${it.name} (${it.user}@${it.host})" },
                singleLine = true,
                enabled = !state.busy,
                supportingText = { Text(stringResource(R.string.workspace_ssh_jump_host_desc)) },
                modifier = Modifier.fillMaxWidth(),
            )
            if (draft.jumpHost.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SelectionContainer(modifier = Modifier.weight(1f, fill = false)) {
                        Text(
                            text = draft.jumpHostKey?.let { key ->
                                stringResource(R.string.workspace_ssh_jump_host_key_trusted, key.type, key.fingerprint)
                            } ?: stringResource(R.string.workspace_ssh_jump_host_key_missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (draft.jumpHostKey == null) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                    val trustedJumpKey = draft.jumpHostKey
                    if (trustedJumpKey != null) {
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString("${trustedJumpKey.type} ${trustedJumpKey.fingerprint}"))
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Copy01,
                                contentDescription = stringResource(R.string.workspace_ssh_host_key_copy),
                            )
                        }
                    }
                }
            }

            state.probeResult?.let { result ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.workspace_ssh_probe_success, result.shell, result.homeDir),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (!result.remoteDirExists) {
                            Text(
                                text = stringResource(R.string.workspace_ssh_probe_remote_dir_missing),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            state.probeError?.let { error ->
                val reason = when (error.kind) {
                    WorkspaceSshEditorVM.ProbeFailure.Kind.AUTH ->
                        stringResource(R.string.workspace_ssh_probe_reason_auth_failed)

                    WorkspaceSshEditorVM.ProbeFailure.Kind.REFUSED ->
                        stringResource(R.string.workspace_ssh_probe_reason_refused)

                    WorkspaceSshEditorVM.ProbeFailure.Kind.TIMEOUT ->
                        stringResource(R.string.workspace_ssh_probe_reason_timeout)

                    WorkspaceSshEditorVM.ProbeFailure.Kind.UNREACHABLE ->
                        stringResource(R.string.workspace_ssh_probe_reason_unreachable)

                    WorkspaceSshEditorVM.ProbeFailure.Kind.EXTRA_VERIFICATION ->
                        stringResource(R.string.workspace_ssh_probe_reason_extra_verification)

                    WorkspaceSshEditorVM.ProbeFailure.Kind.UNKNOWN -> null
                }
                val display = when {
                    reason == null -> error.detail
                    error.detail.isBlank() -> reason
                    else -> "$reason (${error.detail})"
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.workspace_ssh_probe_failed, display),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    // 测连失败后的直接保存入口：用实心主按钮，别只藏在报错文字下面当次要按钮。
                    Button(onClick = { showSaveAnyway = true }) {
                        Text(stringResource(R.string.workspace_ssh_save_anyway))
                    }
                }
            }

            state.saveError?.let { error ->
                Text(
                    text = stringResource(R.string.workspace_ssh_save_failed, error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        secretState.commitAll()
                        vm.testConnection()
                    },
                    enabled = canSubmit && !state.busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(
                            if (state.busy) R.string.workspace_ssh_connecting else R.string.workspace_ssh_test,
                        ),
                    )
                }
                Button(
                    onClick = {
                        secretState.commitAll()
                        vm.save()
                    },
                    enabled = canSubmit && !state.busy,
                    modifier = Modifier.weight(1f),
                ) {
                    // 测连失败后底部保存不再重测、直接保存，文案同步改成“仍然保存”，
                    // 否则用户会以为点它还要再测一次。
                    Text(
                        stringResource(
                            if (state.probeError != null) {
                                R.string.workspace_ssh_save_anyway
                            } else {
                                R.string.common_save
                            },
                        ),
                    )
                }
            }
        }
    }

    state.pendingHostKey?.let { pending ->
        HostKeyConfirmDialog(
            address = if (pending.jumpHost) draft.jumpHost.trim() else "${draft.username}@${draft.host}:${state.portInput}",
            actual = pending.actual,
            expected = pending.expected,
            onConfirm = vm::confirmHostKey,
            onDismiss = vm::dismissHostKey,
        )
    }

    if (showSaveAnyway) {
        AlertDialog(
            onDismissRequest = { showSaveAnyway = false },
            title = { Text(stringResource(R.string.workspace_ssh_save_anyway_title)) },
            text = { Text(stringResource(R.string.workspace_ssh_save_anyway_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    showSaveAnyway = false
                    secretState.commitAll()
                    vm.saveAnyway()
                }) { Text(stringResource(R.string.common_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showSaveAnyway = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (showImport) {
        AlertDialog(
            onDismissRequest = { showImport = false },
            title = { Text(stringResource(R.string.workspace_ssh_import_pick_title)) },
            text = {
                if (importHosts.isEmpty()) {
                    Text(stringResource(R.string.workspace_ssh_import_no_hosts))
                } else {
                    Column(
                        modifier =
                            Modifier
                                .heightIn(max = 320.dp)
                                .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        importHosts.forEach { h ->
                            Surface(
                                modifier = Modifier.fillMaxWidth().clickable { importFromHost(h) },
                                shape = MaterialTheme.shapes.small,
                                color = CustomColors.cardColors.containerColor,
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    Text(h.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "${h.user}@${h.host}:${h.port}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showImport = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/** 平台枚举到界面文案的映射（与 SSH 主机编辑器同款）。 */
private fun workspaceSshPlatformLabelRes(platform: SshPlatform): Int =
    when (platform) {
        SshPlatform.AUTO -> R.string.setting_ssh_platform_auto
        SshPlatform.LINUX -> R.string.setting_ssh_platform_linux
        SshPlatform.WINDOWS -> R.string.setting_ssh_platform_windows
    }
