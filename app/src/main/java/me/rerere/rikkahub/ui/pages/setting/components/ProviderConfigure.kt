package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.provider.OpenRouterRouting
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.data.datastore.ProviderDescriptors
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.vault.CredentialMeta
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultProviderKeyRefs
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.components.vault.BaseUrlRefState
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.ui.components.vault.baseUrlRefState
import me.rerere.rikkahub.ui.components.vault.baseUrlRefSupportingText
import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.UiSpacing
import me.rerere.rikkahub.utils.parseDecimalDoubleOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.koin.compose.koinInject

@Composable
fun ProviderConfigure(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    showTypeSwitcher: Boolean = false,
    onEdit: (provider: ProviderSetting) -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
        modifier = modifier,
    ) {
        if (showTypeSwitcher && !provider.builtIn) {
            CardGroup {
                formItem {
                    ConnectedChoiceButtons(
                        options = ProviderSetting.Types,
                        selected = provider.providerKey,
                        onSelect = { onEdit(provider.convertTo(it)) },
                    ) { type, selected ->
                        ConnectedChoiceLabel(text = providerTypeName(type), selected = selected)
                    }
                }
            }
        }

        when (provider) {
            is ProviderSetting.OpenAI -> {
                ProviderConfigureOpenAI(provider, onEdit)
            }

            is ProviderSetting.Google -> {
                ProviderConfigureGoogle(provider, onEdit)
            }

            is ProviderSetting.Claude -> {
                ProviderConfigureClaude(provider, onEdit)
            }

            is ProviderSetting.DeepSeek -> {
                ProviderConfigureDeepSeek(provider, onEdit)
            }

            is ProviderSetting.AICore -> {
                ProviderConfigureAICore(provider, onEdit)
            }

            is ProviderSetting.LiteRtLocal -> {
                ProviderConfigureLiteRT(provider, onEdit)
            }

            is ProviderSetting.Codex -> {
                Unit
            }

            is ProviderSetting.ChatGPT -> {
                Unit
            }

            is ProviderSetting.Grok -> {
                Unit
            }

            is ProviderSetting.Backend -> {
                BackendProviderConfigure(
                    provider = provider,
                    onEdit = onEdit,
                )
            }

            is ProviderSetting.GeminiOAuth -> {
                GeminiProviderConfigure(provider, onEdit)
            }

            is ProviderSetting.LlamaCppLocal -> {
                ProviderConfigureLlamaCpp(provider, onEdit)
            }
        }
    }
}

@Composable
internal fun providerTypeName(typeKey: String): String =
    when (typeKey) {
        "openai" -> "OpenAI"
        "openai_compatible" -> stringResource(R.string.setting_provider_page_type_openai_compatible)
        "google" -> "Google"
        "claude" -> "Claude"
        "deepseek" -> "DeepSeek"
        "backend" -> stringResource(R.string.backend_service)
        "codex" -> stringResource(R.string.setting_provider_page_type_subscription, "Codex")
        "chatgpt" -> stringResource(R.string.setting_provider_page_type_subscription, "ChatGPT")
        "grok" -> stringResource(R.string.setting_provider_page_type_subscription, "Grok")
        "gemini_oauth" -> stringResource(R.string.setting_provider_page_type_subscription, "Gemini")
        "aicore" -> "AICore"
        "local_litert" -> "LiteRtLocal"
        "local_llamacpp" -> "LlamaCppLocal"
        else -> typeKey
    }

