package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * mergeStoredProviders 回归：加载设置不再把 AICore 强制顶回首位，
 * 拖动后的顺序与新建插在最前的顺序在加载后保持；缺失的内置项仍按旧口径重补。
 */
class ProviderOrderMergeTest {

    private val aicore = DEFAULT_PROVIDERS.first { it is ProviderSetting.AICore }
    private val litert = DEFAULT_PROVIDERS.first { it is ProviderSetting.LiteRtLocal }
    private val llamacpp = DEFAULT_PROVIDERS.first { it is ProviderSetting.LlamaCppLocal }

    @Test
    fun `aicore stays where the user put it`() {
        val first = ProviderSetting.OpenAI(name = "User OpenAI")
        val last = ProviderSetting.OpenAI(name = "Another")
        val merged = mergeStoredProviders(listOf(first, aicore, last), emptySet())
        assertEquals(0, merged.indexOf(first))
        assertEquals(1, merged.indexOf(aicore))
        assertTrue(merged.indexOf(last) > merged.indexOf(aicore))
    }

    @Test
    fun `new provider added at the front stays at the front`() {
        val added = ProviderSetting.OpenAI(name = "Fresh")
        val merged = mergeStoredProviders(listOf(added, aicore), emptySet())
        assertEquals(0, merged.indexOf(added))
        assertEquals(1, merged.indexOf(aicore))
    }

    @Test
    fun `missing on-device providers are re-seeded at the top`() {
        val remote = ProviderSetting.OpenAI(name = "Remote")
        val merged = mergeStoredProviders(listOf(remote), emptySet())
        assertEquals(listOf(aicore, litert, llamacpp), merged.take(3))
        assertEquals(3, merged.indexOf(remote))
    }

    @Test
    fun `deleted built-ins are not resurrected`() {
        val remote = ProviderSetting.OpenAI(name = "Remote")
        val merged = mergeStoredProviders(
            listOf(remote),
            setOf(aicore.id, litert.id, llamacpp.id),
        )
        assertTrue(merged.none { it.id == aicore.id })
        assertTrue(merged.none { it.id == litert.id })
        assertTrue(merged.none { it.id == llamacpp.id })
        assertEquals(0, merged.indexOf(remote))
    }

    @Test
    fun `empty stored list seeds defaults in order`() {
        val merged = mergeStoredProviders(emptyList(), emptySet())
        assertEquals(DEFAULT_PROVIDERS.size, merged.size)
        assertEquals(listOf(aicore, litert, llamacpp), merged.take(3))
    }
}
