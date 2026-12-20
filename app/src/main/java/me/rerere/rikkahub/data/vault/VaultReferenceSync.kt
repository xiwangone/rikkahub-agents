package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.flow.first
import me.rerere.asr.ASRProviderSetting
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting

/**
 * 引用同步：把配置里对某个凭证名的引用，整体改为另一个名字。
 *
 * 为什么必须有：改名如果只改库内，配置里按名字引用的地方会**静默失效**
 * （表现为莫名的 401 或连接失败）。[VaultReferenceLocator] 负责"查"，本类负责"改"，
 * 两者配套才谈得上"安全改名"。
 *
 * 只改**引用文本**，不触碰任何凭证值；改动位置数会返回给调用方用于报告与审计。
 */
object VaultReferenceSync {

    /** 引用前缀（与运行时解析层一致）。 */
    private const val PREFIX = "\$\$"

    /**
     * 把一段文本里的 `$$oldName` 精确替换为 `$$newName`。
     *
     * 用负向前瞻限定 token 边界，避免把 `$$OLD_SUFFIX` 这类更长名字误改。
     */
    fun renameInText(text: String, oldName: String, newName: String): String {
        // 空的新名会把 `$$OLD` 替换成 `$$`（无效引用，反而破坏配置）→ 防御性拒绝，保持原样
        val hasBlankInput = text.isBlank() || oldName.isBlank() || newName.isBlank()
        if (hasBlankInput || oldName == newName) return text
        // 引用大小写不敏感：$$old_name 与 $$OLD_NAME 都要同步，否则改名后悬空。
        val pattern = Regex(
            Regex.escape(PREFIX + oldName) + "(?![A-Za-z0-9_])",
            RegexOption.IGNORE_CASE,
        )
        // 注意：正则**替换串**里的 `$` 是特殊字符（`$1` = 分组引用），
        // 因此替换文本必须转义，否则 `$$NEW` 会被当作分组引用解析，替换结果错误。
        return pattern.replace(text, Regex.escapeReplacement(PREFIX + newName))
    }

    /** 提供方配置里与凭证相关的字段，逐个做引用替换（值不做任何其它改动）。 */
    internal fun renameInProvider(provider: ProviderSetting, oldName: String, newName: String): ProviderSetting {
        val renamedScalars = when (provider) {
            is ProviderSetting.OpenAI -> provider.copy(
                apiKey = renameInText(provider.apiKey, oldName, newName),
                // baseUrl 也可能是 $$名字.endpoint 引用（端点入库后），改名时一并同步，否则引用静默失效
                baseUrl = renameInText(provider.baseUrl, oldName, newName),
            )
            is ProviderSetting.Claude -> provider.copy(
                apiKey = renameInText(provider.apiKey, oldName, newName),
                baseUrl = renameInText(provider.baseUrl, oldName, newName),
            )
            is ProviderSetting.Google -> provider.copy(
                apiKey = renameInText(provider.apiKey, oldName, newName),
                baseUrl = renameInText(provider.baseUrl, oldName, newName),
            )
            is ProviderSetting.DeepSeek -> provider.copy(
                apiKey = renameInText(provider.apiKey, oldName, newName),
                baseUrl = renameInText(provider.baseUrl, oldName, newName),
            )
            is ProviderSetting.Backend ->
                provider.copy(
                    token = renameInText(provider.token, oldName, newName),
                    password = renameInText(provider.password, oldName, newName),
                    baseUrl = renameInText(provider.baseUrl, oldName, newName),
                    webBridgePassword = renameInText(provider.webBridgePassword, oldName, newName),
                )
            else -> provider
        }
        // 提供方级与模型级自定义头的值可为 $$ 引用（出站请求头），全类型统一改名；
        // 模型内嵌的提供方覆盖同样可能含引用，递归改名
        val renamedHeaders = renameHeaders(renamedScalars.customHeaders, oldName, newName)
        val renamedModels = renamedScalars.models.map { model ->
            model.copy(
                customHeaders = renameHeaders(model.customHeaders, oldName, newName),
                providerOverwrite = model.providerOverwrite?.let { renameInProvider(it, oldName, newName) },
            )
        }
        if (renamedHeaders == renamedScalars.customHeaders && renamedModels == renamedScalars.models) {
            return renamedScalars
        }
        return renamedScalars.copyProvider(models = renamedModels, customHeaders = renamedHeaders)
    }