@Suppress("CyclomaticComplexMethod")
fun ProviderSetting.convertTo(typeKey: String): ProviderSetting {
    if (this.providerKey == typeKey) return this

    // 切换类型时清空 models：旧类型的模型 id 留在新类型下，下次生成会直接 404 模型不存在。
    // id、名称、key、baseUrl 保留，模型需在新类型下拉取后重新添加。
    val (apiKey, sourceBaseUrl) = sourceApiKeyAndBaseUrl()
    val targetDefaultBaseUrl =
        when (typeKey) {
            "openai" -> ProviderSetting.OpenAI().baseUrl
            // 兼容入口没有默认端点：官方地址转过来要清空，逼用户填自己的；
            // 第三方地址转过来则保留（见 convertToTargetBaseUrl，空目标不是合法 URL 时原样返回）。
            "openai_compatible" -> ""
            "google" -> ProviderSetting.Google().baseUrl
            "claude" -> ProviderSetting.Claude().baseUrl
            "deepseek" -> ProviderSetting.DeepSeek().baseUrl
            "aicore" -> ""
            "local_litert" -> ""
            "local_llamacpp" -> ""
            "backend" -> ProviderSetting.Backend().baseUrl
            else -> error("Unsupported provider type: $typeKey")
        }
    val convertedBaseUrl = sourceBaseUrl.convertToTargetBaseUrl(targetDefaultBaseUrl)

    return when (typeKey) {
        // 官方与兼容是同一个类，只差默认 baseUrl（上面已按入口分开），构造完全一样。
        "openai", "openai_compatible" -> {
            ProviderSetting.OpenAI(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                customHeaders = this.customHeaders,
                builtIn = this.builtIn,
                apiKey = apiKey,
                baseUrl = convertedBaseUrl,
            )
        }

        "google" -> {
            ProviderSetting.Google(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                customHeaders = this.customHeaders,
                builtIn = this.builtIn,
                apiKey = apiKey,
                baseUrl = convertedBaseUrl,
            )
        }

        "claude" -> {
            ProviderSetting.Claude(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                customHeaders = this.customHeaders,
                builtIn = this.builtIn,
                apiKey = apiKey,
                baseUrl = convertedBaseUrl,
            )
        }

        "deepseek" -> {
            ProviderSetting.DeepSeek(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                customHeaders = this.customHeaders,
                builtIn = this.builtIn,
                apiKey = apiKey,
                baseUrl = convertedBaseUrl,
            )
        }

        "aicore" -> {
            ProviderSetting.AICore(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                builtIn = this.builtIn,
            )
        }

        "local_litert" -> {
            ProviderSetting.LiteRtLocal(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                builtIn = this.builtIn,
            )
        }

        "local_llamacpp" -> {
            ProviderSetting.LlamaCppLocal(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                builtIn = this.builtIn,
            )
        }

        "backend" -> {
            ProviderSetting.Backend(
                id = this.id,
                enabled = this.enabled,
                name = this.name,
                models = emptyList(),
                balanceOption = this.balanceOption,
                builtIn = this.builtIn,
                baseUrl = convertedBaseUrl,
            )
        }

        else -> {
            error("Unsupported provider type: $typeKey")
        }
    }
}

// 能从源提供商带过去的只有 key 与 baseUrl；其余本地/内置类型两者皆空。
private fun ProviderSetting.sourceApiKeyAndBaseUrl(): Pair<String, String> =
    when (this) {
        is ProviderSetting.OpenAI -> apiKey to baseUrl
        is ProviderSetting.Google -> apiKey to baseUrl
        is ProviderSetting.Claude -> apiKey to baseUrl
        is ProviderSetting.DeepSeek -> apiKey to baseUrl
        else -> "" to ""
    }

internal fun ProviderSetting.defaultBaseUrlForReset(): String {
    val defaultProvider = DEFAULT_PROVIDERS.find { it.id == id }
    if (defaultProvider != null) {
        when (this) {
            is ProviderSetting.OpenAI -> if (defaultProvider is ProviderSetting.OpenAI) return defaultProvider.baseUrl
            is ProviderSetting.Google -> if (defaultProvider is ProviderSetting.Google) return defaultProvider.baseUrl
            is ProviderSetting.Claude -> if (defaultProvider is ProviderSetting.Claude) return defaultProvider.baseUrl
            is ProviderSetting.DeepSeek -> if (defaultProvider is ProviderSetting.DeepSeek) return defaultProvider.baseUrl
            is ProviderSetting.AICore -> return ""
            is ProviderSetting.LiteRtLocal -> return ""
            is ProviderSetting.Codex -> return ""
            is ProviderSetting.ChatGPT -> return ""
            is ProviderSetting.Grok -> return ""
            is ProviderSetting.Backend -> return ""
            is ProviderSetting.GeminiOAuth -> return ""
            is ProviderSetting.LlamaCppLocal -> return ""
        }
    }
    return when (this) {
        is ProviderSetting.OpenAI -> ProviderSetting.OpenAI().baseUrl
        is ProviderSetting.Google -> ProviderSetting.Google().baseUrl
        is ProviderSetting.Claude -> ProviderSetting.Claude().baseUrl
        is ProviderSetting.DeepSeek -> ProviderSetting.DeepSeek().baseUrl
        is ProviderSetting.AICore -> ""
        is ProviderSetting.LiteRtLocal -> ""
        is ProviderSetting.Codex -> ""
        is ProviderSetting.ChatGPT -> ""
        is ProviderSetting.Grok -> ""
        is ProviderSetting.Backend -> ProviderSetting.Backend().baseUrl
        is ProviderSetting.GeminiOAuth -> ""
        is ProviderSetting.LlamaCppLocal -> ""
    }
}

