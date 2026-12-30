package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Key01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SshHostProbeMode
import me.rerere.rikkahub.data.datastore.SshHostSort
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.data.vault.decryptValue
import me.rerere.rikkahub.ui.components.setting.SshKeyPairDialog
import me.rerere.rikkahub.ui.components.ui.SelectTextField
import me.rerere.rikkahub.ui.components.setting.sshKeyChoiceAvailability
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.ui.components.vault.SecretRefFieldState
import me.rerere.rikkahub.ui.components.vault.VaultCredentialPickerDialog
import me.rerere.workspace.ssh.MAX_FALLBACK_ADDRESSES
import me.rerere.workspace.ssh.encodeFallbackAddresses
import me.rerere.workspace.ssh.parseFallbackAddressLines
import me.rerere.workspace.ssh.parseFallbackAddressText
import me.rerere.rikkahub.ui.theme.UiSpacing

@Composable
internal fun SshHostEditDialog(
    initial: SshHostEntity?,
    vaultRepo: me.rerere.rikkahub.data.vault.CredentialVaultRepository,
    /** 已保存主机列表：跳板机下拉用（与 SSH 工作区编辑页同一个交互） */
    savedHosts: List<SshHostEntity> = emptyList(),
    onDismiss: () -> Unit,
    /**
     * 已保存主机：跳终端页。部署公钥只在终端页做（连上去后直接写当前会话），
     * 避免面板另开连接 + 选凭证那条容易自锁的路。
     */
    onOpenTerminal: ((String) -> Unit)? = null,
    onSave: (SshHostEntity) -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    // 自定义显示标题：列表与终端页都显示它；为空时回落显示主机名（name 是查找键，
    // 标题与键分开才敢随便改）。
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var port by remember { mutableStateOf((initial?.port ?: 22).toString()) }
    // 备用地址：每行一个文本输入（`host` / `host:port` / `[ipv6]` / `[ipv6]:port` /
    // 裸 IPv6）。保存时整表校验、去重、截到上限；非法非空行保留并阻止保存。
    var fallbackTexts by remember {
        mutableStateOf(
            initial?.fallbackAddresses().orEmpty()
                .map { it.displayAddress(initial?.port ?: 22) },
        )
    }
    var user by remember { mutableStateOf(initial?.user ?: "") }
    var password by remember { mutableStateOf(initial?.password ?: "") }
    var privateKey by remember {
        mutableStateOf(
            initial?.privateKey?.takeIf { it.isNotBlank() }
                ?: initial?.vaultCredentialRef?.takeIf { it.isNotBlank() }?.let { "\$\$$it" }
                ?: "",
        )
    }
    var passphrase by remember { mutableStateOf(initial?.passphrase ?: "") }
    var vaultCredentialRef by remember {
        mutableStateOf(
            if (initial?.privateKey.isNullOrBlank()) null else initial?.vaultCredentialRef,
        )
    }
    var certificate by remember {
        mutableStateOf(
            initial?.certificate?.takeIf { it.isNotBlank() }
                ?: initial?.vaultCertificateRef?.takeIf { it.isNotBlank() }?.let { "\$\$$it" }
                ?: "",
        )
    }
    var vaultCertificateRef by remember {
        mutableStateOf(
            if (initial?.certificate.isNullOrBlank()) null else initial?.vaultCertificateRef,
        )
    }
    var proxyCommand by remember { mutableStateOf(initial?.proxyCommand ?: "") }
    var jumpHost by remember { mutableStateOf(initial?.jumpHost ?: "") }
    var showCertVaultPicker by remember { mutableStateOf(false) }
    var templateRef by remember { mutableStateOf(initial?.templateRef) }
    var platform by remember { mutableStateOf(SshPlatform.fromPreference(initial?.platform)) }
    var allowHostKeyRotation by remember { mutableStateOf(initial?.allowHostKeyRotation ?: false) }
    var vaultEntries by remember { mutableStateOf<List<me.rerere.rikkahub.data.db.entity.VaultCredentialEntity>>(emptyList()) }
    var showVaultPicker by remember { mutableStateOf(false) }
    var showKeyGen by remember { mutableStateOf(false) }
    var showTemplatePicker by remember { mutableStateOf(false) }
    var validationAttempted by remember { mutableStateOf(false) }
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    val templateApplyFailedFormat = stringResource(R.string.setting_ssh_template_apply_failed)
    val templateDecryptFailedText = stringResource(R.string.setting_ssh_template_decrypt_failed)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val appContext = androidx.compose.ui.platform.LocalContext.current
    // 凭据字段打字只改本地草稿、失焦才写回：确认前先同步提交全部草稿，
    // 否则直接点确认时读到的仍是旧值（口令静默丢失）。
    val secretState = remember { SecretRefFieldState() }

    /** 表单参数 → 临时实体：部署公钥 / 关密码都能在“保存前”直接连，不必先存一遍主机。 */
    fun currentFormHost(): SshHostEntity? {
        val hostV = host.trim()
        val userV = user.trim()
        val fallbackAddresses = parseFallbackAddressLines(fallbackTexts) ?: return null
        val portV = port.toIntOrNull() ?: return null
        if (hostV.isBlank() || userV.isBlank()) return null
        return SshHostEntity(
            // 编辑已有主机时带回稳定 id，保存按 id 对齐同一行；新建走默认值生成。
            id = initial?.id ?: java.util.UUID.randomUUID().toString(),
            name = name.trim().ifBlank { hostV },
            host = hostV,
            port = portV,
            user = userV,
            password = password.ifBlank { null },
            privateKey = privateKey.ifBlank { null },
            passphrase = passphrase.ifBlank { null },
            vaultCredentialRef = vaultCredentialRef,
            certificate = certificate.ifBlank { null },
            vaultCertificateRef = vaultCertificateRef,
            proxyCommand = proxyCommand.ifBlank { null },
            templateRef = templateRef,
            jumpHost = jumpHost.ifBlank { null },
            platform = platform.preferenceName,
            allowHostKeyRotation = allowHostKeyRotation,
            title = title.trim().ifBlank { null },
            fallbackAddressesJson = encodeFallbackAddresses(fallbackAddresses),
            createdAtMs = initial?.createdAtMs ?: System.currentTimeMillis(),
        )
    }

    val nameInvalid = validationAttempted && name.trim().isBlank()
    // 改名撞上另一台已保存主机的名字时不让保存：name 有唯一索引，撞名保存会被拒绝，
    // 先在界面上拦住给明确提示。
    val nameTaken = name.trim().isNotEmpty() &&
        name.trim() != (initial?.name ?: "") &&
        savedHosts.any { it.name == name.trim() }
    val nameConflict = validationAttempted && nameTaken
    val hostInvalid = validationAttempted && host.trim().isBlank()
    val portValue = port.toIntOrNull()
    val portInvalid = validationAttempted && (portValue == null || portValue !in 1..65535)
    val userInvalid = validationAttempted && user.trim().isBlank()
    LaunchedEffect(Unit) { vaultEntries = vaultRepo.getAll() }
    val serverTemplates = vaultEntries.filter { it.grp == "server" }
    val keyCandidates = vaultEntries.filter { it.grp == "SSH" }
    val keyChoice = sshKeyChoiceAvailability(serverTemplates.isNotEmpty(), keyCandidates.isNotEmpty())

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (initial == null) R.string.setting_ssh_host_add else R.string.setting_ssh_host_edit)) },
        text = {
            ScrollableDialogContent(
                verticalArrangement = Arrangement.spacedBy(UiSpacing.inline),
            ) {
                if (initial != null && onOpenTerminal != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_ssh_deploy_hint_in_terminal),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                onOpenTerminal.invoke(initial.name)
                                onDismiss()
                            },
                        ) {
                            Text(stringResource(R.string.setting_ssh_host_connect))
                        }
                    }
                }
                SettingTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.setting_ssh_host_name)) },
                    singleLine = true,
                    isError = nameInvalid || nameConflict,
                    supportingText = {
                        if (nameInvalid) Text(stringResource(R.string.setting_ssh_host_name_required))
                        else if (nameConflict) Text(stringResource(R.string.setting_ssh_host_name_exists))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.setting_ssh_host_title)) },
                    singleLine = true,
                    supportingText = {
                        Text(stringResource(R.string.setting_ssh_host_title_hint))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                ) {
                    SettingTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text(stringResource(R.string.setting_ssh_host_addr)) },
                        singleLine = true,
                        isError = hostInvalid,
                        supportingText = {
                            if (hostInvalid) Text(stringResource(R.string.setting_ssh_host_addr_required))
                        },
                        modifier = Modifier.weight(0.60f),
                    )
                    SettingTextField(
                        value = port,
                        onValueChange = { port = it.filter { ch -> ch.isDigit() } },
                        label = { Text(stringResource(R.string.setting_ssh_host_port)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        isError = portInvalid,
                        supportingText = {
                            if (portInvalid) Text(stringResource(R.string.setting_ssh_host_port_invalid))
                        },
                        modifier = Modifier.weight(0.40f),
                    )
                }
                SettingTextField(
                    value = user,
                    onValueChange = { user = it },
                    label = { Text(stringResource(R.string.setting_ssh_host_user)) },
                    singleLine = true,
                    isError = userInvalid,
                    supportingText = {
                        if (userInvalid) Text(stringResource(R.string.setting_ssh_host_user_required))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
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
                fallbackTexts.forEachIndexed { index, text ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SettingTextField(
                            value = text,
                            onValueChange = { newValue ->
                                fallbackTexts = fallbackTexts.toMutableList().also { it[index] = newValue }
                            },
                            label = { Text(stringResource(R.string.setting_ssh_host_fallback_address)) },
                            singleLine = true,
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
                                fallbackTexts = fallbackTexts.toMutableList().also {
                                    if (index > 0) {
                                        val prev = it[index - 1]
                                        it[index - 1] = it[index]
                                        it[index] = prev
                                    }
                                }
                            },
                            enabled = index > 0,
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowUp01,
                                contentDescription = stringResource(R.string.setting_ssh_host_fallback_address_move_up),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                fallbackTexts = fallbackTexts.toMutableList().also {
                                    if (index < it.size - 1) {
                                        val next = it[index + 1]
                                        it[index + 1] = it[index]
                                        it[index] = next
                                    }
                                }
                            },
                            enabled = index < fallbackTexts.size - 1,
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowDown01,
                                contentDescription = stringResource(R.string.setting_ssh_host_fallback_address_move_down),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                fallbackTexts = fallbackTexts.toMutableList().also { it.removeAt(index) }
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Delete01,
                                contentDescription = stringResource(R.string.common_delete),
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                if (fallbackTexts.size < MAX_FALLBACK_ADDRESSES) {
                    OutlinedButton(
                        onClick = { fallbackTexts = fallbackTexts + "" },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Add01,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.setting_ssh_host_fallback_address_add),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.setting_ssh_host_fallback_address_max, MAX_FALLBACK_ADDRESSES),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SecretRefField(
                    value = password,
                    onValueChange = { password = it },
                    label = stringResource(R.string.setting_ssh_host_password),
                    nameHint = "SSH_PASSWORD",
                    typeHint = CredentialType.BASIC_AUTH,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    state = secretState,
                )
                SecretRefField(
                    value = privateKey,
                    onValueChange = { privateKey = it },
                    label = stringResource(R.string.setting_ssh_host_private_key),
                    nameHint = "SSH_KEY",
                    typeHint = CredentialType.SSH_KEY,
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                    state = secretState,
                )
                SecretRefField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = stringResource(R.string.setting_ssh_host_passphrase),
                    nameHint = "SSH_PASSPHRASE",
                    typeHint = CredentialType.BASIC_AUTH,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    state = secretState,
                )
                SecretRefField(
                    value = certificate,
                    onValueChange = { certificate = it },
                    label = stringResource(R.string.setting_ssh_host_certificate),
                    nameHint = "SSH_CERTIFICATE",
                    typeHint = CredentialType.SSH_KEY,
                    singleLine = false,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                    state = secretState,
                )
                OutlinedButton(
                    onClick = { showCertVaultPicker = true },
                    enabled = keyChoice.vaultPickEnabled,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Key01,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.setting_ssh_pick_vault_certificate),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (showCertVaultPicker) {
                    VaultCredentialPickerDialog(
                        entries = keyCandidates,
                        onPick = {
                            certificate = "\$\$${it.name}"
                            vaultCertificateRef = null
                            showCertVaultPicker = false
                        },
                        onDismiss = { showCertVaultPicker = false },
                    )
                }
                vaultCertificateRef?.let { ref ->
                    Text(
                        stringResource(R.string.setting_ssh_vault_certificate_used, ref),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = stringResource(R.string.setting_ssh_host_no_auth_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingTextField(
                    value = proxyCommand,
                    onValueChange = { proxyCommand = it },
                    label = { Text(stringResource(R.string.setting_ssh_host_proxy_command)) },
                    singleLine = true,
                    supportingText = {
                        Text(stringResource(R.string.setting_ssh_host_proxy_command_hint))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                // 跳板机：与 SSH 工作区同一套交互——下拉选已保存主机，也可手写主机名。
                // 自排除用原始名（initial?.name）：按实时输入的 name 过滤时，把 A 改名成 B
                // 的过程中下拉会短暂出现 A（改名前的自己），选上即构成自指。
                SelectTextField(
                    value = jumpHost,
                    options = savedHosts.filter { it.name != (initial?.name ?: "") },
                    onOptionSelected = { entity -> jumpHost = entity.name },
                    onValueChange = { jumpHost = it },
                    label = { Text(stringResource(R.string.workspace_ssh_jump_host)) },
                    optionToString = { "${it.name} (${it.user}@${it.host})" },
                    singleLine = true,
                    supportingText = { Text(stringResource(R.string.workspace_ssh_jump_host_desc)) },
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
                            selected = platform == platformOption,
                            onClick = { platform = platformOption },
                        ) {
                            Text(stringResource(sshPlatformLabelRes(platformOption)))
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.setting_ssh_allow_host_key_rotation),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.setting_ssh_allow_host_key_rotation_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = allowHostKeyRotation,
                        onCheckedChange = { allowHostKeyRotation = it },
                    )
                }

                // “从模板新建”始终显示：空库时置灰并注明原因，否则用户根本不知道有模板功能。
                OutlinedButton(
                    onClick = { showTemplatePicker = true },
                    enabled = keyChoice.templateEnabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.setting_ssh_from_template))
                }
                if (keyChoice.templateHintVisible) {
                    Text(
                        text = stringResource(R.string.setting_ssh_no_saved_template_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showTemplatePicker) {
                        serverTemplates.forEach { tpl ->
                            TextButton(
                                onClick = {
                                    val json = vaultRepo.decryptValue(tpl)
                                    if (json == null) {
                                        toaster.show(
                                            templateApplyFailedFormat.format(templateDecryptFailedText),
                                        )
                                    } else {
                                        runCatching {
                                            val obj = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
                                            host = obj["host"]?.jsonPrimitive?.contentOrNull ?: host
                                            port = (obj["port"]?.jsonPrimitive?.contentOrNull ?: port)
                                            user = obj["user"]?.jsonPrimitive?.contentOrNull ?: user
                                            obj["keyRef"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { keyRef ->
                                                privateKey = "\$\$$keyRef"
                                                vaultCredentialRef = null
                                            }
                                            templateRef = tpl.name
                                        }.onFailure { e ->
                                            toaster.show(
                                                templateApplyFailedFormat.format(
                                                    e.message ?: e.javaClass.simpleName,
                                                ),
                                            )
                                        }
                                    }
                                    showTemplatePicker = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(tpl.name)
                            }
                        }
                    }
                if (templateRef != null) {
                    Text(
                        stringResource(R.string.setting_ssh_template_used, templateRef!!),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                // “新建密钥”始终显示（空库时最需要）；仅“从凭证库选择”在无候选项时置灰。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                ) {
                    OutlinedButton(
                        onClick = { showVaultPicker = true },
                        enabled = keyChoice.vaultPickEnabled,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Key01,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.setting_ssh_pick_vault_key),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = { showKeyGen = true },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Add01,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.vault_new_key),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (keyChoice.vaultHintVisible) {
                    Text(
                        text = stringResource(R.string.setting_ssh_no_saved_key_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showVaultPicker) {
                    VaultCredentialPickerDialog(
                        entries = keyCandidates,
                        onPick = {
                            privateKey = ""
                            vaultCredentialRef = it.name
                            showVaultPicker = false
                        },
                        onDismiss = { showVaultPicker = false },
                    )
                }
                if (showKeyGen) {
                    SshKeyPairDialog(
                        credentialName = "",
                        defaultGroup = "SSH",
                        onDismiss = { showKeyGen = false },
                        onSaved = { savedName ->
                            // 用结构化引用，不把 $$NAME 塞进 PEM 输入框（会按文本折行、易被误改）
                            privateKey = ""
                            vaultCredentialRef = savedName
                            showKeyGen = false
                        },
                    )
                }
                if (vaultCredentialRef != null) {
                    Text(
                        stringResource(R.string.setting_ssh_vault_key_used, vaultCredentialRef!!),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    // 先同步提交凭据草稿再读值：字段失焦回调与点击不在同一帧，
                    // 不提交就直接读，刚输的凭据还是旧值。
                    secretState.commitAll()
                    val nameV = name.trim()
                    val hostV = host.trim()
                    val portV = port.toIntOrNull()
                    val userV = user.trim()
                    val fieldsInvalid = nameV.isBlank() || hostV.isBlank() || userV.isBlank()
                    val portRangeInvalid = portV == null || portV !in 1..65535
                    val fallbackAddresses = parseFallbackAddressLines(fallbackTexts)
                    if (fieldsInvalid || portRangeInvalid) {
                        validationAttempted = true
                        return@TextButton
                    }
                    if (nameTaken || fallbackAddresses == null) {
                        validationAttempted = true
                        return@TextButton
                    }
                    onSave(
                        SshHostEntity(
                            // 编辑已有主机时带回稳定 id，改名也还是同一行；新建走默认值生成。
                            id = initial?.id ?: java.util.UUID.randomUUID().toString(),
                            name = nameV,
                            host = hostV,
                            port = portV,
                            user = userV,
                            password = password.ifBlank { null },
                            privateKey = privateKey.ifBlank { null },
                            passphrase = passphrase.ifBlank { null },
                            vaultCredentialRef = vaultCredentialRef,
                            certificate = certificate.ifBlank { null },
                            vaultCertificateRef = vaultCertificateRef,
                            proxyCommand = proxyCommand.ifBlank { null },
                            templateRef = templateRef,
                            // 编辑保存是整行 upsert：未在界面上编辑的字段必须从原实体带回，
                            // 否则一次保存会把它们悄悄清成 null。
                            fallbackHostsJson = initial?.fallbackHostsJson,
                            jumpHost = jumpHost.ifBlank { null },
                            sshOptions = initial?.sshOptions,
                            platform = platform.preferenceName,
                            allowHostKeyRotation = allowHostKeyRotation,
                            title = title.trim().ifBlank { null },
                            fallbackAddressesJson = encodeFallbackAddresses(fallbackAddresses),
                            lastConnectedAtMs = initial?.lastConnectedAtMs,
                            lastConnectedAddress = initial?.lastConnectedAddress,
                            lastConnectionOk = initial?.lastConnectionOk,
                            createdAtMs = initial?.createdAtMs ?: System.currentTimeMillis(),
                        ),
                    )
                },
            ) { Text(stringResource(R.string.settings_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) }
        },
    )
}

/** 平台枚举到界面文案的映射。 */
internal fun sshPlatformLabelRes(platform: SshPlatform): Int =
    when (platform) {
        SshPlatform.AUTO -> R.string.setting_ssh_platform_auto
        SshPlatform.LINUX -> R.string.setting_ssh_platform_linux
        SshPlatform.WINDOWS -> R.string.setting_ssh_platform_windows
    }

/** 探针触发模式枚举到界面文案的映射。 */
internal fun sshHostProbeModeLabelRes(mode: SshHostProbeMode): Int =
    when (mode) {
        SshHostProbeMode.AUTO -> R.string.setting_ssh_host_probe_auto
        SshHostProbeMode.MANUAL_ONLY -> R.string.setting_ssh_host_probe_manual_only
        SshHostProbeMode.OFF -> R.string.setting_ssh_host_probe_off
    }

/** 列表排序枚举到界面文案的映射。 */
internal fun sshHostSortLabelRes(sort: SshHostSort): Int =
    when (sort) {
        SshHostSort.RECENT -> R.string.setting_ssh_host_sort_recent
        SshHostSort.NAME -> R.string.setting_ssh_host_sort_name
        SshHostSort.CREATED -> R.string.setting_ssh_host_sort_created
    }
