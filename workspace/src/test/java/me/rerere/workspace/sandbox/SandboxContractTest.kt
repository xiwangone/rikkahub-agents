package me.rerere.workspace.sandbox

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceListResult
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SandboxContractTest {

    @Test
    fun `sandbox workspace capabilities match the batch contract`() {
        val caps = WorkspaceType.SANDBOX.capabilities
        assertFalse(caps.rootfs)
        // 沙箱能力层已允许终端（云档走 envd PTY）；自托管档由 WorkspaceEntity.supportsTerminal 再门控。
        assertTrue(caps.terminal)
        assertFalse(caps.localFiles)
        assertTrue(caps.fileWriteTools)
        assertFalse(caps.backgroundShell)
    }

    @Test
    fun `config defaults keep public traffic off and round trip`() {
        val config = SandboxConfig()
        assertEquals(SandboxProviderType.SELF_HOSTED, config.providerType)
        assertFalse(config.allowPublicTraffic)
        assertNull(config.apiKeyRef)
        assertEquals(config, parseSandboxConfig(config.encode()))
    }

    @Test
    fun `config parse failure is explicit and never falls back`() {
        assertThrowsSandboxConfig { parseSandboxConfig(null) }
        assertThrowsSandboxConfig { parseSandboxConfig("") }
        assertThrowsSandboxConfig { parseSandboxConfig("{not json") }
        assertThrowsSandboxConfig { parseSandboxConfig("""{"providerType":"NOPE"}""") }
    }

    @Test
    fun `plaintext api key is rejected, vault reference is kept`() {
        assertThrowsSandboxConfig {
            parseSandboxConfig("""{"providerType":"E2B","apiKeyRef":"sk-plaintext"}""")
        }
        val config = parseSandboxConfig(
            """{"providerType":"E2B","apiKeyRef":"${'$'}${'$'}E2B_KEY"}"""
        )
        assertEquals("${'$'}${'$'}E2B_KEY", config.apiKeyRef)
    }

    @Test
    fun `external providers require key reference and custom requires endpoint`() {
        assertThrowsSandboxConfig { parseSandboxConfig("""{"providerType":"QWEN"}""") }
        assertThrowsSandboxConfig {
            parseSandboxConfig("""{"providerType":"CUSTOM","apiKeyRef":"${'$'}${'$'}K"}""")
        }
    }

    @Test
    fun `session state machine only allows declared transitions`() {
        assertTrue(
            SandboxSessionTransitions.canTransition(
                SandboxSessionState.CREATING, SandboxSessionState.RUNNING,
            )
        )
        assertTrue(
            SandboxSessionTransitions.canTransition(
                SandboxSessionState.PAUSED, SandboxSessionState.RUNNING,
            )
        )
        assertFalse(
            SandboxSessionTransitions.canTransition(
                SandboxSessionState.TERMINATED, SandboxSessionState.RUNNING,
            )
        )
        assertFalse(
            SandboxSessionTransitions.canTransition(
                SandboxSessionState.LOST, SandboxSessionState.RUNNING,
            )
        )
        try {
            SandboxSessionTransitions.requireTransition(
                SandboxSessionState.LOST, SandboxSessionState.PAUSED,
            )
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun `port mapping validates ports and defaults to not public`() {
        val mapping = SandboxPortMapping(containerPort = 8080)
        assertNull(mapping.publicUrl)
        assertNull(mapping.hostPort)
        try {
            SandboxPortMapping(containerPort = 0)
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun `self hosted degrades with explicit reason when docker and proot are absent`() {
        val host = FakeBackend("/home/user/ws")
        val provider = SelfHostedSandboxProvider(
            hostBackend = host,
            sessionBackendFactory = { dir -> FakeBackend(dir, host.files) },
            clock = { 1000L },
            idGenerator = { "session-1" },
        )
        val session = provider.createSession("ws-1", SandboxConfig())
        assertEquals(SandboxSessionState.RUNNING, session.state)
        assertEquals(SandboxIsolation.DIRECTORY, session.isolation)
        assertNotNull(session.degradedReason)
        assertTrue(session.degradedReason.orEmpty().contains("Docker is not available"))

        provider.writeFile(session.id, "notes/a.txt", "hello".toByteArray())
        assertEquals("hello", String(provider.readFile(session.id, "notes/a.txt")))

        val paused = provider.pauseSession(session.id)
        assertEquals(SandboxSessionState.PAUSED, paused.state)
        // 暂停后执行命令自动唤醒，文件仍在。
        val result = provider.execute(session.id, "echo hi", "", 1000)
        assertEquals(0, result.exitCode)
        assertEquals(SandboxSessionState.RUNNING, provider.sessionState(session.id))

        val mapping = provider.declarePortMapping(session.id, 3000)
        assertNull(mapping.publicUrl)

        provider.terminateSession(session.id)
        assertEquals(SandboxSessionState.LOST, provider.sessionState(session.id))
    }

    @Test
    fun `lost session throws instead of silently recreating`() {
        val host = FakeBackend("/home/user/ws")
        val provider = SelfHostedSandboxProvider(
            hostBackend = host,
            sessionBackendFactory = { dir -> FakeBackend(dir, host.files) },
            idGenerator = { "session-2" },
        )
        try {
            provider.execute("missing-session", "echo hi", "", 1000)
            fail("expected SandboxLostException")
        } catch (expected: SandboxLostException) {
            assertEquals("missing-session", expected.sessionId)
            assertTrue(expected.message.orEmpty().contains("not restarted automatically"))
        }
    }

    @Test
    fun `session paths cannot escape the session directory`() {
        assertEquals("a/b.txt", relativeSessionPath("a/./b.txt"))
        assertEquals("", relativeSessionPath("."))
        try {
            relativeSessionPath("../secret")
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
        try {
            relativeSessionPath("/etc/passwd")
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun `docker pause failure is explicit and keeps running state`() {
        val host = FakeBackend("/home/user/ws")
        host.commandHandler = { command ->
            when {
                command.contains("DOCKER_OK") -> WorkspaceCommandResult(0, "DOCKER_OK\n", "")
                command.contains("docker stop") -> WorkspaceCommandResult(1, "", "daemon busy")
                else -> WorkspaceCommandResult(0, "ok\n", "")
            }
        }
        val provider = SelfHostedSandboxProvider(
            hostBackend = host,
            sessionBackendFactory = { dir -> FakeBackend(dir, host.files) },
            idGenerator = { "session-docker" },
        )
        val session = provider.createSession("ws-1", SandboxConfig())
        assertEquals(SandboxIsolation.DOCKER, session.isolation)
        try {
            provider.pauseSession(session.id)
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("daemon busy"))
        }
        assertEquals(SandboxSessionState.RUNNING, provider.sessionState(session.id))
    }

    @Test
    fun `terminate failure is explicit and retryable`() {
        val host = FakeBackend("/home/user/ws")
        val provider = SelfHostedSandboxProvider(
            hostBackend = host,
            sessionBackendFactory = { dir -> FakeBackend(dir, host.files) },
            idGenerator = { "session-term" },
        )
        val session = provider.createSession("ws-1", SandboxConfig())
        host.deleteFailure = true
        try {
            provider.terminateSession(session.id)
            fail("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("delete session dir"))
        }
        // 本地记录保留，修好后可重试终止。
        assertEquals(SandboxSessionState.RUNNING, provider.sessionState(session.id))
        host.deleteFailure = false
        provider.terminateSession(session.id)
        assertEquals(SandboxSessionState.LOST, provider.sessionState(session.id))
    }

    private fun assertThrowsSandboxConfig(block: () -> Unit) {
        try {
            block()
            fail("expected SandboxConfigException")
        } catch (expected: SandboxConfigException) {
            assertNotNull(expected.message)
        }
    }
}

/** 内存文件面 + 脚本化命令面的假后端：探针一律报无 docker/proot。 */
private class FakeBackend(
    private val dir: String,
    val files: MutableMap<String, ByteArray> = mutableMapOf(),
) : WorkspaceBackend {
    var commandHandler: ((String) -> WorkspaceCommandResult?)? = null
    var deleteFailure: Boolean = false
    override val layout: WorkspaceLayout = WorkspaceLayout(dir, listOf(dir))

    override fun shell(): String = "/bin/sh"

    override fun listFiles(
        area: WorkspaceStorageArea,
        path: String,
        limit: Int?,
    ): List<WorkspaceFileEntry> = emptyList()

    override fun listFilesDetailed(
        area: WorkspaceStorageArea,
        path: String,
        limit: Int?,
    ): WorkspaceListResult = WorkspaceListResult(emptyList(), false, 0)

    override fun readText(path: String): String =
        String(files.getValue("$dir/$path"))

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry =
        writeAbsoluteBytes("$dir/$path", text.toByteArray(), overwrite)

    override fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = error("not used")

    override fun fileSize(area: WorkspaceStorageArea, path: String): Long =
        files.getValue(layout.absolutePath(area, path)).size.toLong()

    override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) {
        outputStream.write(files.getValue(layout.absolutePath(area, path)))
    }

    override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean {
        if (deleteFailure) error("delete failed")
        val prefix = layout.absolutePath(area, path)
        val keys = files.keys.filter { it == prefix || it.startsWith("$prefix/") }
        keys.forEach { files.remove(it) }
        return keys.isNotEmpty()
    }

    override fun moveFile(
        area: WorkspaceStorageArea,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = error("not used")

    override fun copyFile(
        area: WorkspaceStorageArea,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = error("not used")

    override fun absoluteFileSize(path: String): Long = files.getValue(path).size.toLong()

    override fun exportAbsoluteFile(path: String, outputStream: OutputStream) {
        val bytes = files[path] ?: throw IllegalArgumentException("Path does not exist: $path")
        outputStream.write(bytes)
    }

    override fun writeAbsoluteBytes(
        path: String,
        bytes: ByteArray,
        overwrite: Boolean,
        mode: String?,
    ): WorkspaceFileEntry {
        files[path] = bytes
        return WorkspaceFileEntry(path, path.substringAfterLast('/'), false, bytes.size.toLong(), 0)
    }

    override fun createAbsoluteFolder(path: String): WorkspaceFileEntry =
        WorkspaceFileEntry(path, path.substringAfterLast('/'), true, 0, 0)

    override fun localFile(area: WorkspaceStorageArea, path: String): File? = null

    override fun localAbsoluteFile(path: String): File? = null

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult = commandHandler?.invoke(command) ?: when {
        command.contains("DOCKER_OK") -> WorkspaceCommandResult(0, "NO_DOCKER\n", "")
        command.contains("PROOT_OK") -> WorkspaceCommandResult(0, "NO_PROOT\n", "")
        else -> WorkspaceCommandResult(0, "ok\n", "")
    }
}
