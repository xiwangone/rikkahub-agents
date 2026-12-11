package me.rerere.rikkahub.data.telegram

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramResultUnpackTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun obj(raw: String): JsonObject =
        json.parseToJsonElement(raw) as JsonObject

    @Test
    fun `result object accepts object and rejects other shapes`() {
        val ok = buildJsonObject { put("message_id", 5) }
        assertEquals(ok, telegramResultObject(ok, "sendMessage"))
        assertThrows(TelegramApiException::class.java) {
            telegramResultObject(JsonPrimitive(true), "sendMessage")
        }
        assertThrows(TelegramApiException::class.java) {
            telegramResultObject(buildJsonArray { }, "getMe")
        }
        assertThrows(TelegramApiException::class.java) {
            telegramResultObject(JsonNull, "getFile")
        }
    }

    @Test
    fun `result array accepts array and rejects other shapes`() {
        val ok = buildJsonArray { }
        assertEquals(ok, telegramResultArray(ok, "getUpdates"))
        assertThrows(TelegramApiException::class.java) {
            telegramResultArray(buildJsonObject { }, "getUpdates")
        }
        assertThrows(TelegramApiException::class.java) {
            telegramResultArray(JsonPrimitive("[]"), "getMyCommands")
        }
    }

    @Test
    fun `result boolean accepts boolean and rejects quoted or container shapes`() {
        assertEquals(true, telegramResultBoolean(JsonPrimitive(true), "sendChatAction"))
        assertEquals(false, telegramResultBoolean(JsonPrimitive(false), "deleteMessage"))
        assertThrows(TelegramApiException::class.java) {
            telegramResultBoolean(JsonPrimitive("true"), "sendChatAction")
        }
        assertThrows(TelegramApiException::class.java) {
            telegramResultBoolean(buildJsonObject { }, "setMyCommands")
        }
        assertThrows(TelegramApiException::class.java) {
            telegramResultBoolean(JsonNull, "deleteMyCommands")
        }
    }

    @Test
    fun `non object updates are skipped without dropping the batch`() {
        val updates = json.parseToJsonElement(
            """[{"update_id":1},"bad",42,null,{"update_id":2}]"""
        ) as kotlinx.serialization.json.JsonArray
        val objects = telegramUpdateObjects(updates)
        assertEquals(2, objects.size)
        assertEquals(1L, objects[0]["update_id"].telegramLongOrNull())
        assertEquals(2L, objects[1]["update_id"].telegramLongOrNull())
    }

    @Test
    fun `scalar guards reject type mismatched values`() {
        assertEquals("hi", JsonPrimitive("hi").telegramStringOrNull())
        assertNull(JsonPrimitive(123).telegramStringOrNull())
        assertNull(JsonPrimitive(true).telegramStringOrNull())
        assertNull(JsonNull.telegramStringOrNull())
        assertEquals(42L, JsonPrimitive(42).telegramLongOrNull())
        assertNull(JsonPrimitive("42").telegramLongOrNull())
        assertNull(JsonPrimitive("7").telegramIntOrNull())
        assertNull(JsonPrimitive("true").telegramBooleanOrNull())
    }

    @Test
    fun `envelope scalar fields degrade on type mismatch`() {
        val e = assertThrows(TelegramApiException::class.java) {
            parseTelegramEnvelope(
                """{"ok":"true","error_code":"429","description":123,""" +
                    """"parameters":{"retry_after":"7"}}""",
                "getUpdates",
                json,
            )
        }
        assertEquals(-1, e.errorCode)
        assertEquals("unknown", e.description)
        assertNull(e.retryAfterSec)
    }

    @Test
    fun `incoming message rejects quoted ids and numeric text`() {
        assertNull(
            parseIncoming(
                obj(
                    """{"update_id":"1","message":{"message_id":5,""" +
                        """"chat":{"id":42},"text":"hi"}}"""
                )
            )
        )
        assertNull(
            parseIncoming(
                obj(
                    """{"update_id":1,"message":{"message_id":5,""" +
                        """"chat":{"id":"42"},"text":"hi"}}"""
                )
            )
        )
        // Numeric text is not a ghost "123" message; nothing actionable remains.
        assertNull(
            parseIncoming(
                obj(
                    """{"update_id":1,"message":{"message_id":5,""" +
                        """"chat":{"id":42},"text":123}}"""
                )
            )
        )
    }

    @Test
    fun `incoming message degrades malformed optional fields`() {
        val parsed = parseIncoming(
            obj(
                """{"update_id":1,"message":{"message_id":5,"chat":{"id":42},""" +
                    """"from":{"id":"99"},"caption":true,"text":"hello",""" +
                    """"photo":[{"file_id":123}],""" +
                    """"document":{"file_id":456,"file_name":7}}}"""
            )
        )
        assertEquals("hello", parsed?.text)
        assertNull(parsed?.senderId)
        assertTrue(parsed?.photoFileIds?.isEmpty() == true)
        assertTrue(parsed?.attachments?.isEmpty() == true)
    }

    @Test
    fun `callback query and chat member reject numeric string fields`() {
        assertNull(
            parseCallbackQuery(
                obj(
                    """{"update_id":1,"callback_query":{"id":123,""" +
                        """"message":{"message_id":5,"chat":{"id":42}}}}"""
                )
            )
        )
        val degraded = parseCallbackQuery(
            obj(
                """{"update_id":1,"callback_query":{"id":"cb-1","data":123,""" +
                    """"message":{"message_id":5,"chat":{"id":42}}}}"""
            )
        )
        assertEquals("", degraded?.data)
        assertNull(
            parseMyChatMember(
                obj(
                    """{"update_id":1,"my_chat_member":{"chat":{"id":42},""" +
                        """"new_chat_member":{"status":123}}}"""
                )
            )
        )
    }
}
