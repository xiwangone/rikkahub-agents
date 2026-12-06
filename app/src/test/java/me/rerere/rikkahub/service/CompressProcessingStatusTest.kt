package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 长任务状态提示的成对 set/clear 契约：进行中显示文案，结束（成功/失败/取消）
 * 后必须清除，否则提示一直挂在聊天页。压缩入口 [compressConversation]
 * 靠它在手动/自动两路显示“压缩中”。
 */
class CompressProcessingStatusTest {

    @Test
    fun `status shows while block runs and clears after success`() = runBlocking {
        val status = MutableStateFlow<String?>(null)
        var seenInside: String? = null

        val result = withProcessingStatus(status, "Compressing...") {
            seenInside = status.value
            42
        }

        assertEquals(42, result)
        assertEquals("Compressing...", seenInside)
        assertNull(status.value)
    }

    @Test
    fun `status clears when block throws and exception propagates`() = runBlocking {
        val status = MutableStateFlow<String?>(null)

        try {
            withProcessingStatus(status, "Compressing...") {
                error("boom")
            }
            fail("expected exception")
        } catch (e: IllegalStateException) {
            assertEquals("boom", e.message)
        }
        assertNull(status.value)
    }

    @Test
    fun `status clears on cancellation`() = runBlocking {
        val status = MutableStateFlow<String?>(null)
        var cancelled = false

        try {
            withProcessingStatus(status, "Compressing...") {
                throw CancellationException("cancelled")
            }
        } catch (e: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertNull(status.value)
    }

    @Test
    fun `stale pre-existing status is cleared to null, not restored`() = runBlocking {
        // 调用前若残留旧提示，结束后必须回到 null，不能把旧提示留在聊天页。
        val status = MutableStateFlow<String?>("Stale")

        withProcessingStatus(status, "Compressing...") { }

        assertNull(status.value)
    }
}
