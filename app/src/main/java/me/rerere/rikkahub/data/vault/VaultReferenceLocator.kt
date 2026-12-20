package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting

/**
 * 引用反查：回答"某凭证被哪些配置**按名字**引用"。
 *
 * 为什么必须先有这个：改名或删除凭证时，若不知道有哪些地方引用它，
 * 改完/删完才会发现某处配置**静默失效**（表现为莫名的 401 或连接失败）。
 * 因此它是"安全改名 / 安全删除"的共同前置。
 *
 * 只做**只读匹配**：不返回值、不改配置。
 */
object VaultReferenceLocator {

    /** 引用前缀（与运行时解析层保持一致）。 */
    const val PREFIX = "\$\$"

    /**
     * 文本里是否引用了该凭证名。
     *
     * 用负向前瞻限定 token 边界，避免 `$$A` 命中 `$$AB` 这类前缀误判。
     *
     * 正则按名字缓存：本方法会在"逐个配置项"的循环里被调用（引用反查），
     * 每次新建 Regex 是无谓开销。条目数量有限，缓存无需淘汰。
     */
    fun mentions(text: String, name: String): Boolean {
        if (text.isBlank() || name.isBlank()) return false
        // 引用大小写不敏感，反查同样不敏感，否则小写引用会被漏报。
        val pattern =
            PATTERN_CACHE.computeIfAbsent(name.uppercase()) { n ->
                Regex(Regex.escape(PREFIX + n) + "(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
            }
        return pattern.containsMatchIn(text)
    }

    /** 名字 → 匹配模式（并发安全；条目数有限，无需淘汰）。 */
    private val PATTERN_CACHE = java.util.concurrent.ConcurrentHashMap<String, Regex>()

    /**
     * 从一段文本中提取所有 `$$名字` 引用（按出现顺序、去重）。
     *
     * 用于「反向检查」：配置引用了什么，而不是「某个名字被谁引用」。
     */
    fun extractRefs(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        return Regex(Regex.escape(PREFIX) + "([A-Za-z0-9_]+)")
            .findAll(text)
            .map { it.groupValues[1].uppercase() }
            .distinct()
            .toList()
    }

    /** 取出某提供方配置里可能与凭证有关的字段（拼接后做匹配）。 */
    fun providerSecrets(provider: ProviderSetting): String {
        // baseUrl 可为 $$名字.endpoint 引用（端点入库后），查不到它，改名前预检
        // 与失效引用检查都会漏报
        val base = when (provider) {
            is ProviderSetting.OpenAI -> "${provider.apiKey} ${provider.baseUrl}"
            is ProviderSetting.Claude -> "${provider.apiKey} ${provider.baseUrl}"
            is ProviderSetting.DeepSeek -> "${provider.apiKey} ${provider.baseUrl}"
            is ProviderSetting.Google -> "${provider.apiKey} ${provider.privateKey} ${provider.baseUrl}"
            is ProviderSetting.Backend -> "${provider.token} ${provider.password} ${provider.webBridgePassword} ${provider.baseUrl}"
            else -> ""
        }
        val headers = (provider.customHeaders + provider.models.flatMap { it.customHeaders })
            .joinToString(" ") { it.value }
        // 模型内嵌的提供方覆盖同样可能含引用，递归扫描
        val overwrites = provider.models.mapNotNull { it.providerOverwrite }
            .joinToString(" ") { providerSecrets(it) }
        return listOf(base, headers, overwrites).filter { it.isNotBlank() }.joinToString(" ")
    }

    fun mediaSecrets(provider: MediaGenerationProviderSetting): String {
        val headers = provider.customHeaders.joinToString(" ") { it.value }
        return if (headers.isBlank()) provider.apiKey else "${provider.apiKey} $headers"
    }

    @Suppress("CyclomaticComplexMethod")  // 凭证/重试链路本质是分支枚举，拆分反而打散可读性；复杂度优化列入后续专项
    fun searchSecrets(options: SearchServiceOptions): String = when (options) {
        is SearchServiceOptions.ZhipuOptions -> options.apiKey
        is SearchServiceOptions.DoubaoOptions -> options.apiKey
        is SearchServiceOptions.TavilyOptions -> options.apiKey
        is SearchServiceOptions.ExaOptions -> options.apiKey
        is SearchServiceOptions.SearXNGOptions -> options.password
        is SearchServiceOptions.LinkUpOptions -> options.apiKey
        is SearchServiceOptions.BraveOptions -> options.apiKey
        is SearchServiceOptions.MetasoOptions -> options.apiKey
        is SearchServiceOptions.OllamaOptions -> options.apiKey
        is SearchServiceOptions.PerplexityOptions -> options.apiKey
        is SearchServiceOptions.FirecrawlOptions -> options.apiKey
        is SearchServiceOptions.JinaOptions -> options.apiKey
        is SearchServiceOptions.BochaOptions -> options.apiKey
        is SearchServiceOptions.RikkaHubOptions -> options.apiKey
        is SearchServiceOptions.GrokOptions -> options.apiKey
        is SearchServiceOptions.TinyfishOptions -> options.apiKey
        is SearchServiceOptions.SerperOptions -> options.apiKey
        is SearchServiceOptions.DeepSeekOptions -> options.apiKey
        is SearchServiceOptions.KimiOptions -> options.apiKey
        else -> ""
    }

    fun asrSecrets(provider: ASRProviderSetting): String = when (provider) {
        is ASRProviderSetting.OpenAIRealtime -> provider.apiKey
        is ASRProviderSetting.DashScope -> provider.apiKey
        is ASRProviderSetting.Volcengine -> provider.apiKey
        is ASRProviderSetting.MiMo -> provider.apiKey
        is ASRProviderSetting.Step -> provider.apiKey
        is ASRProviderSetting.DeepSeek -> provider.apiKey
    }

    fun ttsSecrets(provider: TTSProviderSetting): String = when (provider) {
        is TTSProviderSetting.OpenAI -> provider.apiKey
        is TTSProviderSetting.Gemini -> provider.apiKey
        is TTSProviderSetting.MiniMax -> provider.apiKey
        is TTSProviderSetting.SystemTTS -> ""
        is TTSProviderSetting.DeepSeek -> provider.apiKey
        is TTSProviderSetting.Qwen -> provider.apiKey
        is TTSProviderSetting.Groq -> provider.apiKey
        is TTSProviderSetting.XAI -> provider.apiKey
        is TTSProviderSetting.MiMo -> provider.apiKey
        is TTSProviderSetting.ElevenLabs -> provider.apiKey
        is TTSProviderSetting.FishAudio -> provider.apiKey
        is TTSProviderSetting.Step -> provider.apiKey
        is TTSProviderSetting.Volcengine -> provider.apiKey
    }
}


/**
 * 单台已保存 SSH 主机的悬空引用检查（纯函数，供 [vaultDanglingRefsTool] 与单测共用）。
 *
 * 名称字段（vaultCredentialRef / vaultCertificateRef）按整体匹配，
 * `$$` 文本字段（password / privateKey / passphrase / certificate）按引用提取。
 * certificate 明文栏也可填 `$$引用`，漏了它，删凭证后悬空的证书引用要等到拨号时
 * 才以 unusable certificate 的形式出现。
 */
internal fun danglingSshHostIssues(host: SshHostEntity, known: Set<String>): List<String> = buildList {
    fun checkText(location: String, text: String) {
        VaultReferenceLocator.extractRefs(text)
            .filter { it !in known }
            .forEach { add(location + " → " + "\$\$" + it + "(not in vault)") }
    }
    fun checkName(location: String, name: String) {
        // 只存引用名的字段：裸名/$$名/小写都规范化后再判悬空。
        val normalized = vaultRefNameOf(name)
        if (name.isNotBlank() && normalized !in known) {
            add(location + " → " + name + "(not in vault)")
        }
    }
    checkName("SSH host: " + host.name, host.vaultCredentialRef?.trim().orEmpty())
    checkName("SSH host: " + host.name, host.vaultCertificateRef?.trim().orEmpty())
    checkText("SSH host: ${host.name} password", host.password.orEmpty())
    checkText("SSH host: ${host.name} privateKey", host.privateKey.orEmpty())
    checkText("SSH host: ${host.name} passphrase", host.passphrase.orEmpty())
    checkText("SSH host: ${host.name} certificate", host.certificate.orEmpty())
}

/**
 * 检查配置里的**失效引用**：引用了不存在的凭证名。
 *
 * 为什么需要：引用写错、或凭证被删/改名之后，配置不会立刻报错，而是等到真正使用时
 * 才以 401 / 连接失败的形式出现 —— 排查成本高。本工具把这类问题提前暴露。
 *
 * 只读：不返回值，也不改配置。
 */
fun vaultDanglingRefsTool(
    repository: CredentialVaultRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository,
    telegramBotPreferences: TelegramBotPreferences,
): Tool = Tool(
    name = "vault_dangling_refs",
    description =
        "List configurations that reference a credential name which does NOT exist in the vault " +
            "(dangling references). These otherwise surface much later as confusing 401 / connection errors. " +
            "Read-only: reports locations and missing names, never values.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
    execute = { _ ->
        val known = repository.getAll().map { it.name }.toSet()
        val settings = settingsStore.settingsFlow.first()
        val issues = mutableListOf<String>()

        fun checkText(location: String, text: String) {
            VaultReferenceLocator.extractRefs(text)
                .filter { it !in known }
                .forEach { issues += location + " → " + "\$\$" + it + "(not in vault)" }
        }
        fun checkName(location: String, name: String) {
            val normalized = vaultRefNameOf(name)
            if (name.isNotBlank() && normalized !in known) {
                issues += location + " → " + name + "(not in vault)"
            }
        }

        settings.providers.forEach { p ->
            checkText("Model providers: " + p.name, VaultReferenceLocator.providerSecrets(p))
        }
        settings.mediaGenerationProviders.forEach { p ->
            checkText("Media generation: " + p.name, VaultReferenceLocator.mediaSecrets(p))
        }
        settings.searchServices.forEach { options ->
            checkText("Search services: " + options.typeKey, VaultReferenceLocator.searchSecrets(options))
        }
        settings.asrProviders.forEach { p ->
            checkText("ASR：" + p.name, VaultReferenceLocator.asrSecrets(p))
        }
        settings.ttsProviders.forEach { p ->
            checkText("TTS：" + p.name, VaultReferenceLocator.ttsSecrets(p))
        }
        settings.mcpServers.forEach { m ->
            checkText(
                "MCP servers: " + m.commonOptions.name.ifBlank { m.id.toString().take(8) },
                m.commonOptions.headers.joinToString(" ") { it.second },
            )
        }
        (listOf(settings.s3Config) + settings.s3Configs).distinctBy { it.id }
            .forEach { checkText("S3 backup: " + it.name.ifBlank { it.id.take(8) }, it.secretAccessKey) }
        checkText("S3 upload", settings.uploadS3Config.secretAccessKey)
        (listOf(settings.webDavConfig) + settings.webDavConfigs).distinctBy { it.id }
            .forEach { checkText("WebDAV backup: " + it.name.ifBlank { it.id.take(8) }, it.password) }
        settings.localMcpProfiles.forEach {
            checkName("Local MCP: " + it.name.ifBlank { it.id }, it.authTokenRef.trim())
        }
        checkName("Web bridge", settings.webBridgeCredentialRef.trim())
        checkText("Web Bridge private key path", settings.webBridgePrivateKeyPath)
        checkText("Global proxy password", settings.networkSetting.proxyPassword)
        checkText("Tailscale auth key", settings.networkSetting.tailscaleAuthKey)
        checkText("Web bridge password", settings.webBridgePassword)
        checkText("Web service access password", settings.webServerAccessPassword)
        val telegram = telegramBotPreferences.current()
        checkText("Telegram bot token", telegram.token)
        checkText("Telegram proxy password", telegram.proxyPassword)
        sshHostRepository.getAll().forEach { host ->
            issues += danglingSshHostIssues(host, known)
        }

        val body =
            if (issues.isEmpty()) {
                "✅ No broken references found (every credential reference in the config resolves in the vault)"
            } else {
                buildString {
                    appendLine("⚠ Found " + issues.size + " broken reference(s):")
                    issues.forEach { appendLine("- " + it) }
                    append("Fix the config or create the missing credentials; use vault_credential_refs to pre-check before renaming.")
                }
            }
        listOf(UIMessagePart.Text(body))
    },
)

/** 查出某凭证被哪些配置引用（只读；不含任何值）。 */
@Suppress("CyclomaticComplexMethod")  // 凭证/重试链路本质是分支枚举，拆分反而打散可读性；复杂度优化列入后续专项
fun vaultCredentialRefsTool(
    settingsStore: SettingsStore,
    sshHostRepository: SshHostRepository,
    telegramBotPreferences: TelegramBotPreferences,
): Tool = Tool(
    name = "vault_credential_refs",
    description =
        "Find which configurations reference a credential BY NAME (e.g. `\$\$GITHUB_TOKEN`), so that " +
            "renaming or deleting it can be done safely. Read-only: returns locations only, never values. " +
            "Covers model/media/search/ASR/TTS providers, global proxy, MCP headers, Telegram token/proxy, " +
            "Web passwords, local MCP auth token, backup and upload S3 / WebDAV credentials, " +
            "the web-bridge credential reference, " +
            "and saved SSH hosts (vaultCredentialRef/vaultCertificateRef and `$$` references in password/privateKey/passphrase/certificate). " +
            "Use before vault_credential_update(rename) or vault_credential_delete; " +
            "an empty result means no configuration references it.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put(
                        "name",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "Credential name to look up, e.g. GITHUB_TOKEN")
                        },
                    )
                },
            required = listOf("name"),
        )
    },
    execute = { params ->
        val name = params.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name.isEmpty()) {
            return@Tool listOf(UIMessagePart.Text("❌ name is required"))
        }

        val settings = settingsStore.settingsFlow.first()
        val hits = mutableListOf<String>()

        // 模型提供方：apiKey（含后端提供方的 token / password）
        settings.providers.forEach { provider ->
            if (VaultReferenceLocator.mentions(VaultReferenceLocator.providerSecrets(provider), name)) {
                hits += "Model providers: ${provider.name}"
            }
        }

        settings.mediaGenerationProviders.forEach { provider ->
            if (VaultReferenceLocator.mentions(VaultReferenceLocator.mediaSecrets(provider), name)) {
                hits += "Media generation: ${provider.name}"
            }
        }
        settings.searchServices.forEach { options ->
            if (VaultReferenceLocator.mentions(VaultReferenceLocator.searchSecrets(options), name)) {
                hits += "Search services: ${options.typeKey}"
            }
        }
        settings.asrProviders.forEach { provider ->
            if (VaultReferenceLocator.mentions(VaultReferenceLocator.asrSecrets(provider), name)) {
                hits += "ASR：${provider.name}"
            }
        }
        settings.ttsProviders.forEach { provider ->
            if (VaultReferenceLocator.mentions(VaultReferenceLocator.ttsSecrets(provider), name)) {
                hits += "TTS：${provider.name}"
            }
        }

        // MCP 服务器出站头部值
        settings.mcpServers.forEach { server ->
            val headerValues = server.commonOptions.headers.joinToString(" ") { it.second }
            if (VaultReferenceLocator.mentions(headerValues, name)) {
                hits += "MCP servers: ${server.commonOptions.name.ifBlank { server.id.toString().take(8) }}"
            }
        }

        // 备份目标：S3 / WebDAV 的密钥字段（漏掉它们会让人误判"无引用"从而改断配置）
        (listOf(settings.s3Config) + settings.s3Configs).distinctBy { it.id }.forEach { s3 ->
            if (VaultReferenceLocator.mentions(s3.secretAccessKey, name)) {
                hits += "S3 backup: ${s3.name.ifBlank { s3.id.take(8) }}"
            }
        }
        if (VaultReferenceLocator.mentions(settings.uploadS3Config.secretAccessKey, name)) {
            hits += "S3 upload: ${settings.uploadS3Config.name.ifBlank { settings.uploadS3Config.id.ifBlank { "Media upload" } }}"
        }
        (listOf(settings.webDavConfig) + settings.webDavConfigs).distinctBy { it.id }.forEach { dav ->
            if (VaultReferenceLocator.mentions(dav.password, name)) {
                hits += "WebDAV backup: ${dav.name.ifBlank { dav.id.take(8) }}"
            }
        }

        // 本地 MCP 服务的鉴权令牌（按名引用）
        settings.localMcpProfiles.forEach { profile ->
            if (profile.authTokenRef.trim() == name) {
                hits += "Local MCP: ${profile.name.ifBlank { profile.id }}"
            }
        }

        // Web 桥的凭证引用（直接就是凭证名）
        if (settings.webBridgeCredentialRef.trim() == name) {
            hits += "Web bridge: credential reference"
        }

        listOf(
            "Global proxy password" to settings.networkSetting.proxyPassword,
            "Tailscale auth key" to settings.networkSetting.tailscaleAuthKey,
            "Web bridge password" to settings.webBridgePassword,
            "Web service access password" to settings.webServerAccessPassword,
            "Web Bridge private key path" to settings.webBridgePrivateKeyPath,
        ).forEach { (location, value) ->
            if (VaultReferenceLocator.mentions(value, name)) hits += location
        }

        val telegram = telegramBotPreferences.current()
        if (VaultReferenceLocator.mentions(telegram.token, name)) hits += "Telegram bot token"
        if (VaultReferenceLocator.mentions(telegram.proxyPassword, name)) hits += "Telegram proxy password"

        val debugToken = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<me.rerere.rikkahub.service.debug.DebugApiManager>()
            ?.tokenFlow
            ?.first()
        if (!debugToken.isNullOrBlank() && VaultReferenceLocator.mentions(debugToken, name)) {
            hits += "AI debug API token"
        }

        // 已保存的 SSH 主机（私钥/证书引用及四个支持 $$ 引用的认证字段）
        hits += findSshHostCredentialReferences(name, sshHostRepository)

        val head = "Places referencing \"$name\" (${hits.size}):"
        val body =
            if (hits.isEmpty()) {
                "$head\n(none) — no config references it by name, so renaming/deleting it will not break references"
            } else {
                buildString {
                    appendLine(head)
                    hits.forEach { appendLine("- $it") }
                    append("Before renaming or deleting, update the places above accordingly.")
                }
            }
        listOf(UIMessagePart.Text(body))
    },
)

