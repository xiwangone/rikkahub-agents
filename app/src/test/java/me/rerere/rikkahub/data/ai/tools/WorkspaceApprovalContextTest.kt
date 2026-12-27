package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Approval must follow the target workspace named in the call arguments,
 * not only the assistant's bound workspace: switching `workspace` to another
 * workspace must apply that workspace's approval overrides and writable
 * roots, and an unknown target must fail closed.
 */
class WorkspaceApprovalContextTest {

    // Bound workspace A: writable area /a, no approval overrides (writes free).
    private val layoutA = WorkspaceLayout(
        workspaceDir = "/a",
        writableRoots = listOf("/a", "/tmp"),
    )

    // Target workspace B: writable area /b, write tool explicitly gated.
    private val layoutB = WorkspaceLayout(
        workspaceDir = "/b",
        writableRoots = listOf("/b", "/tmp"),
    )

    private val context = WorkspaceApprovalContext(
        boundId = "id-a",
        targets = mapOf(
            "id-a" to WorkspaceApprovalTarget(layoutA, emptyMap()),
            "id-b" to WorkspaceApprovalTarget(
                layoutB,
                mapOf("workspace_write_file" to true),
            ),
        ),
        labelToIds = mapOf(
            "alpha#id-a" to listOf("id-a"),
            "beta#id-b" to listOf("id-b"),
        ),
    )

    @Test
    fun `bound workspace write inside its writable root stays free`() {
        val args = buildJsonObject { put("path", "/a/notes.txt") }
        assertFalse(context.needsApprovalForPath("workspace_write_file", args))
    }

    @Test
    fun `switching to gated workspace requires approval even inside its writable root`() {
        val byId = buildJsonObject {
            put("workspace", "id-b")
            put("path", "/b/notes.txt")
        }
        assertTrue(context.needsApprovalForPath("workspace_write_file", byId))

        val byLabel = buildJsonObject {
            put("workspace", "Beta#id-b")
            put("path", "/b/notes.txt")
        }
        assertTrue(context.needsApprovalForPath("workspace_write_file", byLabel))

        // 纯名称不是标识：审批层 fail-closed（执行期会报错并给出 label）。
        val byPlainName = buildJsonObject {
            put("workspace", "Beta")
            put("path", "/b/notes.txt")
        }
        assertTrue(context.needsApprovalForPath("workspace_write_file", byPlainName))
    }

    @Test
    fun `bound writable root does not exempt a path in the target workspace`() {
        // /a is writable in the bound workspace but outside B's writable roots;
        // use a tool B has not gated so only the path rule can require approval.
        val args = buildJsonObject {
            put("workspace", "id-b")
            put("path", "/a/notes.txt")
        }
        assertTrue(context.needsApprovalForPath("workspace_edit_file", args))

        val insideB = buildJsonObject {
            put("workspace", "id-b")
            put("path", "/b/notes.txt")
        }
        assertFalse(context.needsApprovalForPath("workspace_edit_file", insideB))
    }

    @Test
    fun `unknown or malformed target fails closed`() {
        val unknown = buildJsonObject {
            put("workspace", "no-such-workspace")
            put("path", "/b/notes.txt")
        }
        assertTrue(context.needsApprovalForPath("workspace_write_file", unknown))
        assertTrue(context.needsApproval("workspace_read_file", unknown))

        val malformed = buildJsonObject {
            put("workspace", 42)
            put("path", "/a/notes.txt")
        }
        assertTrue(context.needsApprovalForPath("workspace_write_file", malformed))

        assertTrue(context.needsApproval("workspace_read_file", JsonPrimitive("nope")))
    }

    @Test
    fun `apply edits uses target writable roots`() {
        val insideB = buildJsonObject {
            put("workspace", "id-b")
            put("files", buildJsonArray {
                add(buildJsonObject { put("path", "/b/notes.txt") })
            })
        }
        assertFalse(context.needsApprovalForApplyEdits(insideB))

        val outsideB = buildJsonObject {
            put("workspace", "id-b")
            put("files", buildJsonArray {
                add(buildJsonObject { put("path", "/a/notes.txt") })
            })
        }
        assertTrue(context.needsApprovalForApplyEdits(outsideB))
    }
}
