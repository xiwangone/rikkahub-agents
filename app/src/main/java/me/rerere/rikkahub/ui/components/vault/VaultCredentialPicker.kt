package me.rerere.rikkahub.ui.components.vault

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.ui.components.ui.CappedLazyColumn
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.theme.CustomColors

/** 「全部」筛选项：与类型标识一样用语言中立写法，避免为每种语言新增翻译。 */
private const val FILTER_ALL = "all"

/** 部署用的公钥类型前缀：与凭证库 picker 的 entries 过滤同口径。 */
internal val DEPLOY_PUBLIC_KEY_PREFIXES = listOf("ssh-", "ecdsa-", "sk-")

/**
 * 直接粘贴公钥的校验结果：有效时带 trim 后的完整公钥（注释段原样保留）。
 *
 * 只做轻校验（前缀 + 有体）：不校验 base64，避免误拦合法密钥。
 */
internal sealed interface DeployPublicKeyCheck {
    data class Ok(val publicKey: String) : DeployPublicKeyCheck
    /** 空白输入：不显示红字，只禁用部署按钮。 */
    data object Empty : DeployPublicKeyCheck
    /** 类型前缀不对（如私钥头、普通文本）。 */
    data object BadPrefix : DeployPublicKeyCheck
    /** 只有类型、没有密钥体。 */
    data object MissingKeyBody : DeployPublicKeyCheck
    /** 含行内换行：换行会把 authorized_keys 的一行截断，部署后密钥不可用。 */
    data object Multiline : DeployPublicKeyCheck
}

/** 直接粘贴的公钥校验：首尾空白先 trim；注释段（第三段起）原样保留。 */
internal fun checkDeployPublicKey(raw: String): DeployPublicKeyCheck {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return DeployPublicKeyCheck.Empty
    if (trimmed.contains('\n') || trimmed.contains('\r')) return DeployPublicKeyCheck.Multiline
    val segments = trimmed.split(Regex("\\s+"))
    if (DEPLOY_PUBLIC_KEY_PREFIXES.none { segments[0].startsWith(it) }) {
        return DeployPublicKeyCheck.BadPrefix
    }
    if (segments.size < 2) return DeployPublicKeyCheck.MissingKeyBody
    return DeployPublicKeyCheck.Ok(trimmed)
}

/**
 * 凭证选择器：**搜索 + 按分组 / 按类型筛选**（Material 3 Expressive 分段卡片样式）。
 *
 * 为什么需要：凭证条目增多后（数十条），各处"引用凭证"时靠记忆手输名字既慢又易错；
 * 统一用本选择器即可：输入关键词缩小范围，或按分组、按类型快速定位。
 *
 * - 分组与类型各有一个「全部」选项，两者可叠加。
 * - 未分类（类型为空）的条目会出现在「全部」下，不会被筛选漏掉。
 * - 全部内容装在**限高的惰性列表**里：条目再多也不会把底部按钮挤出屏幕，
 *   也不会出现嵌套可滚动组件导致的测量异常。
 */
