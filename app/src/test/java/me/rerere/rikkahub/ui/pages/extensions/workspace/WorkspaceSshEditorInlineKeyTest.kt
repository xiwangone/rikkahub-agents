package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.model.SshWorkspaceDraft
import me.rerere.workspace.ssh.SshAuthType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一次性私钥工作区私钥留空、只改口令：内存里有私钥才能合成，否则编辑页要求重填私钥。
 */
class WorkspaceSshEditorInlineKeyTest {

    private fun draft(privateKey: String = "", passphrase: String = "") = SshWorkspaceDraft(
        name = "ws",
        host = "example.com",
        username = "user",
        authType = SshAuthType.PRIVATE_KEY,
        privateKeyRef = privateKey,
        passphraseRef = passphrase,
        remoteDir = "/home/user",
    )

    @Test
    fun `new passphrase without a stored key requires the key again`() {
        assertTrue(isInlinePrivateKeyRequired(draft(passphrase = "newpp"), null))
        assertTrue(isInlinePrivateKeyRequired(draft(passphrase = "newpp"), ""))
    }

    @Test
    fun `new passphrase with a stored key does not require the key`() {
        assertFalse(isInlinePrivateKeyRequired(draft(passphrase = "newpp"), "stored-key"))
    }

    @Test
    fun `other edits never require the key`() {
        // 全留空（只改端口/目录）、私钥栏已填、口令填的是库引用：都不走合成
        assertFalse(isInlinePrivateKeyRequired(draft(), null))
        assertFalse(isInlinePrivateKeyRequired(draft(privateKey = "k", passphrase = "pp"), null))
        assertFalse(isInlinePrivateKeyRequired(draft(passphrase = "\$\$MY_PP"), null))
    }
}
