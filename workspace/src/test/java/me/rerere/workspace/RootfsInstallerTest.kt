package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.OutputStream
import java.net.URL
import java.util.zip.GZIPOutputStream

class RootfsInstallerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `https mirror redirect to http is refused even for a private target`() {
        // The cleartext gate direct-allows private hosts, so the
        // downgrade itself must be refused at redirect resolution.
        assertThrows(
            me.rerere.common.http.CleartextDeniedException::class.java,
        ) {
            resolveRootfsRedirect(
                URL("https://mirror.example.com/rootfs.tar.gz"),
                "http://192.168.1.10/rootfs.tar.gz",
            )
        }
        assertThrows(
            me.rerere.common.http.CleartextDeniedException::class.java,
        ) {
            resolveRootfsRedirect(
                URL("https://mirror.example.com/rootfs.tar.gz"),
                "http://mirror.example.com/rootfs.tar.gz",
            )
        }
    }

    @Test
    fun `same scheme and upgrade rootfs redirects resolve`() {
        assertEquals(
            "https://cdn.example.com/rootfs.tar.gz",
            resolveRootfsRedirect(
                URL("https://mirror.example.com/rootfs.tar.gz"),
                "https://cdn.example.com/rootfs.tar.gz",
            ).toString(),
        )
        assertEquals(
            "https://mirror.example.com/rootfs.tar.gz",
            resolveRootfsRedirect(
                URL("http://mirror.example.com/rootfs.tar.gz"),
                "https://mirror.example.com/rootfs.tar.gz",
            ).toString(),
        )
        assertEquals(
            "http://192.168.1.10/rootfs.tar.gz",
            resolveRootfsRedirect(
                URL("http://192.168.1.10/rootfs.tar.gz"),
                "/rootfs.tar.gz",
            ).toString(),
        )
    }

    @Test
    fun `rootfs redirect to a non http protocol is refused`() {
        assertThrows(java.io.IOException::class.java) {
            resolveRootfsRedirect(
                URL("https://mirror.example.com/rootfs.tar.gz"),
                "ftp://mirror.example.com/rootfs.tar.gz",
            )
        }
    }

    @Test
    fun `extract skips OTHER entry data exactly once`() {
        // OTHER 条目（如未知类型 '7'）带 size>0 数据区, 双重 skip 会让后续 header 错位
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("a.txt", '0', "hello".toByteArray())
            out.writeTarEntry("unknown.bin", '7', ByteArray(700) { 1 })
            out.writeTarEntry("b.txt", '0', "world".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        createInstaller().extractTar(archive, target) {}

        assertEquals("hello", File(target, "a.txt").readText())
        assertEquals("world", File(target, "b.txt").readText())
        assertFalse(File(target, "unknown.bin").exists())
    }

    @Test
    fun `extract rejects GNU sparse entries as disk images`() {
        // GNU sparse（'S'，如 Debian cloud 的 disk.raw）不是 rootfs 结构：
        // 其数据布局由扩展头描述，按普通条目解析会导致后续 header 错位，应直接报错指引用户
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("a.txt", '0', "hello".toByteArray())
            out.writeTarEntry("disk.raw", 'S', ByteArray(700) { 1 })
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                createInstaller().extractTar(archive, target) {}
            }
        assertTrue(error.message!!.contains("disk image"))
    }

    @Test
    fun `extract handles directories and zero size entries`() {
        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("dir/", '5', ByteArray(0))
            out.writeTarEntry("dir/file.txt", '0', "content".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        val target = tmp.newFolder("out")
        createInstaller().extractTar(archive, target) {}

        assertEquals(true, File(target, "dir").isDirectory)
        assertEquals("content", File(target, "dir/file.txt").readText())
    }

    @Test
    fun `reinstall over old rootfs with read-only directory succeeds`() {
        val manager = WorkspaceManager(tmp.newFolder())
        val installer = RootfsInstaller(manager)
        val root = "test"
        manager.ensureWorkspace(root)
        val linuxDir = manager.linuxDir(root)
        // Old rootfs whose tree contains a read-only directory: a plain
        // recursive delete stops at the first entry it cannot remove.
        val readOnlyDir = File(linuxDir, "usr/lib")
        readOnlyDir.mkdirs()
        File(readOnlyDir, "old.txt").writeText("old")
        File(linuxDir, "bin").mkdirs()
        File(linuxDir, "bin/sh").writeText("old sh")
        readOnlyDir.setWritable(false)
        File(linuxDir, "usr").setWritable(false)

        val archive = tmp.newFile("rootfs.tar.gz")
        GZIPOutputStream(archive.outputStream()).use { out ->
            out.writeTarEntry("bin/sh", '0', "new sh".toByteArray())
            out.write(ByteArray(TAR_BLOCK * 2))
        }

        installer.installFromFile(root, archive) {}

        assertEquals("new sh", File(linuxDir, "bin/sh").readText())
        assertFalse(File(linuxDir, "usr/lib/old.txt").exists())
    }

    private fun createInstaller() = RootfsInstaller(WorkspaceManager(tmp.newFolder()))

    private fun OutputStream.writeTarEntry(
        name: String,
        type: Char,
        data: ByteArray,
    ) {
        val header = ByteArray(TAR_BLOCK)
        name.toByteArray(Charsets.UTF_8).copyInto(header, 0)
        "0000755".toByteArray().copyInto(header, 100)
        data.size
            .toLong()
            .toOctalField()
            .copyInto(header, 124)
        header[156] = type.code.toByte()
        write(header)
        write(data)
        val padding = (TAR_BLOCK - data.size % TAR_BLOCK) % TAR_BLOCK
        write(ByteArray(padding))
    }

    private fun Long.toOctalField(): ByteArray = toString(8).padStart(11, '0').toByteArray(Charsets.UTF_8)

    companion object {
        private const val TAR_BLOCK = 512
    }
}
