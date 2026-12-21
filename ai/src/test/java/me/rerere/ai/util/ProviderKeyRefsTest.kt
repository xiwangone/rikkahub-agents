package me.rerere.ai.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * provider 密钥「引用展开」的契约测试。
 *
 * 锁死两条最容易被后续改动破坏的性质：
 * 1. **未注入解析器 / 引用未命中 → 抛配置错误**（绝不把 `$$名字` 字面量当真值发出）；
 * 2. **多 key 轮询前每个 token 都过一遍引用展开**（否则 `$$名` 会被当字面 key 发出去）。
 *
 * 注意：`ProviderKeyRefs.resolve` 是全局钩子，测试结束必须还原，避免污染其它用例。
 */
class ProviderKeyRefsTest {

    @After
    fun tearDown() {
        ProviderKeyRefs.resolve = null
        ProviderKeyRefs.onExpanded = null
    }

    // ── expand 的四态 ────────────────────────────────────────────────

    @Test
    fun `non reference token is returned as is`() {
        ProviderKeyRefs.resolve = { name -> "SHOULD_NOT_BE_USED_$name" }
        assertEquals("sk-abc123", ProviderKeyRefs.expand("sk-abc123"))
    }

    @Test
    fun `reference resolves to the real value`() {
        ProviderKeyRefs.resolve = { name -> if (name == "OPENAI_API_KEY") "sk-real" else null }
        assertEquals("sk-real", ProviderKeyRefs.expand("\$\$OPENAI_API_KEY"))
    }

    @Test
    fun `missing reference throws instead of sending verbatim`() {
        ProviderKeyRefs.resolve = { null }
        assertThrows(IllegalStateException::class.java) { ProviderKeyRefs.expand("\$\$MISSING") }
        assertNull(ProviderKeyRefs.expandOrNull("\$\$MISSING"))
    }

    @Test
    fun `without a resolver reference throws but literal passes`() {
        ProviderKeyRefs.resolve = null
        assertThrows(IllegalStateException::class.java) { ProviderKeyRefs.expand("\$\$OPENAI_API_KEY") }
        assertEquals("sk-abc123", ProviderKeyRefs.expand("sk-abc123"))
        assertEquals("", ProviderKeyRefs.expand(""))
    }

    @Test
    fun `reference name is case insensitive and trimmed`() {
        ProviderKeyRefs.resolve = { name -> if (name == "OPENAI_API_KEY") "sk-real" else null }
        assertEquals("sk-real", ProviderKeyRefs.expand("  \$\$openai_api_key  "))
        assertEquals("Bearer sk-real", ProviderKeyRefs.expandEmbedded("Bearer \$\$Openai_Api_Key"))
    }

    @Test
    fun `empty reference name throws`() {
        ProviderKeyRefs.resolve = { "SHOULD_NOT_BE_USED" }
        assertThrows(IllegalStateException::class.java) { ProviderKeyRefs.expand("\$\$") }
        assertThrows(IllegalStateException::class.java) { ProviderKeyRefs.expand("  \$\$  ") }
    }

    // ── 展开通知（上层写审计用）────────────────────────────────────

    @Test
    fun `onExpanded reports the credential name only when a reference resolves`() {
        val seen = mutableListOf<String>()
        ProviderKeyRefs.resolve = { name -> if (name == "OPENAI_API_KEY") "sk-real" else null }
        ProviderKeyRefs.onExpanded = { name -> seen.add(name) }

        assertEquals("sk-real", ProviderKeyRefs.expand("\$\$OPENAI_API_KEY"))
        assertThrows(IllegalStateException::class.java) { ProviderKeyRefs.expand("\$\$MISSING") }
        assertEquals("sk-abc123", ProviderKeyRefs.expand("sk-abc123"))
        assertEquals(listOf("OPENAI_API_KEY"), seen)
    }

    @Test
    fun `onExpanded stays silent without a resolver`() {
        val seen = mutableListOf<String>()
        ProviderKeyRefs.resolve = null
        ProviderKeyRefs.onExpanded = { name -> seen.add(name) }
        assertThrows(IllegalStateException::class.java) { ProviderKeyRefs.expand("\$\$OPENAI_API_KEY") }
        assertTrue(seen.isEmpty())
    }

    // ── 轮询（splitKey 经 KeyRoulette.next 间接覆盖）────────────────────

    @Test
    fun `single key is returned unchanged`() {
        assertEquals("sk-only", KeyRoulette.default().next("sk-only", "p1"))
    }

    @Test
    fun `multiple keys split on comma space and newline`() {
        val picked = KeyRoulette.default().next("k1, k2\n k3", "p1")
        assertTrue("unexpected pick: $picked", picked in setOf("k1", "k2", "k3"))
    }

