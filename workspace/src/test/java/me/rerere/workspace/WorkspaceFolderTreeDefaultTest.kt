package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WorkspaceBackend.folderTree] 默认实现 (云沙箱等只有 listFiles 的后端):
 * 广度优先拼树、条目 path 相对起始目录、软链不展开、深度/条目上限截断。
 */
class WorkspaceFolderTreeDefaultTest {

    private fun entry(path: String, dir: Boolean = false, size: Long = 1, link: Boolean = false) =
        WorkspaceFileEntry(
            path = path,
            name = path.substringAfterLast('/'),
            isDirectory = dir,
            sizeBytes = size,
            updatedAt = 0,
            isSymlink = link,
        )

    /** 只实现 listFilesDetailed 的假后端: 键为 "AREA:relativeDir"。 */
    private class FakeBackend(
        private val dirs: Map<String, List<WorkspaceFileEntry>>,
    ) : WorkspaceBackend {
        override val layout = WorkspaceLayout("/home/user", listOf("/home/user", "/tmp"))
        override fun shell(): String = "/bin/bash"
        override fun listFiles(area: WorkspaceStorageArea, path: String, limit: Int?) =
            listFilesDetailed(area, path, limit).entries

        override fun listFilesDetailed(
            area: WorkspaceStorageArea,
            path: String,
            limit: Int?,
        ): WorkspaceListResult {
            val all = dirs["$area:$path"] ?: throw IllegalArgumentException("Path does not exist: $path")
            val capped = if (limit != null) all.take(limit) else all
            return WorkspaceListResult(capped, capped.size < all.size, all.size)
        }

        override fun readText(path: String): String = error("not used")
        override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry = error("not used")
        override fun importFile(
            area: WorkspaceStorageArea,
            destinationPath: String,
            fileName: String,
            inputStream: InputStream,
        ): WorkspaceFileEntry = error("not used")

        override fun fileSize(area: WorkspaceStorageArea, path: String): Long = error("not used")
        override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) = error("not used")
        override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean = error("not used")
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

        override fun absoluteFileSize(path: String): Long = error("not used")
        override fun exportAbsoluteFile(path: String, outputStream: OutputStream) = error("not used")
        override fun writeAbsoluteBytes(
            path: String,
            bytes: ByteArray,
            overwrite: Boolean,
            mode: String?,
        ): WorkspaceFileEntry = error("not used")

        override fun createAbsoluteFolder(path: String): WorkspaceFileEntry = error("not used")
        override fun localFile(area: WorkspaceStorageArea, path: String): File? = null
        override fun localAbsoluteFile(path: String): File? = null
        override fun executeCommand(
            command: String,
            cwd: String,
            timeoutMillis: Long,
            stdin: ByteArray?,
            env: Map<String, String>,
        ): WorkspaceCommandResult = error("not used")
    }

    @Test
    fun `default folderTree maps workspace dir to FILES and relativizes paths`() {
        val backend = FakeBackend(
            mapOf(
                "FILES:src" to listOf(
                    entry("src/b.txt", size = 2),
                    entry("src/nested", dir = true),
                    entry("src/link", dir = true, link = true),
                ),
                "FILES:src/nested" to listOf(entry("src/nested/c.txt", size = 3)),
            ),
        )
        val result = backend.folderTree("/home/user/src")
        assertFalse(result.truncated)
        // 目录优先按名排序; 软链目录不展开 (没有 FILES:src/link 的下探)
        assertEquals(
            listOf("link" to 1, "nested" to 1, "b.txt" to 1, "nested/c.txt" to 2),
            result.entries.map { it.path to it.depth },
        )
        assertTrue(result.entries.first { it.path == "link" }.isSymlink)
    }

    @Test
    fun `default folderTree maps outside paths to LINUX area`() {
        val backend = FakeBackend(
            mapOf("LINUX:etc" to listOf(entry("etc/hosts", size = 4))),
        )
        val result = backend.folderTree("/etc")
        assertEquals(listOf("hosts"), result.entries.map { it.path })
    }

    @Test
    fun `default folderTree truncates at depth and entry caps`() {
        val deep = FakeBackend(
            mapOf(
                "FILES:" to listOf(entry("a", dir = true)),
                "FILES:a" to listOf(entry("a/b", dir = true)),
                "FILES:a/b" to listOf(entry("a/b/c.txt")),
            ),
        )
        val depthResult = deep.folderTree("/home/user", maxDepth = 1)
        assertTrue(depthResult.truncated)
        assertEquals(listOf("a"), depthResult.entries.map { it.path })

        val many = FakeBackend(
            mapOf(
                "FILES:" to (0 until MAX_FOLDER_TREE_ENTRIES + 5).map { entry("f$it.txt") },
            ),
        )
        val capResult = many.folderTree("/home/user")
        assertTrue(capResult.truncated)
        assertEquals(MAX_FOLDER_TREE_ENTRIES, capResult.entries.size)
    }

    @Test
    fun `areaOfAbsolutePath splits files and linux areas`() {
        val layout = WorkspaceLayout("/home/user", listOf("/home/user"))
        assertEquals(WorkspaceStorageArea.FILES to "", areaOfAbsolutePath(layout, "/home/user"))
        assertEquals(WorkspaceStorageArea.FILES to "a/b", areaOfAbsolutePath(layout, "/home/user/a/b"))
        assertEquals(WorkspaceStorageArea.LINUX to "tmp/x", areaOfAbsolutePath(layout, "/tmp/x"))
        assertEquals(WorkspaceStorageArea.LINUX to "home/user2", areaOfAbsolutePath(layout, "/home/user2"))
    }
}