    /** 自定义头列表的值逐个做引用替换。 */
    private fun renameHeaders(
        headers: List<CustomHeader>,
        oldName: String,
        newName: String,
    ): List<CustomHeader> = headers.map { header ->
        header.copy(value = renameInText(header.value, oldName, newName))
    }

    @Suppress("CyclomaticComplexMethod")  // 凭证/重试链路本质是分支枚举，拆分反而打散可读性；复杂度优化列入后续专项
    private fun renameInSearchOptions(
        options: SearchServiceOptions,
        oldName: String,
        newName: String,
    ): SearchServiceOptions = when (options) {
        is SearchServiceOptions.ZhipuOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.DoubaoOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.TavilyOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.ExaOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.SearXNGOptions -> options.copy(password = renameInText(options.password, oldName, newName))
        is SearchServiceOptions.LinkUpOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.BraveOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.MetasoOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.OllamaOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.PerplexityOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.FirecrawlOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.JinaOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.BochaOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.RikkaHubOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.GrokOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.TinyfishOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.SerperOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.DeepSeekOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        is SearchServiceOptions.KimiOptions -> options.copy(apiKey = renameInText(options.apiKey, oldName, newName))
        else -> options
    }

    @Suppress("CyclomaticComplexMethod")  // 凭证/重试链路本质是分支枚举，拆分反而打散可读性；复杂度优化列入后续专项
    internal fun renameCredentialReferencesInSettings(
        settings: Settings,
        oldName: String,
        newName: String,
    ): Pair<Settings, Int> {
        var changed = 0
        val mediaProviders = settings.mediaGenerationProviders.map { provider ->
            provider.copyProvider(
                apiKey = renameInText(provider.apiKey, oldName, newName),
                customHeaders = provider.customHeaders.map { header ->
                    header.copy(value = renameInText(header.value, oldName, newName))
                },
            ).also {
                if (it != provider) changed++
            }
        }
        val searchServices = settings.searchServices.map { options ->
            renameInSearchOptions(options, oldName, newName).also { if (it != options) changed++ }
        }
        val asrProviders = settings.asrProviders.map { provider ->
            val renamed = when (provider) {
                is ASRProviderSetting.OpenAIRealtime -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is ASRProviderSetting.DashScope -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is ASRProviderSetting.Volcengine -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is ASRProviderSetting.MiMo -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is ASRProviderSetting.Step -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is ASRProviderSetting.DeepSeek -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
            }
            if (renamed != provider) changed++
            renamed
        }
        val ttsProviders = settings.ttsProviders.map { provider ->
            val renamed = when (provider) {
                is TTSProviderSetting.OpenAI -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.Gemini -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.MiniMax -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.SystemTTS -> provider
                is TTSProviderSetting.DeepSeek -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.Qwen -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.Groq -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.XAI -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.MiMo -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.ElevenLabs -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.FishAudio -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.Step -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
                is TTSProviderSetting.Volcengine -> provider.copy(apiKey = renameInText(provider.apiKey, oldName, newName))
            }
            if (renamed != provider) changed++
            renamed
        }
        val s3Config = settings.s3Config.copy(
            secretAccessKey = renameInText(settings.s3Config.secretAccessKey, oldName, newName),
        ).also { if (it != settings.s3Config) changed++ }
        val s3Configs = settings.s3Configs.map { config ->
            config.copy(secretAccessKey = renameInText(config.secretAccessKey, oldName, newName)).also {
                if (it != config) changed++
            }
        }
        val uploadS3Config = settings.uploadS3Config.copy(
            secretAccessKey = renameInText(settings.uploadS3Config.secretAccessKey, oldName, newName),
        ).also { if (it != settings.uploadS3Config) changed++ }
        val networkSetting = settings.networkSetting.copy(
            proxyPassword = renameInText(settings.networkSetting.proxyPassword, oldName, newName),
            tailscaleAuthKey = renameInText(settings.networkSetting.tailscaleAuthKey, oldName, newName),
        ).also {
            if (it.proxyPassword != settings.networkSetting.proxyPassword) changed++
            if (it.tailscaleAuthKey != settings.networkSetting.tailscaleAuthKey) changed++
        }
        val webBridgePassword = renameInText(settings.webBridgePassword, oldName, newName).also {
            if (it != settings.webBridgePassword) changed++
        }
        val webServerAccessPassword = renameInText(settings.webServerAccessPassword, oldName, newName).also {
            if (it != settings.webServerAccessPassword) changed++
        }
        val webBridgePrivateKeyPath = renameInText(settings.webBridgePrivateKeyPath, oldName, newName).also {
            if (it != settings.webBridgePrivateKeyPath) changed++
        }
        return settings.copy(
            mediaGenerationProviders = mediaProviders,
            searchServices = searchServices,
            asrProviders = asrProviders,
            ttsProviders = ttsProviders,
            s3Config = s3Config,
            s3Configs = s3Configs,
            uploadS3Config = uploadS3Config,
            networkSetting = networkSetting,
            webBridgePassword = webBridgePassword,
            webServerAccessPassword = webServerAccessPassword,
            webBridgePrivateKeyPath = webBridgePrivateKeyPath,
        ) to changed
    }