    @Test
    fun `references take part in roulette as real values`() {
        ProviderKeyRefs.resolve = { name ->
            when (name) {
                "A" -> "k1"
                "B" -> "k2"
                else -> null
            }
        }
        val picked = KeyRoulette.default().next("\$\$A,\$\$B", "p1")
        assertTrue("should be a resolved value, got $picked", picked in setOf("k1", "k2"))
    }

    @Test
    fun `duplicate keys collapse and never empty the list`() {
        assertEquals("k1", KeyRoulette.default().next("k1, k1", "p1"))
    }

    @Test
    fun `unresolved reference in roulette throws config error`() {
        ProviderKeyRefs.resolve = { null }
        assertThrows(IllegalStateException::class.java) {
            KeyRoulette.default().next("\$\$MISSING", "p1")
        }
    }

    @Test
    fun `roulette skips unresolved reference when another key works`() {
        ProviderKeyRefs.resolve = { null }
        assertEquals("k1", KeyRoulette.default().next("\$\$MISSING, k1", "p1"))
    }

    // ── 带字段的引用（`$$名字.endpoint`：端点入库后请求处按它解析）────────────

    @Test
    fun `dotted field reference resolves through the injected resolver`() {
        ProviderKeyRefs.resolve = { name ->
            when (name) {
                "QINIUYUN.endpoint" -> "https://api.qiniu.com/v1"
                else -> null
            }
        }
        assertEquals("https://api.qiniu.com/v1", ProviderKeyRefs.expand("\$\$QINIUYUN.endpoint"))
    }

    @Test
    fun `unresolved field reference throws`() {
        ProviderKeyRefs.resolve = { null }
        assertThrows(IllegalStateException::class.java) {
            ProviderKeyRefs.expand("\$\$QINIUYUN.endpoint")
        }
    }

    @Test
    fun `plain url is returned as is even with a resolver installed`() {
        ProviderKeyRefs.resolve = { "SHOULD_NOT_BE_USED" }
        assertEquals("https://api.openai.com/v1", ProviderKeyRefs.expand("https://api.openai.com/v1"))
    }

    @Test
    fun `embedded unresolved fragment stays literal`() {
        ProviderKeyRefs.resolve = { null }
        assertEquals(
            "Bearer \$\$literal-token",
            ProviderKeyRefs.expandEmbedded("Bearer \$\$literal-token"),
        )
        assertEquals(
            "prefix-\$\$abc-suffix",
            ProviderKeyRefs.expandEmbedded("prefix-\$\$abc-suffix"),
        )
    }

    @Test
    fun `embedded resolved fragment expands next to literal fragment`() {
        ProviderKeyRefs.resolve = { name -> if (name == "KNOWN") "real" else null }
        assertEquals(
            "real-x \$\$unknown-y",
            ProviderKeyRefs.expandEmbedded("\$\$KNOWN-x \$\$unknown-y"),
        )
    }

    @Test
    fun `standalone embedded token throws when unresolved`() {
        ProviderKeyRefs.resolve = { null }
        // 空白分隔的独立 token 引用意图明确：未命中抛错，不把字面量当真值发出。
        assertThrows(IllegalStateException::class.java) {
            ProviderKeyRefs.expandEmbedded("Bearer \$\$MISSING")
        }
        // 非独立形态仍是字面量（cookie / 口令里出现 $$ 是正常值）。
        assertEquals("ab\$\$cd", ProviderKeyRefs.expandEmbedded("ab\$\$cd"))
        assertEquals(
            "sid=x\$\$y; t=1",
            ProviderKeyRefs.expandEmbedded("sid=x\$\$y; t=1"),
        )
    }

    @Test
    fun `unresolved embedded fragment is logged by header name and length only`() {
        val logged = mutableListOf<String>()
        me.rerere.common.log.AppLogger.install(object : me.rerere.common.log.AppLogger.Sink {
            override fun d(tag: String, message: String) { logged += message }
            override fun i(tag: String, message: String) { logged += message }
            override fun w(tag: String, message: String) { logged += message }
            override fun w(tag: String, message: String, tr: Throwable?) { logged += message }
            override fun e(tag: String, message: String) { logged += message }
            override fun e(tag: String, message: String, tr: Throwable?) { logged += message }
        })
        ProviderKeyRefs.resolve = { null }
        assertEquals(
            "sid=ab\$\$Xy12z",
            ProviderKeyRefs.expandEmbedded("sid=ab\$\$Xy12z", headerName = "Cookie"),
        )
        val line = logged.single()
        assertTrue(line.contains("Cookie"))
        assertTrue(line.contains("length 7"))
        assertTrue(!line.contains("Xy12z"))
    }

    @Test
    fun `whole value reference still throws when unresolved`() {
        ProviderKeyRefs.resolve = { null }
        assertThrows(IllegalStateException::class.java) {
            ProviderKeyRefs.expandEmbedded("\$\$MISSING")
        }
    }

}