internal fun ProviderSetting.resetBaseUrlToDefault(): ProviderSetting {
    val defaultBaseUrl = defaultBaseUrlForReset()
    return when (this) {
        is ProviderSetting.OpenAI -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Google -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.Claude -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.DeepSeek -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.AICore -> this
        is ProviderSetting.LiteRtLocal -> this
        is ProviderSetting.Codex -> this
        is ProviderSetting.ChatGPT -> this
        is ProviderSetting.Grok -> this
        is ProviderSetting.Backend -> this.copy(baseUrl = defaultBaseUrl)
        is ProviderSetting.GeminiOAuth -> this
        is ProviderSetting.LlamaCppLocal -> this
    }
}

internal fun ProviderSetting.isUsingDefaultBaseUrl(): Boolean {
    val baseUrl =
        when (this) {
            is ProviderSetting.OpenAI -> this.baseUrl
            is ProviderSetting.Google -> this.baseUrl
            is ProviderSetting.Claude -> this.baseUrl
            is ProviderSetting.DeepSeek -> this.baseUrl
            is ProviderSetting.AICore -> return true
            is ProviderSetting.LiteRtLocal -> return true
            is ProviderSetting.Codex -> return true
            is ProviderSetting.ChatGPT -> return true
            is ProviderSetting.Grok -> return true
            is ProviderSetting.Backend -> this.baseUrl
            is ProviderSetting.GeminiOAuth -> return true
            is ProviderSetting.LlamaCppLocal -> return true
        }
    return baseUrl == defaultBaseUrlForReset()
}

internal fun resetBaseUrlButton(
    provider: ProviderSetting,
    onReset: () -> Unit,
): (@Composable () -> Unit)? {
    if (provider.isUsingDefaultBaseUrl()) return null
    return {
        IconButton(onClick = onReset) {
            Icon(
                imageVector = HugeIcons.Refresh03,
                contentDescription = stringResource(R.string.setting_model_page_reset_to_default),
            )
        }
    }
}

private fun String.convertToTargetBaseUrl(targetDefaultBaseUrl: String): String {
    val sourceUrl = this.toHttpUrlOrNull() ?: return this
    val sourceHost = sourceUrl.host.lowercase()
    if (sourceHost in OFFICIAL_PROVIDER_HOSTS) return targetDefaultBaseUrl
    val targetUrl = targetDefaultBaseUrl.toHttpUrlOrNull() ?: return this
    val convertedPath = sourceUrl.encodedPath.convertToTargetPath(targetUrl.encodedPath)
    return sourceUrl
        .newBuilder()
        .encodedPath(convertedPath)
        .build()
        .toString()
}

private fun String.convertToTargetPath(targetPath: String): String {
    val source = this.normalizePath()
    val target = targetPath.normalizePath()
    val replaced =
        when {
            source.lowercase().endsWith(V1_BETA_SUFFIX) -> source.dropLast(V1_BETA_SUFFIX.length) + target
            source.lowercase().endsWith(V1_SUFFIX) -> source.dropLast(V1_SUFFIX.length) + target
            source.isBlank() -> target
            else -> source + target
        }
    return replaced.normalizePath()
}

private fun String.normalizePath(): String {
    val value = this.trim()
    if (value.isEmpty() || value == "/") return ""
    val path = if (value.startsWith("/")) value else "/$value"
    return path.trimEnd('/')
}

