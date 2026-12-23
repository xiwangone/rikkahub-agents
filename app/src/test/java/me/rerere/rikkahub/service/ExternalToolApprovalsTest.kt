package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalToolApprovalsTest {

    @Test
    fun `approval and answer need app confirmation, plain rejection does not`() {
        assertTrue(externalApprovalNeedsAppConfirmation(approved = true, answer = null))
        assertTrue(externalApprovalNeedsAppConfirmation(approved = false, answer = "yes"))
        assertFalse(externalApprovalNeedsAppConfirmation(approved = false, answer = null))
    }

    @Test
    fun `queue keeps one entry per pending call and take removes it`() {
        var now = 0L
        val queue = ExternalToolApprovalQueue(clock = { now })
        val conv = Uuid.random()
        queue.submit(conv, "call1", "ssh_exec", ChatService.ApprovalScope.Once, "", null, "Web API")
        val second = queue.submit(
            conv, "call1", "ssh_exec", ChatService.ApprovalScope.Always, "", null, "Web API",
        )
        assertEquals(1, queue.pending.value.size)
        assertEquals(second.id, queue.take(second.id)?.id)
        assertTrue(queue.pending.value.isEmpty())
        assertNull(queue.take(second.id))
    }

    @Test
    fun `queue expires entries and caps size`() {
        var now = 0L
        val queue = ExternalToolApprovalQueue(clock = { now }, ttlMs = 1000, maxSize = 2)
        val conv = Uuid.random()
        repeat(3) { i ->
            queue.submit(conv, "call$i", "tap", ChatService.ApprovalScope.Once, "", null, "Web API")
        }
        assertEquals(2, queue.pending.value.size)
        now = 2000
        queue.pruneExpired()
        assertTrue(queue.pending.value.isEmpty())
    }

    @Test
    fun `queued request carries the actual arguments and answer`() {
        val queue = ExternalToolApprovalQueue(clock = { 0L })
        val conv = Uuid.random()
        val first = queue.submit(
            conv, "call1", "ssh_exec_saved", ChatService.ApprovalScope.Once,
            "", null, "Web API",
            toolInput = """{"name":"host-a","command":"uptime"}""",
        )
        val second = queue.submit(
            conv, "call2", "ssh_exec_saved", ChatService.ApprovalScope.Once,
            "", null, "Web API",
            toolInput = """{"name":"host-b","command":"uptime"}""",
        )
        // Same source/tool/scope, different target: the dialog content differs.
        assertTrue(first.argumentsSummary.contains("host-a"))
        assertTrue(second.argumentsSummary.contains("host-b"))
        assertTrue(first.inputDigest != second.inputDigest)
        assertEquals(
            externalApprovalInputDigest("""{"name":"host-a","command":"uptime"}"""),
            first.inputDigest,
        )
        val answered = queue.submit(
            conv, "call3", "ask_user", ChatService.ApprovalScope.Once,
            "", "yes, proceed", "Web API",
            toolInput = """{"question":"Proceed?"}""",
        )
        assertEquals("yes, proceed", answered.answer)
        assertTrue(answered.argumentsSummary.contains("Proceed?"))
    }

    @Test
    fun `arguments summary masks sensitive fields`() {
        val summary = externalApprovalArgumentsSummary(
            """{"host":"example.com","password":"hunter2","nested":{"api_key":"sk-123"}}""",
        )
        assertTrue(summary.contains("example.com"))
        assertFalse(summary.contains("hunter2"))
        assertFalse(summary.contains("sk-123"))
        assertTrue(summary.contains("***"))
    }

    @Test
    fun `telegram dropped sender log reports size only`() {
        val line = telegramDroppedSenderLogMessage(sender = 1, chatId = 2, whitelistSize = 3)
        assertTrue(line.contains("size=3"))
        assertFalse(line.contains("whitelist=["))
    }
}
