package me.rerere.rikkahub.ui.components.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 直接粘贴公钥的校验：前缀 + 有体，只做轻校验（不校验 base64，避免误拦合法密钥）。
 *
 * 与凭证库 picker 的 entries 过滤同口径（ssh- / ecdsa- / sk- 开头）；注释段原样保留；
 * 行内换行单独拦截——换行会把 authorized_keys 的一行截断，部署后密钥不可用，
 * 不能静默放过。
 */
class DeployPublicKeyCheckTest {

    private val ed25519Body = "AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl"
    private val ed25519Key = "ssh-ed25519 $ed25519Body user@host"

    @Test
    fun `ssh-ed25519 with comment is ok and keeps comment`() {
        val check = checkDeployPublicKey(ed25519Key)
        assertTrue(check is DeployPublicKeyCheck.Ok)
        assertEquals(ed25519Key, (check as DeployPublicKeyCheck.Ok).publicKey)
    }

    @Test
    fun `ssh-rsa is ok`() {
        assertTrue(
            checkDeployPublicKey("ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQC7 user@host")
                is DeployPublicKeyCheck.Ok,
        )
    }

    @Test
    fun `ecdsa key is ok`() {
        assertTrue(
            checkDeployPublicKey("ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTY= user@host")
                is DeployPublicKeyCheck.Ok,
        )
    }

    @Test
    fun `sk-ssh-ed25519 key is ok`() {
        assertTrue(
            checkDeployPublicKey("sk-ssh-ed25519@openssh.com $ed25519Body user@host")
                is DeployPublicKeyCheck.Ok,
        )
    }

    @Test
    fun `sk-ecdsa key is ok`() {
        assertTrue(
            checkDeployPublicKey("sk-ecdsa-sha2-nistp256@openssh.com AAAAE2VjZHNhLXNoYTItbmlzdHAyNTY= user@host")
                is DeployPublicKeyCheck.Ok,
        )
    }

    @Test
    fun `leading and trailing whitespace and newline are trimmed`() {
        val check = checkDeployPublicKey("  \n$ed25519Key  \n")
        assertTrue(check is DeployPublicKeyCheck.Ok)
        assertEquals(ed25519Key, (check as DeployPublicKeyCheck.Ok).publicKey)
    }

    @Test
    fun `key without comment is ok`() {
        assertTrue(checkDeployPublicKey("ssh-ed25519 $ed25519Body") is DeployPublicKeyCheck.Ok)
    }

    @Test
    fun `empty input is empty`() {
        assertEquals(DeployPublicKeyCheck.Empty, checkDeployPublicKey(""))
    }

    @Test
    fun `whitespace-only input is empty`() {
        assertEquals(DeployPublicKeyCheck.Empty, checkDeployPublicKey("   \n  "))
    }

    @Test
    fun `type without body is missing body`() {
        assertEquals(DeployPublicKeyCheck.MissingKeyBody, checkDeployPublicKey("ssh-ed25519"))
    }

    @Test
    fun `private key header is bad prefix`() {
        assertEquals(
            DeployPublicKeyCheck.BadPrefix,
            checkDeployPublicKey("-----BEGIN OPENSSH PRIVATE KEY-----"), // ALLOW-FAKE-SECRET
        )
    }

    @Test
    fun `plain text is bad prefix`() {
        assertEquals(DeployPublicKeyCheck.BadPrefix, checkDeployPublicKey("hello world"))
    }

    @Test
    fun `ssh2 prefix is bad prefix`() {
        assertEquals(
            DeployPublicKeyCheck.BadPrefix,
            checkDeployPublicKey("ssh2-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQC7"),
        )
    }

    @Test
    fun `internal newline is multiline`() {
        assertEquals(
            DeployPublicKeyCheck.Multiline,
            checkDeployPublicKey("ssh-ed25519 AAAA\nBBBB user@host"),
        )
    }

    @Test
    fun `internal crlf is multiline`() {
        assertEquals(
            DeployPublicKeyCheck.Multiline,
            checkDeployPublicKey("ssh-ed25519 AAAA\r\nBBBB"),
        )
    }
}