/**
 * baseUrl 静态校验：`$$名字.endpoint` 引用不是 URL，但解析后才是；
 * 引用本身的合法性由运行时解析决定，这里不把它标红。
 */
internal fun String.isValidBaseUrl(): Boolean = startsWith("\$\$") || this.toHttpUrlOrNull() != null

/**
 * 新建提供商保存前的校验：名字必填；baseUrl 必须是合法地址，
 * OpenAI/Google/Claude/DeepSeek 留空也不行（空地址保存后所有请求都会失败），只有 Backend 允许留空。
 */
internal enum class NewProviderValidationError {
    NAME_REQUIRED,
    INVALID_BASE_URL,
}

internal fun ProviderSetting.validateForCreate(): NewProviderValidationError? {
    // 基类没有 baseUrl 字段：按子类取原始值（不解析 $$ 引用，与字段级标红口径一致）。
    val rawBaseUrl = when (this) {
        is ProviderSetting.OpenAI -> baseUrl
        is ProviderSetting.Google -> baseUrl
        is ProviderSetting.Claude -> baseUrl
        is ProviderSetting.DeepSeek -> baseUrl
        is ProviderSetting.Backend -> baseUrl
        else -> null
    }
    return when {
        name.trim().isEmpty() -> NewProviderValidationError.NAME_REQUIRED
        rawBaseUrl == null -> null
        rawBaseUrl.isBlank() ->
            if (this is ProviderSetting.Backend) null else NewProviderValidationError.INVALID_BASE_URL
        !rawBaseUrl.isValidBaseUrl() -> NewProviderValidationError.INVALID_BASE_URL
        else -> null
    }
}

/**
 * 端点写回凭证库的守门条件：空值、未改动、非法地址一律不写。
 *
 * 端点只存在凭证库里，写成非法值之后没有第二份可回滚，所以宁可跳过这次写回、
 * 让输入框继续标红，等改成合法地址再写。
 */
internal fun shouldWriteBackEndpoint(draft: String, original: String): Boolean {
    val next = draft.trim()
    return next.isNotEmpty() && next != original && next.isValidBaseUrl()
}

/**
 * 端点写回凭证库：把新地址写进该凭证的 endpoint 元数据（key 与端点成对存放）。
 * 守门与失败提示由调用方负责（[shouldWriteBackEndpoint] / Toast）。
 */
internal suspend fun writeBackEndpointToVault(
    vaultRepository: CredentialVaultRepository,
    name: String,
    next: String,
) {
    val entry = vaultRepository.getByName(name) ?: return
    val meta = CredentialMeta.decode(entry.metaJson) + ("endpoint" to next)
    vaultRepository.save(
        name = name,
        value = "",
        description = entry.description,
        group = entry.grp,
        publicKey = entry.publicKey,
        type = entry.type,
        metaJson = CredentialMeta.encode(meta),
    )
}

private const val OPENAI_OFFICIAL_HOST = "api.openai.com"
private const val GOOGLE_OFFICIAL_HOST = "generativelanguage.googleapis.com"
private const val CLAUDE_OFFICIAL_HOST = "api.anthropic.com"
private const val DEEPSEEK_OFFICIAL_HOST = "api.deepseek.com"
private const val V1_SUFFIX = "/v1"
private const val V1_BETA_SUFFIX = "/v1beta"
private val OFFICIAL_PROVIDER_HOSTS =
    setOf(
        OPENAI_OFFICIAL_HOST,
        GOOGLE_OFFICIAL_HOST,
        CLAUDE_OFFICIAL_HOST,
        DEEPSEEK_OFFICIAL_HOST,
    )

