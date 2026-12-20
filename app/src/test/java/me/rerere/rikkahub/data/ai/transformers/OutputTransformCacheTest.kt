package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutputTransformCacheTest {

    private fun assistant(text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
    )

    @Test
    fun unchangedHeadHitsCache() {
        val cache = OutputTransformCache()
        val head = listOf(assistant("hello"))
        cache.storeHead(head, head)
        assertEquals(head, cache.cachedHead(head))
    }

    @Test
    fun sameIdWithGrownTextMissesCache() {
        // 合成提醒追加后助手消息落进历史段且仍在增长：同 id 内容变了必须重算，
        // 否则续写文本会被旧缓存结果整段吞掉。
        val cache = OutputTransformCache()
        val before = assistant("")
        cache.storeHead(listOf(before), listOf(before))
        val grown = before.copy(parts = listOf(UIMessagePart.Text("BUDGET-OK")))
        assertNull(cache.cachedHead(listOf(grown)))
    }
}