    internal fun renameTelegramCredentialReferences(
        config: TelegramBotConfig,
        oldName: String,
        newName: String,
    ): Pair<TelegramBotConfig, Int> {
        val renamed = config.copy(
            token = renameInText(config.token, oldName, newName),
            proxyPassword = renameInText(config.proxyPassword, oldName, newName),
        )
        val changedFields = listOf(config.token to renamed.token, config.proxyPassword to renamed.proxyPassword)
            .count { (before, after) -> before != after }
        return renamed to changedFields
    }

    /** Rename all credential references stored on a saved SSH host. */
    internal fun renameSshHostReferences(
        host: SshHostEntity,
        oldName: String,
        newName: String,
    ): Pair<SshHostEntity, Int> {
        val renamed = host.copy(
            password = host.password?.let { renameInText(it, oldName, newName) },
            privateKey = host.privateKey?.let { renameInText(it, oldName, newName) },
            passphrase = host.passphrase?.let { renameInText(it, oldName, newName) },
            // certificate 明文栏也可填 `$$引用`（对话框的 Vault 证书选择器正是往这里写
            // `$$名`），改名时必须一并同步，否则引用悬空、下次拨号报 unusable certificate。
            certificate = host.certificate?.let { renameInText(it, oldName, newName) },
            vaultCredentialRef =
                if (vaultRefNameOf(host.vaultCredentialRef) == oldName.uppercase()) {
                    newName
                } else {
                    host.vaultCredentialRef
                },
            vaultCertificateRef =
                if (vaultRefNameOf(host.vaultCertificateRef) == oldName.uppercase()) {
                    newName
                } else {
                    host.vaultCertificateRef
                },
        )
        val changedFields =
            listOf(
                host.password to renamed.password,
                host.privateKey to renamed.privateKey,
                host.passphrase to renamed.passphrase,
                host.certificate to renamed.certificate,
                host.vaultCredentialRef to renamed.vaultCredentialRef,
                host.vaultCertificateRef to renamed.vaultCertificateRef,
            ).count { (before, after) -> before != after }
        return renamed to changedFields
    }

