package me.rerere.rikkahub.ui.components.vault

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.VisualTransformation
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultProviderKeyRefs
import me.rerere.rikkahub.data.vault.VaultReferenceSync
import me.rerere.rikkahub.ui.components.setting.bringIntoViewOnFocus
import me.rerere.rikkahub.ui.pages.setting.CredentialEditorDialog
import me.rerere.rikkahub.ui.pages.setting.EditorMode
import kotlinx.serialization.SerializationException
import org.koin.compose.koinInject
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** 引用前缀：与运行时解析层（provider 密钥解析）保持一致。 */
private const val REF_PREFIX = "\$\$"

private const val TAG = "SecretRefField"

/**
 * 改名同步中途失败时的回滚：renameEverywhere 不是原子的，settings 可能已经改成新名。
 * 先把引用改回旧名（新名 → 旧名），成功了才删新条目；改回失败就保留新条目，避免已改的引用悬空。
 * 返回是否删掉了新条目。
 */
internal suspend fun rollbackPartialRename(
    revertReferences: suspend () -> Unit,
    deleteNewEntry: suspend () -> Unit,
): Boolean {
    try {
        revertReferences()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        // DataStore 读写失败：引用可能已部分改名，保留新条目避免悬空。
        AppLog.w(TAG, "rollbackPartialRename: revert references failed, keeping new entry", e)
        return false
    } catch (e: SQLiteException) {
        // Room 读写失败：同上。
        AppLog.w(TAG, "rollbackPartialRename: revert references failed, keeping new entry", e)
        return false
    } catch (e: IllegalStateException) {
        // DataStore/Room 未就绪或已关闭：同上。
        AppLog.w(TAG, "rollbackPartialRename: revert references failed, keeping new entry", e)
        return false
    } catch (e: GeneralSecurityException) {
        // Keystore 失败（锁住/损坏）：同上，保留新条目避免悬空。
        AppLog.w(TAG, "rollbackPartialRename: revert references failed, keeping new entry", e)
        return false
    } catch (e: ProviderException) {
        // Keystore 提供方失败：同上。
        AppLog.w(TAG, "rollbackPartialRename: revert references failed, keeping new entry", e)
        return false
    } catch (e: SerializationException) {
        // DataStore 载荷损坏：同上。
        AppLog.w(TAG, "rollbackPartialRename: revert references failed, keeping new entry", e)
        return false
    }
    return runCatching { deleteNewEntry() }.isSuccess
}

/**
 * 保存前同步提交草稿的句柄：父级在读取字段值之前调 [commitAll]，把各字段
 * 还没失焦的本地草稿一次性写回。
 *
 * 背景：字段打字只改本地草稿、失焦才写回；父级保存按钮的 onClick 与失焦回调
 * 不在同一帧，点保存时读到的仍是旧值（对话框里输完口令直接点确认，口令
 * 静默丢失）。句柄让保存先提交再读值，提交是同步函数调用，不依赖焦点时序。
 * 不传时行为不变（只靠失焦/离开兜底），已有效果的调用方不用改。
 */
class SecretRefFieldState {
    private val committers = LinkedHashSet<() -> Unit>()

    internal fun register(commit: () -> Unit) {
        committers.add(commit)
    }

    internal fun unregister(commit: () -> Unit) {
        committers.remove(commit)
    }

    /** 同步提交全部已注册字段的草稿；无字段时什么也不做。 */
    fun commitAll() {
        committers.toList().forEach { it() }
    }
}

/**
 * 密钥引用输入框 —— "引用已有 / 粘贴即入库"的统一入口。
 *
 * 凡是需要填写密钥或令牌的地方（provider 的 apiKey、MCP 的令牌、SSH 凭据引用等）都应改用它，
 * 目的是让这些位置**默认不留下明文**：
 * - 点钥匙图标 → 从凭证库挑一条 → 回填 `$$名字` 引用（运行时由解析层取真值）；
 * - 直接粘贴明文后，点存入图标 → 立即入库（自动定名、自动判类型并做重复检查）→ 输入框替换为引用；
 * - 仍保留原有的"显示/隐藏"能力。
 *
 * 状态提示只回显**凭证名**与符号，不引入新文案（避免多语言负担）。
 */
