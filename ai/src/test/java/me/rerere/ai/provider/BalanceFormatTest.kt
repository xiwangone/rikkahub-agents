package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Coverage for [formatBalance]：多字段余额展示（标签 + 单位 + 后缀）与旧单字段配置的兼容。
 *
 * 契约：
 * - `fields` 非空 → 按 `标签 单位值后缀` 组装、以 ` · ` 连接；
 * - `fields` 为空 → 回退到旧的 `resultPath`（数值两位小数）；
 * - 两者都空 → 返回空串（不显示余额）；
 * - 单项求值失败只影响该项，不影响其它字段。
 */
class BalanceFormatTest {

    private fun body(json: String) = Json.parseToJsonElement(json) as JsonObject

    @Test
    fun `multi fields render label unit and suffix`() {
        val option = BalanceOption(
            fields = listOf(
                BalanceField(label = "Monthly", path = "credits.monthly", unit = "$"),
                BalanceField(label = "5h", path = "win.fiveHour.used", unit = "$", suffix = "/14"),
            ),
        )
        val out = formatBalance(body("""{"credits":{"monthly":58.48},"win":{"fiveHour":{"used":0.42}}}"""), option)
        assertEquals("Monthly $58.48 · 5h $0.42/14", out)
    }

    @Test
    fun `field without label shows value only`() {
        val option = BalanceOption(fields = listOf(BalanceField(path = "v")))
        assertEquals("3.50", formatBalance(body("""{"v":3.5}"""), option))
    }

    @Test
    fun `falls back to legacy single resultPath`() {
        val option = BalanceOption(resultPath = "data.total")
        assertEquals("12.30", formatBalance(body("""{"data":{"total":12.3}}"""), option))
    }

    @Test
    fun `blank option renders nothing`() {
        assertEquals("", formatBalance(body("{}"), BalanceOption()))
    }

    @Test
    fun `mimo balance response resolves total available via resultPath`() {
        val option = BalanceOption(resultPath = "balance_infos[0].total_available")
        assertEquals(
            "12.34",
            formatBalance(body("""{"balance_infos":[{"total_available":12.34}]}"""), option),
        )
    }

    @Test
    fun `broken field only blanks that field`() {
        val option = BalanceOption(
            fields = listOf(
                BalanceField(label = "A", path = "missing.deep.path", unit = "$"),
                BalanceField(label = "B", path = "ok", unit = "$"),
            ),
        )
        val out = formatBalance(body("""{"ok":3}"""), option)
        assertTrue("应保留可求值的字段: $out", out.contains("B $3.00"))
    }

    @Test
    fun `legacy option resolves to GET with default bearer header`() {
        val resolved = resolveBalanceRequest(
            BalanceOption(enabled = true, apiPath = "/credits", resultPath = "data.total_usage"),
            baseUrl = "https://api.example.com/v1",
            apiKey = "key-1",
        )
        assertEquals("GET", resolved.method)
        assertEquals("https://api.example.com/v1/credits", resolved.url)
        assertEquals(listOf(CustomHeader("Authorization", "Bearer key-1")), resolved.headers)
        assertNull(resolved.body)
    }

    @Test
    fun `template POST expands url headers and body without duplicating authorization`() {
        val resolved = resolveBalanceRequest(
            BalanceOption(
                enabled = true,
                apiPath = "{{baseUrl}}/credits",
                resultPath = "data.total_usage",
                method = "post",
                headers = listOf(CustomHeader("Authorization", "Bearer {{apiKey}}")),
                body = "{\"key\":\"{{ apiKey }}\"}",
            ),
            baseUrl = "https://api.example.com/v1",
            apiKey = "key-2",
        )
        assertEquals("POST", resolved.method)
        assertEquals("https://api.example.com/v1/credits", resolved.url)
        assertEquals(
            listOf(
                CustomHeader("Authorization", "Bearer key-2"),
                CustomHeader("Content-Type", "application/json"),
            ),
            resolved.headers,
        )
        assertEquals("{\"key\":\"key-2\"}", resolved.body)
    }

    @Test
    fun `blank POST body defaults to empty json object`() {
        val resolved = resolveBalanceRequest(
            BalanceOption(apiPath = "https://billing.example.com/credits", method = "POST"),
            baseUrl = "https://api.example.com/v1",
            apiKey = "key-3",
        )
        assertEquals("https://billing.example.com/credits", resolved.url)
        assertEquals("{}", resolved.body)
    }

    @Test
    fun `cross origin balance url does not get default bearer`() {
        val resolved = resolveBalanceRequest(
            BalanceOption(apiPath = "https://billing.example.com/credits"),
            baseUrl = "https://api.example.com/v1",
            apiKey = "key-x",
        )
        assertTrue(resolved.headers.none { it.name == "Authorization" })
    }

    @Test
    fun `cross origin explicit authorization header is kept`() {
        val resolved = resolveBalanceRequest(
            BalanceOption(
                apiPath = "https://billing.example.com/credits",
                headers = listOf(CustomHeader("Authorization", "Bearer {{apiKey}}")),
            ),
            baseUrl = "https://api.example.com/v1",
            apiKey = "key-x",
        )
        assertEquals(
            listOf(CustomHeader("Authorization", "Bearer key-x")),
            resolved.headers,
        )
    }

    @Test
    fun `same origin absolute balance url keeps default bearer`() {
        val resolved = resolveBalanceRequest(
            BalanceOption(apiPath = "https://api.example.com/credits"),
            baseUrl = "https://api.example.com/v1",
            apiKey = "key-x",
        )
        assertEquals(
            listOf(CustomHeader("Authorization", "Bearer key-x")),
            resolved.headers,
        )
    }

    @Test
    fun `unsupported method is a config error`() {
        try {
            resolveBalanceRequest(
                BalanceOption(apiPath = "/credits", method = "PUT"),
                baseUrl = "https://api.example.com/v1",
                apiKey = "key-4",
            )
            fail("应抛出配置错误")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("PUT"))
        }
    }
}
