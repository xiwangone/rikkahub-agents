package me.rerere.rikkahub.data.datastore

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.ai.provider.AICORE_PROVIDER_ID
import me.rerere.ai.provider.LLAMACPP_PROVIDER_ID
import me.rerere.ai.provider.LITERT_PROVIDER_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import kotlin.uuid.Uuid

/**
 * Provider UI 描述。
 *
 * ProviderSetting（ai 模块）是纯数据层，不再携带 @Composable 描述；
 * 内置预设的展示文案集中在此注册表，按 provider id 索引。
 * 用户自建 provider 无注册项时回退为空描述（与此前 data class 默认值 {} 行为一致）。
 */
data class ProviderDescriptor(
    val description: @Composable () -> Unit = {},
    val shortDescription: @Composable () -> Unit = {},
)

object ProviderDescriptors {
    private val descriptors: Map<Uuid, ProviderDescriptor> = mapOf(
        AICORE_PROVIDER_ID to ProviderDescriptor(
            description = {
                Text(stringResource(R.string.aicore_provider_description))
            },
            shortDescription = {
                Text(stringResource(R.string.aicore_provider_short_description))
            },
        ),
        LITERT_PROVIDER_ID to ProviderDescriptor(
            description = {
                Text(stringResource(R.string.litert_provider_description))
            },
            shortDescription = {
                Text(stringResource(R.string.litert_provider_short_description))
            },
        ),
        LLAMACPP_PROVIDER_ID to ProviderDescriptor(
            description = {
                Text(stringResource(R.string.llamacpp_provider_description))
            },
            shortDescription = {
                Text(stringResource(R.string.llamacpp_provider_short_description))
            },
        ),
        DEFAULT_GEMINI_OAUTH_PROVIDER_ID to ProviderDescriptor(
            shortDescription = {
                Text(stringResource(R.string.gemini_provider_short_description))
            },
        ),
        Uuid.parse("56a94d29-c88b-41c5-8e09-38a7612d6cf8") to ProviderDescriptor( // 硅基流动
            description = {
                MarkdownBlock(
                    content = """
                    ${stringResource(R.string.silicon_flow_description)}
                    ${stringResource(R.string.silicon_flow_website)}
                """.trimIndent()
                )
            },
        ),
        // 两条同名 MiniMax 内置预设只差端点：卡片上副标题直接写域名区分，
        // 否则两张卡同名同图标同状态，用户点错就配错端点。域名是数据不是文案，
        // 不走 strings.xml。
        Uuid.parse("b4deabea-20fb-4101-a74c-65679c7e4754") to ProviderDescriptor( // MiniMax (api.minimaxi.com)
            shortDescription = {
                Text("api.minimaxi.com")
            },
        ),
        Uuid.parse("b55716c7-e465-4666-a788-4243aab13fb3") to ProviderDescriptor( // MiniMax (api.minimax.io)
            shortDescription = {
                Text("api.minimax.io")
            },
        ),
    )

    fun get(id: Uuid): ProviderDescriptor = descriptors[id] ?: ProviderDescriptor()
}
