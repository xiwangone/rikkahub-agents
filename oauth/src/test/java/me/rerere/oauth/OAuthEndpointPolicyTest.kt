package me.rerere.oauth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthEndpointPolicyTest {

    @Test
    fun `https endpoints are secure`() {
        assertTrue(OAuthEndpointPolicy.isSecureEndpoint("https://auth.example.com/token"))
        assertTrue(OAuthEndpointPolicy.isSecureEndpoint("https://auth.example.com:8443/oauth/token"))
    }

    @Test
    fun `loopback http endpoints are secure`() {
        assertTrue(OAuthEndpointPolicy.isSecureEndpoint("http://localhost:8080/token"))
        assertTrue(OAuthEndpointPolicy.isSecureEndpoint("http://127.0.0.1:8080/token"))
        assertTrue(OAuthEndpointPolicy.isSecureEndpoint("http://127.5.6.7/token"))
        assertTrue(OAuthEndpointPolicy.isSecureEndpoint("http://[::1]:8080/token"))
    }

    @Test
    fun `remote and lan http endpoints are insecure`() {
        assertFalse(OAuthEndpointPolicy.isSecureEndpoint("http://auth.example.com/token"))
        assertFalse(OAuthEndpointPolicy.isSecureEndpoint("http://192.168.1.10:8080/token"))
        assertFalse(OAuthEndpointPolicy.isSecureEndpoint("http://10.0.0.5/token"))
        assertFalse(OAuthEndpointPolicy.isSecureEndpoint("not a url"))
    }

    @Test
    fun `requireSecureEndpoint rejects http token endpoint with reason`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            OAuthEndpointPolicy.requireSecureEndpoint("http://auth.example.com/token", "token_endpoint")
        }
        assertTrue(failure.message.orEmpty().contains("token_endpoint"))
        assertTrue(failure.message.orEmpty().contains("https is required"))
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
