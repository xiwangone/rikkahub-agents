package me.rerere.rikkahub.ui.pages.setting

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.ui.pages.setting.components.oauthAccountCountFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 提供商列表长按操作（置顶 / 复制）与 OAuth 账号数映射：
 * 置顶只改顺序、复制只放位置、名字拼接与账号池映射都是纯函数。
 */
class SettingProviderPageActionsTest {

    private fun provider(name: String, models: List<Model> = emptyList()): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(id = Uuid.random(), name = name, models = models)

    @Test
    fun `pin moves target to front and keeps the rest in order`() {
        val a = provider("A")
        val b = provider("B")
        val c = provider("C")
        assertEquals(listOf(c, a, b), listOf(a, b, c).pinProviderToTop(c.id))
    }

    @Test
    fun `pin is a no-op when target is already first or missing`() {
        val a = provider("A")
        val b = provider("B")
        assertEquals(listOf(a, b), listOf(a, b).pinProviderToTop(a.id))
        assertEquals(listOf(a, b), listOf(a, b).pinProviderToTop(Uuid.random()))
    }

    @Test
    fun `duplicate inserts the copy right after the original`() {
        val model = Model(id = Uuid.random(), modelId = "gpt-1", displayName = "GPT 1")
        val a = provider("A", listOf(model))
        val b = provider("B")
        val copy = a.copyProvider(id = Uuid.random(), name = duplicateProviderName(a.name, "Copy"))
        val result = listOf(a, b).withDuplicatedProvider(a, copy)

        assertEquals(listOf(a, copy, b), result)
        assertEquals("A Copy", copy.name)
        assertNotEquals(a.id, copy.id)
        assertEquals(a.models, copy.models)
    }

    @Test
    fun `duplicate appends at the end when the target is gone`() {
        val a = provider("A")
        val b = provider("B")
        val copy = a.copyProvider(id = Uuid.random(), name = duplicateProviderName(a.name, "Copy"))
        assertEquals(listOf(a, b, copy), listOf(a, b).withDuplicatedProvider(provider("Ghost"), copy))
    }

    @Test
    fun `fresh model ids keep model content but replace every id`() {
        val m1 = Model(id = Uuid.random(), modelId = "gpt-1", displayName = "GPT 1")
        val m2 = Model(id = Uuid.random(), modelId = "gpt-2", displayName = "GPT 2")
        val a = provider("A", listOf(m1, m2))
        val copy = a.copyProvider(id = Uuid.random(), name = "A Copy").withFreshModelIds()
        assertEquals(listOf("gpt-1", "gpt-2"), copy.models.map { it.modelId })
        assertEquals(listOf("GPT 1", "GPT 2"), copy.models.map { it.displayName })
        copy.models.zip(a.models).forEach { (new, old) -> assertNotEquals(old.id, new.id) }
        assertEquals(2, copy.models.map { it.id }.toSet().size)
        // 原提供商不受影响
        assertEquals(listOf(m1, m2), a.models)
        assertEquals("A Copy", copy.name)
    }

    @Test
    fun `duplicate name joins the original name and the suffix with a space`() {
        assertEquals("OpenAI Copy", duplicateProviderName("OpenAI", "Copy"))
    }

    @Test
    fun `oauth account count is per type and chatgpt has its own pool`() {
        assertEquals(2, oauthAccountCountFor("codex", 2, 0, 0, chatgptCount = 1))
        assertEquals(1, oauthAccountCountFor("chatgpt", 2, 0, 0, chatgptCount = 1))
        assertEquals(0, oauthAccountCountFor("chatgpt", 2, 0, 0))
        assertEquals(1, oauthAccountCountFor("gemini_oauth", 0, 1, 0))
        assertEquals(0, oauthAccountCountFor("grok", 0, 0, 0))
    }

    @Test
    fun `oauth account count is null for providers without oauth sign-in`() {
        assertNull(oauthAccountCountFor("openai", 1, 1, 1))
        assertNull(oauthAccountCountFor("claude", 1, 1, 1))
        assertNull(oauthAccountCountFor("backend", 1, 1, 1))
    }
}