@Composable
fun VaultCredentialPickerDialog(
    entries: List<VaultCredentialEntity>,
    onPick: (VaultCredentialEntity) -> Unit,
    onDismiss: () -> Unit,
    /**
     * 打开时预选的类型（如 `ssh-key` / `basic-auth`）；null = 全部。
     * 按用途预筛能显著降低「把 API key 选去当 SSH 凭据」这类误选。
     */
    initialTypeFilter: String? = null,
    /** 标题文案：不同场景含义不同（选连接私钥 / 选待部署公钥），默认沿用私钥选择。 */
    titleRes: Int = R.string.setting_ssh_pick_vault_key,
    /**
     * 直接粘贴公钥部署：非 null 时在列表末尾加粘贴区（多行输入 + 行内校验 +
     * 部署按钮），部署时回调收到的就是 trim 后校验通过的完整公钥。
     * null = 不显示，调用方行为不变。
     */
    onPickCustomPublicKey: ((String) -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    var groupFilter by remember { mutableStateOf(FILTER_ALL) }
    var typeFilter by remember(initialTypeFilter) { mutableStateOf(initialTypeFilter ?: FILTER_ALL) }
    // 默认最近更新：刚生成的密钥最常被选
    var sortOrder by remember { mutableStateOf("updated") }

    val groups = remember(entries) { entries.map { it.grp }.filter { it.isNotBlank() }.distinct().sorted() }
    val types = remember(entries) { entries.map { it.type }.filter { it.isNotBlank() }.distinct().sorted() }

    val q = query.trim().lowercase()
    val filtered = entries.filter { e ->
        (q.isEmpty() ||
            e.name.lowercase().contains(q) ||
            e.description.lowercase().contains(q)) &&
            (groupFilter == FILTER_ALL || e.grp == groupFilter) &&
            (typeFilter == FILTER_ALL || e.type == typeFilter)
    }.let { sortVaultEntries(it, sortOrder) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            CappedLazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
                item(key = "search") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text(stringResource(R.string.vault_search_hint)) },
                        leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
                                    Icon(HugeIcons.Cancel01, contentDescription = null)
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    )
                }

                item(key = "group_filter") {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    ) {
                        FilterChip(
                            selected = groupFilter == FILTER_ALL,
                            onClick = { groupFilter = FILTER_ALL },
                            label = { Text(stringResource(R.string.vault_type_filter_all)) },
                        )
                        groups.forEach { g ->
                            FilterChip(
                                selected = groupFilter == g,
                                onClick = { groupFilter = g },
                                label = { Text(vaultGroupLabelText(g), maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                }

                // 类型筛选：只在库里确实有类型时出现，避免空行占位
                if (types.isNotEmpty()) {
                    item(key = "type_filter") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        ) {
                            FilterChip(
                                selected = typeFilter == FILTER_ALL,
                                onClick = { typeFilter = FILTER_ALL },
                                label = { Text(stringResource(R.string.vault_type_filter_all)) },
                            )
                            types.forEach { t ->
                                FilterChip(
                                    selected = typeFilter == t,
                                    onClick = { typeFilter = t },
                                    label = { Text(vaultTypeLabelText(t), maxLines = 1, softWrap = false) },
                                    leadingIcon = { VaultTypeMark(t, size = 20.dp) },
                                )
                            }
                        }
                    }
                }

                item(key = "sort") {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    ) {
                        listOf(
                            "updated" to R.string.vault_sort_updated,
                            "created" to R.string.vault_sort_created,
                            "name" to R.string.vault_sort_name,
                            "group" to R.string.vault_view_grouped,
                        ).forEach { (key, res) ->
                            FilterChip(
                                selected = sortOrder == key,
                                onClick = { sortOrder = key },
                                label = { Text(stringResource(res)) },
                            )
                        }
                    }
                }

                item(key = "count") {
                    Text(
                        text = "${filtered.size} / ${entries.size}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }

                items(filtered.size, key = { filtered[it].id }) { index ->
                    val entry = filtered[index]
                    val shape = cardGroupItemShape(index, filtered.size)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 2.dp)
                            .clip(shape)
                            .clickable { onPick(entry) },
                        shape = shape,
                        color = CustomColors.cardColors.containerColor,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            val typeDesign = vaultTypeDesign(entry.type)
                            val (typeContainer, typeContent) = vaultToneColors(typeDesign.tone)
                            CardGroupIcon(
                                icon = typeDesign.icon,
                                containerColor = typeContainer,
                                contentColor = typeContent,
                                modifier = Modifier.size(34.dp),
                                iconSize = 18.dp,
                                containerShape = vaultIconShape(typeDesign.shape),
                            )
                            VaultEntryHeadline(
                                entry = entry,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                // 直接粘贴公钥：与凭证库选择并列的另一条部署路。只在调用方传了
                // onPickCustomPublicKey 时出现，其他调用方看不到这一区。
                if (onPickCustomPublicKey != null) {
                    item(key = "custom_key") {
                        DeployCustomPublicKeySection(onDeploy = onPickCustomPublicKey)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) }
        },
    )
}

/**
 * 直接粘贴公钥部署区：多行输入 + 行内校验 + 部署按钮。
 *
 * 校验不通过显示红字、部署按钮禁用；私钥头、普通文本都拦在这里，
 * 不会发进终端执行。只做一次性部署，不写凭证库。
 */
@Composable
private fun DeployCustomPublicKeySection(
    onDeploy: (String) -> Unit,
) {
    var pasted by remember { mutableStateOf("") }
    val check = checkDeployPublicKey(pasted)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            text = stringResource(R.string.setting_ssh_deploy_custom_key_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        OutlinedTextField(
            value = pasted,
            onValueChange = { pasted = it },
            placeholder = { Text(stringResource(R.string.setting_ssh_deploy_custom_key_hint)) },
            minLines = 3,
            maxLines = 5,
            modifier = Modifier.fillMaxWidth(),
        )
        val errorRes = when (check) {
            DeployPublicKeyCheck.BadPrefix -> R.string.setting_ssh_deploy_custom_key_invalid_prefix
            DeployPublicKeyCheck.MissingKeyBody -> R.string.setting_ssh_deploy_custom_key_missing_body
            DeployPublicKeyCheck.Multiline -> R.string.setting_ssh_deploy_custom_key_invalid_format
            else -> null
        }
        if (errorRes != null) {
            Text(
                text = stringResource(errorRes),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Button(
            onClick = {
                val ok = check as? DeployPublicKeyCheck.Ok ?: return@Button
                onDeploy(ok.publicKey)
            },
            enabled = check is DeployPublicKeyCheck.Ok,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.setting_ssh_deploy_button))
        }
    }
}
