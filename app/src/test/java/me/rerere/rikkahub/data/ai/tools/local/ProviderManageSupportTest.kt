package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderManageSupportTest {

    @Test
    fun `key ref accepts vault reference and normalizes name`() {
        assertEquals("\$\$MY_KEY", validateKeyRef("\$\$my_key"))
        assertEquals("\$\$MY_KEY.field", validateKeyRef(" \$\$MY_KEY.field "))
    }

    @Test
    fun `key ref rejects plaintext`() {
        assertNull(validateKeyRef("sk-plaintext-value"))
        assertNull(validateKeyRef("MY_KEY"))
        assertNull(validateKeyRef("$$"))
        assertNull(validateKeyRef(""))
    }

    @Test
    fun `summary never exposes stored key or endpoint path`() {
        val provider = ProviderSetting.OpenAI(
            name = "Example",
            apiKey = "stored-secret-value",
            baseUrl = "https://example.com/v1?token=abc",
        )
        val summary = providerSummaryJson(provider).toString()
        assertTrue(summary.contains("example.com"))
        assertTrue(summary.contains("stored"))
        assertTrue(!summary.contains("stored-secret-value"))
        assertTrue(!summary.contains("token=abc"))
    }

    @Test
    fun `summary shows vault reference name only`() {
        val provider = ProviderSetting.OpenAI(name = "Example", apiKey = "\$\$MY_KEY")
        val summary = providerSummaryJson(provider).toString()
        assertTrue(summary.contains("vault_ref"))
        assertTrue(summary.contains("\$\$MY_KEY"))
    }

    @Test
    fun `endpoint update applies supported fields and ignores others`() {
        val provider = ProviderSetting.Claude(name = "Example")
        val params = buildJsonObject {
            put("base_url", "https://proxy.example.com/v1")
            put("use_response_api", true)
        }
        val result = applyEndpointUpdate(provider, params)
        assertEquals(listOf("base_url"), result.applied)
        assertEquals(listOf("use_response_api"), result.ignored)
        assertEquals("example.com", endpointHostOf(result.provider)?.substringAfter("proxy."))
    }

    @Test
    fun `build new provider rejects subscription type and plaintext key`() {
        val params = buildJsonObject {
            put("api_key_ref", "sk-plaintext")
        }
        val created = buildNewProvider("openai", "Example", params)
        assertTrue(created is ProviderSetting.OpenAI)
        assertEquals("", (created as ProviderSetting.OpenAI).apiKey)
        assertNull(buildNewProvider("codex", "Example", buildJsonObject {}))
    }

    @Test
    fun `parse custom headers drops invalid entries`() {
        val parsed = parseCustomHeaders(
            Json.parseToJsonElement("""[{"name":"X-A","value":"1"},{"name":"","value":"2"},{"value":"3"},42]"""),
        )
        assertEquals(1, parsed?.size)
        assertEquals("X-A", parsed?.first()?.name)
        assertNull(parseCustomHeaders(Json.parseToJsonElement("""{"name":"X"}""")))
        assertNull(parseCustomHeaders(null))
    }

    @Test
    fun `parse custom bodies drops invalid entries`() {
        val parsed = parseCustomBodies(
            Json.parseToJsonElement("""[{"key":"temperature","value":0.7},{"key":"","value":1},{"value":2}]"""),
        )
        assertEquals(1, parsed?.size)
        assertEquals("temperature", parsed?.first()?.key)
        assertNull(parseCustomBodies(null))
    }

    @Test
    fun `parse balance option is partial and rejects bad method`() {
        val current = BalanceOption(enabled = false, apiPath = "/old", method = "GET")
        val parsed = parseBalanceOption(
            Json.parseToJsonElement("""{"enabled":true,"method":"DELETE","fields":[{"label":"a","path":"x"}]}"""),
            current,
        )
        assertEquals(true, parsed?.enabled)
        assertEquals("/old", parsed?.apiPath)
        assertEquals("GET", parsed?.method)
        assertEquals(1, parsed?.fields?.size)
        assertNull(parseBalanceOption(Json.parseToJsonElement("""[]"""), current))
    }
}
