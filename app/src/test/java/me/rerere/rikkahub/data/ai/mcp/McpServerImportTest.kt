package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpServerImportTest {

    @Test
    fun `valid entries imported`() {
        val result = parseMcpServersFromJson(
            """
            {"mcpServers":{
              "alpha":{"url":"https://example.com/mcp"},
              "beta":{"type":"sse","url":"https://example.com/sse","headers":{"X-Key":"v"}}
            }}
            """.trimIndent(),
        )
        assertEquals(0, result.rejectedCount)
        assertEquals(listOf("alpha", "beta"), result.configs.map { it.commonOptions.name })
        assertTrue(result.configs[0] is McpServerConfig.StreamableHTTPServer)
        assertTrue(result.configs[1] is McpServerConfig.SseTransportServer)
        assertEquals(listOf("X-Key" to "v"), result.configs[1].commonOptions.headers)
    }

    @Test
    fun `invalid url entries filtered and counted`() {
        val result = parseMcpServersFromJson(
            """
            {"mcpServers":{
              "good":{"url":"https://example.com/mcp"},
              "empty":{"url":""},
              "scheme":{"url":"file:///etc/passwd"},
              "nohost":{"url":"http:///mcp"}
            }}
            """.trimIndent(),
        )
        assertEquals(listOf("good"), result.configs.map { it.commonOptions.name })
        assertEquals(3, result.rejectedCount)
    }

    @Test
    fun `missing url and blank name counted as rejected`() {
        val result = parseMcpServersFromJson(
            """
            {"mcpServers":{
              "nourl":{"type":"sse"},
              "":{"url":"https://example.com/mcp"}
            }}
            """.trimIndent(),
        )
        assertTrue(result.configs.isEmpty())
        assertEquals(2, result.rejectedCount)
    }

    @Test
    fun `loopback url imported in interactive context`() {
        val result = parseMcpServersFromJson(
            """{"mcpServers":{"local":{"url":"http://127.0.0.1:9090/mcp"}}}""",
        )
        assertEquals(1, result.configs.size)
        assertEquals(0, result.rejectedCount)
    }

    @Test
    fun `missing mcpServers yields empty result`() {
        val result = parseMcpServersFromJson("""{"other":{}}""")
        assertTrue(result.configs.isEmpty())
        assertEquals(0, result.rejectedCount)
    }
}
