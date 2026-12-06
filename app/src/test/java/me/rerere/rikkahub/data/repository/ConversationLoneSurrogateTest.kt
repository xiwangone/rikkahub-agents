package me.rerere.rikkahub.data.repository

import android.app.Application
import android.content.Context
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * 落单代理字符的会话加载测试：含落单代理字符的消息节点存库后，会话仍能打开。
 *
 * 解码失败路径会记 [AppLog]，纯 JVM 下 `android.util.Log` 未 mock 会直接抛，
 * 所以这组断言走 Robolectric。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConversationLoneSurrogateTest {

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("rikkahub.preferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        AppLog.clear()
        AppLog.startIfEnabled(context)
    }

    /** 模拟 SQLite 的 UTF-16 → UTF-8 转换：遇到代理字符就把下一个码元当低位代理拼起来，不做校验 */
    private fun simulateSqliteRoundTrip(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i].code
            if (c in 0xD800..0xDFFF && i + 1 < text.length) {
                val c2 = text[i + 1].code
                val cp = (c2 and 0x3FF) + ((c and 0x3F) shl 10) + (((c and 0x3C0) + 0x40) shl 10)
                out.appendCodePoint(cp)
                i += 2
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    private fun text(message: UIMessage) = (message.parts.single() as UIMessagePart.Text).text

    @Test
    fun `mangled node is repaired and conversation opens`() {
        // 旧版本直接写入的落单代理字符：存进去后 JSON 已坏（引号被吞）
        val raw = JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" [action: click]")))
        val stored = simulateSqliteRoundTrip(raw)

        val messages = decodeNodeMessages("node-1", stored)

        assertEquals("word \"�\" [action: click]", messages?.let { text(it.single()) })
    }

    @Test
    fun `unrecoverable node is skipped instead of failing the load`() {
        assertNull(decodeNodeMessages("node-1", "not json"))
    }

    @Test
    fun `clean node decodes normally`() {
        val raw = JsonInstant.encodeToString(listOf(UIMessage.user("hello 👜")))
        assertEquals("hello 👜", decodeNodeMessages("node-1", raw)?.let { text(it.single()) })
    }

    @Test
    fun `chat suggestions with lone surrogate survive entity round trip`() {
        val conversation = Conversation.ofId(
            Uuid.random(),
            assistantId = Uuid.random(),
            newConversation = true,
        ).copy(chatSuggestions = listOf("ask \uD83D", "next"))

        val stored = conversationToConversationEntityImpl(conversation)
        val roundTripped = stored.copy(
            chatSuggestions = simulateSqliteRoundTrip(stored.chatSuggestions)
        )
        val loaded = conversationEntityToConversationImpl(roundTripped, emptyList())

        assertEquals(listOf("ask �", "next"), loaded.chatSuggestions)
    }
}
