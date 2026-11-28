package me.rerere.rikkahub.qa

import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QaDeepLinksTest {
    @Test
    fun `resolvePath maps known routes and defaults local_tools to active assistant`() {
        assertEquals(Screen.Setting, QaDeepLinks.resolvePath("/settings", activeAssistantId = "a1"))
        assertEquals(Screen.SettingToolApprovals, QaDeepLinks.resolvePath("/tool_approvals", activeAssistantId = "a1"))
        assertEquals(Screen.SettingProvider, QaDeepLinks.resolvePath("/providers", activeAssistantId = "a1"))
        assertEquals(Screen.Assistant, QaDeepLinks.resolvePath("/assistants", activeAssistantId = "a1"))
        assertEquals(Screen.AssistantLocalTool("a1"), QaDeepLinks.resolvePath("/local_tools", activeAssistantId = "a1"))
        assertEquals(
            Screen.AssistantLocalTool("custom-id"),
            QaDeepLinks.resolvePath("/local_tools", query = mapOf("id" to "custom-id"), activeAssistantId = "a1"),
        )
        assertEquals(Screen.Workspaces(), QaDeepLinks.resolvePath("/workspace", activeAssistantId = "a1"))
        assertEquals(Screen.Backup, QaDeepLinks.resolvePath("/backup", activeAssistantId = "a1"))
        assertEquals(Screen.Log, QaDeepLinks.resolvePath("/logs", activeAssistantId = "a1"))
        assertEquals(Screen.SettingDoctor, QaDeepLinks.resolvePath("/doctor", activeAssistantId = "a1"))
        assertEquals(Screen.SettingTools, QaDeepLinks.resolvePath("/tools", activeAssistantId = "a1"))
        assertEquals(Screen.SettingPreferencesGeneral, QaDeepLinks.resolvePath("/preferences", activeAssistantId = "a1"))
        assertNull(QaDeepLinks.resolvePath("/unknown_route", activeAssistantId = "a1"))
    }
}
