package me.rerere.ai.provider

import android.content.Context
import me.rerere.ai.provider.providers.AICoreProvider
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.deepseek.DeepSeekProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.provider.providers.backend.CliCommandExecutor
import me.rerere.ai.provider.providers.backend.BackendProvider
import okhttp3.OkHttpClient

/**
 * Provider管理器，负责注册和获取Provider实例
 */
class ProviderManager(
    client: OkHttpClient,
    context: Context,
    cliExecutor: CliCommandExecutor? = null,
) {
    // 存储已注册的Provider实例
    private val providers = mutableMapOf<String, Provider<*>>()

    init {
        // 注册默认Provider
        val openAIProvider = OpenAIProvider(client, context)
        registerProvider("openai", openAIProvider)
        registerProvider("google", GoogleProvider(client, context))
        registerProvider("claude", ClaudeProvider(client, context))
        // DeepSeek uses the OpenAI wire format; the adapter only translates settings.
        registerProvider("deepseek", DeepSeekProvider(openAIProvider))
        registerProvider("aicore", AICoreProvider(context))
        registerProvider("backend", BackendProvider(client, cliExecutor))
    }

    /**
     * 注册Provider实例
     *
     * @param name Provider名称
     * @param provider Provider实例
     */
    fun registerProvider(name: String, provider: Provider<*>) {
        providers[name] = provider
    }

    /**
     * 获取Provider实例
     *
     * @param name Provider名称
     * @return Provider实例
     * @throws IllegalArgumentException 如果不存在该名称的Provider
     */
    fun getProvider(name: String): Provider<*> {
        return providers[name] ?: throw IllegalArgumentException("Provider not found: $name")
    }

    /**
     * 根据ProviderSetting获取对应的Provider实例
     *
     * @param setting Provider设置
     * @return Provider实例
     * @throws IllegalArgumentException 如果该设置类型没有注册对应的Provider
     */
    fun <T : ProviderSetting> getProviderByType(setting: T): Provider<T> {
        @Suppress("UNCHECKED_CAST")
        return getProvider(setting.providerKey) as Provider<T>
    }
}