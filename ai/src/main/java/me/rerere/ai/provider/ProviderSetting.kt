package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.uuid.Uuid

@Serializable
data class BalanceField(
    /** 显示标签（如「月度余额」）；留空则只显示值 */
    val label: String = "",
    /** JSON 表达式（支持 a.b / a[0] 与算术） */
    val path: String = "",
    /** 值前缀（单位，如 `$`） */
    val unit: String = "",
    /** 值后缀（如 `/14`） */
    val suffix: String = "",
)

@Serializable
data class BalanceOption(
    val enabled: Boolean = false, // 是否开启余额获取功能
    /**
     * 余额接口地址：相对路径（拼在 provider baseUrl 后）、http(s) 绝对地址，
     * 或含 `{{baseUrl}}` / `{{apiKey}}` 模板变量的地址。
     */
    val apiPath: String = "",
    /** 单字段的 JSON 表达式（旧配置沿用；[fields] 非空时忽略） */
    val resultPath: String = "",
    /** 多字段展示（如 月度余额 / 5h 窗口 / 周窗口）；为空时回退到 [resultPath] */
    val fields: List<BalanceField> = emptyList(),
    /** 请求方法，只支持 GET / POST；旧配置缺省 GET。 */
    val method: String = "GET",
    /**
     * 自定义请求头（复用 [CustomHeader]）；值可写 `{{apiKey}}` / `{{baseUrl}}` 模板
     * 或 `$$凭证名` 引用。为空时按旧行为自动带 `Authorization: Bearer <key>`；
     * 自定义了 Authorization 时以自定义为准、不再叠加默认头。
     */
    val headers: List<CustomHeader> = emptyList(),
    /** POST 请求体（JSON 文本，可含模板变量）；为空时发 `{}`。GET 时忽略。 */
    val body: String = "",
)

@Serializable
enum class ClaudePromptCacheTtl(val apiValue: String?) {
    @SerialName("5m")
    FIVE_MINUTES(null),

    @SerialName("1h")
    ONE_HOUR("1h")
}

/**
 * 是否支持模型内置联网搜索（[BuiltInTools.Search]）。
 *
 * OpenAI 兼容提供商只有 Responses API 有 `web_search` 工具，Chat Completions 没有。
 * GeminiOAuth 走 Google 的请求实现、ChatGPT 订阅走顶层 web_search 工具，同样支持；Codex/Grok 未实现内置搜索，
 * AICore 与本地模型是端侧模型、Backend 是自定义后端，均不支持。
 */
val ProviderSetting.supportsBuiltInSearch: Boolean
    get() = when (this) {
        is ProviderSetting.OpenAI -> useResponseApi
        is ProviderSetting.Google -> true
        is ProviderSetting.Claude -> true
        is ProviderSetting.GeminiOAuth -> true
        is ProviderSetting.AICore -> false
        is ProviderSetting.LiteRtLocal -> false
        is ProviderSetting.LlamaCppLocal -> false
        is ProviderSetting.Codex -> false
        is ProviderSetting.Grok -> false
        is ProviderSetting.ChatGPT -> true
        is ProviderSetting.DeepSeek -> false
        is ProviderSetting.Backend -> false
    }

@Serializable
sealed class ProviderSetting {
    abstract val id: Uuid
    abstract val enabled: Boolean
    abstract val name: String
    abstract val models: List<Model>
    abstract val balanceOption: BalanceOption
    abstract val customHeaders: List<CustomHeader>

    abstract val builtIn: Boolean
    /** Provider 注册键:getProviderByType 经此键查表,加新 provider 只需声明子类 */
    abstract val providerKey: String

    abstract fun addModel(model: Model): ProviderSetting
    abstract fun editModel(model: Model): ProviderSetting
    abstract fun delModel(model: Model): ProviderSetting
    abstract fun moveMove(from: Int, to: Int): ProviderSetting
    abstract fun copyProvider(
        id: Uuid = this.id,
        enabled: Boolean = this.enabled,
        name: String = this.name,
        models: List<Model> = this.models,
        balanceOption: BalanceOption = this.balanceOption,
        customHeaders: List<CustomHeader> = this.customHeaders,
        builtIn: Boolean = this.builtIn,
    ): ProviderSetting

