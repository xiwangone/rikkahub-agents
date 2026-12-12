package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerConfigValidationTest {

    private fun http(name: String, url: String) = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = name),
        url = url,
    )

    @Test
    fun `blank name rejected`() {
        assertEquals(
            McpServerConfigValidationError.NAME_BLANK,
            http("", "https://example.com/mcp").validationError(),
        )
        assertEquals(
            McpServerConfigValidationError.NAME_BLANK,
            http("  ", "https://example.com/mcp").validationError(),
        )
    }

    @Test
    fun `name with illegal characters rejected`() {
        assertEquals(
            McpServerConfigValidationError.NAME_INVALID,
            http("my server", "https://example.com/mcp").validationError(),
        )
        assertTrue(!isValidMcpName("服务器"))
        assertTrue(isValidMcpName("my-server_1"))
    }

    @Test
    fun `empty url rejected`() {
        assertEquals(
            McpServerConfigValidationError.URL_INVALID,
            http("srv", "").validationError(),
        )
    }

    @Test
    fun `non http url rejected`() {
        assertEquals(
            McpServerConfigValidationError.URL_INVALID,
            http("srv", "file:///etc/passwd").validationError(),
        )
        assertEquals(
            McpServerConfigValidationError.URL_INVALID,
            http("srv", "example.com/mcp").validationError(),
        )
    }

    @Test
    fun `url without host rejected`() {
        assertEquals(
            McpServerConfigValidationError.URL_INVALID,
            http("srv", "http:///mcp").validationError(),
        )
    }

    @Test
    fun `valid https url passes`() {
        assertNull(http("srv", "https://example.com/mcp").validationError())
    }

    @Test
    fun `loopback url passes in interactive context`() {
        assertNull(http("srv", "http://127.0.0.1:9090/mcp").validationError())
        assertNull(http("srv", "http://localhost:9090/mcp").validationError())
    }

    @Test
    fun `sse subtype url validated too`() {
        val sse = McpServerConfig.SseTransportServer(
            commonOptions = McpCommonOptions(name = "srv"),
            url = "",
        )
        assertEquals(McpServerConfigValidationError.URL_INVALID, sse.validationError())
        assertNull(sse.copy(url = "https://example.com/sse").validationError())
    }
}
