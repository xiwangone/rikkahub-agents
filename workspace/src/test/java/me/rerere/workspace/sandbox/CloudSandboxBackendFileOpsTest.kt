package me.rerere.workspace.sandbox

import java.io.File
import java.nio.file.Files
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 云沙箱后端文件操作语义与本地/SSH 对齐: folderTree 可用 (默认实现)、
 * delete 区分不存在/目录需 recursive、move/copy 目标是精确目的地。
 * 假 provider 把会话内 /home/user 映射到临时目录并真跑 bash。
 */
class CloudSandboxBackendFileOpsTest {

    private class LocalShellProvider(private val root: File) : CloudSandboxProvider {
        override val type: SandboxProviderType = SandboxProviderType.E2B
        override fun createSession(workspaceId: String, config: SandboxConfig): SandboxSession =
            SandboxSession("s1", workspaceId, SandboxSessionState.RUNNING)

        override fun pauseSession(sessionId: String): SandboxSession =
            SandboxSession(sessionId, "w", SandboxSessionState.PAUSED)

        override fun resumeSession(sessionId: String): SandboxSession =
            SandboxSession(sessionId, "w", SandboxSessionState.RUNNING)

        override fun terminateSession(sessionId: String) = Unit
        override fun sessionState(sessionId: String): SandboxSessionState = SandboxSessionState.RUNNING
        override fun readFile(sessionId: String, path: String): ByteArray = File(root, path).readBytes()
        override fun writeFile(sessionId: String, path: String, bytes: ByteArray) {
            File(root, path).apply { parentFile?.mkdirs() }.writeBytes(bytes)
        }

        override fun execute(
            sessionId: String,
            command: String,
            cwd: String,
            timeoutMillis: Long,
            stdin: ByteArray?,
            env: Map<String, String>,
        ): WorkspaceCommandResult {
            val mapped = command.replace(SandboxConfig.CLOUD_WORKSPACE_DIR, root.absolutePath)
            val process = ProcessBuilder("bash", "-c", mapped)
                .directory(root)
                .redirectErrorStream(false)
                .start()
            stdin?.let { process.outputStream.use { out -> out.write(it) } }
                ?: process.outputStream.close()
            val stdout = process.inputStream.readBytes().toString(Charsets.UTF_8)
            val stderr = process.errorStream.readBytes().toString(Charsets.UTF_8)
            val exit = process.waitFor()
            return WorkspaceCommandResult(exit, stdout, stderr)
        }

        override fun declarePortMapping(sessionId: String, containerPort: Int): SandboxPortMapping =
            SandboxPortMapping(containerPort)
    }

    private fun backend(root: File) = CloudSandboxBackend(LocalShellProvider(root), "s1")

    @Test
    fun `folderTree works on cloud sandbox via default implementation`() {
        val root = Files.createTempDirectory("cloud-tree").toFile()
        File(root, "src/nested").mkdirs()
        File(root, "src/a.txt").writeText("a")
        File(root, "src/nested/b.txt").writeText("bb")
        File(root, "top.txt").writeText("t")

        val result = backend(root).folderTree(SandboxConfig.CLOUD_WORKSPACE_DIR)
        assertFalse(result.truncated)
        assertEquals(
            listOf("src", "top.txt", "src/nested", "src/a.txt", "src/nested/b.txt"),
            result.entries.map { it.path },
        )
    }

    @Test
    fun `folderTree on a file is an explicit error not an empty tree`() {
        val root = Files.createTempDirectory("cloud-tree-file").toFile()
        File(root, "a.txt").writeText("a")
        try {
            backend(root).folderTree("${SandboxConfig.CLOUD_WORKSPACE_DIR}/a.txt")
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("not a directory"))
        }
    }

    @Test
    fun `delete distinguishes missing directory and recursive`() {
        val root = Files.createTempDirectory("cloud-delete").toFile()
        File(root, "dir").mkdirs()
        File(root, "dir/a.txt").writeText("a")
        val backend = backend(root)

        assertFalse(backend.deleteFile(WorkspaceStorageArea.FILES, "missing.txt", recursive = true))
        try {
            backend.deleteFile(WorkspaceStorageArea.FILES, "dir", recursive = false)
            fail("expected recursive requirement")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("recursive"))
        }
        assertTrue(File(root, "dir/a.txt").exists())
        assertTrue(backend.deleteFile(WorkspaceStorageArea.FILES, "dir", recursive = true))
        assertFalse(File(root, "dir").exists())
    }

    @Test
    fun `move and copy treat target as exact destination`() {
        val root = Files.createTempDirectory("cloud-relocate").toFile()
        File(root, "src").mkdirs()
        File(root, "src/a.txt").writeText("a")
        File(root, "dst").mkdirs()
        File(root, "dst/keep.txt").writeText("keep")
        val backend = backend(root)

        // overwrite=false: 已有目录目标报错, 不把 src 移进 dst/src
        try {
            backend.moveFile(WorkspaceStorageArea.FILES, "src", "dst", overwrite = false)
            fail("expected target-exists error")
        } catch (expected: Exception) {
            assertTrue(expected.message!!.contains("already exists"))
        }
        assertTrue(File(root, "src/a.txt").exists())
        assertFalse(File(root, "dst/src").exists())

        // overwrite=true: 精确替换 dst, 旧内容不保留
        backend.moveFile(WorkspaceStorageArea.FILES, "src", "dst", overwrite = true)
        assertFalse(File(root, "src").exists())
        assertTrue(File(root, "dst/a.txt").exists())
        assertFalse(File(root, "dst/keep.txt").exists())

        // copy 同口径, 且源保留
        backend.copyFile(WorkspaceStorageArea.FILES, "dst", "copy", overwrite = false)
        assertTrue(File(root, "dst/a.txt").exists())
        assertTrue(File(root, "copy/a.txt").exists())
    }
}
