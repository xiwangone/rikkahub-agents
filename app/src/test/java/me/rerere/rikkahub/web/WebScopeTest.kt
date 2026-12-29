package me.rerere.rikkahub.web

import me.rerere.rikkahub.data.ai.ConversationOrigin
import org.junit.Assert.assertEquals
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
    fun `only an explicit web-ui client resolves to the web ui origin`() {
        assertEquals(WEB_CLIENT_UI, resolveWebClient("web-ui"))
        assertEquals(WEB_CLIENT_UI, resolveWebClient("WEB-UI"))
        assertEquals(ConversationOrigin.WEB_UI, conversationOriginForWebClient("web-ui"))
    }

    @Test
    fun `missing api or unknown client resolves to the web api origin`() {
        for (client in listOf(null, "", "api", "API", "web", "admin")) {
            assertEquals(client, WEB_CLIENT_API, resolveWebClient(client))
            assertEquals(
                client,
                ConversationOrigin.WEB_API,
                conversationOriginForWebClient(client),
            )
        }
    }

    @Test
    fun `missing or unknown scope is treated as read`() {
        assertTrue(webScopeAllowsMethod("GET", null))
        assertFalse(webScopeAllowsMethod("POST", null))
        assertFalse(webScopeAllowsMethod("POST", "admin"))
        assertFalse(webScopeAllowsMethod("POST", ""))
    }
}
