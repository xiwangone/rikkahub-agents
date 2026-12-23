package me.rerere.workspace.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Windows 交互终端启动命令的纯函数单测（不连接远端）：
 * - 探测一次定 shell：`where pwsh` 找到用 pwsh，否则 powershell，两者皆无回退 cmd；
 * - 交互 shell 后跟 `& exit /b 0`：shell 以非零码退出（用户敲 `exit 1`、pwsh 崩溃）
 *   时不触发 `||` 回退到下一个 shell；
 * - 目录处理：空目录不切目录；`/C:/Users/x` 与 `C:\`、`D:/work` 归一化；
 *   UNC 路径保留前导 `\\`；单引号转义为 `''`。
 */
class SshWorkspaceBackendTest {

    private val backend = SshWorkspaceBackend(
        pool = SshConnectionPool(),
        id = "test",
        config = SshConnectionConfig(
            host = "example.invalid",
            username = "test",
            authType = SshAuthType.PASSWORD,
            remoteDir = "/tmp/ws",
        ),
    )

    /** 从命令里取出 -EncodedCommand 的值并按 UTF-16LE 解码，剥掉固定的编码设置前缀。 */
    private fun decodedScript(command: String): String {
        val encoded = command.substringAfter("-EncodedCommand ").substringBefore(" ").trim()
        val full = String(Base64.getDecoder().decode(encoded), Charsets.UTF_16LE)
        return full.substringAfter("[Console]::OutputEncoding=[Text.Encoding]::UTF8", full)
            .trim().removePrefix(";").trim()
    }

    @Test
    fun `pwsh is launched directly without cmd shell operators`() {
        val command = backend.windowsShellCommand("C:\\Users\\x")
        assertTrue(command.startsWith("pwsh -NoLogo -NoProfile -NoExit -EncodedCommand "))
        // 关键：不能出现任何 shell 运算符 —— 分配 PTY 时命令由远端默认 shell 解析，
        // Windows 上它常是 pwsh，cmd 语法的 `(`/`&` 会直接报 ParserError。
        listOf("cmd /c", "&&", "||", "& exit", ">nul", "where pwsh").forEach {
            assertFalse("命令不应含 $it: $command", command.contains(it))
        }
    }

    @Test
    fun `windows shell command has no parentheses or operators`() {
        val command = backend.windowsShellCommand("C:\\Users\\x")
        listOf("(", ")", "&", "|", ">").forEach {
            assertFalse("命令不应含 $it: $command", command.contains(it))
        }
    }

    @Test
    fun `windows dir conversion supports sftp style`() {
        assertEquals("C:\\Users\\x", backend.toWindowsDir("/C:/Users/x"))
        assertEquals("D:\\work", backend.toWindowsDir("D:/work"))
        assertEquals("", backend.toWindowsDir(""))
    }

    @Test
    fun `empty dir does not change directory`() {
        val command = backend.windowsShellCommand("")
        // 空目录仍然走 EncodedCommand（脚本里带 UTF-8 编码设置），但不含 Set-Location。
        assertFalse(decodedScript(command).contains("Set-Location"))
        assertTrue(command.startsWith("pwsh -NoLogo -NoProfile -NoExit -EncodedCommand "))
    }

    @Test
    fun `root dir C colon backslash is kept`() {
        val script = decodedScript(backend.windowsShellCommand("C:\\"))
        assertEquals("Set-Location -LiteralPath 'C:'", script)
    }

    @Test
    fun `sftp style slash C path is normalized`() {
        val script = decodedScript(backend.windowsShellCommand("/C:/Users/x"))
        assertEquals("Set-Location -LiteralPath 'C:\\Users\\x'", script)
    }

    @Test
    fun `forward slash drive path is normalized`() {
        val script = decodedScript(backend.windowsShellCommand("D:/work"))
        assertEquals("Set-Location -LiteralPath 'D:\\work'", script)
    }

    @Test
    fun `UNC path keeps leading double backslash`() {
        val script = decodedScript(backend.windowsShellCommand("\\\\server\\share"))
        assertEquals("Set-Location -LiteralPath '\\\\server\\share'", script)
    }

    @Test
    fun `single quote in dir is doubled`() {
        val script = decodedScript(backend.windowsShellCommand("C:\\Users\\o'brien"))
        assertEquals("Set-Location -LiteralPath 'C:\\Users\\o''brien'", script)
    }

    @Test
    fun `SFTP reported permissions must match the requested private mode`() {
        // Synthetic S_IFREG plus 0600; no SSH connection or real credentials.
        requireSftpFileMode(0x8000 or 0x180, "600")
        try {
            requireSftpFileMode(0x8000 or 0x1A4, "600") // 0644
            throw AssertionError("expected a mode mismatch to fail")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("does not match"))
        }
    }

    @Test
    fun `absolute writable root matching uses the most specific path boundary`() {
        val roots = listOf("/workspace", "/tmp", "/workspace/project")

        assertEquals("/workspace", findWritableRootForAbsolutePath("/workspace/src/Main.kt", roots))
        assertEquals("/workspace/project", findWritableRootForAbsolutePath("/workspace/project/out", roots))
        assertEquals("/tmp", findWritableRootForAbsolutePath("/tmp/output.txt", roots))
        assertNull(findWritableRootForAbsolutePath("/workspace2/file", roots))
        assertNull(findWritableRootForAbsolutePath("/etc/passwd", roots))
    }

    @Test
    fun `resolved writable root may cross to another writable root but not approval roots`() {
        val writableRoots = listOf("/workspace", "/tmp")
        val approvalRoots = listOf("/workspace/needs-approval", "/sdcard")

        assertEquals("/tmp", findWritableRootForResolvedAbsolutePath("/tmp/out.txt", writableRoots, approvalRoots))
        assertEquals("/workspace", findWritableRootForResolvedAbsolutePath("/workspace/out.txt", writableRoots, approvalRoots))
        assertNull(findWritableRootForResolvedAbsolutePath("/workspace/needs-approval/out.txt", writableRoots, approvalRoots))
        assertNull(findWritableRootForResolvedAbsolutePath("/sdcard/Download/out.txt", writableRoots, approvalRoots))
        assertNull(findWritableRootForResolvedAbsolutePath("/etc/passwd", writableRoots, approvalRoots))
    }

    @Test
    fun `absolute writable root matching normalizes dot dot before checking`() {
        assertEquals(
            "/tmp",
            findWritableRootForAbsolutePath("/workspace/../tmp/generated.txt", listOf("/workspace", "/tmp")),
        )
        assertEquals(
            "/workspace",
            findWritableRootForAbsolutePath("/workspace/src/../notes.txt", listOf("/workspace")),
        )
    }

    @Test
    fun `normalizeAbsolute rejects invalid relative and empty paths`() {
        val invalidPaths = listOf("root/file", "./root", "../root", "", "   ", "C:\\Users\\x")
        invalidPaths.forEach { path ->
            try {
                normalizeAbsolute(path)
                throw AssertionError("expected IllegalArgumentException for invalid path: $path")
            } catch (expected: IllegalArgumentException) {
                // pass
            }
        }
    }

    @Test
    fun `normalizeAbsolute rejects illegal nul character`() {
        try {
            normalizeAbsolute("/a\u0000b")
            throw AssertionError("expected IllegalArgumentException for illegal nul character")
        } catch (expected: IllegalArgumentException) {
            // pass
        }
    }

    @Test
    fun `normalizeAbsolute clamps dotdot at root and folds separators`() {
        assertEquals("/", normalizeAbsolute("/"))
        assertEquals("/", normalizeAbsolute("/.."))
        assertEquals("/etc", normalizeAbsolute("/../../etc"))
        assertEquals("/b", normalizeAbsolute("/a/../../b"))
        assertEquals("/a/b", normalizeAbsolute("//a///./b/./"))
        assertEquals("/a/c", normalizeAbsolute("/a\\b\\..\\c"))
        assertEquals("/a/b", normalizeAbsolute("\\a\\b"))
        assertEquals("/C:/Users/x", normalizeAbsolute("\\C:\\Users\\x"))
        assertEquals("/a/b", normalizeAbsolute("  /a/b  "))
        assertEquals("/.../..a/a..", normalizeAbsolute("/.../..a/a.."))
        assertEquals("/a b/c", normalizeAbsolute("/a b/c"))
    }

    @Test
    fun `windows remote refuses mode writes instead of reporting unverified protection`() {
        // 带 mode 的写在 Windows 上明确拒绝（写入前），不虚报 600 已落实。
        try {
            requireSftpModeSupported("600", isWindows = true, displayPath = "/tmp/cred.pem")
            throw AssertionError("expected IllegalStateException for Windows mode write")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Cannot enforce file mode 600"))
            assertTrue(expected.message.orEmpty().contains("/tmp/cred.pem"))
        }
        // POSIX 远端与不带 mode 的写不受影响。
        requireSftpModeSupported("600", isWindows = false, displayPath = "/tmp/cred.pem")
        requireSftpModeSupported(null, isWindows = true, displayPath = "/tmp/cred.pem")
    }

    @Test
    fun `windows acl command restricts inheritance and maps mode bits`() {
        val ownerOnly = buildWindowsAclCommand("C:\\Users\\x\\cred.pem", "600")
        assertTrue(ownerOnly.contains("icacls 'C:\\Users\\x\\cred.pem' /inheritance:r"))
        assertTrue(ownerOnly.contains("\$env:USERNAME`:F"))
        assertTrue(ownerOnly.contains("SYSTEM:F"))
        assertFalse(ownerOnly.contains("Users:"))
        val readable = buildWindowsAclCommand("C:\\a'b.pem", "644")
        assertTrue(readable.contains("Users:R"))
        // 单引号按 PowerShell 规则双写。
        assertTrue(readable.contains("'C:\\a''b.pem'"))
        assertTrue(buildWindowsAclCommand("C:\\x.pem", "666").contains("Users:M"))
    }

}