internal suspend fun findSshHostCredentialReferences(
    name: String,
    sshHostRepository: SshHostRepository,
): List<String> = buildList {
    for (host in sshHostRepository.getAll()) {
        if (host.vaultCredentialRef?.trim() == name) {
            add("SSH host: ${host.name} (Vault private key reference)")
        }
        if (host.vaultCertificateRef?.trim() == name) {
            add("SSH host: ${host.name} (Vault certificate reference)")
        }
        val fields = listOf(
            "password" to host.password,
            "privateKey" to host.privateKey,
            "passphrase" to host.passphrase,
            // certificate 明文栏也可填 `$$引用`（对话框的 Vault 证书选择器正是往这里写
            // `$$名`），反查漏了它，改名/删除前预检会漏报。
            "certificate" to host.certificate,
        )
        for ((field, value) in fields) {
            if (value != null && VaultReferenceLocator.mentions(value, name)) {
                add("SSH host: ${host.name} ($field)")
            }
        }
    }
}

/** 一处可能按名引用凭证的配置字段：[exactName] 为真时字段本身就是凭证名，否则按 `$$名字` 文本匹配。 */
internal data class VaultReferenceField(
    val location: String,
    val text: String,
    val exactName: Boolean = false,
)

/**
 * 收集全部可能引用凭证的配置字段（与失效引用检查同一覆盖面）。
 *
 * 清空凭证库前数引用、失效引用检查都以这份清单为准，新增配置面只补一处。
 */