@Composable
fun SecretRefField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String? = null,
    modifier: Modifier = Modifier,
    description: String? = null,
    /** "粘贴即入库"时的默认命名依据（如 provider 名）；会被规范化成合法名。 */
    nameHint: String = "KEY",
    enabled: Boolean = true,
    /** 是否保留"显示/隐藏"图标（原先各页面自带的那个）。 */
    showVisibilityToggle: Boolean = true,
    /** 默认单行（API Key / Token 等绝大多数场景）；多行私钥/JSON 显式传 false。 */
    singleLine: Boolean = true,
    /** 非单行时的最大行数（多行密钥/私钥等场景用）。 */
    maxLines: Int = 3,
    /** 空值时的占位提示；默认提示可直接写 `$$名字` 引用（语法可发现性）。 */
    placeholder: String? = null,
    /**
     * 该引用位的**用途**（凭证类型名，如 `ssh-key` / `basic-auth`）。
     * 选择器打开时会预筛到该类型，避免跨用途误选。
     */
    typeHint: String? = null,
    /**
     * 快速入库时的分组提示（提供商 apiKey → `"AI"`；为空则不指定，
     * 新建时回退 "Other"、改名时保留旧分组）。
     */
    groupHint: String = "",
    /**
     * 快速入库时的显式类型（提供商 apiKey → `"api-key"`；为空则按既有规则推断）。
     * 与 [typeHint] 不同：[typeHint] 只筛选择器，[importType] 决定入库类型。
     */
    importType: String = "",
    /** 快速入库时一并存进 `endpoint` 元数据的端点；为空不写。 */
    endpointHint: String? = null,
    /**
     * 端点已入库时的回调（同时带上本次的密钥引用）。
     * 调用方用一次编辑同时写密钥与端点，避免两次编辑互相覆盖。
     */
    onEndpointStored: ((apiKeyRef: String, endpointRef: String) -> Unit)? = null,
    /**
     * 保存前同步提交草稿的句柄：父级在读取字段值之前调 `commitAll()`。
     * 不传则只靠失焦/离开兜底（旧行为）；有离散保存动作的父级应传入。
     */
    state: SecretRefFieldState? = null,
) {
    // 导入结果提示模板：在组合期取好（本地化），回调里只做格式化 ——
    // 回调不在组合上下文，不能直接调 stringResource。
    val reusedTpl = stringResource(R.string.vault_import_reused)
    val reusedUpdatedTpl = stringResource(R.string.vault_import_reused_updated)
    val createdTpl = stringResource(R.string.vault_import_created)
    val createdSuffixedTpl = stringResource(R.string.vault_import_created_suffixed)
    val targetExistsTpl = stringResource(R.string.vault_rename_target_exists)
    val noticeFailedTpl = stringResource(R.string.vault_ref_notice_failed)
    // 入库只写凭证库，配置里的引用要等页面保存才落库；这半句把“尚未引用”说清楚。
    val pendingSaveTpl = stringResource(R.string.vault_import_pending_save)
    val repository: CredentialVaultRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val sshHostRepository: SshHostRepository = koinInject()
    val telegramBotPreferences: TelegramBotPreferences = koinInject()
    val scope = rememberCoroutineScope()

    // 打字走本地草稿、失焦再写回：值直接取自设置时，逐键写库会让回流的旧值把刚输入
    // 的字符顶回来。选择器选取、快速入库、清空、改名是离散动作，直接写回并同步草稿。
    var draft by remember { mutableStateOf(value) }
    var lastSynced by remember { mutableStateOf(value) }
    var focused by remember { mutableStateOf(false) }
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestValue by rememberUpdatedState(value)
    if (!focused && draft == lastSynced && value != lastSynced) {
        draft = value
        lastSynced = value
    }
    fun commitDraft() {
        val text = draft
        if (text == latestValue) return
        latestOnValueChange(text)
        draft = text
        lastSynced = text
    }
    fun commitExternal(newValue: String) {
        latestOnValueChange(newValue)
        draft = newValue
        lastSynced = newValue
    }
    DisposableEffect(Unit) {
        onDispose { commitDraft() }
    }
    // 保存前同步提交：在组合期间把最新提交动作登记进父级句柄，父级保存时先调
    // commitAll() 再读值；离开组合时注销（已提交过的动作再次调用是空操作）。
    val latestCommitDraft by rememberUpdatedState(::commitDraft)
    DisposableEffect(state) {
        val action: () -> Unit = { latestCommitDraft() }
        state?.register(action)
        onDispose { state?.unregister(action) }
    }

    var entries by remember { mutableStateOf<List<VaultCredentialEntity>>(emptyList()) }
    var showPicker by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var visible by remember { mutableStateOf(false) }
    // 引用态可直接打开凭证编辑弹窗：改描述/元数据/分组，值不动（不会误清空已生效的引用）。
    var editingEntry by remember { mutableStateOf<VaultCredentialEntity?>(null) }

    editingEntry?.let { entry ->
        CredentialEditorDialog(
            mode = EditorMode.Edit(entry),
            existingGroups = (entries.map { it.grp } + "Other").distinct().sorted(),
            onDismiss = { editingEntry = null },
            onSave = { oldName, newName, newValue, newDescription, newGroup, newPublicKey, newType, newMeta ->
                scope.launch {
                    var failure: String? = null
                    var createdNew = false
                    var syncDone = false
                    runCatching {
                        // 改名要先建新名、同步其余配置里的旧引用，再删旧名；否则引用会静默失效
                        if (oldName != null && oldName != newName) {
                            if (repository.getByName(newName) != null) {
                                failure = targetExistsTpl
                                return@runCatching
                            }
                            repository.save(
                                name = newName,
                                value = newValue,
                                description = newDescription,
                                group = newGroup,
                                publicKey = newPublicKey,
                                type = newType,
                                metaJson = newMeta,
                            )
                            createdNew = true
                            VaultReferenceSync.renameEverywhere(
                                settingsStore,
                                sshHostRepository,
                                telegramBotPreferences,
                                oldName,
                                newName,
                            )
                            syncDone = true
                            repository.getByName(oldName)?.let { repository.delete(it) }
                            commitExternal(REF_PREFIX + newName)
                        } else {
                            repository.save(
                                name = newName,
                                value = newValue,
                                description = newDescription,
                                group = newGroup,
                                publicKey = newPublicKey,
                                type = newType,
                                metaJson = newMeta,
                            )
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        failure = e.message ?: ""
                    }
                    // 改名失败时回滚：先把可能已改成新名的引用改回旧名，再删刚建的新条目；源凭证一直保留。
                    // 引用改不回去就保留新条目（两条都在），否则已改的引用会悬空。
                    // 只有同步失败才回滚：同步成功后删旧条目失败时引用已指向新名，再删新条目反而悬空。
                    val needsRollback = failure != null && createdNew && !syncDone && oldName != null
                    if (needsRollback) {
                        rollbackPartialRename(
                            revertReferences = {
                                VaultReferenceSync.renameEverywhere(
                                    settingsStore,
                                    sshHostRepository,
                                    telegramBotPreferences,
                                    newName,
                                    oldName,
                                )
                            },
                            deleteNewEntry = { repository.getByName(newName)?.let { repository.delete(it) } },
                        )
                    }
                    notice = if (failure == null) "✅ $newName" else noticeFailedTpl.format(failure)
                    entries = runCatching { repository.getAll() }.getOrDefault(entries)
                    editingEntry = null
                }
            },
        )
    }

    LaunchedEffect(showPicker) {
        entries = runCatching { repository.getAll() }.getOrDefault(entries)
    }

    val isReference = value.startsWith(REF_PREFIX)
    val refName = if (isReference) value.removePrefix(REF_PREFIX).trim() else ""
    // 只在解析层已安装时判定：启动早期 / 授权未就绪时一律不报，避免把"还没加载"误报成"引用失效"
    val refMissing = refName.isNotEmpty() &&
        VaultProviderKeyRefs.installed && !VaultProviderKeyRefs.canResolve(refName)

    if (isReference) {
        Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Key01,
                    contentDescription = null,
                    tint = if (refMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    label?.let { text ->
                        Text(
                            text = text,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = if (refMissing) stringResource(R.string.vault_ref_missing, refName) else refName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (refMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = {
                    scope.launch {
                        editingEntry = runCatching { repository.getByName(refName) }.getOrNull()
                    }
                }) {
                    Icon(HugeIcons.PencilEdit01, contentDescription = stringResource(R.string.vault_ref_edit))
                }
                IconButton(onClick = { showPicker = true }) {
                    Icon(HugeIcons.Key01, contentDescription = stringResource(R.string.vault_ref_replace))
                }
                IconButton(onClick = { commitExternal(""); notice = null }) {
                    Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.vault_ref_clear))
                }
            }
        }
    } else {
    OutlinedTextField(
        value = draft,
        onValueChange = {
            draft = it
            notice = null
        },
        label = label?.let { text -> { Text(text) } },
        placeholder = placeholder?.let { text ->
            {
                Text(
                    text = text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        supportingText = {
            val hint = notice
            when {
                hint != null -> Text(hint)
                // 引用指向的凭证不存在（被删/改名）→ 明示失效，别等运行时 401
                refMissing -> Text(
                    text = stringResource(R.string.vault_ref_missing, refName),
                    color = MaterialTheme.colorScheme.error,
                )
                description != null -> Text(description)
                else -> Text(stringResource(R.string.vault_ref_hint))
            }
        },
        enabled = enabled && !busy,
        isError = refMissing,
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else maxLines,
        visualTransformation = if (visible || isReference) VisualTransformation.None else PasswordVisualTransformation(),
        leadingIcon = if (isReference) {
            {
                Icon(
                    imageVector = HugeIcons.Key01,
                    contentDescription = null,
                    tint = if (refMissing) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            null
        },
        trailingIcon = {
            Row(modifier = Modifier.padding(end = 4.dp)) {
                if (showVisibilityToggle) {
                    IconButton(
                        onClick = { visible = !visible },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = if (visible) HugeIcons.ViewOff else HugeIcons.View,
                            contentDescription = stringResource(
                                if (visible) R.string.accessibility_hide_password
                                else R.string.accessibility_show_password,
                            ),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                // 只有"确实是一段明文"时才提供入库：已是引用则无意义
                if (draft.isNotBlank() && !isReference) {
                    IconButton(
                        modifier = Modifier.size(34.dp),
                        // 入库进行中禁用：busy 只禁了输入框，图标本身可点，连点会把同一段明文入库两次。
                        enabled = !busy,
                        onClick = {
                            if (busy) return@IconButton
                            busy = true
                            scope.launch {
                                runCatching {
                                    repository.quickImport(
                                        rawValue = draft,
                                        preferredName = nameHint,
                                        // 自动带描述：优先字段自带的说明文案，其次标签，最后退回命名依据 ——
                                        // 避免库里只剩一个光名字（用户日后认不出这条是干嘛的）。
                                        description = description?.takeIf { it.isNotBlank() }
                                            ?: label?.takeIf { it.isNotBlank() }
                                            ?: nameHint,
                                        group = groupHint,
                                        type = importType,
                                        endpoint = endpointHint,
                                    )
                                }.onSuccess { r ->
                                    commitExternal(REF_PREFIX + r.name)
                                    var syncFailed: String? = null
                                    // 改名：同步配置里的旧引用（只改库内会让其它位置的 $$旧名 静默失效）
                                    r.renamedFrom?.let { oldName ->
                                        runCatching {
                                            VaultReferenceSync.renameEverywhere(
                                                settingsStore,
                                                sshHostRepository,
                                                telegramBotPreferences,
                                                oldName,
                                                r.name,
                                            )
                                        }.onFailure { e ->
                                            if (e is CancellationException) throw e
                                            syncFailed = e.message
                                        }
                                    }
                                    notice = when {
                                        syncFailed != null -> noticeFailedTpl.format(syncFailed)
                                        r.renamedFrom != null -> "♻ ${r.renamedFrom} → ${r.name} · $pendingSaveTpl"
                                        r.reusedExisting && r.descriptionUpdated ->
                                            "${reusedUpdatedTpl.format(r.name)} · $pendingSaveTpl"
                                        r.reusedExisting -> "${reusedTpl.format(r.name)} · $pendingSaveTpl"
                                        r.nameSuffixed -> "${createdSuffixedTpl.format(r.name)} · $pendingSaveTpl"
                                        else -> "${createdTpl.format(r.name)} · $pendingSaveTpl"
                                    }
                                    if (r.endpointStored) {
                                        onEndpointStored?.invoke(
                                            REF_PREFIX + r.name,
                                            "$REF_PREFIX${r.name}.endpoint",
                                        )
                                    }
                                    entries = runCatching { repository.getAll() }.getOrDefault(entries)
                                }.onFailure { e ->
                                    if (e is CancellationException) throw e
                                    notice = noticeFailedTpl.format(e.message ?: "")
                                }
                                busy = false
                            }
                        },
                    ) {
                        Icon(
                            imageVector = HugeIcons.FileImport,
                            contentDescription = stringResource(R.string.vault_ref_store),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                IconButton(
                    onClick = { showPicker = true },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Key01,
                        contentDescription = stringResource(R.string.vault_ref_pick),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        },
        modifier = modifier.fillMaxWidth().bringIntoViewOnFocus().onFocusChanged { state ->
            if (focused && !state.isFocused) commitDraft()
            focused = state.isFocused
        },
    )
    }

    if (showPicker) {
        VaultCredentialPickerDialog(
            entries = entries,
            initialTypeFilter = typeHint,
            onPick = {
                commitExternal(REF_PREFIX + it.name)
                notice = null
                showPicker = false
            },
            onDismiss = { showPicker = false },
        )
    }
}
