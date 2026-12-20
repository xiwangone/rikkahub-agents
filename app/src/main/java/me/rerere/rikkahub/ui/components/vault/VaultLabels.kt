package me.rerere.rikkahub.ui.components.vault

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Api
import me.rerere.hugeicons.stroke.Bookmark01
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.CloudServer
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.File01
import me.rerere.hugeicons.stroke.Globe
import me.rerere.hugeicons.stroke.Grid
import me.rerere.hugeicons.stroke.Internet
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.ShieldKey
import me.rerere.hugeicons.stroke.SlidersHorizontal
import me.rerere.hugeicons.stroke.User
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.ui.theme.extendColors

/**
 * 凭证分组 / 类型的显示名。
 *
 * 存储值是与交换格式对齐的英文标识（`ssh-key`、`Other`），**显示层必须本地化** —— 这条规则原本只写在
 * 凭证库页面里，其它引用入口（SSH 工作区、主机、SecretRefField）直接把原始 id 显示出来。收到这里统一。
 *
 * 每个都有两个重载：`Context` 版（普通函数，供排序 / 非 Compose 处调用）与 `@Composable` 版
 * （用 `stringResource`，避免 `LocalContextGetResourceValueCall` —— 配置变化不重建、可能拿旧值）。
 */

/** 分组显示名；未知分组回退原值。 */
internal fun vaultGroupLabel(context: Context, grp: String): String = when (grp) {
    "Git" -> context.getString(R.string.vault_group_git)
    "AI" -> context.getString(R.string.vault_group_ai)
    "ECS" -> context.getString(R.string.vault_group_ecs)
    "SSH" -> context.getString(R.string.vault_group_ssh)
    "Network" -> context.getString(R.string.vault_group_network)
    "MCP" -> context.getString(R.string.vault_group_mcp)
    "Backend" -> context.getString(R.string.vault_group_backend)
    "System" -> context.getString(R.string.vault_group_system)
    "Notification" -> context.getString(R.string.vault_group_notification)
    "Other" -> context.getString(R.string.vault_group_other)
    else -> grp
}

/** 分组显示名（Composable 版）。 */
@Composable
internal fun vaultGroupLabelText(grp: String): String = when (grp) {
    "Git" -> stringResource(R.string.vault_group_git)
    "AI" -> stringResource(R.string.vault_group_ai)
    "ECS" -> stringResource(R.string.vault_group_ecs)
    "SSH" -> stringResource(R.string.vault_group_ssh)
    "Network" -> stringResource(R.string.vault_group_network)
    "MCP" -> stringResource(R.string.vault_group_mcp)
    "Backend" -> stringResource(R.string.vault_group_backend)
    "System" -> stringResource(R.string.vault_group_system)
    "Notification" -> stringResource(R.string.vault_group_notification)
    "Other" -> stringResource(R.string.vault_group_other)
    else -> grp
}

/** 类型显示名；未知值回退原值。 */
internal fun vaultTypeLabel(context: Context, type: String): String = when (CredentialType.normalize(type)) {
    CredentialType.SSH_KEY -> context.getString(R.string.vault_type_ssh_key)
    CredentialType.API_KEY -> context.getString(R.string.vault_type_api_key)
    CredentialType.BASIC_AUTH -> context.getString(R.string.vault_type_basic_auth)
    CredentialType.TOTP -> context.getString(R.string.vault_type_totp)
    CredentialType.CUSTOM -> context.getString(R.string.vault_type_custom_fields)
    CredentialType.CLOUD_AK -> context.getString(R.string.vault_type_cloud_ak)
    CredentialType.OAUTH2_CC -> context.getString(R.string.vault_type_oauth2_cc)
    CredentialType.OAUTH2_REFRESH -> context.getString(R.string.vault_type_oauth2_refresh)
    CredentialType.FILE -> context.getString(R.string.vault_type_file)
    CredentialType.MULTI -> context.getString(R.string.vault_type_multi_fields)
    CredentialType.MTLS -> context.getString(R.string.vault_type_mtls)
    CredentialType.SSH_CERT -> context.getString(R.string.vault_type_ssh_certificate)
    CredentialType.COOKIE -> context.getString(R.string.vault_type_cookie_session)
    CredentialType.SAML -> context.getString(R.string.vault_type_saml)
    else -> type
}

