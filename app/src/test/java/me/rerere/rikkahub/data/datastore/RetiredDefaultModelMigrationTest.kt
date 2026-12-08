package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 默认模型改名迁移回归：已安装用户的 provider.models 是旧快照，
 * 加载设置时必须把固定 id 的旧模型名换成现行默认名，否则会继续请求已停用的模型。
 */
class RetiredDefaultModelMigrationTest {

    private val deepseekId = DEFAULT_PROVIDERS.first { it.providerKey == "deepseek" }.id
    private val flashModelId = Uuid.parse("dee95e01-1111-4000-8000-000000000001")
    private val v4ProModelId = Uuid.parse("dee95e01-1111-4000-8000-000000000002")

    @Test
    fun `stored deepseek models are renamed to the current defaults`() {
        val stored = ProviderSetting.DeepSeek(
            id = deepseekId,
            models = listOf(
                Model(
                    id = flashModelId,
                    modelId = "deepseek-chat",
                    displayName = "DeepSeek Chat",
                    abilities = listOf(ModelAbility.TOOL),
                ),
                Model(
                    id = v4ProModelId,
                    modelId = "deepseek-reasoner",
                    displayName = "DeepSeek Reasoner",
                    abilities = listOf(ModelAbility.REASONING),
                ),
            ),
        )

        val merged = mergeStoredProviders(listOf(stored), emptySet())
        val deepseek = merged.first { it.providerKey == "deepseek" }

        assertEquals(
            listOf("deepseek-flash", "deepseek-v4-pro"),
            deepseek.models.map { it.modelId },
        )
        assertEquals(listOf("DeepSeek Flash", "DeepSeek V4 Pro"), deepseek.models.map { it.displayName })
        assertTrue(ModelAbility.REASONING in deepseek.models[0].abilities)
        assertTrue(ModelAbility.TOOL in deepseek.models[1].abilities)
    }

    @Test
    fun `custom model names and unrelated models are left alone`() {
        val stored = ProviderSetting.DeepSeek(
            id = deepseekId,
            models = listOf(
                Model(
                    id = flashModelId,
                    modelId = "deepseek-chat",
                    displayName = "My Fast Model",
                ),
                Model(id = Uuid.random(), modelId = "deepseek-chat", displayName = "User Added"),
            ),
        )

        val merged = mergeStoredProviders(listOf(stored), emptySet())
        val deepseek = merged.first { it.providerKey == "deepseek" }

        // 命中旧名且 id 对上固定默认模型：只换 modelId，保留用户改过的显示名
        assertEquals("deepseek-flash", deepseek.models[0].modelId)
        assertEquals("My Fast Model", deepseek.models[0].displayName)
        // id 不是默认模型：不碰
        assertEquals("deepseek-chat", deepseek.models[1].modelId)
        assertEquals("User Added", deepseek.models[1].displayName)
    }
}
