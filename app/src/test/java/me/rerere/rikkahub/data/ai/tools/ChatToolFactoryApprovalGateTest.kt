package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 装配出口统一审批包装：中央集合命中的工具无论来自哪个装配来源，
 * 漏写 needsApproval 也必须逐次确认。回归 save_remote_workspace 等
 * 三工具经 ChatToolFactory 直加、绕过 LocalTools 包装免确认的问题。
 */
class ChatToolFactoryApprovalGateTest {

    private fun bareTool(name: String, needsApproval: (kotlinx.serialization.json.JsonElement) -> Boolean = { false }) =
        Tool(name = name, description = "", needsApproval = needsApproval, execute = { emptyList() })

    @Test
    fun `workspace manage tools assembled without approval are gated at the exit`() {
        val gated = applyCentralApprovalGate(
            listOf(
                bareTool("save_remote_workspace"),
                bareTool("save_sandbox_workspace"),
                bareTool("delete_workspace"),
            ),
        )
        gated.forEach { tool ->
            assertTrue(tool.name, tool.needsApproval(JsonObject(emptyMap())))
        }
    }

    @Test
    fun `central gate keeps original parameter-aware approval`() {
        val gated = applyCentralApprovalGate(
            listOf(bareTool("workspace_shell") { false }),
        ).single()
        assertTrue(gated.needsApproval(JsonObject(emptyMap())))
    }

    @Test
    fun `dry run preview stays exempt and real delete asks`() {
        val gated = applyCentralApprovalGate(listOf(bareTool("workspace_delete_file"))).single()
        assertFalse(gated.needsApproval(buildJsonObject { put("dry_run", true) }))
        assertTrue(gated.needsApproval(buildJsonObject { put("dry_run", false) }))
        assertTrue(gated.needsApproval(JsonObject(emptyMap())))
    }

    @Test
    fun `mcp relay switch is not overridden by the central gate`() {
        // mcp__* 的判定是名字规则与单工具开关取与：开关拨关的只读工具
        // 装配时 needsApproval 为 false，统一包装不得把它顶回 true。
        val gated = applyCentralApprovalGate(listOf(bareTool("mcp__srv__read_only"))).single()
        assertFalse(gated.needsApproval(JsonObject(emptyMap())))
    }

    @Test
    fun `tools outside the central set keep their own decision`() {
        val free = applyCentralApprovalGate(listOf(bareTool("workspace_list"))).single()
        assertFalse(free.needsApproval(JsonObject(emptyMap())))
        val own = applyCentralApprovalGate(listOf(bareTool("workspace_list") { true })).single()
        assertTrue(own.needsApproval(JsonObject(emptyMap())))
    }
}