    @Serializable
    @SerialName("openai")
    data class OpenAI(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "OpenAI",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        var apiKey: String = "",
        var baseUrl: String = "https://api.openai.com/v1",
        var chatCompletionsPath: String = "/chat/completions",
        var useResponseApi: Boolean = false,
        // OpenRouter only: emit per-block cache_control breakpoints. Anthropic/Gemini/Qwen
        // need them explicitly; auto-caching providers have the field stripped upstream, so
        // it is applied to every model on the OpenRouter host. See ChatCompletionsAPI.
        var promptCaching: Boolean = true,
        var includeHistoryReasoning: Boolean = true,
        // OpenRouter only: provider-routing preferences emitted as the `provider` object.
        var routing: OpenRouterRouting = OpenRouterRouting(),
        var responsesPath: String = "/responses",
    ) : ProviderSetting() {
        override val providerKey = "openai"

        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                builtIn = builtIn,
                balanceOption = balanceOption,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("google")
    data class Google(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "Google",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        var apiKey: String = "",
        var baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
        var vertexAI: Boolean = false,
        var useServiceAccount: Boolean = false,
        var privateKey: String = "", // only for vertex AI service account
        var serviceAccountEmail: String = "", // only for vertex AI service account
        var location: String = "us-central1", // only for vertex AI service account
        var projectId: String = "", // only for vertex AI service account
        var useInteractionsApi: Boolean = false, // vertex AI: service account + global/us/eu location only
    ) : ProviderSetting() {
        override val providerKey = "google"

        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                builtIn = builtIn,
                balanceOption = balanceOption,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("claude")
    data class Claude(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "Claude",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        var apiKey: String = "",
        var baseUrl: String = "https://api.anthropic.com/v1",
        var promptCaching: Boolean = true,  // ~10% input rate on cache hits, near-pure win
        var promptCacheTtl: ClaudePromptCacheTtl = ClaudePromptCacheTtl.FIVE_MINUTES,
    ) : ProviderSetting() {
        override val providerKey = "claude"

        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                balanceOption = balanceOption,
                builtIn = builtIn,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("deepseek")
    data class DeepSeek(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = true,
        override var name: String = "DeepSeek",
        override var models: List<Model> = DEEPSEEK_DEFAULT_MODELS,
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        var apiKey: String = "",
        var baseUrl: String = "https://api.deepseek.com/v1",
        var chatCompletionsPath: String = "/chat/completions",
    ) : ProviderSetting() {
        override val providerKey = "deepseek"

        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                builtIn = builtIn,
                balanceOption = balanceOption,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("aicore")
    data class AICore(
        override var id: Uuid = AICORE_PROVIDER_ID,
        override var enabled: Boolean = true,
        override var name: String = "AICore (on-device)",
        override var models: List<Model> = AICORE_DEFAULT_MODELS,
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
        // Defaults to PREVIEW because the STABLE feature ID is missing on most current
        // AICore beta channels — PREVIEW is what actually resolves to a working model on
        // Pixel 8/9/10 today. Users can flip back to STABLE once Google promotes it.
        var releaseStage: AICoreReleaseStage = AICoreReleaseStage.PREVIEW,
    ) : ProviderSetting() {
        override val providerKey = "aicore"

        override fun addModel(model: Model): ProviderSetting = this // synthetic models, no add
        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model else it })
        }

        override fun delModel(model: Model): ProviderSetting = this // synthetic models, no delete

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val m = removeAt(from)
                add(to, m)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                builtIn = builtIn,
                balanceOption = balanceOption,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("local_litert")
    data class LiteRtLocal(
        override var id: Uuid = LITERT_PROVIDER_ID,
        override var enabled: Boolean = false,
        override var name: String = "Local · LiteRT",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
    ) : ProviderSetting() {
        override val providerKey = "local_litert"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)
        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model else it })
        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })
        override fun moveMove(from: Int, to: Int): ProviderSetting =
            copy(models = models.toMutableList().apply { add(to, removeAt(from)) })
        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting = copy(
            id = id, enabled = enabled, name = name, models = models,
            builtIn = builtIn,
            balanceOption = balanceOption,
            customHeaders = customHeaders,
        )
    }

    @Serializable
    @SerialName("local_llamacpp")
    data class LlamaCppLocal(
        override var id: Uuid = LLAMACPP_PROVIDER_ID,
        override var enabled: Boolean = false,
        override var name: String = "Local · llama.cpp",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
    ) : ProviderSetting() {
        override val providerKey = "local_llamacpp"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)
        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model else it })
        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })
        override fun moveMove(from: Int, to: Int): ProviderSetting =
            copy(models = models.toMutableList().apply { add(to, removeAt(from)) })
        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting = copy(
            id = id, enabled = enabled, name = name, models = models,
            builtIn = builtIn,
            balanceOption = balanceOption,
            customHeaders = customHeaders,
        )
    }

    @Serializable
    @SerialName("codex")
    data class Codex(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = false,
        override var name: String = "Codex",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
    ) : ProviderSetting() {
        override val providerKey = "codex"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                balanceOption = balanceOption,
                builtIn = builtIn,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("chatgpt")
    data class ChatGPT(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = false,
        override var name: String = "ChatGPT",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
    ) : ProviderSetting() {
        override val providerKey = "chatgpt"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                balanceOption = balanceOption,
                builtIn = builtIn,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("grok")
    data class Grok(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = false,
        override var name: String = "Grok",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
    ) : ProviderSetting() {
        override val providerKey = "grok"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                balanceOption = balanceOption,
                builtIn = builtIn,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("gemini_oauth")
    data class GeminiOAuth(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = false,
        override var name: String = "Gemini OAuth",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
    ) : ProviderSetting() {
        override val providerKey = "gemini_oauth"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                balanceOption = balanceOption,
                builtIn = builtIn,
                customHeaders = customHeaders,
            )
        }
    }

    @Serializable
    @SerialName("backend")
    data class Backend(
        override var id: Uuid = Uuid.random(),
        override var enabled: Boolean = false,
        override var name: String = "Backend Service",
        override var models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        // ── 后端类型：backend（专有 SSE）| custom（自定义 HTTP）| cli（命令行）──
        var backendType: String = "backend",
        // ── CLI 后端（backendType=cli）：命令行模板，{prompt} 为提示词占位符 ──
        var cliCommand: String = "",
        // ── CLI 后端：SSH 主机名（SshHostRepository 的 name）；空 = 本地 Termux 执行 ──
        var cliSshHost: String = "",
        var baseUrl: String = "",
        var username: String = "",
        var password: String = "",
        var token: String = "",
        // ── 连接方式：serve（HTTP/SSE 直连）| ssh（SSH 反向隧道）──
        var connectionMode: String = "serve",
        // ── Web 桥（手机 Web 服务反向隧道到 ECS，供 backend 访问）──
        var webBridgeEnabled: Boolean = false,
        var webBridgeEcsHost: String = "",
        var webBridgeEcsPort: Int = 22,
        var webBridgeEcsUser: String = "root",
        var webBridgeRemotePort: Int = 8080,
        var webBridgeLocalPort: Int = 8080,
        var webBridgePrivateKeyPath: String = "",
        var webBridgePassword: String = "",
    ) : ProviderSetting() {
        override val providerKey = "backend"

        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(
                models =
                    models.map {
                        if (it.id == model.id) model.copy() else it
                    },
            )

        override fun delModel(model: Model): ProviderSetting = copy(models = models.filter { it.id != model.id })

        override fun moveMove(
            from: Int,
            to: Int,
        ): ProviderSetting =
            copy(
                models =
                    models.toMutableList().apply {
                        val model = removeAt(from)
                        add(to, model)
                    },
            )

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
        ): ProviderSetting =
            copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                builtIn = builtIn,
                balanceOption = balanceOption,
                customHeaders = customHeaders,
            )
    }

    companion object {
        // Types presented to the user when converting a provider (the type segmented
        // row in ProviderConfigure) and, together with the subscription entries,
        // in the add-provider sheet. AICore is intentionally NOT in this list: it
        // is a singleton built-in (one per device, synthesized from the AICore
        // system app), so the "type segmented row" inside the Add-Provider dialog
        // and ProviderConfigure should not offer it as a choice.
        // Including it overflowed the dialog width and wrapped the OpenAI / Google labels
        // onto two lines on a Pixel 10 Pro.
        // The subscription types (codex / grok / gemini_oauth) are NOT in this list
        // either: convertTo cannot build them from an apiKey/baseUrl pair, so the
        // sheet constructs them directly instead of going through convertTo.
        // 元素是 providerKey 字符串（= 各子类 @SerialName 字面量，与子类里 `override val providerKey`
        // 一致）：KClass 相等匹配在 R8 优化后的 release 包里不可靠，查找/显示一律用该稳定字符串。
        val Types by lazy {
            listOf(
                "openai",
                "google",
                "claude",
                "deepseek",
                "backend",
            )
        }
    }
}

