package me.rerere.rikkahub.ui.pages.setting

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.registry.ModelCatalogBridge
import me.rerere.ai.registry.ModelRegistry
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * 手动添加模型的能力补全：手动输入模型 ID 应与选择器添加走同一套补全——
 * 注册表查不到的文本模型默认勾上工具与推理，而不是静默失去能力。
 */
class ModelIdCompletionTest {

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
    fun `unregistered id is not in the registry`() {
        assertEquals(emptyList<ModelAbility>(), ModelRegistry.MODEL_ABILITIES.getData(UNREGISTERED_ID))
        assertEquals(listOf(Modality.TEXT), ModelRegistry.MODEL_INPUT_MODALITIES.getData(UNREGISTERED_ID))
        assertEquals(listOf(Modality.TEXT), ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(UNREGISTERED_ID))
    }

    @Test
    fun `unregistered chat model gets tool and reasoning by default`() {
        val completed = Model().withModelId(UNREGISTERED_ID)
        assertEquals(UNREGISTERED_ID, completed.modelId)
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), completed.abilities)
        assertEquals(ModelType.CHAT, completed.type)
    }

    @Test
    fun `registered model keeps registry abilities`() {
        val completed = Model().withModelId("gpt-5")
        assertEquals(listOf(ModelAbility.TOOL, ModelAbility.REASONING), completed.abilities)
        assertEquals(listOf(Modality.TEXT, Modality.IMAGE), completed.inputModalities)
    }

    @Test
    fun `non chat pattern model gets no abilities`() {
        val completed = Model().withModelId("whisper-large-v3")
        assertEquals(emptyList<ModelAbility>(), completed.abilities)
    }

    @Test
    fun `embedding pattern model infers embedding type`() {
        val completed = Model().withModelId("bge-large-en")
        assertEquals(ModelType.EMBEDDING, completed.type)
    }

    private companion object {
        const val UNREGISTERED_ID = "acme-xyzzy-quux"
    }
}