internal fun collectVaultReferenceFields(
    settings: me.rerere.rikkahub.data.datastore.Settings,
    telegram: me.rerere.rikkahub.data.telegram.TelegramBotConfig,
    hosts: List<SshHostEntity>,
): List<VaultReferenceField> = buildList {
    settings.providers.forEach { p ->
        add(VaultReferenceField("Model providers: " + p.name, VaultReferenceLocator.providerSecrets(p)))
    }
    settings.mediaGenerationProviders.forEach { p ->
        add(VaultReferenceField("Media generation: " + p.name, VaultReferenceLocator.mediaSecrets(p)))
    }
    settings.searchServices.forEach { options ->
        add(VaultReferenceField("Search services: " + options.typeKey, VaultReferenceLocator.searchSecrets(options)))
    }
    settings.asrProviders.forEach { p ->
        add(VaultReferenceField("ASR: " + p.name, VaultReferenceLocator.asrSecrets(p)))
    }
    settings.ttsProviders.forEach { p ->
        add(VaultReferenceField("TTS: " + p.name, VaultReferenceLocator.ttsSecrets(p)))
    }
    settings.mcpServers.forEach { m ->
        add(
            VaultReferenceField(
                "MCP servers: " + m.commonOptions.name.ifBlank { m.id.toString().take(8) },
                m.commonOptions.headers.joinToString(" ") { it.second },
            ),
        )
    }
    (listOf(settings.s3Config) + settings.s3Configs).distinctBy { it.id }.forEach { s3 ->
        add(VaultReferenceField("S3 backup: " + s3.name.ifBlank { s3.id.take(8) }, s3.secretAccessKey))
    }
    add(VaultReferenceField("S3 upload", settings.uploadS3Config.secretAccessKey))
    (listOf(settings.webDavConfig) + settings.webDavConfigs).distinctBy { it.id }.forEach { dav ->
        add(VaultReferenceField("WebDAV backup: " + dav.name.ifBlank { dav.id.take(8) }, dav.password))
    }
    settings.localMcpProfiles.forEach { profile ->
        add(
            VaultReferenceField(
                "Local MCP: " + profile.name.ifBlank { profile.id },
                profile.authTokenRef.trim(),
                exactName = true,
            ),
        )
    }
    add(VaultReferenceField("Web bridge", settings.webBridgeCredentialRef.trim(), exactName = true))
    add(VaultReferenceField("Web Bridge private key path", settings.webBridgePrivateKeyPath))
    add(VaultReferenceField("Global proxy password", settings.networkSetting.proxyPassword))
    add(VaultReferenceField("Tailscale auth key", settings.networkSetting.tailscaleAuthKey))
    add(VaultReferenceField("Web bridge password", settings.webBridgePassword))
    add(VaultReferenceField("Web service access password", settings.webServerAccessPassword))
    add(VaultReferenceField("Telegram bot token", telegram.token))
    add(VaultReferenceField("Telegram proxy password", telegram.proxyPassword))
    hosts.forEach { host ->
        add(
            VaultReferenceField(
                "SSH host: " + host.name,
                host.vaultCredentialRef?.trim().orEmpty(),
                exactName = true,
            ),
        )
        add(
            VaultReferenceField(
                "SSH host: " + host.name,
                host.vaultCertificateRef?.trim().orEmpty(),
                exactName = true,
            ),
        )
        add(VaultReferenceField("SSH host: ${host.name} password", host.password.orEmpty()))
        add(VaultReferenceField("SSH host: ${host.name} privateKey", host.privateKey.orEmpty()))
        add(VaultReferenceField("SSH host: ${host.name} passphrase", host.passphrase.orEmpty()))
        add(VaultReferenceField("SSH host: ${host.name} certificate", host.certificate.orEmpty()))
    }
}

/**
 * 数出引用了 [names] 中凭证的配置处数：同一字段引用同一名字只算一处，
 * 引用多个不同名字按名字个数计。纯函数，供清空确认与单测共用。
 */
internal fun countVaultReferences(fields: List<VaultReferenceField>, names: Set<String>): Int =
    fields.sumOf { field ->
        if (field.exactName) {
            if (field.text.isNotBlank() && field.text in names) 1 else 0
        } else {
            VaultReferenceLocator.extractRefs(field.text).count { it in names }
        }
    }

/** 清空凭证库前数引用：读当前配置与已保存主机，按 [countVaultReferences] 计数。 */
suspend fun countVaultReferences(
    names: Set<String>,
    settingsStore: SettingsStore,
    sshHostRepository: SshHostRepository,
    telegramBotPreferences: TelegramBotPreferences,
): Int = countVaultReferences(
    collectVaultReferenceFields(
        settings = settingsStore.settingsFlow.first(),
        telegram = telegramBotPreferences.current(),
        hosts = sshHostRepository.getAll(),
    ),
    names,
)
