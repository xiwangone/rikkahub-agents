package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import me.rerere.rikkahub.data.db.entity.SshHostEntity

class SshSftpToolTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test fun `ssh local path resolves tool_outputs inside app files dir`() {
        val fakeFilesDir = tmp.newFolder("app_files")
        val outDir = File(fakeFilesDir, "tool_outputs").apply { mkdirs() }
        val target = File(outDir, "run1.txt").apply { writeText("x") }
        val resolved = resolveSshLocalPath("/tool_outputs/run1.txt") { fakeFilesDir }
        assertEquals(target.canonicalPath, resolved)
        assertTrue(File(resolved).isFile)
    }

    @Test fun `ssh local path resolves upload inside app files dir`() {
        val fakeFilesDir = tmp.newFolder("app_files")
        val uploadDir = File(fakeFilesDir, "upload").apply { mkdirs() }
        val target = File(uploadDir, "report.pdf").apply { writeText("x") }
        val resolved = resolveSshLocalPath("/upload/report.pdf") { fakeFilesDir }
        assertEquals(target.canonicalPath, resolved)
        assertTrue(File(resolved).isFile)
    }

    @Test fun `ssh local path traversal falls back to raw path`() {
        val fakeFilesDir = tmp.newFolder("app_files")
        File(fakeFilesDir, "tool_outputs").mkdirs()
        val resolved = resolveSshLocalPath("/tool_outputs/../secrets.txt") { fakeFilesDir }
        assertEquals("/tool_outputs/../secrets.txt", resolved)
    }

    @Test fun `ssh local path passes plain absolute paths through`() {
        val fakeFilesDir = tmp.newFolder("app_files")
        val resolved = resolveSshLocalPath("/sdcard/Download/a.txt") { fakeFilesDir }
        assertEquals("/sdcard/Download/a.txt", resolved)
    }

    @Test fun `explicit SFTP address selects only configured route and rejects unknown route`() {
        val host = SshHostEntity(
            name = "synthetic",
            host = "192.0.2.10",
            user = "deploy",
            fallbackAddressesJson = """[{"host":"192.0.2.11"},{"host":"2001:db8::1","port":2222}]""",
            createdAtMs = 1L,
        )

        assertEquals(
            listOf("192.0.2.11" to 22),
            selectSftpDialTargets(host, "192.0.2.11"),
        )
        assertEquals(
            listOf("2001:db8::1" to 2222),
            selectSftpDialTargets(host, "[2001:db8::1]:2222"),
        )
        assertNull(selectSftpDialTargets(host, "192.0.2.99"))
    }

    @Test fun `SFTP without selected address keeps ordered automatic failover`() {
        val host = SshHostEntity(
            name = "synthetic",
            host = "192.0.2.10",
            user = "deploy",
            fallbackAddressesJson = """[{"host":"192.0.2.11"}]""",
            createdAtMs = 1L,
        )

        assertEquals(
            listOf("192.0.2.10" to 22, "192.0.2.11" to 22),
            selectSftpDialTargets(host, null),
        )
    }
}
