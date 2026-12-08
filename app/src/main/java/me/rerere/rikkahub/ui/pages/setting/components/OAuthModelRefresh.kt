package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.Model

/**
 * OAuth 登录成功后拉取模型列表的结果。
 *
 * @property models 写回提供商的模型列表：成功时为合并后的新列表，失败时为原列表。
 * @property error 拉取失败的原因；成功时为 null。协程取消不进这里——调用方须先排除
 *   [kotlinx.coroutines.CancellationException] 再按失败处理。
 */
internal data class OAuthModelRefreshOutcome(
    val models: List<Model>,
    val error: Throwable?,
) {
    val failed: Boolean get() = error != null
}

/**
 * OAuth 登录成功后拉取模型列表的结果归约：成功时按 [merge] 合并新旧列表，失败时保留原列表
 * 并把原因带回给调用方，由调用方记日志并向用户报错。
 *
 * 拉取失败不能静默吞掉：登录本身已成功，用户看到"登录成功"却没有任何模型可用时，
 * 必须知道是模型列表拉取失败、而不是登录没生效。
 */
internal fun applyOAuthModelRefresh(
    existing: List<Model>,
    result: Result<List<Model>>,
    merge: (List<Model>, List<Model>) -> List<Model>,
): OAuthModelRefreshOutcome =
    result.fold(
        onSuccess = { refreshed -> OAuthModelRefreshOutcome(merge(existing, refreshed), error = null) },
        onFailure = { OAuthModelRefreshOutcome(existing, error = it) },
    )
