package me.rerere.common.http

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 跨源判定：同 host 的 http:80→https:443 升级视为同源，凭据头不剥（N5）。 */
class CleartextCrossOriginTest {
    @Test
    fun `same host http 80 to https 443 upgrade is same origin`() {
        assertFalse(isCrossOriginHop("http", "api.example.com", 80, "https", "API.example.com", 443))
    }

    @Test
    fun `same host same port is same origin`() {
        assertFalse(isCrossOriginHop("https", "api.example.com", 443, "https", "api.example.com", 443))
    }

    @Test
    fun `host change is cross origin`() {
        assertTrue(isCrossOriginHop("http", "api.example.com", 80, "https", "evil.example.com", 443))
    }

    @Test
    fun `other port changes stay cross origin`() {
        assertTrue(isCrossOriginHop("http", "nas.local", 8080, "https", "nas.local", 443))
        assertTrue(isCrossOriginHop("http", "nas.local", 80, "http", "nas.local", 8080))
        assertTrue(isCrossOriginHop("https", "api.example.com", 443, "https", "api.example.com", 8443))
        // https:443 → http:80 不是升级（降级另有 requireNoHttpsDowngrade 拒绝）
        assertTrue(isCrossOriginHop("https", "api.example.com", 443, "http", "api.example.com", 80))
    }
}
