package me.rerere.rikkahub.data.telegram

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher

private val Context.telegramDataStore by preferencesDataStore(name = "telegram_bot")

// Top-level (not class members) so TelegramProxyConfigTest can round-trip a hand-built
// Preferences map directly — TelegramBotPreferences itself needs a real Context-backed
// DataStore to construct, which this project has no Robolectric/Mockito seam to fake.
private val K_PROXY_ENABLED = booleanPreferencesKey("proxy_enabled")
private val K_PROXY_TYPE = stringPreferencesKey("proxy_type")
private val K_PROXY_HOST = stringPreferencesKey("proxy_host")
private val K_PROXY_PORT = intPreferencesKey("proxy_port")
private val K_PROXY_USERNAME = stringPreferencesKey("proxy_username")
private val K_PROXY_PASSWORD = stringPreferencesKey("proxy_password")

internal fun encryptTelegramCredential(
    raw: String,
    encrypt: (String) -> String = { ProviderCredentialCipher.encrypt(it) },
): String = encrypt(raw)

internal fun decryptTelegramCredential(
    raw: String?,
    decrypt: (String) -> String? = { ProviderCredentialCipher.decrypt(it) },
): String = raw?.let { decrypt(it) ?: it }.orEmpty()

internal fun readTelegramProxyConfig(
    p: Preferences,
    decodeSecret: (String) -> String = { it },
): TelegramBotConfig =
    TelegramBotConfig(
        // proxyEnabled defaults false, so absence must read as false — p[K] == true.
        proxyEnabled = p[K_PROXY_ENABLED] == true,
        proxyType = p[K_PROXY_TYPE] ?: "SOCKS5",
        proxyHost = p[K_PROXY_HOST].orEmpty(),
        proxyPort = p[K_PROXY_PORT] ?: 0,
        proxyUsername = p[K_PROXY_USERNAME].orEmpty(),
        proxyPassword = p[K_PROXY_PASSWORD]?.let(decodeSecret).orEmpty(),
    )

internal fun writeTelegramProxyConfig(
    p: MutablePreferences,
    cfg: TelegramBotConfig,
    encodeSecret: (String) -> String = { it },
) {
    p[K_PROXY_ENABLED] = cfg.proxyEnabled
    p[K_PROXY_TYPE] = cfg.proxyType
    p[K_PROXY_HOST] = cfg.proxyHost
    p[K_PROXY_PORT] = cfg.proxyPort
    p[K_PROXY_USERNAME] = cfg.proxyUsername
    p[K_PROXY_PASSWORD] = encodeSecret(cfg.proxyPassword)
}

class TelegramBotPreferences(private val context: Context) {
    private val store = context.telegramDataStore

    private val K_TOKEN = stringPreferencesKey("token")
    private val K_ENABLED = booleanPreferencesKey("enabled")
    private val K_DEFAULT_CHAT_ID = longPreferencesKey("default_chat_id")
    private val K_WHITELIST = stringPreferencesKey("whitelist")
    private val K_ASSISTANT_ID = stringPreferencesKey("assistant_id")
    private val K_CUSTOM_COMMANDS = stringPreferencesKey("custom_commands")
    private val K_STREAM_SCREENSHOTS = booleanPreferencesKey("stream_screenshots")
    private val K_API_BASE_URL = stringPreferencesKey("api_base_url")
    // Long-poll update_id offset survives process death. Without this, an OEM kill
    // followed by a restart would re-process up to 24 h of cached updates (Telegram
    // retains unconfirmed updates server-side) — the user would see the bot replying
    // to messages from yesterday on every cold start. Kept out of TelegramBotConfig
    // because it's runtime state, not user-facing configuration.
    private val K_LAST_OFFSET = longPreferencesKey("last_offset")

    val flow = store.data.map { p -> readConfig(p) }