/** 类型显示名（Composable 版）。 */
@Composable
internal fun vaultTypeLabelText(type: String): String = when (CredentialType.normalize(type)) {
    CredentialType.SSH_KEY -> stringResource(R.string.vault_type_ssh_key)
    CredentialType.API_KEY -> stringResource(R.string.vault_type_api_key)
    CredentialType.BASIC_AUTH -> stringResource(R.string.vault_type_basic_auth)
    CredentialType.TOTP -> stringResource(R.string.vault_type_totp)
    CredentialType.CUSTOM -> stringResource(R.string.vault_type_custom_fields)
    CredentialType.CLOUD_AK -> stringResource(R.string.vault_type_cloud_ak)
    CredentialType.OAUTH2_CC -> stringResource(R.string.vault_type_oauth2_cc)
    CredentialType.OAUTH2_REFRESH -> stringResource(R.string.vault_type_oauth2_refresh)
    CredentialType.FILE -> stringResource(R.string.vault_type_file)
    CredentialType.MULTI -> stringResource(R.string.vault_type_multi_fields)
    CredentialType.MTLS -> stringResource(R.string.vault_type_mtls)
    CredentialType.SSH_CERT -> stringResource(R.string.vault_type_ssh_certificate)
    CredentialType.COOKIE -> stringResource(R.string.vault_type_cookie_session)
    CredentialType.SAML -> stringResource(R.string.vault_type_saml)
    else -> type
}

/**
 * 凭证排序：凭证库本体与引用选择器共用同一口径，避免两处各自排序导致「同名不同序」。
 *
 * order: updated（默认）/ created / name / group
 */
internal fun sortVaultEntries(
    list: List<VaultCredentialEntity>,
    order: String,
    lastUsed: Map<String, Long> = emptyMap(),
): List<VaultCredentialEntity> =
    when (order) {
        "created" ->
            list.sortedWith(
                compareByDescending<VaultCredentialEntity> { it.createdAt }.thenBy { it.name.lowercase() },
            )
        "used" -> list.sortedWith(compareByDescending<VaultCredentialEntity> { lastUsed[it.name] ?: 0L }.thenByDescending { it.updatedAt })
        "name" -> list.sortedBy { it.name.lowercase() }
        "group" ->
            list.sortedWith(compareBy({ it.grp.lowercase() }, { it.name.lowercase() }))
        else ->
            list.sortedWith(
                compareByDescending<VaultCredentialEntity> { it.updatedAt }.thenBy { it.name.lowercase() },
            )
    }

/** 类型色档：同族类型共用一档；「其他」有正式设计色，不留灰档。 */
internal enum class VaultTypeTone { BLUE, TEAL, GREEN, ORANGE, PURPLE, PINK, RED }

/** 图标底/徽章形状档：形状先于颜色区分类型，色觉不敏感也能分辨。 */
internal enum class VaultBadgeShape { CIRCLE, ROUNDED, SQUARE, CUT, LEAF }

/** 一种凭证类型的完整设计：专属图标 + 色档 + 形状档，列表图标与类型徽章共用。 */
internal data class VaultTypeDesign(
    val icon: ImageVector,
    val tone: VaultTypeTone,
    val shape: VaultBadgeShape,
)

/**
 * 类型 → 设计（纯函数，供单测锁定映射）：先归一别名再判定，旧写法不落「其他」。
 * 每种已知类型图标互不重复；同色同族靠图标与形状再分一层。
 * 未分类/未知类型归「其他」设计（红色书签 + 切角），与已知类型同样正式上色。
 */
internal fun vaultTypeDesign(type: String): VaultTypeDesign = when (CredentialType.normalize(type)) {
    CredentialType.SSH_KEY -> VaultTypeDesign(HugeIcons.Key01, VaultTypeTone.TEAL, VaultBadgeShape.CIRCLE)
    CredentialType.SSH_CERT -> VaultTypeDesign(HugeIcons.ShieldKey, VaultTypeTone.GREEN, VaultBadgeShape.LEAF)
    CredentialType.MTLS -> VaultTypeDesign(HugeIcons.Shield01, VaultTypeTone.GREEN, VaultBadgeShape.SQUARE)
    CredentialType.API_KEY -> VaultTypeDesign(HugeIcons.Api, VaultTypeTone.ORANGE, VaultBadgeShape.SQUARE)
    CredentialType.COOKIE -> VaultTypeDesign(HugeIcons.Internet, VaultTypeTone.ORANGE, VaultBadgeShape.CIRCLE)
    CredentialType.CLOUD_AK -> VaultTypeDesign(HugeIcons.CloudServer, VaultTypeTone.BLUE, VaultBadgeShape.ROUNDED)
    CredentialType.FILE -> VaultTypeDesign(HugeIcons.File01, VaultTypeTone.BLUE, VaultBadgeShape.CUT)
    CredentialType.OAUTH2_CC -> VaultTypeDesign(HugeIcons.Connect, VaultTypeTone.PURPLE, VaultBadgeShape.ROUNDED)
    CredentialType.OAUTH2_REFRESH -> VaultTypeDesign(HugeIcons.Refresh01, VaultTypeTone.PURPLE, VaultBadgeShape.CIRCLE)
    CredentialType.MULTI -> VaultTypeDesign(HugeIcons.Grid, VaultTypeTone.PURPLE, VaultBadgeShape.SQUARE)
    CredentialType.SAML -> VaultTypeDesign(HugeIcons.Globe, VaultTypeTone.PURPLE, VaultBadgeShape.LEAF)
    CredentialType.BASIC_AUTH -> VaultTypeDesign(HugeIcons.User, VaultTypeTone.PINK, VaultBadgeShape.SQUARE)
    CredentialType.TOTP -> VaultTypeDesign(HugeIcons.Clock01, VaultTypeTone.PINK, VaultBadgeShape.CIRCLE)
    CredentialType.CUSTOM -> VaultTypeDesign(HugeIcons.SlidersHorizontal, VaultTypeTone.TEAL, VaultBadgeShape.SQUARE)
    else -> VaultTypeDesign(HugeIcons.Bookmark01, VaultTypeTone.RED, VaultBadgeShape.CUT)
}