@Serializable
enum class AICoreReleaseStage { STABLE, PREVIEW }

// Stable IDs for the synthetic AICore provider + models so saved settings and
// conversations referencing them survive app re-installs and provider re-seeds.
val AICORE_PROVIDER_ID: Uuid = Uuid.parse("a1c0a1c0-1234-4111-a000-000000000001")
val LITERT_PROVIDER_ID: Uuid = Uuid.parse("11111111-aaaa-bbbb-cccc-000000000002")
val LLAMACPP_PROVIDER_ID: Uuid = Uuid.parse("11111111-aaaa-bbbb-cccc-000000000003")
private val AICORE_NANO_FAST_ID: Uuid = Uuid.parse("a1c0a1c0-1234-4111-a000-000000000002")
private val AICORE_NANO_FULL_ID: Uuid = Uuid.parse("a1c0a1c0-1234-4111-a000-000000000003")

val AICORE_NANO_FAST_MODEL: Model = Model(
    id = AICORE_NANO_FAST_ID,
    modelId = "nano-fast",
    displayName = "Gemini Nano (FAST)",
    abilities = listOf(ModelAbility.TOOL),
)

val AICORE_NANO_FULL_MODEL: Model = Model(
    id = AICORE_NANO_FULL_ID,
    modelId = "nano-full",
    displayName = "Gemini Nano (FULL)",
    abilities = listOf(ModelAbility.TOOL),
)