    /**
     * 全量同步：把配置中所有 `$$oldName` 引用改为 `$$newName`。
     *
     * @return 发生改动的位置数（0 = 没有任何配置引用它）
     */
    /**
     * 把 SSH 工作区配置里指向 [oldName] 的引用改成 [newName]（含 `$$old.endpoint`）。
     * 返回（新实体，改动字段数）；无改动时原样返回。
     */
    internal fun renameWorkspaceSshReferences(
        workspace: me.rerere.rikkahub.data.db.entity.WorkspaceEntity,
        oldName: String,
        newName: String,
    ): Pair<me.rerere.rikkahub.data.db.entity.WorkspaceEntity, Int> {
        val settings = workspace.sshSettings() ?: return workspace to 0
        val renamed = settings.copy(
            passwordRef = settings.passwordRef?.let { renameInText(it, oldName, newName) },
            privateKeyRef = settings.privateKeyRef?.let { renameInText(it, oldName, newName) },
            passphraseRef = settings.passphraseRef?.let { renameInText(it, oldName, newName) },
        )
        if (renamed == settings) return workspace to 0
        var changed = 0
        if (settings.passwordRef != renamed.passwordRef) changed++
        if (settings.privateKeyRef != renamed.privateKeyRef) changed++
        if (settings.passphraseRef != renamed.passphraseRef) changed++
        return workspace.copy(
            sshConfig = me.rerere.rikkahub.utils.JsonInstant.encodeToString(renamed),
        ) to changed
    }

    /**
     * 对一份 Settings 做全部凭证引用改名（纯函数：只依赖入参，不读 store）。
     *
     * 必须在 `SettingsStore.update` 的 lambda 里调它、从 `current` 派生——改名
     * 前取到的快照与上锁之间有窗口，期间另一路写设置会被快照值覆盖丢掉。
     * 改名幂等：对已改过的名字再改一次不产生新改动，重复调用不重复计数。
     */
    internal fun renameSettingsReferences(
        current: Settings,
        oldName: String,
        newName: String,
    ): Pair<Settings, Int> {
        var changed = 0
        // 1) 模型提供方
        val newProviders = current.providers.map { provider ->
            val renamed = renameInProvider(provider, oldName, newName)
            if (renamed != provider) changed++
            renamed
        }
        // 2) MCP 服务器出站头部值
        val newMcpServers = current.mcpServers.map { server ->
            val headers = server.commonOptions.headers.map { (n, v) ->
                val nv = renameInText(v, oldName, newName)
                if (nv != v) changed++
                n to nv
            }
            server.clone(commonOptions = server.commonOptions.copy(headers = headers))
        }
        // 3) S3 / WebDAV 备份凭据
        fun renameDav(config: me.rerere.rikkahub.data.datastore.WebDavConfig) =
            config.copy(password = renameInText(config.password, oldName, newName)).also {
                if (it != config) changed++
            }
        // 4) 本地 MCP 令牌引用（按名字整体匹配）
        val newLocalMcp = current.localMcpProfiles.map { profile ->
            if (vaultRefNameOf(profile.authTokenRef) == oldName.uppercase()) {
                changed++
                profile.copy(authTokenRef = newName)
            } else {
                profile
            }
        }
        // 5) Web 桥引用（按名字整体匹配）
        val newWebBridgeRef =
            if (vaultRefNameOf(current.webBridgeCredentialRef) == oldName.uppercase()) {
                changed++
                newName
            } else {
                current.webBridgeCredentialRef
            }
        val (credentialFields, credentialChanges) = renameCredentialReferencesInSettings(current, oldName, newName)
        changed += credentialChanges
        return current.copy(
            providers = newProviders,
            mcpServers = newMcpServers,
            s3Config = credentialFields.s3Config,
            s3Configs = credentialFields.s3Configs,
            uploadS3Config = credentialFields.uploadS3Config,
            webDavConfig = renameDav(current.webDavConfig),
            webDavConfigs = current.webDavConfigs.map { renameDav(it) },
            localMcpProfiles = newLocalMcp,
            webBridgeCredentialRef = newWebBridgeRef,
            mediaGenerationProviders = credentialFields.mediaGenerationProviders,
            searchServices = credentialFields.searchServices,
            asrProviders = credentialFields.asrProviders,
            ttsProviders = credentialFields.ttsProviders,
            networkSetting = credentialFields.networkSetting,
            webBridgePassword = credentialFields.webBridgePassword,
            webBridgePrivateKeyPath = credentialFields.webBridgePrivateKeyPath,
            webServerAccessPassword = credentialFields.webServerAccessPassword,
        ) to changed
    }

