package me.rerere.rikkahub.ui.pages.setting

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.registry.ModelCatalogBridge
import me.rerere.ai.registry.ModelRegistry
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * “匹配能力”按钮：注册表查不到的模型应原样保留，不把手动设置的能力清掉；
 * 注册表登记的模型仍按注册表值刷新。
 */
class MatchCapabilitiesTest {

    @Before
    fun setUp() {
        // 把注册表钉在“内置表”上：桥置空、目录置空，避免其他单测的全局注入漏进来。
        ModelCatalogBridge.install(
            object : ModelCatalogBridge.Provider {
                override fun inputModalities(modelId: String) = null
                override fun outputModalities(modelId: String) = null
                override fun abilities(modelId: String) = null
            },
        )
        ModelRegistry.installCatalog(null)
    }

    @Test
    fun `unregistered model keeps manually set abilities`() {
        val model = Model(
            modelId = UNREGISTERED_ID,
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        assertEquals(model, matchCapabilitiesFromRegistry(model))
    }

    @Test
    fun `unregistered model keeps a single manually set ability`() {
        val model = Model(
            modelId = UNREGISTERED_ID,
            abilities = listOf(ModelAbility.TOOL),
        )
        assertEquals(model, matchCapabilitiesFromRegistry(model))
    }

    @Test
    fun `unregistered model keeps manually set input modalities`() {
        val model = Model(
            modelId = UNREGISTERED_ID,
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        assertEquals(model, matchCapabilitiesFromRegistry(model))
    }

    @Test
    fun `registered model refreshes stale abilities from the registry`() {
        val model = Model(modelId = "gpt-5", abilities = emptyList())
        val matched = matchCapabilitiesFromRegistry(model)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), matched.abilities)
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), matched.inputModalities)
    }

    @Test
    fun `registered model already matching the registry is unchanged`() {
        val model = Model(
            modelId = "gpt-5",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            outputModalities = listOf(Modality.TEXT),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        assertEquals(model, matchCapabilitiesFromRegistry(model))
    }

    private companion object {
        const val UNREGISTERED_ID = "acme-xyzzy-quux"
    }
}
