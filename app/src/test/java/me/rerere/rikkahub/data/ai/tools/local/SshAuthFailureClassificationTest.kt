package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Auth-failure classification shared by the terminal page, the test-connection path and
 * the fallback / retry gates: one caliber for raw exception messages and error codes.
 */
class SshAuthFailureClassificationTest {

    @Test fun `isAuthFailure matches jsch auth failure variants`() {
        assertTrue(isAuthFailure("Auth fail"))
        assertTrue(isAuthFailure("AUTH FAIL"))
        assertTrue(isAuthFailure("USERAUTH fail"))
        assertTrue(isAuthFailure("Authentication failed"))
        assertTrue(isAuthFailure("Permission denied (publickey,password)"))
        assertTrue(isAuthFailure("Permission denied (password)"))
        assertTrue(isAuthFailure("Permission denied"))
        assertTrue(isAuthFailure("auth cancel"))
    }

    @Test fun `isAuthFailure matches the auth_failed error code`() {
        assertTrue(isAuthFailure("auth_failed"))
    }

    @Test fun `isAuthFailure stays silent for connection failures`() {
        assertFalse(isAuthFailure("Connection timed out"))
        assertFalse(isAuthFailure("Connection refused: connect"))
        assertFalse(isAuthFailure("Session.connect: java.net.SocketTimeoutException"))
        assertFalse(isAuthFailure(null))
        assertFalse(isAuthFailure(""))
    }

    @Test fun `isAuthFailure does not treat an auth hostname as an auth failure`() {
        assertFalse(isAuthFailure("UnknownHostException: auth-01.example.com"))
    }

    @Test fun `isHostKeyChange matches key change messages and code`() {
        assertTrue(isHostKeyChange("HostKey has been changed"))
        assertTrue(isHostKeyChange("REMOTE HOST IDENTIFICATION HAS CHANGED"))
        assertTrue(isHostKeyChange("identification has changed"))
        assertTrue(isHostKeyChange("host_key_changed"))
    }

    @Test fun `isHostKeyChange stays silent for other failures`() {
        assertFalse(isHostKeyChange("Connection refused"))
        assertFalse(isHostKeyChange("auth_failed"))
        assertFalse(isHostKeyChange(null))
    }

    @Test fun `isFallbackEligible stops on auth failure codes and messages`() {
        assertFalse(isFallbackEligible("auth_failed"))
        assertFalse(isFallbackEligible("Auth fail"))
        assertFalse(isFallbackEligible("USERAUTH fail"))
        assertFalse(isFallbackEligible("Permission denied (publickey,password)"))
    }

    @Test fun `isFallbackEligible stops on host key change code and message`() {
        assertFalse(isFallbackEligible("host_key_changed"))
        assertFalse(isFallbackEligible("HostKey has been changed"))
    }

    @Test fun `isFallbackEligible retries connection failures`() {
        assertTrue(isFallbackEligible("connect_failed"))
        assertTrue(isFallbackEligible("tcp_unreachable"))
        assertTrue(isFallbackEligible("Connection timed out"))
    }

    @Test fun `isFallbackEligible retries jump tunnel failures`() {
        assertTrue(isFallbackEligible("jump host unreachable"))
        assertTrue(isFallbackEligible("proxy command failed"))
    }
}