    /** Latest hydrated config, for synchronous client providers. */
    @Volatile
    private var cachedConfig: TelegramBotConfig? = null

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            flow.collect { cachedConfig = it }
        }
    }

    suspend fun current(): TelegramBotConfig = flow.first().also { cachedConfig = it }

    /**
     * Synchronous config for the bot client's token/config providers: the
     * hydrated cache when available, otherwise one blocking first read.
     * Returning a default config before hydration would bake an empty token
     * and no proxy into the client singleton until process death.
     */
    fun currentCached(): TelegramBotConfig =
        cachedConfig ?: kotlinx.coroutines.runBlocking { current() }

    /** 整份替换配置（备份恢复）：轮询偏移一并清掉，避免新配置跳过未确认更新。 */
    suspend fun restore(config: TelegramBotConfig) {
        store.edit { p ->
            writeConfig(p, config)
            p.remove(K_LAST_OFFSET)
        }
        current()
    }

    suspend fun update(fn: (TelegramBotConfig) -> TelegramBotConfig) {
        store.edit { p ->
            val cur = readConfig(p)
            val next = fn(cur)
            writeConfig(p, next)
            // A different Bot API server has its own update queue; an offset
            // confirmed against the old server must not skip updates on the new one.
            if (next.apiBaseUrl != cur.apiBaseUrl) p.remove(K_LAST_OFFSET)
        }
        // Refresh the synchronous cache before returning, so a bot restart
        // right after saving never reads the pre-edit token or endpoint.
        current()
    }

    private fun writeConfig(p: MutablePreferences, config: TelegramBotConfig) {
        p[K_TOKEN] = encryptTelegramCredential(config.token)
        p[K_ENABLED] = config.enabled
        if (config.defaultChatId != null) p[K_DEFAULT_CHAT_ID] = config.defaultChatId
        else p.remove(K_DEFAULT_CHAT_ID)
        p[K_WHITELIST] = config.whitelist.sorted().joinToString(",")
        if (config.assistantId != null) p[K_ASSISTANT_ID] = config.assistantId
        else p.remove(K_ASSISTANT_ID)
        if (config.customCommands.isNotEmpty()) {
            p[K_CUSTOM_COMMANDS] = serializeCustomCommands(config.customCommands)
        } else p.remove(K_CUSTOM_COMMANDS)
        p[K_STREAM_SCREENSHOTS] = config.streamScreenshots
        if (config.apiBaseUrl.isBlank()) p.remove(K_API_BASE_URL)
        else p[K_API_BASE_URL] = config.apiBaseUrl
        writeTelegramProxyConfig(p, config) { encryptTelegramCredential(it) }
    }

    private fun readConfig(p: Preferences): TelegramBotConfig {
        val proxy = readTelegramProxyConfig(p) { decryptTelegramCredential(it) }
        return TelegramBotConfig(
            token = decryptTelegramCredential(p[K_TOKEN]),
            enabled = p[K_ENABLED] == true,
            defaultChatId = p[K_DEFAULT_CHAT_ID],
            whitelist = parseWhitelist(p[K_WHITELIST].orEmpty()),
            assistantId = p[K_ASSISTANT_ID],
            customCommands = parseCustomCommands(p[K_CUSTOM_COMMANDS].orEmpty()),
            // Default to true — preference key absent on first launch means "stream on",
            // matching the default in TelegramBotConfig.
            streamScreenshots = p[K_STREAM_SCREENSHOTS] != false,
            apiBaseUrl = p[K_API_BASE_URL].orEmpty(),
            proxyEnabled = proxy.proxyEnabled,
            proxyType = proxy.proxyType,
            proxyHost = proxy.proxyHost,
            proxyPort = proxy.proxyPort,
            proxyUsername = proxy.proxyUsername,
            proxyPassword = proxy.proxyPassword,
        )
    }

    /** Last update_id confirmed to Telegram. The next getUpdates pass uses this + 1
     *  so server-cached updates from before a process restart don't replay. */
    suspend fun lastOffset(): Long = store.data.first()[K_LAST_OFFSET] ?: 0L

    /** Persist after every successful getUpdates cycle. Reset to 0 on token change
     *  (handled by the poll loop). */
    suspend fun setLastOffset(offset: Long) {
        store.edit { p -> p[K_LAST_OFFSET] = offset }
    }

    private fun parseWhitelist(s: String): Set<Long> =
        s.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()

    /** "name|description\nname|description" → list of pairs. Empty input → empty list. */
    private fun parseCustomCommands(s: String): List<Pair<String, String>> {
        if (s.isBlank()) return emptyList()
        return s.split("\n").mapNotNull { line ->
            val idx = line.indexOf('|')
            if (idx <= 0 || idx == line.lastIndex) null
            else line.substring(0, idx) to line.substring(idx + 1)
        }
    }

    private fun serializeCustomCommands(list: List<Pair<String, String>>): String =
        list.joinToString("\n") { "${it.first}|${it.second}" }
}