@Composable
private fun ProviderConfigureOpenAI(
    provider: ProviderSetting.OpenAI,
    onEdit: (provider: ProviderSetting.OpenAI) -> Unit,
) {
    val toaster = LocalToaster.current
    val responseAPIWarning = stringResource(R.string.setting_provider_page_response_api_warning)
    // 端点可能是 $$名字.endpoint 引用：host 判断按解析后的地址算（解析不到时原样返回，行为不变）
    val resolvedBaseUrlHost = VaultProviderKeyRefs.resolveValue(provider.baseUrl).toHttpUrlOrNull()?.host

    ProviderDescriptors.get(provider.id).description()

    CardGroup {
        switchItem(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_enable)) },
        )
    }

    CardGroup {
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_name)) },
        ) {
            SettingTextField(
                value = provider.name,
                onValueChange = { onEdit(provider.copy(name = it)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        formItem {
            SecretRefField(
                value = provider.apiKey,
                onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
                label = stringResource(R.string.setting_provider_page_api_key),
                nameHint = provider.name,
                // 描述带上来源：提供商名 + 端点（有值时）。库里只看得到描述，
                // 多条都写“API 密钥”时无法分辨是哪家、连的是哪个地址。
                description = listOfNotNull(
                    provider.name.takeIf { it.isNotBlank() },
                    stringResource(R.string.setting_provider_page_api_key),
                    provider.baseUrl.takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                groupHint = "AI",
                importType = CredentialType.API_KEY,
                // 自定义端点才入库：默认地址不需要存引用（重置后就是它）
                endpointHint = provider.baseUrl.takeIf {
                    it.isNotBlank() && it != provider.defaultBaseUrlForReset()
                },
                onEndpointStored = { apiKeyRef, endpointRef ->
                    onEdit(provider.copy(apiKey = apiKeyRef, baseUrl = endpointRef))
                },
            )
        }
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        ) {
            // 端点入库后配置里存的是 `$$名字.endpoint`：主字段显示真实地址且可编辑，
            // 引用名放到下面作存储位置；编辑结果写回该凭证的 endpoint 元数据，
            // key 与端点仍成对存放（换 key / 恢复备份时一起走）。
            val baseUrlRef = baseUrlRefState(provider.baseUrl)
            val baseUrlRefName = when (baseUrlRef) {
                null -> null
                else -> provider.baseUrl.removePrefix("\$\$").removeSuffix(".endpoint")
            }
            val resolvedUrl = (baseUrlRef as? BaseUrlRefState.Resolved)?.url
            var baseUrlDraft by remember(provider.baseUrl) {
                mutableStateOf(resolvedUrl ?: provider.baseUrl)
            }
            val vaultRepository: CredentialVaultRepository = koinInject()
            val baseUrlSaveFailedMsg = stringResource(R.string.setting_provider_page_api_base_url_save_failed)
            LaunchedEffect(baseUrlDraft, baseUrlRefName) {
                val name = baseUrlRefName ?: return@LaunchedEffect
                val original = resolvedUrl ?: return@LaunchedEffect
                if (!shouldWriteBackEndpoint(baseUrlDraft, original)) return@LaunchedEffect
                val next = baseUrlDraft.trim()
                delay(600)
                runCatching {
                    writeBackEndpointToVault(vaultRepository, name, next)
                }.onFailure { e ->
                    // 写回失败必须可见：否则用户以为改了地址，实际库里还是旧的
                    if (e is CancellationException) throw e
                    toaster.show(message = baseUrlSaveFailedMsg, type = ToastType.Error)
                }
            }
            // 离页时把未落盘的改动刷掉：防抖的 600ms 还没到就离页，LaunchedEffect 会被取消、
            // 改动只留在输入框的草稿里，凭证库仍是旧地址。AppScope 退页不取消，进程杀才停。
            val appScope: AppScope = koinInject()
            val latestDraft by rememberUpdatedState(baseUrlDraft)
            val latestRefName by rememberUpdatedState(baseUrlRefName)
            val latestOriginal by rememberUpdatedState(resolvedUrl)
            DisposableEffect(Unit) {
                onDispose {
                    val name = latestRefName ?: return@onDispose
                    val original = latestOriginal ?: return@onDispose
                    val draft = latestDraft
                    if (!shouldWriteBackEndpoint(draft, original)) return@onDispose
                    appScope.launch(Dispatchers.IO) {
                        runCatching {
                            writeBackEndpointToVault(vaultRepository, name, draft.trim())
                        }.onFailure { e ->
                            // 离页后无法再弹 Toast，记日志；防抖路径的失败仍走 Toast。
                            AppLog.w("ProviderConfigure", "endpoint flush on dispose failed", e)
                        }
                    }
                }
            }
            SettingTextField(
                value = baseUrlDraft,
                onValueChange = { input ->
                    baseUrlDraft = input
                    // 非引用态、或引用已失效（解析不到）时直接写配置，避免改动被悄悄丢掉
                    if (baseUrlRefName == null || baseUrlRef is BaseUrlRefState.Unresolved) {
                        onEdit(provider.copy(baseUrl = input.trim()))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                isError = baseUrlDraft.isNotBlank() && !baseUrlDraft.isValidBaseUrl(),
                supportingText = if (baseUrlRefName != null) {
                    { Text("\$\$$baseUrlRefName.endpoint") }
                } else {
                    baseUrlRefSupportingText(provider.baseUrl)
                },
                trailingIcon =
                    resetBaseUrlButton(provider) {
                        onEdit(provider.copy(baseUrl = provider.defaultBaseUrlForReset()))
                    },
            )
        }
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_api_path)) },
        ) {
            DeferredTextField(
                value = if (provider.useResponseApi) provider.responsesPath else provider.chatCompletionsPath,
                onCommit = {
                    onEdit(
                        if (provider.useResponseApi) {
                            provider.copy(responsesPath = it)
                        } else {
                            provider.copy(chatCompletionsPath = it)
                        },
                    )
                    true
                },
                transform = { it.trim() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !provider.builtIn,
            )
        }
    }

    CardGroup {
        switchItem(
            checked = provider.useResponseApi,
            onCheckedChange = {
                onEdit(provider.copy(useResponseApi = it))
                if (it && resolvedBaseUrlHost != "api.openai.com") {
                    toaster.show(message = responseAPIWarning, type = ToastType.Warning)
                }
            },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_response_api)) },
        )
        switchItem(
            checked = provider.includeHistoryReasoning,
            onCheckedChange = { onEdit(provider.copy(includeHistoryReasoning = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_include_history_reasoning)) },
        )
        if (resolvedBaseUrlHost == "openrouter.ai") {
            switchItem(
                checked = provider.promptCaching,
                onCheckedChange = { onEdit(provider.copy(promptCaching = it)) },
                headlineContent = { Text(stringResource(R.string.setting_provider_page_claude_prompt_caching)) },
            )
        }
    }

    if (resolvedBaseUrlHost == "openrouter.ai") {
        OpenRouterRoutingSection(
            routing = provider.routing,
            onChange = { onEdit(provider.copy(routing = it)) },
        )
    }
}

