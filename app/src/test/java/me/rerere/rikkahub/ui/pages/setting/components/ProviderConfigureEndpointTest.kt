package me.rerere.rikkahub.ui.pages.setting.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端点写回凭证库的守门条件：只在改动过、非空、合法地址时写回。
 * 端点只存在凭证库里，写成非法值之后没有第二份可回滚。
 */
class ProviderConfigureEndpointTest {

    @Test
    fun `changed valid url is written back`() {
        assertTrue(shouldWriteBackEndpoint("https://example.com/v1", "https://old.example.com"))
    }

    @Test
    fun `unchanged url is not written back`() {
        assertFalse(shouldWriteBackEndpoint("https://old.example.com", "https://old.example.com"))
    }

    @Test
    fun `blank draft is not written back`() {
        assertFalse(shouldWriteBackEndpoint("", "https://old.example.com"))
        assertFalse(shouldWriteBackEndpoint("   ", "https://old.example.com"))
    }

    @Test
    fun `invalid url is not written back`() {
        assertFalse(shouldWriteBackEndpoint("http://", "https://old.example.com"))
        assertFalse(shouldWriteBackEndpoint("not a url", "https://old.example.com"))
        assertFalse(shouldWriteBackEndpoint("://missing-scheme", "https://old.example.com"))
    }

    @Test
    fun `surrounding whitespace is trimmed before the check`() {
        assertTrue(shouldWriteBackEndpoint("  https://example.com/v1  ", "https://old.example.com"))
    }

    @Test
    fun `isValidBaseUrl accepts refs and real urls only`() {
        assertTrue("\$\$NAME.endpoint".isValidBaseUrl())
        assertTrue("https://example.com/v1".isValidBaseUrl())
        assertFalse("http://".isValidBaseUrl())
        assertFalse("".isValidBaseUrl())
    }
}
