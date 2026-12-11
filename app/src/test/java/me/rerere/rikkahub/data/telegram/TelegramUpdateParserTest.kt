package me.rerere.rikkahub.data.telegram

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramUpdateParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun update(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    @Test
    fun `my chat member with missing or malformed fields is dropped`() {
        assertNull(parseMyChatMember(update("{}")))
        assertNull(parseMyChatMember(update("""{"my_chat_member": {}}""")))
        assertNull(parseMyChatMember(update("""{"update_id": 1, "my_chat_member": "bad"}""")))
        assertNull(
            parseMyChatMember(
                update(
                    """
                    {"update_id": 1, "my_chat_member": {
                      "chat": "bad",
                      "new_chat_member": {"status": "member"}
                    }}
                    """.trimIndent()
                )
            )
        )
        assertNull(
            parseMyChatMember(
                update(
                    """
                    {"update_id": 1, "my_chat_member": {
                      "chat": {"id": {"bad": 1}},
                      "new_chat_member": {"status": "member"}
                    }}
                    """.trimIndent()
                )
            )
        )
        assertNull(
            parseMyChatMember(
                update(
                    """
                    {"update_id": 1, "my_chat_member": {
                      "chat": {"id": -100123},
                      "new_chat_member": {"status": {"bad": 1}}
                    }}
                    """.trimIndent()
                )
            )
        )
    }

    @Test
    fun `valid my chat member parses`() {
        val parsed = parseMyChatMember(
            update(
                """
                {"update_id": 7, "my_chat_member": {
                  "chat": {"id": -100123},
                  "new_chat_member": {"status": "administrator"}
                }}
                """.trimIndent()
            )
        )
        assertEquals(TelegramMyChatMember(7L, -100123L, "administrator"), parsed)
    }

    @Test
    fun `callback query with missing or malformed fields is dropped`() {
        assertNull(parseCallbackQuery(update("{}")))
        assertNull(parseCallbackQuery(update("""{"update_id": 1, "callback_query": []}""")))
        assertNull(
            parseCallbackQuery(
                update("""{"update_id": 1, "callback_query": {"id": {"bad": 1}}}""")
            )
        )
        assertNull(
            parseCallbackQuery(
                update("""{"update_id": 1, "callback_query": {"id": "cb-1"}}""")
            )
        )
        assertNull(
            parseCallbackQuery(
                update(
                    """
                    {"update_id": 1, "callback_query": {
                      "id": "cb-1",
                      "message": {"message_id": 5, "chat": "bad"}
                    }}
                    """.trimIndent()
                )
            )
        )
    }

    @Test
    fun `valid callback query parses and malformed optional fields degrade`() {
        val parsed = parseCallbackQuery(
            update(
                """
                {"update_id": 9, "callback_query": {
                  "id": "cb-1",
                  "from": {"id": 99},
                  "data": "approve",
                  "message": {"message_id": 5, "chat": {"id": 42}}
                }}
                """.trimIndent()
            )
        )
        assertEquals(TelegramCallbackQuery(9L, "cb-1", 42L, 5L, 99L, "approve"), parsed)

        val degraded = parseCallbackQuery(
            update(
                """
                {"update_id": 9, "callback_query": {
                  "id": "cb-1",
                  "from": "bad",
                  "data": {"bad": 1},
                  "message": {"message_id": 5, "chat": {"id": 42}}
                }}
                """.trimIndent()
            )
        )
        assertEquals(TelegramCallbackQuery(9L, "cb-1", 42L, 5L, null, ""), degraded)
    }

    @Test
    fun `incoming message with malformed attachment fields keeps text`() {
        val parsed = parseIncoming(
            update(
                """
                {"update_id": 3, "message": {
                  "message_id": 5,
                  "chat": {"id": 42},
                  "from": "bad",
                  "text": "hello",
                  "photo": "bad",
                  "document": "bad"
                }}
                """.trimIndent()
            )
        )
        assertEquals("hello", parsed?.text)
        assertNull(parsed?.senderId)
        assertTrue(parsed?.photoFileIds?.isEmpty() == true)
        assertTrue(parsed?.attachments?.isEmpty() == true)
    }
}
