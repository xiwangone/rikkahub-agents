package me.rerere.rikkahub.data.ai.tools.local

import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SshReview3FixesTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private fun genKeyBlob(): ByteArray {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val raw = pair.public.encoded.takeLast(32).toByteArray()
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { w ->
            w.writeInt("ssh-ed25519".length)
            w.write("ssh-ed25519".toByteArray(Charsets.US_ASCII))
            w.writeInt(raw.size)
            w.write(raw)
        }
        return out.toByteArray()
    }

    @Test
    fun `rotation trigger requires a confirmed key change message`() {
        assertTrue(isConfirmedHostKeyChange("HostKey has been changed: example.test"))
        assertTrue(isConfirmedHostKeyChange("REMOTE HOST IDENTIFICATION HAS CHANGED"))
        assertFalse(isConfirmedHostKeyChange("HostKey algorithm negotiation failed"))
        assertFalse(isConfirmedHostKeyChange("host key verification unavailable"))
        assertFalse(isConfirmedHostKeyChange(null))
    }

    @Test
    fun `concurrent first use trusts only one key for an endpoint`() {
        val file = tempFolder.newFile("known_hosts")
        val blobs = listOf(genKeyBlob(), genKeyBlob())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = blobs.map { blob ->
                pool.submit<Int> {
                    val jsch = JSch()
                    jsch.setKnownHosts(file.absolutePath)
                    val repo = AcceptNewHostKeyRepository(
                        jsch.hostKeyRepository,
                        backingFile = file,
                    ) { persistKnownHosts(jsch) }
                    repo.check("example.test", blob)
                }
            }.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == HostKeyRepository.OK })
            assertEquals(1, results.count { it == HostKeyRepository.CHANGED })
            assertEquals(1, file.readLines().filter { it.isNotBlank() }.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `changed key is captured for pinning`() {
        val file = tempFolder.newFile("known_hosts")
        val first = genKeyBlob()
        val second = genKeyBlob()
        file.writeText("example.test ssh-ed25519 ${Base64.getEncoder().encodeToString(first)}\n")
        val jsch = JSch()
        jsch.setKnownHosts(file.absolutePath)
        var presented: PresentedHostKey? = null
        val repo = AcceptNewHostKeyRepository(
            jsch.hostKeyRepository,
            backingFile = file,
            onChanged = { presented = it },
        ) { persistKnownHosts(jsch) }
        assertEquals(HostKeyRepository.CHANGED, repo.check("example.test", second))
        assertEquals("example.test", presented?.host)
        assertEquals(Base64.getEncoder().encodeToString(second), presented?.keyBase64)
    }

    @Test
    fun `known hosts line matching covers endpoint forms`() {
        val forms = knownHostsForms("example.test", 2222)
        assertTrue(knownHostsLineMatches("example.test ssh-ed25519 AAAA", forms))
        assertTrue(knownHostsLineMatches("[example.test]:2222 ssh-ed25519 AAAA", forms))
        assertFalse(knownHostsLineMatches("[example.test]:22 ssh-ed25519 AAAA", forms))
        assertFalse(knownHostsLineMatches("other.test ssh-ed25519 AAAA", forms))
    }

    @Test
    fun `session cache lease survives another caller invalidation`() = runBlocking {
        val jsch = JSch()
        val cache = SshSessionCache(isAlive = { true })
        val key = SshSessionKey("h", 22, "u", "hash", null)
        val first = cache.acquire(key) { SshConnection(jsch.getSession("u", "h", 22), null) }
        val second = cache.acquire(key) { error("must reuse") }
        assertTrue(second.fromCache)
        // First caller fails and invalidates: entry retires but the second
        // lease keeps the session until it ends.
        cache.invalidate(key, first.session)
        assertEquals(0, cache.size())
        assertEquals(1, cache.retiredSize())
        cache.release(key, second.session)
        assertEquals(0, cache.retiredSize())
        cache.closeAll()
    }

    @Test
    fun `session cache caps idle entries`() = runBlocking {
        val jsch = JSch()
        val cache = SshSessionCache(maxIdleEntries = 2, isAlive = { true })
        repeat(4) { i ->
            val key = SshSessionKey("h$i", 22, "u", "hash", null)
            val leased = cache.acquire(key) { SshConnection(jsch.getSession("u", "h$i", 22), null) }
            cache.release(key, leased.session)
        }
        assertTrue(cache.size() <= 2)
        cache.closeAll()
    }

    @Test
    fun `config fingerprint separates ssh options and logical identity`() {
        val a = sshConfigFingerprint("ServerAliveInterval 10", "host", 22)
        val b = sshConfigFingerprint("ServerAliveInterval 30", "host", 22)
        val c = sshConfigFingerprint("ServerAliveInterval 10", "other", 22)
        assertFalse(a == b)
        assertFalse(a == c)
        assertEquals(a, sshConfigFingerprint("ServerAliveInterval 10", "host", 22))
    }

    @Test
    fun `sftp remote path must be absolute`() {
        assertTrue(isAbsoluteRemotePath("/home/u/file.txt"))
        assertTrue(isAbsoluteRemotePath("C:/Users/u/file.txt"))
        assertTrue(isAbsoluteRemotePath("C:\\Users\\u\\file.txt"))
        assertFalse(isAbsoluteRemotePath("relative/file.txt"))
        assertFalse(isAbsoluteRemotePath("/home/u/"))
        assertFalse(isAbsoluteRemotePath(""))
    }

    @Test
    fun `metered streams count digest and enforce cap`() {
        val data = "hello world".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256")
        val input = MeteredInputStream(ByteArrayInputStream(data), 100, listOf(digest))
        assertEquals(data.size, input.readBytes().size)
        assertEquals(data.size.toLong(), input.total)
        assertEquals(
            MessageDigest.getInstance("SHA-256").digest(data)
                .joinToString("") { "%02x".format(it) },
            digest.digest().joinToString("") { "%02x".format(it) },
        )
        try {
            MeteredOutputStream(ByteArrayOutputStream(), 4, emptyList())
                .write("12345".toByteArray())
            fail("cap must throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        // maxBytes=0 lifts the cap explicitly.
        val uncapped = MeteredOutputStream(ByteArrayOutputStream(), 0, emptyList())
        uncapped.write(ByteArray(10_000))
        assertEquals(10_000L, uncapped.total)
    }

    @Test
    fun `env values stay out of wrapped commands`() {
        val env = mapOf("TOKEN" to "s3cr3t-value", "QUOTE" to "a'b\"c")
        val posix = wrapPosixEnvFileCommand("echo ok", "/tmp/.rikkahub-env-x")
        assertFalse(posix.contains("s3cr3t-value"))
        assertTrue(buildPosixEnvFileContent(env).contains("TOKEN='s3cr3t-value'"))
        val windows = wrapWindowsEnvFileCommand("echo ok", "C:\\Users\\u\\.rikkahub-env-x.json")
        assertFalse(windows.contains("s3cr3t-value"))
        val json = buildWindowsEnvJson(env)
        assertTrue(json.contains("\"TOKEN\":\"s3cr3t-value\""))
        assertTrue(json.contains("a'b\\\"c"))
    }

    @Test
    fun `proxy input read times out by destroying producer`() {
        var destroyed = false
        val blocking = object : java.io.InputStream() {
            override fun read(): Int {
                Thread.sleep(5_000)
                return -1
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                Thread.sleep(5_000)
                return -1
            }
        }
        val timed = TimedProxyInputStream(blocking, 50, onTimeout = { destroyed = true })
        val start = System.currentTimeMillis()
        // The watchdog fires while the read is still blocked; the read itself
        // returns when the producer dies (simulated by the sleep ending is
        // too slow, so run it on a thread and only assert the watchdog).
        val reader = Thread { runCatching { timed.read(ByteArray(8)) } }
        reader.isDaemon = true
        reader.start()
        Thread.sleep(500)
        assertTrue(destroyed)
        assertTrue(System.currentTimeMillis() - start < 2_000)
    }

    @Test
    fun `remote temp path is a same directory sibling`() {
        val temp = remoteTempPath("/home/u/file.txt")
        assertTrue(temp.startsWith("/home/u/.file.txt.rikkahub-tmp-"))
        assertFalse(temp == "/home/u/file.txt")
    }
}