/** 色档 → 容器色 to 内容色：应用既有扩展色板（浅/深各一套），容器 2 档、内容 8 档。 */
@Composable
internal fun vaultToneColors(tone: VaultTypeTone): Pair<Color, Color> {
    val colors = MaterialTheme.extendColors
    return when (tone) {
        VaultTypeTone.BLUE -> colors.blue2 to colors.blue8
        VaultTypeTone.TEAL -> colors.teal2 to colors.teal8
        VaultTypeTone.GREEN -> colors.green2 to colors.green8
        VaultTypeTone.ORANGE -> colors.orange2 to colors.orange8
        VaultTypeTone.PURPLE -> colors.purple2 to colors.purple8
        VaultTypeTone.PINK -> colors.pink2 to colors.pink8
        VaultTypeTone.RED -> colors.red2 to colors.red8
    }
}

/** 类型语义色（容器色 to 内容色），与 [vaultTypeDesign] 同源。 */
@Composable
internal fun vaultTypeTone(type: String): Pair<Color, Color> = vaultToneColors(vaultTypeDesign(type).tone)

/** 形状档 → 图标底形状（40dp 量级）。 */
internal fun vaultIconShape(shape: VaultBadgeShape): Shape = when (shape) {
    VaultBadgeShape.CIRCLE -> CircleShape
    VaultBadgeShape.ROUNDED -> RoundedCornerShape(12.dp)
    VaultBadgeShape.SQUARE -> RoundedCornerShape(6.dp)
    VaultBadgeShape.CUT -> CutCornerShape(10.dp)
    VaultBadgeShape.LEAF -> RoundedCornerShape(topStart = 16.dp, topEnd = 4.dp, bottomStart = 4.dp, bottomEnd = 16.dp)
}

/** 形状档 → 徽章形状（小尺寸量级，与图标底同轮廓语言）。 */
internal fun vaultBadgeShape(shape: VaultBadgeShape): Shape = when (shape) {
    VaultBadgeShape.CIRCLE -> RoundedCornerShape(999.dp)
    VaultBadgeShape.ROUNDED -> RoundedCornerShape(8.dp)
    VaultBadgeShape.SQUARE -> RoundedCornerShape(4.dp)
    VaultBadgeShape.CUT -> CutCornerShape(6.dp)
    VaultBadgeShape.LEAF -> RoundedCornerShape(topStart = 10.dp, topEnd = 3.dp, bottomStart = 3.dp, bottomEnd = 10.dp)
}

/**
 * 分组徽章色档：已知分组固定色，「其他」用红色设计档；
 * 自定义分组按名字稳定散列到色档（同一分组每次同色），不出现灰色。
 */
internal fun vaultGroupTone(grp: String): VaultTypeTone = when (grp) {
    "Git" -> VaultTypeTone.ORANGE
    "AI" -> VaultTypeTone.PURPLE
    "ECS", "SSH" -> VaultTypeTone.TEAL
    "Network", "MCP" -> VaultTypeTone.BLUE
    "Backend", "System" -> VaultTypeTone.GREEN
    "Notification" -> VaultTypeTone.PINK
    "Other" -> VaultTypeTone.RED
    else -> VaultTypeTone.entries[(grp.hashCode() and Int.MAX_VALUE) % (VaultTypeTone.entries.size - 1)]
}

/**
 * 类型标记：形状底 + 专属图标的小块，编辑器类型选择、类型筛选、引用字段共用，
 * 与列表行图标/徽章同一设计源。
 */
@Composable
internal fun VaultTypeMark(type: String, size: Dp = 28.dp) {
    val design = vaultTypeDesign(type)
    val (container, content) = vaultToneColors(design.tone)
    Box(
        modifier = Modifier.size(size).background(container, vaultIconShape(design.shape)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = design.icon,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(size * 0.55f),
        )
    }
}
