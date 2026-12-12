package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：工作区路径用 `..` 绕过免审批前缀检查（isWritable startsWith 漏洞）。
 * 修复后 isWritable 必须基于折叠后的真实位置判定。
 */
class WorkspaceLayoutPathTest {

    private val layout = WorkspaceLayout(
        workspaceDir = "/root",
        writableRoots = listOf("/root", "/tmp", "/skills", "/mnt/shared"),
    )

    @Test
    fun `dotdot inside root resolves back to root and stays writable`() {
        assertTrue(layout.isWritable("/root/../root/notes.md"))
        assertTrue(layout.isWritable("/root/sub/../notes.md"))
    }

    @Test
    fun `dotdot escape leaves writable roots`() {
        // 修复前 "/root/../etc" 满足 startsWith("/root/"), 会跳过审批
        assertFalse(layout.isWritable("/root/../etc/passwd"))
        assertFalse(layout.isWritable("/root//../data/secret"))
        assertFalse(layout.isWritable("/tmp/../var/tmp/evil"))
        assertFalse(layout.isWritable("/skills/../mnt/other"))
    }

    @Test
    fun `resolved symlink target may use another writable root but not an approval root`() {
        val policyLayout = WorkspaceLayout(
            workspaceDir = "/workspace",
            writableRoots = listOf("/workspace", "/tmp", "/skills"),
            approvalRoots = listOf("/mnt/shared", "/sdcard"),
        )

        assertTrue(isResolvedWorkspaceWriteTargetAllowed(policyLayout, "/workspace/link/out.txt", "/tmp/out.txt"))
        assertTrue(isResolvedWorkspaceWriteTargetAllowed(policyLayout, "/workspace/link/out.txt", "/skills/out.txt"))
        assertFalse(isResolvedWorkspaceWriteTargetAllowed(policyLayout, "/workspace/link/out.txt", "/mnt/shared/out.txt"))
        assertFalse(isResolvedWorkspaceWriteTargetAllowed(policyLayout, "/workspace/link/out.txt", "/etc/passwd"))
    }

    @Test
    fun `approval-gated path stays outside no-prompt writable roots`() {
        val policyLayout = WorkspaceLayout(
            workspaceDir = "/workspace",
            writableRoots = listOf("/workspace", "/tmp"),
            approvalRoots = listOf("/sdcard"),
        )

        assertFalse(policyLayout.isWritable("/sdcard/Download/out.txt"))
    }

    @Test
    fun `canonical rootfs path parser accepts one absolute line and rejects malformed output`() {
        assertEquals(
            "/tmp/out.txt",
            parseCanonicalGuestPath("startup\nRKH_CANONICAL_PATH_BEGIN\n/tmp/out.txt\nRKH_CANONICAL_PATH_END\n"),
        )

        listOf(
            "startup\n/tmp/out.txt\nRKH_CANONICAL_PATH_END\n",
            "RKH_CANONICAL_PATH_BEGIN\n/tmp/out.txt\n",
            "RKH_CANONICAL_PATH_BEGIN\n/tmp/out.txt\n/etc/evil\nRKH_CANONICAL_PATH_END\n",
        ).forEach { malformed ->
            try {
                parseCanonicalGuestPath(malformed)
                throw AssertionError("expected IllegalArgumentException for malformed output")
            } catch (expected: IllegalArgumentException) {
                // pass
            }
        }
    }

    @Test
    fun `trailing slashes and dot segments are folded`() {
        assertTrue(layout.isWritable("/root/sub/./nested/..//file.txt"))
        assertTrue(layout.isWritable("/root/"))
        assertTrue(layout.isWritable("/root"))
    }

    @Test
    fun `normalizeWorkspacePath canonical cases`() {
        assertEquals("/", normalizeWorkspacePath("/"))
        assertEquals("/", normalizeWorkspacePath("/.."))
        assertEquals("/", normalizeWorkspacePath("/../.."))
        assertEquals("/b", normalizeWorkspacePath("/a/..//b/./"))
        assertEquals("/b", normalizeWorkspacePath("/a/../b"))
        assertEquals("/a", normalizeWorkspacePath("//a"))
        assertEquals("/", normalizeWorkspacePath("/a/../.."))
    }

    @Test
    fun `non absolute path is rejected`() {
        try {
            normalizeWorkspacePath("root/file")
            throw AssertionError("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // pass
        }
    }
}