val AICORE_DEFAULT_MODELS: List<Model> = listOf(AICORE_NANO_FAST_MODEL, AICORE_NANO_FULL_MODEL)

// 固定 UUID 沿用旧的 chat/reasoner 两个默认模型（…0001 / …0002），已有会话的引用不失效。
// 旧名 deepseek-chat / deepseek-reasoner 已于 2026-07-24 停用，默认改为官方现行的两个模型名
//（https://api-docs.deepseek.com/quick_start/pricing）。
private val DEEPSEEK_FLASH_MODEL_ID: Uuid = Uuid.parse("dee95e01-1111-4000-8000-000000000001")
private val DEEPSEEK_V4_PRO_MODEL_ID: Uuid = Uuid.parse("dee95e01-1111-4000-8000-000000000002")

// deepseek-flash：思考 + 工具调用，官方支持视觉（图片输入）。
val DEEPSEEK_FLASH_MODEL: Model = Model(
    id = DEEPSEEK_FLASH_MODEL_ID,
    modelId = "deepseek-flash",
    displayName = "DeepSeek Flash",
    inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
)

// deepseek-v4-pro：思考 + 工具调用；官方标注不支持视觉。
val DEEPSEEK_V4_PRO_MODEL: Model = Model(
    id = DEEPSEEK_V4_PRO_MODEL_ID,
    modelId = "deepseek-v4-pro",
    displayName = "DeepSeek V4 Pro",
    abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
)

val DEEPSEEK_DEFAULT_MODELS: List<Model> = listOf(DEEPSEEK_FLASH_MODEL, DEEPSEEK_V4_PRO_MODEL)

const val ENC_V1_SECRET_PREFIX = "enc:v1:"

fun String.isDegradedEncryptedSecret(): Boolean =
    trimStart().startsWith(ENC_V1_SECRET_PREFIX)

fun CustomHeader.isDegradedSecret(): Boolean =
    value.isDegradedEncryptedSecret()

fun Model.degradedSecretFields(): List<String> = buildList {
    customHeaders.forEach { h ->
        if (h.isDegradedSecret()) add("model($modelId).customHeaders[${h.name}]")
    }
    providerOverwrite?.degradedSecretFields()?.forEach { f ->
        add("model($modelId).providerOverwrite.$f")
    }
}

private fun BalanceOption.degradedSecretFields(): List<String> = buildList {
    headers.forEach { h ->
        if (h.isDegradedSecret()) add("balanceOption.headers[${h.name}]")
    }
    if (body.isDegradedEncryptedSecret()) add("balanceOption.body")
}

fun ProviderSetting.degradedSecretFields(): List<String> = buildList {
    when (val p = this@degradedSecretFields) {
        is ProviderSetting.OpenAI -> if (p.apiKey.isDegradedEncryptedSecret()) add("apiKey")
        is ProviderSetting.Google -> {
            if (p.apiKey.isDegradedEncryptedSecret()) add("apiKey")
            if (p.privateKey.isDegradedEncryptedSecret()) add("privateKey")
        }
        is ProviderSetting.Claude -> if (p.apiKey.isDegradedEncryptedSecret()) add("apiKey")
        is ProviderSetting.DeepSeek -> if (p.apiKey.isDegradedEncryptedSecret()) add("apiKey")
        is ProviderSetting.Backend -> {
            if (p.password.isDegradedEncryptedSecret()) add("password")
            if (p.token.isDegradedEncryptedSecret()) add("token")
            if (p.webBridgePassword.isDegradedEncryptedSecret()) add("webBridgePassword")
        }
        else -> Unit
    }
    customHeaders.forEach { h ->
        if (h.isDegradedSecret()) add("customHeaders[${h.name}]")
    }
    addAll(balanceOption.degradedSecretFields())
    models.forEach { m -> addAll(m.degradedSecretFields()) }
}

val ProviderSetting.isCredentialDegraded: Boolean
    get() = degradedSecretFields().isNotEmpty()
