package me.rerere.rikkahub.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 一次性凭据的内存生命周期：按工作区 id 绑定，删除工作区时按 id 清除。
 */
class SshInlineCredentialsTest {

    @Test
    fun `put and get round-trips per workspace id`() {
        SshInlineCredentials.put("ws-a", SshInlineCredentials.Secret(password = "pw-a"))
        SshInlineCredentials.put("ws-b", SshInlineCredentials.Secret(password = "pw-b"))
        try {
            assertEquals("pw-a", SshInlineCredentials.get("ws-a")?.password)
            assertEquals("pw-b", SshInlineCredentials.get("ws-b")?.password)
            assertNull(SshInlineCredentials.get("ws-unknown"))
        } finally {
            SshInlineCredentials.remove("ws-a")
            SshInlineCredentials.remove("ws-b")
        }
    }

    @Test
    fun `remove clears only that workspace`() {
        SshInlineCredentials.put("ws-a", SshInlineCredentials.Secret(password = "pw-a"))
        SshInlineCredentials.put("ws-b", SshInlineCredentials.Secret(password = "pw-b"))
        try {
            SshInlineCredentials.remove("ws-a")
            assertNull(SshInlineCredentials.get("ws-a"))
            assertEquals("pw-b", SshInlineCredentials.get("ws-b")?.password)
        } finally {
            SshInlineCredentials.remove("ws-b")
        }
    }

    @Test
    fun `secret reports emptiness without leaking content`() {
        val empty = SshInlineCredentials.Secret()
        assertEquals(true, empty.isEmpty)
        assertEquals("Secret(present=false)", empty.toString())
        val present = SshInlineCredentials.Secret(password = "hunter2")
        assertEquals(false, present.isEmpty)
        assertEquals("Secret(present=true)", present.toString())
    }
}
