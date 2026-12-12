package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归：ssh_exec_saved 的地址级回退只认握手前 / 握手中失败；
 * 命令可能已执行的错误（timeout、tool_failed、command_timeout）不得换地址重跑。
 */
class SshAddressFallbackEligibilityTest {

    @Test fun `pre-handshake failures fall back to next address`() {
        assertTrue(isAddressFallbackEligible("tcp_unreachable"))
        assertTrue(isAddressFallbackEligible("connect_failed"))
        assertTrue(isAddressFallbackEligible(FAKE_IP_ERROR))
    }

    @Test fun `post-exec failures do not rerun the command`() {
        assertFalse(isAddressFallbackEligible("timeout"))
        assertFalse(isAddressFallbackEligible("tool_failed"))
        assertFalse(isAddressFallbackEligible("command_timeout"))
    }

    @Test fun `auth and host key failures do not fall back`() {
        assertFalse(isAddressFallbackEligible("auth_failed"))
        assertFalse(isAddressFallbackEligible("host_key_changed"))
    }
}