    suspend fun renameEverywhere(
        settingsStore: SettingsStore,
        sshHostRepository: SshHostRepository,
        telegramBotPreferences: TelegramBotPreferences,
        oldName: String,
        newName: String,
    ): Int {
        if (oldName.isBlank() || newName.isBlank() || oldName == newName) return 0
        var changed = 0

        // 设置侧的全部改名都在 update 的 lambda 里从 current 派生：改名执行期间
        // 另一路写设置会先拿到锁提交，update 的 current 是最新值，不会被改名前
        // 的快照覆盖。改名幂等，lambda 即使被重试也不会重复计数。
        // updateOrThrow：Keystore 不可用时写入作废要上抛，不能当作已改名继续（否则留下悬空引用）。
        settingsStore.updateOrThrow { current ->
            val (renamed, count) = renameSettingsReferences(current, oldName, newName)
            changed = count
            renamed
        }

        val telegram = telegramBotPreferences.current()
        val (_, telegramChanges) = renameTelegramCredentialReferences(telegram, oldName, newName)
        if (telegramChanges > 0) {
            telegramBotPreferences.update { current ->
                renameTelegramCredentialReferences(current, oldName, newName).first
            }
            changed += telegramChanges
        }

        // 5.5) AI 调试接口口令引用
        val debugApiManager = org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<me.rerere.rikkahub.service.debug.DebugApiManager>()
        val debugToken = debugApiManager?.tokenFlow?.first()
        if (!debugToken.isNullOrBlank()) {
            val renamedDebugToken = renameInText(debugToken, oldName, newName)
            if (renamedDebugToken != debugToken) {
                debugApiManager.setToken(renamedDebugToken)
                changed++
            }
        }

        // 6) 已保存 SSH 主机：Vault 名称引用及四个支持 `$$name` 的认证字段。
        // 先算好全量再一次提交：逐台 upsert 时中途失败会留部分已改、部分未改的
        // 混杂态；一次提交则要么全写、要么由 upsertAll 的事务整批回滚。
        // 注意：这里只保证 SSH 主机一侧是原子的——settings / Telegram / 工作区
        // 是不同的存储，跨存储没有统一事务；中途失败时调用方按“部分同步”上报，
        // 回滚（rollbackPartialRename）负责把已改的引用改回去。
        val renamedHosts = sshHostRepository.getAll().mapNotNull { host ->
            val (renamedHost, changedFields) = renameSshHostReferences(host, oldName, newName)
            if (changedFields > 0) renamedHost to changedFields else null
        }
        if (renamedHosts.isNotEmpty()) {
            sshHostRepository.upsertAll(renamedHosts.map { it.first })
            changed += renamedHosts.sumOf { it.second }
        }

        // 7) SSH 工作区凭据引用（`workspaces.ssh_config` 里的 `$$NAME` 文本）
        // 只有“Koin 取不到仓库”按 0 处理；改引用本身的异常（含取消）照常抛出，
        // 调用方据此保留新旧两条凭证，而不是把旧条目删掉让工作区引用悬空。
        val workspaceRepository = runCatching {
            org.koin.core.context.GlobalContext.getOrNull()
                ?.getOrNull<me.rerere.rikkahub.data.repository.WorkspaceRepository>()
        }.getOrNull()
        val workspaceRefChanges = workspaceRepository?.renameCredentialReferences(oldName, newName) ?: 0
        changed += workspaceRefChanges

        return changed
    }
}
