package me.rerere.rikkahub.data.datastore

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebServerListenScopeTest {

    @Test
    fun `missing or loopback scope binds localhost only`() {
        // The model default (loopback / localhostOnly=true), the stored
        // scope default and the service extra default must agree: a fresh
        // install with no stored keys is localhost-only everywhere.
        assertTrue(webServerLocalhostOnlyForScope(null))
        assertTrue(webServerLocalhostOnlyForScope(""))
        assertTrue(webServerLocalhostOnlyForScope("loopback"))
        assertTrue(Settings().webServerLocalhostOnly)
        assertTrue(webServerLocalhostOnlyForScope(Settings().webServerListenScope))
    }

    @Test
    fun `only explicit lan or any scope opens the bind`() {
        assertFalse(webServerLocalhostOnlyForScope("lan"))
        assertFalse(webServerLocalhostOnlyForScope("LAN"))
        assertFalse(webServerLocalhostOnlyForScope("any"))
        assertFalse(webServerLocalhostOnlyForScope("Any"))
    }
}
