package me.rerere.rikkahub.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebScopeTest {

    @Test
    fun `read scope can use read-only methods`() {
        assertTrue(webScopeAllowsMethod("GET", WEB_SCOPE_READ))
        assertTrue(webScopeAllowsMethod("HEAD", WEB_SCOPE_READ))
        assertTrue(webScopeAllowsMethod("OPTIONS", WEB_SCOPE_READ))
    }

    @Test
    fun `read scope is denied write methods`() {
        assertFalse(webScopeAllowsMethod("POST", WEB_SCOPE_READ))
        assertFalse(webScopeAllowsMethod("PUT", WEB_SCOPE_READ))
        assertFalse(webScopeAllowsMethod("PATCH", WEB_SCOPE_READ))
        assertFalse(webScopeAllowsMethod("DELETE", WEB_SCOPE_READ))
    }

    @Test
    fun `full scope can use write methods`() {
        assertTrue(webScopeAllowsMethod("POST", WEB_SCOPE_FULL))
        assertTrue(webScopeAllowsMethod("DELETE", WEB_SCOPE_FULL))
        assertTrue(webScopeAllowsMethod("GET", WEB_SCOPE_FULL))
    }

    @Test
    fun `missing or unknown scope is treated as read`() {
        assertTrue(webScopeAllowsMethod("GET", null))
        assertFalse(webScopeAllowsMethod("POST", null))
        assertFalse(webScopeAllowsMethod("POST", "admin"))
        assertFalse(webScopeAllowsMethod("POST", ""))
    }
}
