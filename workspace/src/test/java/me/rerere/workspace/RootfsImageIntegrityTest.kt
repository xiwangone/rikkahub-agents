package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootfsImageIntegrityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun archiveWith(content: ByteArray): File =
        tmp.newFile("rootfs.tar.gz").apply { writeBytes(content) }

    @Test
    fun `sha256Hex matches the known digest of the content`() {
        // SHA-256("abc") is a fixed, well-known value.
        val file = archiveWith("abc".toByteArray())
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex(file),
        )
    }

    @Test
    fun `archive matches only its own digest`() {
        val file = archiveWith("rootfs-bytes".toByteArray())
        val digest = sha256Hex(file)
        assertTrue(rootfsArchiveMatches(file, digest))
        assertTrue(rootfsArchiveMatches(file, digest.uppercase()))
        assertFalse(
            rootfsArchiveMatches(
                file,
                "0000000000000000000000000000000000000000000000000000000000000000",
            ),
        )
    }

    @Test
    fun `pinned table covers the built-in presets with well-formed digests`() {
        val presetUrls = listOf(
            "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/" +
                "ubuntu-base-26.04.1-base-arm64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/26.04/release/" +
                "ubuntu-base-26.04.1-base-amd64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/" +
                "ubuntu-base-24.04.5-base-arm64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/" +
                "ubuntu-base-24.04.5-base-amd64.tar.gz",
            "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/aarch64/" +
                "alpine-minirootfs-3.24.3-aarch64.tar.gz",
            "https://dl-cdn.alpinelinux.org/alpine/v3.24/releases/x86_64/" +
                "alpine-minirootfs-3.24.3-x86_64.tar.gz",
        )
        for (url in presetUrls) {
            val digest = expectedRootfsSha256(url)
            assertNotNull("no pinned digest for $url", digest)
            assertTrue(
                "malformed digest for $url: $digest",
                digest.orEmpty().matches(Regex("[0-9a-f]{64}")),
            )
        }
        // Custom and dated-snapshot URLs have no pinned digest.
        assertNull(expectedRootfsSha256("https://example.com/rootfs.tar.gz"))
        // The same preset image over a plain-http mirror keeps its digest.
        val httpsPreset = presetUrls.first()
        assertEquals(
            expectedRootfsSha256(httpsPreset),
            expectedRootfsSha256("http://" + httpsPreset.removePrefix("https://")),
        )
    }

    @Test
    fun `http and https download urls are accepted, other schemes refused`() {
        requireHttpRootfsUrl("https://example.com/rootfs.tar.gz")
        // Plain http is gated by cleartext approval at download time, not
        // refused outright: LAN mirrors stay usable.
        requireHttpRootfsUrl("http://example.com/rootfs.tar.gz")
        requireHttpRootfsUrl("http://192.168.1.10/rootfs.tar.gz")
        for (url in listOf(
            "ftp://example.com/rootfs.tar.gz",
            "example.com/rootfs.tar.gz",
        )) {
            try {
                requireHttpRootfsUrl(url)
                fail("expected refusal for $url")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("http"))
            }
        }
    }

    @Test
    fun `sha256 hex shape check`() {
        assertTrue(isSha256Hex("a".repeat(64)))
        assertTrue(isSha256Hex("0123456789ABCDEF".repeat(4)))
        assertFalse(isSha256Hex(""))
        assertFalse(isSha256Hex("a".repeat(63)))
        assertFalse(isSha256Hex("z".repeat(64)))
    }
}
