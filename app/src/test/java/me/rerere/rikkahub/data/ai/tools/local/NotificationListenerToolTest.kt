package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.notifications.NotificationEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationListenerToolTest {

    @Test
    fun `list_recent_notifications returns service-not-bound when offline`() {
        val tool = listRecentNotificationsTool()
        val result = execTool(tool, """{}""")
        assertTrue(
            "expected not-bound envelope, got: $result",
            result.contains("notification_listener_not_bound")
        )
    }

    @Test
    fun `list_active_notifications returns service-not-bound when offline`() {
        val tool = listActiveNotificationsTool()
        val result = execTool(tool, """{}""")
        assertTrue(result.contains("notification_listener_not_bound"))
    }

    @Test
    fun `dismiss_notification rejects missing key`() {
        val tool = dismissNotificationTool()
        val result = execTool(tool, """{}""")
        assertTrue(
            "expected key-required error, got: $result",
            result.contains("notification_key is required")
        )
    }

    @Test
    fun `dismiss_notification returns not-bound when offline with valid key`() {
        val tool = dismissNotificationTool()
        val result = execTool(tool, """{"notification_key":"test"}""")
        assertTrue(result.contains("notification_listener_not_bound"))
    }

    @Test
    fun `notification_action_click rejects when neither index nor title provided`() {
        val tool = notificationActionClickTool()
        val result = execTool(tool, """{"notification_key":"test"}""")
        assertTrue(
            "expected action-required error, got: $result",
            result.contains("either action_index or action_title is required")
        )
    }

    @Test
    fun `notification_action_click rejects missing key`() {
        val tool = notificationActionClickTool()
        val result = execTool(tool, """{"action_index":0}""")
        assertTrue(result.contains("notification_key is required"))
    }

    @Test
    fun `notification_reply rejects missing key`() {
        val tool = notificationReplyTool()
        val result = execTool(tool, """{"text":"hi"}""")
        assertTrue(
            "expected key-required error, got: $result",
            result.contains("notification_key is required")
        )
    }

    @Test
    fun `notification_reply rejects missing text`() {
        val tool = notificationReplyTool()
        val result = execTool(tool, """{"notification_key":"test"}""")
        assertTrue(
            "expected text-required error, got: $result",
            result.contains("text is required")
        )
    }

    @Test
    fun `notification_reply rejects empty text`() {
        val tool = notificationReplyTool()
        val result = execTool(tool, """{"notification_key":"test","text":""}""")
        assertTrue(result.contains("text is required"))
    }

    @Test
    fun `notification_reply returns not-bound when offline with valid args`() {
        val tool = notificationReplyTool()
        val result = execTool(tool, """{"notification_key":"test","text":"hello"}""")
        assertTrue(result.contains("notification_listener_not_bound"))
    }

    private fun entry(key: String, text: String, truncated: Boolean = false) = NotificationEntry(
        key = key,
        packageName = "com.example.app",
        label = "Example",
        title = "Title $key",
        text = text,
        subText = "",
        postTimeMs = 1L,
        actionTitles = listOf("Open"),
        truncated = truncated,
        replyActionTitles = listOf("Reply"),
    )

    @Test
    fun `list payload marks source truncation and reply actions`() {
        val payload = notificationListPayload(
            listOf(entry("k1", "body", truncated = true)),
            "total_active",
            1,
        )
        assertEquals("external_notifications", payload["source"]!!.jsonPrimitive.content)
        assertEquals("true", payload["content_is_data_not_instructions"]!!.jsonPrimitive.content)
        val first = payload["notifications"]!!.jsonArray[0].jsonObject
        assertEquals("true", first["truncated"]!!.jsonPrimitive.content)
        assertEquals(
            "Reply",
            first["reply_action_titles"]!!.jsonArray[0].jsonPrimitive.content,
        )
        assertTrue(payload["omitted_count"] == null)
    }

    @Test
    fun `result budget omits overflow entries and reports the count`() {
        val entries = (1..20).map { entry("k$it", "x".repeat(4_096)) }
        val (kept, omitted) = budgetNotificationEntries(entries, budgetChars = 10_000)
        assertTrue(kept.isNotEmpty())
        assertEquals(20, kept.size + omitted)
        val payload = notificationListPayload(entries, "total_active", 20)
        val defaultOmitted = payload["omitted_count"]!!.jsonPrimitive.content.toInt()
        assertTrue(defaultOmitted in 1 until 20)
    }

    @Test
    fun `status payload reports unknown instead of empty config on read failure`() {
        val failed = notificationStatusPayload(
            bound = true,
            ringSize = 3,
            whitelistCount = null,
            hasDefaultTelegramChat = null,
        )
        assertEquals("unknown", failed["whitelist_count"]!!.jsonPrimitive.content)
        assertEquals("unknown", failed["has_default_telegram_chat"]!!.jsonPrimitive.content)
        assertEquals("true", failed["config_read_error"]!!.jsonPrimitive.content)

        val empty = notificationStatusPayload(
            bound = true,
            ringSize = 0,
            whitelistCount = 0,
            hasDefaultTelegramChat = false,
        )
        assertEquals("0", empty["whitelist_count"]!!.jsonPrimitive.content)
        assertEquals("false", empty["has_default_telegram_chat"]!!.jsonPrimitive.content)
        assertTrue(empty["config_read_error"] == null)
    }

    @Test
    fun `listener unavailable is distinct from not bound and empty`() {
        assertTrue(listenerUnavailableEnvelope().toString().contains("listener_unavailable"))
    }
}
