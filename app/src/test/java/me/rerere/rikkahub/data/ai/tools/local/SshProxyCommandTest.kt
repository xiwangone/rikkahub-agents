package me.rerere.rikkahub.data.ai.tools.local

import com.jcraft.jsch.JSchException
import com.jcraft.jsch.ProxyHTTP
import com.jcraft.jsch.ProxySOCKS4
import com.jcraft.jsch.ProxySOCKS5
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Tests for the `nc -X ... -x host:port` proxy-command recognition: Android only
 * ships toybox nc (no -X/-x options), so those spellings are mapped to JSch's
 * built-in proxy classes instead of spawning a process.
 */
class SshProxyCommandTest {

    @Test
    fun httpConnectNcCommandMapsToHttpProxyEndpoint() {
        val argv = splitProxyCommand("nc -X connect -x 127.0.0.1:9999 %h %p", "10.0.0.1", 22)
        assertEquals(NcProxyEndpoint(NcProxyKind.HTTP, "127.0.0.1", 9999), parseNcProxyArgv(argv))
    }

    @Test
    fun socksNcCommandsMapToTheirKinds() {
        assertEquals(
            NcProxyEndpoint(NcProxyKind.SOCKS5, "127.0.0.1", 1080),
            parseNcProxyArgv(splitProxyCommand("nc -X 5 -x 127.0.0.1:1080 %h %p", "10.0.0.1", 22)),
        )
        assertEquals(
            NcProxyEndpoint(NcProxyKind.SOCKS4, "proxy.local", 1080),
            parseNcProxyArgv(splitProxyCommand("nc -X 4 -x proxy.local:1080 %h %p", "10.0.0.1", 22)),
        )
    }

    @Test
    fun combinedShortOptionsAndAbsolutePathAreAccepted() {
        val argv = listOf("/system/bin/nc", "-Xconnect", "-x127.0.0.1:8080", "10.0.0.1", "22")
        assertEquals(NcProxyEndpoint(NcProxyKind.HTTP, "127.0.0.1", 8080), parseNcProxyArgv(argv))
    }

    @Test
    fun bracketsIpv6ProxyEndpointIsParsed() {
        assertEquals(
            NcProxyEndpoint(NcProxyKind.SOCKS5, "::1", 1080),
            parseNcProxyArgv(listOf("netcat", "-X", "5", "-x", "[::1]:1080", "10.0.0.1", "22")),
        )
    }

    @Test
    fun nonProxyNcAndOtherCommandsAreNotRecognised() {
        assertNull(parseNcProxyArgv(splitProxyCommand("nc %h %p", "10.0.0.1", 22)))
        assertNull(parseNcProxyArgv(splitProxyCommand("nc -x 127.0.0.1:9999 %h %p", "10.0.0.1", 22)))
        assertNull(parseNcProxyArgv(splitProxyCommand("nc -X connect %h %p", "10.0.0.1", 22)))
        assertNull(parseNcProxyArgv(splitProxyCommand("nc -X 6 -x 127.0.0.1:1080 %h %p", "10.0.0.1", 22)))
        assertNull(parseNcProxyArgv(splitProxyCommand("nc -X connect -x bad %h %p", "10.0.0.1", 22)))
        assertNull(parseNcProxyArgv(splitProxyCommand("cloudflared access ssh --hostname %h", "10.0.0.1", 22)))
    }

    @Test
    fun buildSshProxyReturnsBuiltInJschProxyForNcSpelling() {
        assertTrue(buildSshProxy("nc -X connect -x 127.0.0.1:9999 %h %p", "10.0.0.1", 22) is ProxyHTTP)
        assertTrue(buildSshProxy("nc -X 5 -x 127.0.0.1:1080 %h %p", "10.0.0.1", 22) is ProxySOCKS5)
        assertTrue(buildSshProxy("nc -X 4 -x 127.0.0.1:1080 %h %p", "10.0.0.1", 22) is ProxySOCKS4)
        assertTrue(buildSshProxy("cloudflared access ssh --hostname %h", "10.0.0.1", 22) is ProcessProxyCommand)
    }

    @Test
    fun buildSshProxyRejectsMalformedCommand() {
        assertThrows(JSchException::class.java) {
            buildSshProxy("nc 'unbalanced", "10.0.0.1", 22)
        }
    }

    @Test
    fun failingProxyCommandCarriesItsStderrInTheReadError() {
        val proxy = ProcessProxyCommand(listOf("sh", "-c", "echo boom >&2; exit 3"))
        proxy.connect(null, "localhost", 22, 2000)
        val err = assertThrows(IOException::class.java) { proxy.inputStream.read(ByteArray(16)) }
        assertTrue((err.message ?: "").contains("exit 3"))
        assertTrue((err.message ?: "").contains("boom"))
        proxy.close()
    }
}
