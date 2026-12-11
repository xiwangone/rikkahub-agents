package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** `parseFallbackNameList` 的边界值：损坏的 JSON 一律视为不可改写（返回 null），不猜、不丢条目。 */
class SshHostFallbackNamesTest {

    @Test
    fun `null input returns null`() {
        assertNull(parseFallbackNameList(null))
    }

    @Test
    fun `blank input returns null`() {
        assertNull(parseFallbackNameList(""))
        assertNull(parseFallbackNameList("   "))
    }

    @Test
    fun `malformed JSON returns null`() {
        assertNull(parseFallbackNameList("[\"a\", "))
        assertNull(parseFallbackNameList("not json"))
    }

    @Test
    fun `non-array JSON returns null`() {
        assertNull(parseFallbackNameList("{\"a\": 1}"))
        assertNull(parseFallbackNameList("\"a\""))
    }

    @Test
    fun `valid name list parses in order`() {
        assertEquals(listOf("a", "b"), parseFallbackNameList("[\"a\", \"b\"]"))
    }

    @Test
    fun `empty array parses to empty list`() {
        assertEquals(emptyList<String>(), parseFallbackNameList("[]"))
    }

    @Test
    fun `numbers and booleans keep their text form, null elements are dropped`() {
        assertEquals(listOf("a", "42", "true"), parseFallbackNameList("[\"a\", 42, true, null]"))
    }

    @Test
    fun `encode then parse round-trips names in order`() {
        val names = listOf("host-a", "host-b")
        assertEquals(names, parseFallbackNameList(buildFallbackNameListJson(names)))
    }

    @Test
    fun `encode empty list produces empty array json`() {
        assertEquals("[]", buildFallbackNameListJson(emptyList()))
    }

    @Test
    fun `nested arrays and objects are dropped`() {
        assertEquals(listOf("a"), parseFallbackNameList("[\"a\", [\"b\"], {\"k\": 1}]"))
    }
}
