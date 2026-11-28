package me.rerere.rikkahub.ui.components.vault

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.vault.SshKeyGenerator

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
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showGroup && entry.grp.isNotBlank()) {
                VaultBadge(
                    text = vaultGroupLabelText(entry.grp),
                    container = MaterialTheme.colorScheme.secondaryContainer,
                    content = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            if (entry.type.isNotBlank()) {
                VaultBadge(
                    text = vaultTypeLabelText(entry.type),
                    container = MaterialTheme.colorScheme.tertiaryContainer,
                    content = MaterialTheme.colorScheme.onTertiaryContainer,
                )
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
private fun VaultBadge(text: String, container: Color, content: Color) {
    Surface(shape = RoundedCornerShape(999.dp), color = container) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}