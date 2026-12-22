package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分享带进来的附件映射回归：复制失败会让成功列表变短，mime/文件名必须按成功顺序
 * 对齐取，不能按原列表下标取——否则后一个附件会被判成前一个的类型；
 * 非媒体附件一律进 Document（含压缩包/未知类型，副本在私有目录经工具读取）。
 */
class IncomingAttachmentsTest {

    private fun attachment(url: String, mime: String?, name: String) =
        IncomingAttachment(localUrl = url, mimeType = mime, displayName = name)

    @Test
    fun `image video audio map to their parts in order`() {
        val result = buildIncomingParts(
            listOf(
                attachment("file:///a.jpg", "image/jpeg", "a.jpg"),
                attachment("file:///b.mp4", "video/mp4", "b.mp4"),
                attachment("file:///c.mp3", "audio/mpeg", "c.mp3"),
            )
        )
        assertEquals(
            listOf(
                UIMessagePart.Image(url = "file:///a.jpg"),
                UIMessagePart.Video(url = "file:///b.mp4"),
                UIMessagePart.Audio(url = "file:///c.mp3"),
            ),
            result.parts,
        )
        assertTrue(result.unsupportedNames.isEmpty())
    }

    @Test
    fun `pdf becomes a document part`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///d.pdf", "application/pdf", "d.pdf"))
        )
        assertEquals(
            listOf(
                UIMessagePart.Document(
                    url = "file:///d.pdf",
                    fileName = "d.pdf",
                    mime = "application/pdf",
                )
            ),
            result.parts,
        )
        assertTrue(result.unsupportedNames.isEmpty())
    }

    @Test
    fun `plain text becomes a document part`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///e.txt", "text/plain", "e.txt"))
        )
        assertEquals(
            listOf(
                UIMessagePart.Document(
                    url = "file:///e.txt",
                    fileName = "e.txt",
                    mime = "text/plain",
                )
            ),
            result.parts,
        )
    }

    @Test
    fun `unknown binary becomes a document part kept in the private directory`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///f.bin", "application/octet-stream", "f.bin"))
        )
        assertEquals(
            listOf(
                UIMessagePart.Document(
                    url = "file:///f.bin",
                    fileName = "f.bin",
                    mime = "application/octet-stream",
                )
            ),
            result.parts,
        )
        assertTrue(result.unsupportedNames.isEmpty())
        assertTrue(result.unsupportedUrls.isEmpty())
    }

    @Test
    fun `null mime falls back to the extension allowlist`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///g.txt", null, "g.txt"))
        )
        assertEquals(
            listOf(
                UIMessagePart.Document(
                    url = "file:///g.txt",
                    fileName = "g.txt",
                    mime = "application/octet-stream",
                )
            ),
            result.parts,
        )
    }

    @Test
    fun `null mime pdf still becomes a document part`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///h.pdf", null, "h.pdf"))
        )
        assertEquals(
            listOf(
                UIMessagePart.Document(
                    url = "file:///h.pdf",
                    fileName = "h.pdf",
                    mime = "application/octet-stream",
                )
            ),
            result.parts,
        )
        assertTrue(result.unsupportedNames.isEmpty())
    }

    @Test
    fun `mixed types keep order including archives as documents`() {
        val result = buildIncomingParts(
            listOf(
                attachment("file:///a.jpg", "image/jpeg", "a.jpg"),
                attachment("file:///f.bin", "application/octet-stream", "f.bin"),
                attachment("file:///d.pdf", "application/pdf", "d.pdf"),
            )
        )
        assertEquals(
            listOf(
                UIMessagePart.Image(url = "file:///a.jpg"),
                UIMessagePart.Document(
                    url = "file:///f.bin",
                    fileName = "f.bin",
                    mime = "application/octet-stream",
                ),
                UIMessagePart.Document(
                    url = "file:///d.pdf",
                    fileName = "d.pdf",
                    mime = "application/pdf",
                ),
            ),
            result.parts,
        )
        assertTrue(result.unsupportedNames.isEmpty())
        assertTrue(result.unsupportedUrls.isEmpty())
    }

    @Test
    fun `archives and packages become document parts in order`() {
        val result = buildIncomingParts(
            listOf(
                attachment("file:///x.apk", "application/vnd.android.package-archive", "x.apk"),
                attachment("file:///a.jpg", "image/jpeg", "a.jpg"),
                attachment("file:///y.zip", "application/zip", "y.zip"),
            )
        )
        assertEquals(
            listOf(
                UIMessagePart.Document(
                    url = "file:///x.apk",
                    fileName = "x.apk",
                    mime = "application/vnd.android.package-archive",
                ),
                UIMessagePart.Image(url = "file:///a.jpg"),
                UIMessagePart.Document(
                    url = "file:///y.zip",
                    fileName = "y.zip",
                    mime = "application/zip",
                ),
            ),
            result.parts,
        )
        assertTrue(result.unsupportedNames.isEmpty())
    }

    @Test
    fun `empty input maps to empty output`() {
        val result = buildIncomingParts(emptyList())
        assertTrue(result.parts.isEmpty())
        assertTrue(result.unsupportedNames.isEmpty())
        assertTrue(result.unsupportedUrls.isEmpty())
    }
}
