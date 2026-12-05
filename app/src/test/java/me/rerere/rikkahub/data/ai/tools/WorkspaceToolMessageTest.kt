package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 工作区工具消息的无 Context 兜底：单测/无界面运行时也必须有可读的英文文案，
 * 不能退回通用的 "Tool error"。
 */
class WorkspaceToolMessageTest {

    @Test
    fun `credential missing message has an English fallback`() {
        // 无 Koin 时走英文兜底；有 Koin 时读 values/strings.xml，英文文案与兜底一致
        assertEquals(
            "Please open the terminal for this workspace and re-enter the credentials.",
            workspaceToolMessage(R.string.workspace_tool_credential_missing),
        )
    }
}
