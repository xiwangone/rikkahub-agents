package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthTransportHeadersTest {

    @Test
    fun `oauth bearer is omitted from remote http resource by default`() {
        val headers = config("http://192.168.1.10/mcp").resolvedHeaders()

        assertFalse(headers.any { it.first.equals("Authorization", ignoreCase = true) })
    }

    @Test
    fun `oauth bearer is sent to remote http resource after explicit opt in`() {
        val headers = config(
            url = "http://192.168.1.10/mcp",
            allowInsecureOAuthHttp = true,
        ).resolvedHeaders()

        assertTrue(headers.contains("Authorization" to "Bearer test-access-token"))
    }

    @Test
    fun `oauth bearer remains available for https and loopback resources`() {
        assertTrue(config("https://mcp.example.com").resolvedHeaders().any { it.first == "Authorization" })
        assertTrue(config("http://127.0.0.1:8080/mcp").resolvedHeaders().any { it.first == "Authorization" })
    }

    @Test
    fun `explicit authorization header still takes precedence`() {
        val headers = config(
            url = "http://192.168.1.10/mcp",
            headers = listOf("Authorization" to "Bearer manually-configured"),
        ).resolvedHeaders()

        assertEquals(listOf("Authorization" to "Bearer manually-configured"), headers)
    }

    private fun config(
        url: String,
        allowInsecureOAuthHttp: Boolean = false,
        headers: List<Pair<String, String>> = emptyList(),
    ) = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(
            name = "Synthetic MCP",
            headers = headers,
            allowInsecureOAuthHttp = allowInsecureOAuthHttp,
            oauth = McpOAuthState(
                enabled = true,
                accessToken = "test-access-token",
            ),
        ),
        url = url,
    )
}
