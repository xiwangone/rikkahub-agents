package me.rerere.rikkahub.data.repository

import android.app.Application
import android.content.Context
import kotlinx.serialization.SerializationException
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * chatSuggestions 行的读侧加固测试：旧版本写坏的行解码失败时回落空列表，会话照常打开。
 *
 * 解码失败路径会记 [AppLog]，纯 JVM 下 `android.util.Log` 未 mock 会直接抛，
 * 所以这组断言走 Robolectric（与 ConversationLoneSurrogateTest 同一做法）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConversationChatSuggestionsDecodeTest {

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

    @Test
    fun `broken suggestions fall back to empty list`() {
        assertEquals(emptyList<String>(), decodeChatSuggestions("conv-1", "not json"))
        assertEquals(emptyList<String>(), decodeChatSuggestions("conv-1", ""))
        assertEquals(emptyList<String>(), decodeChatSuggestions("conv-1", "\"just a string\""))
        assertEquals(emptyList<String>(), decodeChatSuggestions("conv-1", "123"))
    }

    @Test
    fun `valid suggestions decode normally`() {
        val stored = JsonInstant.encodeToString(listOf("ask this", "next step"))
        assertEquals(listOf("ask this", "next step"), decodeChatSuggestions("conv-1", stored))
        assertEquals(emptyList<String>(), decodeChatSuggestions("conv-1", "[]"))
    }

    @Test
    fun `mangled suggestions from old version fall back to empty list`() {
        // 旧版本直接写入的落单代理字符：存进去后 JSON 已坏（引号被吞），先证明这行确实解不出来
        val stored = simulateSqliteRoundTrip(
            JsonInstant.encodeToString(listOf("ask \uD83D\" next"))
        )
        assertThrows(SerializationException::class.java) {
            JsonInstant.decodeFromString<List<String>>(stored)
        }
        assertEquals(emptyList<String>(), decodeChatSuggestions("conv-1", stored))
    }

    @Test
    fun `broken suggestions do not lose the rest of the conversation`() {
        val modeId = Uuid.random()
        val conversation = Conversation.ofId(
            Uuid.random(),
            assistantId = Uuid.random(),
            newConversation = true,
        ).copy(
            title = "kept title",
            modeInjectionIds = setOf(modeId),
            chatSuggestions = listOf("ask this"),
        )
        val stored = conversationToConversationEntityImpl(conversation)
        val broken = stored.copy(
            chatSuggestions = simulateSqliteRoundTrip(
                JsonInstant.encodeToString(listOf("ask \uD83D\" next"))
            )
        )
        val loaded = conversationEntityToConversationImpl(broken, emptyList())

        assertEquals(emptyList<String>(), loaded.chatSuggestions)
        assertEquals("kept title", loaded.title)
        assertEquals(setOf(modeId), loaded.modeInjectionIds)
        assertTrue(loaded.messageNodes.isEmpty())
    }
}
