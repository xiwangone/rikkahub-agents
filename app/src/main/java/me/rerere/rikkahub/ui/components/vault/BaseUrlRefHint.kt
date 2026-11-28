package me.rerere.rikkahub.ui.components.vault

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.vault.VaultProviderKeyRefs

/**
 * 基址字段的引用态。
 *
 * 非 `$$` 引用不显示提示；[Resolved] 与 [Unresolved] 分别对应解析成功与引用失效。
 */
internal sealed interface BaseUrlRefState {
    data class Resolved(val url: String) : BaseUrlRefState

    object Unresolved : BaseUrlRefState
}

/**
 * 判定基址字段是否处于引用态。
 *
 * 非引用返回 null，调用方据此不渲染提示，布局与从前一致。
 */
internal fun baseUrlRefState(raw: String): BaseUrlRefState? {
    if (!raw.startsWith(VaultProviderKeyRefs.PREFIX)) return null
    val resolved = VaultProviderKeyRefs.resolveValue(raw).trim()
    return if (resolved.isNotEmpty() && resolved != raw) {
        BaseUrlRefState.Resolved(resolved)
    } else {
        BaseUrlRefState.Unresolved
    }
}

/**
 * 基址输入框的辅助提示内容。
 *
 * `$$名字.endpoint` 本身不是 URL，用户看不出请求打向哪里，因此引用态在框下显示解析后的
 * 实际地址；解析不到时明示失效，避免拖到运行时才 401。
 */
internal fun baseUrlRefSupportingText(raw: String): (@Composable () -> Unit)? =
    when (val state = baseUrlRefState(raw)) {
        null -> null
        is BaseUrlRefState.Resolved -> {
            val url = state.url
            { Text(stringResource(R.string.setting_provider_page_api_base_url_resolved, url)) }
        }
        BaseUrlRefState.Unresolved -> {
            { Text(stringResource(R.string.setting_provider_page_api_base_url_unresolved)) }
        }
    }