@Composable
private fun ProviderConfigureDeepSeek(
    provider: ProviderSetting.DeepSeek,
    onEdit: (provider: ProviderSetting.DeepSeek) -> Unit,
) {
    val toaster = LocalToaster.current

    CardGroup {
        switchItem(
            checked = provider.enabled,
            onCheckedChange = { onEdit(provider.copy(enabled = it)) },
            headlineContent = { Text(stringResource(R.string.setting_provider_page_enable)) },
        )
    }

    CardGroup {
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_name)) },
        ) {
            SettingTextField(
                value = provider.name,
                onValueChange = { onEdit(provider.copy(name = it)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
        }
        formItem {
            SecretRefField(
                value = provider.apiKey,
                onValueChange = { onEdit(provider.copy(apiKey = it.trim())) },
                label = stringResource(R.string.setting_provider_page_api_key),
                nameHint = provider.name,
                description = listOfNotNull(
                    provider.name.takeIf { it.isNotBlank() },
                    stringResource(R.string.setting_provider_page_api_key),
                    provider.baseUrl.takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                groupHint = "AI",
                importType = CredentialType.API_KEY,
                endpointHint = provider.baseUrl.takeIf {
                    it.isNotBlank() && it != provider.defaultBaseUrlForReset()
                },
                onEndpointStored = { apiKeyRef, endpointRef ->
                    onEdit(provider.copy(apiKey = apiKeyRef, baseUrl = endpointRef))
                },
            )
        }
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_api_base_url)) },
        ) {
            val baseUrlRef = baseUrlRefState(provider.baseUrl)
            val baseUrlRefName = when (baseUrlRef) {
                null -> null
                else -> provider.baseUrl.removePrefix("\$\$").removeSuffix(".endpoint")
            }
            val resolvedUrl = (baseUrlRef as? BaseUrlRefState.Resolved)?.url
            var baseUrlDraft by remember(provider.baseUrl) {
                mutableStateOf(resolvedUrl ?: provider.baseUrl)
            }
            val vaultRepository: CredentialVaultRepository = koinInject()
            val baseUrlSaveFailedMsg = stringResource(R.string.setting_provider_page_api_base_url_save_failed)
            LaunchedEffect(baseUrlDraft, baseUrlRefName) {
                val name = baseUrlRefName ?: return@LaunchedEffect
                val original = resolvedUrl ?: return@LaunchedEffect
                if (!shouldWriteBackEndpoint(baseUrlDraft, original)) return@LaunchedEffect
                val next = baseUrlDraft.trim()
                delay(600)
                runCatching {
                    writeBackEndpointToVault(vaultRepository, name, next)
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    toaster.show(message = baseUrlSaveFailedMsg, type = ToastType.Error)
                }
            }
            // 离页时把未落盘的改动刷掉：防抖的 600ms 还没到就离页，LaunchedEffect 会被取消、
            // 改动只留在输入框的草稿里，凭证库仍是旧地址。AppScope 退页不取消，进程杀才停。
            val appScope: AppScope = koinInject()
            val latestDraft by rememberUpdatedState(baseUrlDraft)
            val latestRefName by rememberUpdatedState(baseUrlRefName)
            val latestOriginal by rememberUpdatedState(resolvedUrl)
            DisposableEffect(Unit) {
                onDispose {
                    val name = latestRefName ?: return@onDispose
                    val original = latestOriginal ?: return@onDispose
                    val draft = latestDraft
                    if (!shouldWriteBackEndpoint(draft, original)) return@onDispose
                    appScope.launch(Dispatchers.IO) {
                        runCatching {
                            writeBackEndpointToVault(vaultRepository, name, draft.trim())
                        }.onFailure { e ->
                            // 离页后无法再弹 Toast，记日志；防抖路径的失败仍走 Toast。
                            AppLog.w("ProviderConfigure", "endpoint flush on dispose failed", e)
                        }
                    }
                }
            }
            SettingTextField(
                value = baseUrlDraft,
                onValueChange = { input ->
                    baseUrlDraft = input
                    if (baseUrlRefName == null || baseUrlRef is BaseUrlRefState.Unresolved) {
                        onEdit(provider.copy(baseUrl = input.trim()))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                isError = baseUrlDraft.isNotBlank() && !baseUrlDraft.isValidBaseUrl(),
                supportingText = if (baseUrlRefName != null) {
                    { Text("\$\$$baseUrlRefName.endpoint") }
                } else {
                    baseUrlRefSupportingText(provider.baseUrl)
                },
                trailingIcon =
                    resetBaseUrlButton(provider) {
                        onEdit(provider.copy(baseUrl = provider.defaultBaseUrlForReset()))
                    },
            )
        }
        formItem(
            headlineContent = { Text(stringResource(R.string.setting_provider_page_api_path)) },
        ) {
            DeferredTextField(
                value = provider.chatCompletionsPath,
                onCommit = { onEdit(provider.copy(chatCompletionsPath = it)); true },
                transform = { it.trim() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !provider.builtIn,
            )
        }
    }
}

@Composable
private fun OpenRouterRoutingSection(
    routing: OpenRouterRouting,
    onChange: (OpenRouterRouting) -> Unit,
) {
    fun listToText(list: List<String>) = list.joinToString(", ")

    fun textToList(text: String) = text.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    CardGroup(title = { Text(stringResource(R.string.openrouter_routing_section_title)) }) {
        formItem {
            val sortOptions = listOf(null, "price", "throughput", "latency")
            val sortLabels =
                listOf(
                    stringResource(R.string.openrouter_routing_sort_auto),
                    stringResource(R.string.openrouter_routing_sort_price),
                    stringResource(R.string.openrouter_routing_sort_throughput),
                    stringResource(R.string.openrouter_routing_sort_latency),
                )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                sortOptions.forEachIndexed { index, option ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = sortOptions.size),
                        selected = routing.sort == option,
                        onClick = { onChange(routing.copy(sort = option)) },
                        label = {
                            Text(
                                sortLabels[index],
                                maxLines = 1,
                                overflow = TextOverflow.Clip,
                                autoSize =
                                    TextAutoSize.StepBased(
                                        minFontSize = 9.sp,
                                        maxFontSize = 14.sp,
                                        stepSize = 1.sp,
                                    ),
                            )
                        },
                    )
                }
            }
        }
        formItem {
            SettingTextField(
                value = listToText(routing.order),
                onValueChange = { onChange(routing.copy(order = textToList(it))) },
                label = { Text(stringResource(R.string.openrouter_routing_provider_order_label)) },
                placeholder = { Text(stringResource(R.string.openrouter_routing_order_placeholder)) },
                modifier = Modifier.fillMaxWidth(),
            )
            SettingTextField(
                value = listToText(routing.only),
                onValueChange = { onChange(routing.copy(only = textToList(it))) },
                label = { Text(stringResource(R.string.openrouter_routing_only_label)) },
                modifier = Modifier.fillMaxWidth(),
            )
            SettingTextField(
                value = listToText(routing.ignore),
                onValueChange = { onChange(routing.copy(ignore = textToList(it))) },
                label = { Text(stringResource(R.string.openrouter_routing_ignore_label)) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        switchItem(
            checked = routing.allowFallbacks,
            onCheckedChange = { onChange(routing.copy(allowFallbacks = it)) },
            headlineContent = { Text(stringResource(R.string.openrouter_routing_allow_fallbacks)) },
        )
        switchItem(
            checked = routing.requireParameters,
            onCheckedChange = { onChange(routing.copy(requireParameters = it)) },
            headlineContent = { Text(stringResource(R.string.openrouter_routing_require_parameters)) },
        )
        switchItem(
            checked = routing.dataCollection == "deny",
            onCheckedChange = { onChange(routing.copy(dataCollection = if (it) "deny" else null)) },
            headlineContent = { Text(stringResource(R.string.openrouter_routing_block_data_collecting)) },
        )
        switchItem(
            checked = routing.zdr,
            onCheckedChange = { onChange(routing.copy(zdr = it)) },
            headlineContent = { Text(stringResource(R.string.openrouter_routing_zdr)) },
        )
        formItem(
            supportingContent = { Text(stringResource(R.string.openrouter_routing_max_price_hint)) },
        ) {
            var promptPriceText by remember { mutableStateOf(routing.maxPricePrompt?.toString() ?: "") }
            var completionPriceText by remember { mutableStateOf(routing.maxPriceCompletion?.toString() ?: "") }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight)) {
                SettingTextField(
                    value = promptPriceText,
                    onValueChange = {
                        promptPriceText = it
                        onChange(routing.copy(maxPricePrompt = it.parseDecimalDoubleOrNull()))
                    },
                    label = { Text(stringResource(R.string.openrouter_routing_max_prompt_label)) },
                    singleLine = true,
                    trailingIcon = {
                        if (promptPriceText.isNotEmpty()) {
                            IconButton(onClick = {
                                promptPriceText = ""
                                onChange(routing.copy(maxPricePrompt = null))
                            }) {
                                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.openrouter_routing_clear))
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                SettingTextField(
                    value = completionPriceText,
                    onValueChange = {
                        completionPriceText = it
                        onChange(routing.copy(maxPriceCompletion = it.parseDecimalDoubleOrNull()))
                    },
                    label = { Text(stringResource(R.string.openrouter_routing_max_completion_label)) },
                    singleLine = true,
                    trailingIcon = {
                        if (completionPriceText.isNotEmpty()) {
                            IconButton(onClick = {
                                completionPriceText = ""
                                onChange(routing.copy(maxPriceCompletion = null))
                            }) {
                                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.openrouter_routing_clear))
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            SettingTextField(
                value = listToText(routing.quantizations),
                onValueChange = { onChange(routing.copy(quantizations = textToList(it))) },
                label = { Text(stringResource(R.string.openrouter_routing_quantizations_label)) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
