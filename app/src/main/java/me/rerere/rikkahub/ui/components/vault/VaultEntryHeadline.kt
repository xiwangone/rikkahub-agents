package me.rerere.rikkahub.ui.components.vault

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.vault.CredentialMeta
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.vault.SshKeyGenerator
import me.rerere.rikkahub.data.vault.VaultFinalHelpers

/**
 * 凭证条目的公共头部：名称独占一行 + 徽标行（分组 / 类型 / 公钥指纹）+ 描述。
 *
 * 凭证库本体、引用选择器、部署面板共用这一套排布 —— 三处各写一遍会漂移
 * （名称被徽标挤成「GIT…」、有的带指纹有的不带）。
 *
 * @param showGroup 平铺列表里显示分组徽标；按分组视图下无需重复
 * @param descriptionLines 描述行数，默认 1 行
 */
@Composable
internal fun VaultEntryHeadline(
    entry: VaultCredentialEntity,
    modifier: Modifier = Modifier,
    nameStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    showGroup: Boolean = true,
    descriptionLines: Int = 1,
    /** 描述被点击（如展开全文）；为 null 时描述不可点 */
    onDescriptionClick: (() -> Unit)? = null,
    /** 描述是否被截断：调用方据此决定要不要提供展开入口 */
    onDescriptionOverflowChange: ((Boolean) -> Unit)? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = entry.name,
            style = nameStyle,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (showGroup && entry.grp.isNotBlank()) {
                val (groupContainer, groupContent) = vaultToneColors(vaultGroupTone(entry.grp))
                VaultBadge(
                    text = vaultGroupLabelText(entry.grp),
                    container = groupContainer,
                    content = groupContent,
                    shape = vaultBadgeShape(VaultBadgeShape.LEAF),
                )
            }
            // 类型徽章始终展示（未分类归「其他」设计），带类型图标靠形状区分，不只靠颜色
            run {
                val design = vaultTypeDesign(entry.type)
                val (typeContainer, typeContent) = vaultToneColors(design.tone)
                VaultBadge(
                    text = if (entry.type.isBlank()) {
                        stringResource(R.string.vault_group_other)
                    } else {
                        vaultTypeLabelText(entry.type)
                    },
                    container = typeContainer,
                    content = typeContent,
                    shape = vaultBadgeShape(design.shape),
                    icon = design.icon,
                )
            }
            // 文件型徽标：种类 + 大小（到期时间在行内文本处显示）
            if (entry.type == CredentialType.FILE) {
                val meta = remember(entry.metaJson) { CredentialMeta.decode(entry.metaJson) }
                val kind = meta["file_kind"].orEmpty()
                val size = meta["file_size"]?.toLongOrNull()
                if (kind.isNotBlank() || size != null) {
                    VaultBadge(
                        text = listOf(kind, size?.let { formatVaultFileSize(it) })
                            .filter { !it.isNullOrBlank() }.joinToString(" · "),
                        container = MaterialTheme.colorScheme.primaryContainer,
                        content = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            // 过期标记：meta expires_at 已过显示红色「已过期」，30 天内到期显示剩余天数
            val expiry = remember(entry.metaJson) {
                VaultFinalHelpers.expiryStatus(CredentialMeta.decode(entry.metaJson), System.currentTimeMillis())
            }
            if (expiry == "expired") {
                VaultBadge(
                    text = stringResource(R.string.vault_expired),
                    container = MaterialTheme.colorScheme.errorContainer,
                    content = MaterialTheme.colorScheme.onErrorContainer,
                )
            } else if (expiry != null && expiry.startsWith("expires_in_")) {
                val days = expiry.removePrefix("expires_in_").removeSuffix("d").toIntOrNull()
                if (days != null) {
                    VaultBadge(
                        text = stringResource(R.string.vault_expires_in_days, days),
                        container = MaterialTheme.colorScheme.errorContainer,
                        content = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            val shortFp =
                remember(entry.publicKey) {
                    entry.publicKey
                        .takeIf { it.isNotBlank() }
                        ?.let { SshKeyGenerator.fingerprint(it.trim()) }
                        ?.removePrefix("SHA256:")
                        ?.take(8)
                }
            if (!shortFp.isNullOrBlank()) {
                Text(
                    text = "fp " + shortFp + "…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        if (entry.description.isNotBlank()) {
            Text(
                text = entry.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = descriptionLines,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { onDescriptionOverflowChange?.invoke(it.hasVisualOverflow) },
                modifier =
                    if (onDescriptionClick != null) {
                        Modifier.clickable { onDescriptionClick() }
                    } else {
                        Modifier
                    },
            )
        }
    }
}

@Composable
private fun VaultBadge(
    text: String,
    container: Color,
    content: Color,
    shape: Shape = RoundedCornerShape(999.dp),
    icon: ImageVector? = null,
) {
    Surface(shape = shape, color = container) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(12.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
/** 文件大小展示（B / KB / MB，保留一位小数）。 */
internal fun formatVaultFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
