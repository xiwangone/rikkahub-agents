package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.workspace.ssh.SshAuthType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 详情页输错密码后的重输判定：只对一次性凭据工作区弹重输框。
 */
class WorkspaceDetailRepromptTest {

    @Test
    fun `auth failure on an inline workspace reprompts`() {
        assertTrue(shouldRepromptInlineCredential(IOException("Auth fail"), true))
        assertTrue(shouldRepromptInlineCredential(IOException("Authentication failed"), true))
        assertTrue(shouldRepromptInlineCredential(IOException("auth failed"), true))
    }

    @Test
    fun `auth failure on a vault-ref workspace does not reprompt`() {
        assertFalse(shouldRepromptInlineCredential(IOException("Auth fail"), false))
    }

    @Test
    fun `non-auth failure on an inline workspace does not reprompt`() {
        assertFalse(shouldRepromptInlineCredential(IOException("Connection refused"), true))
        assertFalse(shouldRepromptInlineCredential(IOException("timed out"), true))
        assertFalse(shouldRepromptInlineCredential(IOException(""), true))
    }
}

/**
 * 编辑 inline 工作区时凭据栏留空是否算「已提供凭据」。
 */
class WorkspaceSshEditorBlockerTest {

    @Test
    fun `blank credential is kept for the same inline auth type`() {
        assertTrue(isInlineCredentialKept(true, SshAuthType.PASSWORD, SshAuthType.PASSWORD))
        assertTrue(isInlineCredentialKept(true, SshAuthType.PRIVATE_KEY, SshAuthType.PRIVATE_KEY))
    }

    @Test
    fun `switching auth type still requires credentials`() {
        assertFalse(isInlineCredentialKept(true, SshAuthType.PASSWORD, SshAuthType.PRIVATE_KEY))
        assertFalse(isInlineCredentialKept(true, SshAuthType.PRIVATE_KEY, SshAuthType.PASSWORD))
    }

    @Test
    fun `vault-ref workspaces never keep a blank credential`() {
        assertFalse(isInlineCredentialKept(false, SshAuthType.PASSWORD, SshAuthType.PASSWORD))
        assertFalse(isInlineCredentialKept(false, null, SshAuthType.PASSWORD))
        assertFalse(isInlineCredentialKept(true, null, SshAuthType.PASSWORD))
    }
}
