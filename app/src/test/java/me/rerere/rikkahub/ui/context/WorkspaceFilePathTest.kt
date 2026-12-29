package me.rerere.rikkahub.ui.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 消息里指向工作区文件的链接/图片地址解析：`sandbox:/path` 总是工作区文件，
 * `/path` 只在绑定了主工作区时算，其余地址原样走默认处理。
 */
class WorkspaceFilePathTest {

    @Test
    fun `sandbox link decodes percent encoding`() {
        assertEquals(
            "/workspace/dir/报告 1.html",
            workspaceFilePath("sandbox:/workspace/dir/%E6%8A%A5%E5%91%8A%201.html", hasWorkspace = true),
        )
    }

    @Test
    fun `sandbox link is a workspace file even without a bound workspace`() {
        // 没绑定时仍要识别出来，调用方才能提示原因而不是静默无反应
        assertEquals(
            "/workspace/dir/a.html",
            workspaceFilePath("sandbox:/workspace/dir/a.html", hasWorkspace = false),
        )
    }

    @Test
    fun `absolute path with spaces in angle brackets`() {
        assertEquals(
            "/workspace/dir/报告 1.html",
            workspaceFilePath("</workspace/dir/报告 1.html>", hasWorkspace = true),
        )
        assertEquals(
            "/workspace/图 1.png",
            workspaceFilePath("<sandbox:/workspace/图 1.png>", hasWorkspace = true),
        )
    }

    @Test
    fun `absolute path needs a bound workspace`() {
        assertNull(workspaceFilePath("/workspace/a.html", hasWorkspace = false))
        assertEquals("/workspace/a.html", workspaceFilePath("/workspace/a.html", hasWorkspace = true))
    }

    @Test
    fun `non workspace addresses are left alone`() {
        assertNull(workspaceFilePath("//example.com/a.html", hasWorkspace = true))
        assertNull(workspaceFilePath("https://example.com/a.html", hasWorkspace = true))
        assertNull(workspaceFilePath("mailto:someone@example.com", hasWorkspace = true))
        assertNull(workspaceFilePath("relative/a.html", hasWorkspace = true))
        assertNull(workspaceFilePath("sandbox:relative/a.html", hasWorkspace = true))
        assertNull(workspaceFilePath("sandbox://example.com", hasWorkspace = true))
    }

    @Test
    fun `sandbox authority form keeps only the path`() {
        assertEquals(
            "/workspace/a.html",
            workspaceFilePath("sandbox://host/workspace/a.html", hasWorkspace = true),
        )
        assertEquals(
            "/workspace/a.html",
            workspaceFilePath("SANDBOX:/workspace/a.html", hasWorkspace = true),
        )
    }

    @Test
    fun `query and fragment are dropped and plus stays literal`() {
        assertEquals(
            "/workspace/a+b.html",
            workspaceFilePath("/workspace/a+b.html?download=1#top", hasWorkspace = true),
        )
        // 非法百分号序列原样保留，不抛异常
        assertEquals(
            "/workspace/100%.html",
            workspaceFilePath("/workspace/100%.html", hasWorkspace = true),
        )
    }
}
