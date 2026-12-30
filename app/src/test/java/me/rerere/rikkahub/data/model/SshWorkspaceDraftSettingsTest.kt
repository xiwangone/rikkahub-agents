package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.repository.toSettings
import me.rerere.workspace.ssh.SshAuthType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 表单转持久化配置的凭据分支：编辑已有的一次性工作区留空沿用、私钥明文 + 口令引用的混合模式。
 */
class SshWorkspaceDraftSettingsTest {

    private fun previousInline(
        authType: SshAuthType = SshAuthType.PASSWORD,
        passphraseRef: String? = null,
    ) = SshWorkspaceSettings(
        host = "example.com",
        username = "user",
        authType = authType,
        remoteDir = "/home/user",
        passphraseRef = passphraseRef,
        inlineCredential = true,
    )

    private fun previousVaultRef(authType: SshAuthType = SshAuthType.PASSWORD) = SshWorkspaceSettings(
        host = "example.com",
        username = "user",
        authType = authType,
        remoteDir = "/home/user",
        passwordRef = "\$\$MY_PASS",
        privateKeyRef = "\$\$MY_KEY",
        inlineCredential = false,
    )

    private fun draft(
        authType: SshAuthType,
        password: String = "",
        privateKey: String = "",
        passphrase: String = "",
    ) = SshWorkspaceDraft(
        name = "ws",
        host = "example.com",
        username = "user",
        authType = authType,
        passwordRef = password,
        privateKeyRef = privateKey,
        passphraseRef = passphrase,
        remoteDir = "/home/user",
    )

    @Test
    fun `editing an inline workspace with a blank password keeps inline mode`() {
        val settings = draft(SshAuthType.PASSWORD).toSettings(previousInline())
        assertTrue(settings.inlineCredential)
        assertNull(settings.passwordRef)
    }

    @Test
    fun `editing an inline key workspace with blank fields keeps inline mode`() {
        val settings = draft(SshAuthType.PRIVATE_KEY).toSettings(previousInline(SshAuthType.PRIVATE_KEY))
        assertTrue(settings.inlineCredential)
        assertNull(settings.privateKeyRef)
    }

    @Test
    fun `editing an inline workspace with a new password stays inline`() {
        val settings = draft(SshAuthType.PASSWORD, password = "newpw").toSettings(previousInline())
        assertTrue(settings.inlineCredential)
        assertNull(settings.passwordRef)
    }

    @Test
    fun `switching auth type on an inline workspace still requires credentials`() {
        try {
            draft(SshAuthType.PRIVATE_KEY).toSettings(previousInline(SshAuthType.PASSWORD))
            fail("expected credential requirement")
        } catch (e: IllegalArgumentException) {
            assertEquals("Private key credential is required", e.message)
        }
    }

    @Test
    fun `new workspace with a blank password still requires credentials`() {
        try {
            draft(SshAuthType.PASSWORD).toSettings(null)
            fail("expected credential requirement")
        } catch (e: IllegalArgumentException) {
            assertEquals("Password credential is required", e.message)
        }
    }

    @Test
    fun `editing a vault-ref workspace with a blank password keeps the saved ref`() {
        val settings = draft(SshAuthType.PASSWORD).toSettings(previousVaultRef())
        assertTrue(!settings.inlineCredential)
        assertEquals("\$\$MY_PASS", settings.passwordRef)
    }

    @Test
    fun `inline private key with a vault passphrase reference keeps the reference`() {
        val settings = draft(
            SshAuthType.PRIVATE_KEY,
            privateKey = "test-key-body",
            passphrase = "\$\$MY_PP",
        ).toSettings(null)
        assertTrue(settings.inlineCredential)
        assertNull(settings.privateKeyRef)
        assertEquals("\$\$MY_PP", settings.passphraseRef)
    }

    @Test
    fun `inline private key with a literal passphrase keeps it out of refs`() {
        val settings = draft(
            SshAuthType.PRIVATE_KEY,
            privateKey = "test-key-body",
            passphrase = "plainpp",
        ).toSettings(null)
        assertTrue(settings.inlineCredential)
        assertNull(settings.passphraseRef)
    }

    @Test
    fun `ref private key with a ref passphrase stays fully referenced`() {
        val settings = draft(
            SshAuthType.PRIVATE_KEY,
            privateKey = "\$\$MY_KEY",
            passphrase = "\$\$MY_PP",
        ).toSettings(null)
        assertTrue(!settings.inlineCredential)
        assertEquals("\$\$MY_KEY", settings.privateKeyRef)
        assertEquals("\$\$MY_PP", settings.passphraseRef)
    }

    @Test
    fun `blank passphrase on an inline key workspace keeps the saved passphrase ref`() {
        val settings = draft(SshAuthType.PRIVATE_KEY).toSettings(
            previousInline(SshAuthType.PRIVATE_KEY, passphraseRef = "\$\$MY_PP"),
        )
        assertTrue(settings.inlineCredential)
        assertEquals("\$\$MY_PP", settings.passphraseRef)
    }

    @Test
    fun `blank key with a new literal passphrase keeps inline mode and the saved passphrase ref`() {
        // 私钥留空只改口令：新口令与内存私钥合成后进内存，库里原 $$ 口令引用不清掉
        val settings = draft(SshAuthType.PRIVATE_KEY, passphrase = "newpp").toSettings(
            previousInline(SshAuthType.PRIVATE_KEY, passphraseRef = "\$\$MY_PP"),
        )
        assertTrue(settings.inlineCredential)
        assertNull(settings.privateKeyRef)
        assertEquals("\$\$MY_PP", settings.passphraseRef)
    }

    @Test
    fun `blank key with a new literal passphrase and no saved ref stays without ref`() {
        val settings = draft(SshAuthType.PRIVATE_KEY, passphrase = "newpp").toSettings(
            previousInline(SshAuthType.PRIVATE_KEY),
        )
        assertTrue(settings.inlineCredential)
        assertNull(settings.passphraseRef)
    }

    @Test
    fun `toSettings parses fallback address texts and caps at five`() {
        val settings = draft(SshAuthType.PASSWORD).copy(
            fallbackAddressTexts = listOf(
                "64.205.78.70",
                "2606:6680:5:1::1:2222",
                "[2606:6680:5:1::1]:2222",
                "10.0.0.2",
                "10.0.0.3",
                "10.0.0.4",
            ),
        ).toSettings(previousVaultRef())
        // 去重、上限 5；裸 IPv6（多个 `:`）整行当主机名、无端口。
        assertEquals(
            listOf(
                me.rerere.workspace.ssh.SshFallbackAddress("64.205.78.70", null),
                me.rerere.workspace.ssh.SshFallbackAddress("2606:6680:5:1::1:2222", null),
                me.rerere.workspace.ssh.SshFallbackAddress("2606:6680:5:1::1", 2222),
                me.rerere.workspace.ssh.SshFallbackAddress("10.0.0.2", null),
                me.rerere.workspace.ssh.SshFallbackAddress("10.0.0.3", null),
            ),
            settings.fallbackAddresses,
        )
    }

    @Test
    fun `parseFallbackAddressTextsOrThrow rejects invalid lines instead of dropping`() {
        assertEquals(
            listOf(me.rerere.workspace.ssh.SshFallbackAddress("10.0.0.2", 2222)),
            me.rerere.rikkahub.data.repository.parseFallbackAddressTextsOrThrow(
                listOf("", "10.0.0.2:2222"),
            ),
        )
        try {
            me.rerere.rikkahub.data.repository.parseFallbackAddressTextsOrThrow(
                listOf("not an address"),
            )
            fail("invalid fallback address must be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
