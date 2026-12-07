package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分享带进来的附件映射回归：复制失败会让成功列表变短，mime/文件名必须按成功顺序
 * 对齐取，不能按原列表下标取——否则后一个附件会被判成前一个的类型；
 * 非媒体附件按文件选择器同口径判定进 Document，不允许的只记名不上报。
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
    fun `unknown extension without mime is unsupported, not silently dropped`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///f.bin", "application/octet-stream", "f.bin"))
        )
        assertTrue(result.parts.isEmpty())
        assertEquals(listOf("f.bin"), result.unsupportedNames)
        // 不支持的附件本地副本要交给调用方删除，不能留成孤儿文件
        assertEquals(listOf("file:///f.bin"), result.unsupportedUrls)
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
    fun `null mime with a non-listed extension is unsupported`() {
        val result = buildIncomingParts(
            listOf(attachment("file:///h.pdf", null, "h.pdf"))
        )
        assertTrue(result.parts.isEmpty())
        assertEquals(listOf("h.pdf"), result.unsupportedNames)
    }

    @Test
    fun `mixed types keep order and report only the unsupported ones`() {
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
                    url = "file:///d.pdf",
                    fileName = "d.pdf",
                    mime = "application/pdf",
                ),
            ),
            result.parts,
        )
        assertEquals(listOf("f.bin"), result.unsupportedNames)
        // 只有不支持的那份副本待删，已组装进部件的不能删
        assertEquals(listOf("file:///f.bin"), result.unsupportedUrls)
    }

    @Test
    fun `unsupported urls align with unsupported names`() {
        val result = buildIncomingParts(
            listOf(
                attachment("file:///x.apk", "application/vnd.android.package-archive", "x.apk"),
                attachment("file:///a.jpg", "image/jpeg", "a.jpg"),
                attachment("file:///y.zip", "application/zip", "y.zip"),
            )
        )
        assertEquals(listOf(UIMessagePart.Image(url = "file:///a.jpg")), result.parts)
        assertEquals(listOf("x.apk", "y.zip"), result.unsupportedNames)
        assertEquals(listOf("file:///x.apk", "file:///y.zip"), result.unsupportedUrls)
    }

    @Test
    fun `empty input maps to empty output`() {
        val result = buildIncomingParts(emptyList())
        assertTrue(result.parts.isEmpty())
        assertTrue(result.unsupportedNames.isEmpty())
        assertTrue(result.unsupportedUrls.isEmpty())
    }
}
