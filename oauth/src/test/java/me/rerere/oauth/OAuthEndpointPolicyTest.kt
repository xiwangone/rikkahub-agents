package me.rerere.oauth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthEndpointPolicyTest {

    @Test
    fun `https endpoints are secure`() {
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("https://auth.example.com/token"))
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("https://auth.example.com:8443/oauth/token"))
    }

    @Test
    fun `loopback http endpoints are secure`() {
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("http://localhost:8080/token"))
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("http://127.0.0.1:8080/token"))
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("http://127.5.6.7/token"))
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("http://[::1]:8080/token"))
    }

    @Test
    fun `remote and lan http endpoints require per-server opt in`() {
        assertFalse(OAuthEndpointPolicy.isAllowedEndpoint("http://auth.example.com/token"))
        assertFalse(OAuthEndpointPolicy.isAllowedEndpoint("http://192.168.1.10:8080/token"))
        assertFalse(OAuthEndpointPolicy.isAllowedEndpoint("http://10.0.0.5/token"))
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("http://auth.example.com/token", true))
        assertTrue(OAuthEndpointPolicy.isAllowedEndpoint("http://192.168.1.10:8080/token", true))
        assertFalse(OAuthEndpointPolicy.isAllowedEndpoint("ftp://auth.example.com/token", true))
        assertFalse(OAuthEndpointPolicy.isAllowedEndpoint("not a url", true))
    }

    @Test
    fun `requireAllowedEndpoint rejects remote http token endpoint by default`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            OAuthEndpointPolicy.requireAllowedEndpoint("http://auth.example.com/token", "token_endpoint")
        }
        assertTrue(failure.message.orEmpty().contains("token_endpoint"))
        assertTrue(failure.message.orEmpty().contains("https is required"))
    }

    @Test
    fun `https downgrade redirects are denied unless explicitly allowed`() {
        assertTrue(
            OAuthEndpointPolicy.shouldBlockRedirect(
                "https://auth.example.com/token",
                "http://attacker.example.com/collect",
            )
        )
        assertFalse(
            OAuthEndpointPolicy.shouldBlockRedirect(
                "https://auth.example.com/token",
                "http://auth.example.com/token",
                allowInsecureHttp = true,
            )
        )
        assertFalse(
            OAuthEndpointPolicy.shouldBlockRedirect(
                "http://auth.example.com/metadata",
                "https://auth.example.com/metadata",
            )
        )
        assertFalse(
            OAuthEndpointPolicy.shouldBlockRedirect(
                "https://auth.example.com/metadata",
                "/next",
            )
        )
    }

    @Test
    fun `issuer match accepts same issuer and missing declaration`() {
        OAuthEndpointPolicy.requireIssuerMatch(
            "https://auth.example.com/tenant",
            "https://auth.example.com/tenant",
        )
        OAuthEndpointPolicy.requireIssuerMatch(
            "https://auth.example.com/tenant/",
            "https://auth.example.com/tenant",
        )
        OAuthEndpointPolicy.requireIssuerMatch("https://auth.example.com", null)
        OAuthEndpointPolicy.requireIssuerMatch("https://auth.example.com", "")
    }

    @Test
    fun `issuer mismatch is rejected`() {
        assertThrows(IllegalStateException::class.java) {
            OAuthEndpointPolicy.requireIssuerMatch(
                "https://auth.example.com",
                "https://attacker.example.com",
            )
        }
        assertThrows(IllegalStateException::class.java) {
            OAuthEndpointPolicy.requireIssuerMatch(
                "https://auth.example.com/tenant-a",
                "https://auth.example.com/tenant-b",
            )
        }
    }
}
