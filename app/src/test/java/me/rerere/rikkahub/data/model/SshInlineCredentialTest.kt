package me.rerere.rikkahub.data.model

import me.rerere.workspace.ssh.SshAuthType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一次性凭据的判定：`$$NAME` 前缀是凭证库引用，其余非空内容按"本次运行有效"处理。
 * 判定错一边的后果：明文被当成条目名存进库，或引用被当成明文写进内存。
 */
class SshInlineCredentialTest {

    private fun draft(
        authType: SshAuthType,
        password: String = "",
        privateKey: String = "",
        passphrase: String = "",
    ) = SshWorkspaceDraft(
        name = "w",
        host = "example.com",
        username = "root",
        authType = authType,
        passwordRef = password,
        privateKeyRef = privateKey,
        passphraseRef = passphrase,
        remoteDir = "/",
    )

    @Test
    fun `direct password input becomes a one-time secret`() {
        val secret = draft(SshAuthType.PASSWORD, password = "hunter2").inlineSecretOrNull()
        assertEquals("hunter2", secret?.password)
        assertNull(secret?.privateKey)
    }

    @Test
    fun `vault reference is not treated as an inline secret`() {
        assertNull(draft(SshAuthType.PASSWORD, password = "\$\$SSH_PASSWORD").inlineSecretOrNull())
    }

    @Test
    fun `blank credential yields no inline secret`() {
        assertNull(draft(SshAuthType.PASSWORD).inlineSecretOrNull())
        assertNull(draft(SshAuthType.PRIVATE_KEY).inlineSecretOrNull())
    }

    @Test
    fun `direct private key keeps the passphrase and ignores the password field`() {
        val secret = draft(
            SshAuthType.PRIVATE_KEY,
            password = "ignored",
            privateKey = "test-key-body",
            passphrase = "pp",
        ).inlineSecretOrNull()
        assertEquals("test-key-body", secret?.privateKey)
        assertEquals("pp", secret?.passphrase)
        assertNull(secret?.password)
    }

    @Test
    fun `vault reference for the key does not leak the passphrase as a secret`() {
        val secret = draft(
            SshAuthType.PRIVATE_KEY,
            privateKey = "\$\$SSH_KEY",
            passphrase = "pp",
        ).inlineSecretOrNull()
        assertNull(secret)
    }

    @Test
    fun `passphrase vault reference is not stored as a literal`() {
        // 私钥走一次性明文、口令填 $$ 引用时，内存里不能存 "$$PASS" 字面量
        val secret = draft(
            SshAuthType.PRIVATE_KEY,
            privateKey = "test-key-body",
            passphrase = "\$\$SSH_PASSPHRASE",
        ).inlineSecretOrNull()
        assertEquals("test-key-body", secret?.privateKey)
        assertNull(secret?.passphrase)
    }

    @Test
    fun `password keeps leading and trailing spaces`() {
        // 首尾空格是合法的密码字符，不能 trim
        val secret = draft(SshAuthType.PASSWORD, password = " hunter2 ").inlineSecretOrNull()
        assertEquals(" hunter2 ", secret?.password)
    }

    @Test
    fun `passphrase keeps leading and trailing spaces`() {
        val secret = draft(
            SshAuthType.PRIVATE_KEY,
            privateKey = "test-key-body",
            passphrase = " pp ",
        ).inlineSecretOrNull()
        assertEquals(" pp ", secret?.passphrase)
    }

    // ---- effectiveInlineSecret：留空沿用回退内存、私钥留空只改口令时合成 ----

    @Test
    fun `form plaintext wins over the stored secret`() {
        val stored = SshInlineCredentials.Secret(password = "old")
        val secret = draft(SshAuthType.PASSWORD, password = "new").effectiveInlineSecret(true, stored)
        assertEquals("new", secret?.password)
    }

    @Test
    fun `blank form on an inline workspace falls back to the stored secret`() {
        val stored = SshInlineCredentials.Secret(password = "old")
        assertSame(stored, draft(SshAuthType.PASSWORD).effectiveInlineSecret(true, stored))
        val storedKey = SshInlineCredentials.Secret(privateKey = "key", passphrase = "pp")
        assertSame(storedKey, draft(SshAuthType.PRIVATE_KEY).effectiveInlineSecret(true, storedKey))
    }

    @Test
    fun `stored secret is not used outside inline mode`() {
        val stored = SshInlineCredentials.Secret(password = "old")
        assertNull(draft(SshAuthType.PASSWORD).effectiveInlineSecret(false, stored))
        assertNull(draft(SshAuthType.PASSWORD, password = "\$\$REF").effectiveInlineSecret(false, stored))
    }

    @Test
    fun `blank key with a new passphrase combines the stored key and the new passphrase`() {
        val stored = SshInlineCredentials.Secret(privateKey = "stored-key", passphrase = null)
        val secret = draft(SshAuthType.PRIVATE_KEY, passphrase = " new pp ").effectiveInlineSecret(true, stored)
        assertEquals("stored-key", secret?.privateKey)
        // 口令不 trim
        assertEquals(" new pp ", secret?.passphrase)
        assertNull(secret?.password)
    }

    @Test
    fun `blank key with a new passphrase and no stored key yields nothing`() {
        assertNull(draft(SshAuthType.PRIVATE_KEY, passphrase = "pp").effectiveInlineSecret(true, null))
        val noKey = SshInlineCredentials.Secret(privateKey = "")
        assertNull(draft(SshAuthType.PRIVATE_KEY, passphrase = "pp").effectiveInlineSecret(true, noKey))
    }

    @Test
    fun `passphrase-only edit detection`() {
        assertTrue(draft(SshAuthType.PRIVATE_KEY, passphrase = "pp").isInlinePassphraseOnlyEdit())
        // 私钥栏填了、口令是引用或留空、认证方式不是私钥：都不算
        assertFalse(draft(SshAuthType.PRIVATE_KEY, privateKey = "k", passphrase = "pp").isInlinePassphraseOnlyEdit())
        assertFalse(draft(SshAuthType.PRIVATE_KEY, passphrase = "\$\$PP").isInlinePassphraseOnlyEdit())
        assertFalse(draft(SshAuthType.PRIVATE_KEY).isInlinePassphraseOnlyEdit())
        assertFalse(draft(SshAuthType.PASSWORD, passphrase = "pp").isInlinePassphraseOnlyEdit())
    }
}
