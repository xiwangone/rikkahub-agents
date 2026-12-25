package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.datastore.decodePrefOrDefault
import me.rerere.rikkahub.data.model.TerminalQuickCommand
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 快捷命令的纯逻辑：平台预设、生效套决议、平台标志映射、上下换位、存储编解码。
 *
 * 生效套的“键在不在”是关键语义：专属套键在、哪怕是空表，也是用户清掉后的
 * 结果，不再回落；全局默认 null 表示“从未改过”，回落到系统预设。
 */
class TerminalQuickCommandsTest {

    private val posixPreset = TerminalQuickCommand("ls -la", "ls -la")
    private val windowsPreset = TerminalQuickCommand("Get-ComputerInfo", "Get-ComputerInfo")
    private val custom = TerminalQuickCommand("top", "top")
    private val global = TerminalQuickCommand("htop", "htop")

    @Test
    fun `windows platform selects windows presets`() {
        val result = defaultTerminalQuickCommands(true)

        assertEquals(TERMINAL_QUICK_COMMANDS_WINDOWS, result)
        assertEquals("Get-ComputerInfo", result.first().label)
        assertEquals(SYSINFO_WINDOWS, result.last().command)
    }

    @Test
    fun `linux platform selects posix presets`() {
        val result = defaultTerminalQuickCommands(false)

        assertEquals(TERMINAL_QUICK_COMMANDS_POSIX, result)
        assertEquals("ls -la", result.first().label)
        assertEquals(SYSINFO_POSIX, result.last().command)
    }

    @Test
    fun `undetermined platform falls back to posix presets`() {
        assertEquals(TERMINAL_QUICK_COMMANDS_POSIX, defaultTerminalQuickCommands(null))
    }

    @Test
    fun `workspace custom set wins over global default`() {
        val result = effectiveTerminalQuickCommands(
            workspaceId = "ws-1",
            byWorkspace = mapOf("ws-1" to listOf(custom)),
            globalDefault = listOf(global),
            isWindows = false,
        )

        assertEquals(listOf(custom), result)
    }

    @Test
    fun `empty workspace custom set does not fall back`() {
        val result = effectiveTerminalQuickCommands(
            workspaceId = "ws-1",
            byWorkspace = mapOf("ws-1" to emptyList()),
            globalDefault = listOf(global),
            isWindows = false,
        )

        assertEquals(emptyList<TerminalQuickCommand>(), result)
    }

    @Test
    fun `missing workspace set falls back to global default`() {
        val result = effectiveTerminalQuickCommands(
            workspaceId = "ws-1",
            byWorkspace = mapOf("ws-2" to listOf(custom)),
            globalDefault = listOf(global),
            isWindows = false,
        )

        assertEquals(listOf(global), result)
    }

    @Test
    fun `missing workspace set and null global default fall back to posix presets`() {
        val result = effectiveTerminalQuickCommands(
            workspaceId = "ws-1",
            byWorkspace = emptyMap(),
            globalDefault = null,
            isWindows = false,
        )

        assertEquals(TERMINAL_QUICK_COMMANDS_POSIX, result)
    }

    @Test
    fun `missing workspace set and null global default fall back to windows presets on windows`() {
        val result = effectiveTerminalQuickCommands(
            workspaceId = "ws-1",
            byWorkspace = emptyMap(),
            globalDefault = null,
            isWindows = true,
        )

        assertEquals(TERMINAL_QUICK_COMMANDS_WINDOWS, result)
    }

    @Test
    fun `empty global default does not fall back to presets`() {
        val result = effectiveTerminalQuickCommands(
            workspaceId = "ws-1",
            byWorkspace = emptyMap(),
            globalDefault = emptyList(),
            isWindows = false,
        )

        assertEquals(emptyList<TerminalQuickCommand>(), result)
    }

    @Test
    fun `platform flag maps resolved strings`() {
        assertEquals(true, terminalPlatformFlag("WINDOWS"))
        assertEquals(false, terminalPlatformFlag("LINUX"))
        assertNull(terminalPlatformFlag("AUTO"))
        assertNull(terminalPlatformFlag(null))
        assertNull(terminalPlatformFlag(""))
        // 后端存的是大写全称，小写不命中，调用方按未判定处理。
        assertNull(terminalPlatformFlag("windows"))
    }

    @Test
    fun `swap adjacent exchanges neighbours and keeps the original list`() {
        val source = listOf(posixPreset, windowsPreset, custom)

        assertEquals(listOf(windowsPreset, posixPreset, custom), source.swapAdjacent(0, 1))
        assertEquals(listOf(posixPreset, custom, windowsPreset), source.swapAdjacent(1, 2))
        assertEquals(source, source.swapAdjacent(0, 3))
        assertEquals(source, source.swapAdjacent(3, 0))
        assertEquals(source, source)
    }

    @Test
    fun `swap adjacent on single element list is a no-op`() {
        val source = listOf(custom)

        assertEquals(source, source.swapAdjacent(0, 1))
    }

    @Test
    fun `by workspace map survives json round trip`() {
        val raw = JsonInstant.encodeToString(
            mapOf("ws-1" to listOf(custom), "ws-2" to emptyList<TerminalQuickCommand>()),
        )

        val decoded = decodePrefOrDefault<Map<String, List<TerminalQuickCommand>>>(raw, emptyMap())

        assertEquals(mapOf("ws-1" to listOf(custom), "ws-2" to emptyList<TerminalQuickCommand>()), decoded)
    }

    @Test
    fun `null global default survives json round trip`() {
        val raw = JsonInstant.encodeToString<List<TerminalQuickCommand>?>(null)

        val decoded = decodePrefOrDefault<List<TerminalQuickCommand>?>(raw, emptyList())

        assertNull(decoded)
    }

    @Test
    fun `global default list survives json round trip`() {
        val raw = JsonInstant.encodeToString(listOf(global, custom))

        val decoded = decodePrefOrDefault<List<TerminalQuickCommand>?>(raw, null)

        assertEquals(listOf(global, custom), decoded)
    }

    @Test
    fun `missing stored value returns the supplied default`() {
        assertEquals(
            emptyMap<String, List<TerminalQuickCommand>>(),
            decodePrefOrDefault<Map<String, List<TerminalQuickCommand>>>(null, emptyMap()),
        )
        assertNull(decodePrefOrDefault<List<TerminalQuickCommand>?>(null, null))
    }

    @Test
    fun `malformed stored value propagates instead of silently resetting`() {
        val failure = runCatching {
            decodePrefOrDefault<List<TerminalQuickCommand>>("not json", emptyList())
        }

        assertTrue(failure.isFailure)
    }

    @Test
    fun `ip check command round trips script bytes`() {
        val script = "#!/usr/bin/env bash\necho hi\n".toByteArray()
        val command = nodeCheckShellCommand(script)
        val encoded = command.substringAfter("printf %s '").substringBefore("'")
        assertEquals(script.toList(), java.util.Base64.getDecoder().decode(encoded).toList())
        // 单独目录 + 随机名，不落 /tmp 固定名；两次生成名字不同（并发不互覆）。
        assertTrue(command.contains("d=\"\$HOME/.yao/nodecheck\""))
        assertTrue(command.contains("-yao-nodecheck.sh\""))
        assertTrue(command.contains("bash \"\$d/\$f\" --color"))
        assertTrue(command.endsWith("rm -f \"\$d/\$f\""))
        assertTrue(!command.contains("/tmp/"))
        assertTrue(command != nodeCheckShellCommand(script))
    }

    @Test
    fun `nodecheck asset follows platform`() {
        assertEquals(NODECHECK_PS1_ASSET, nodeCheckAssetForPlatform(true))
        assertEquals(NODECHECK_ASSET, nodeCheckAssetForPlatform(false))
        assertEquals(NODECHECK_ASSET, nodeCheckAssetForPlatform(null))
    }

    @Test
    fun `powershell nodecheck command round trips script bytes`() {
        val script = "Write-Output hi\r\n".toByteArray()
        val command = nodeCheckPowerShellCommand(script)
        // cmd 一行式回退链：where pwsh → where powershell → 降级提示，
        // 并设 NODECHECK_LAUNCHER=cmd 标注档位。
        assertTrue(command.startsWith("cmd /c \"set NODECHECK_LAUNCHER=cmd&& where pwsh >nul 2>nul && (pwsh "))
        assertTrue(command.contains("|| (where powershell >nul 2>nul && (powershell "))
        assertTrue(command.contains("echo NodeCheck: no PowerShell found"))
        val outer = command.substringAfter("-EncodedCommand ").substringBefore(")")
        val inner = java.util.Base64.getDecoder().decode(outer).toString(Charsets.UTF_16LE)
        val encoded = inner.substringAfter("FromBase64String('").substringBefore("'")
        assertEquals(script.toList(), java.util.Base64.getDecoder().decode(encoded).toList())
        assertTrue(inner.contains("LOCALAPPDATA"))
        assertTrue(inner.contains("Yao\\nodecheck"))
        assertTrue(inner.contains("yao-nodecheck-"))
        assertTrue(inner.contains(".ps1'"))
        assertTrue(!inner.contains("env:TEMP"))
        assertTrue(inner.contains("-All -NoInstall"))
        assertTrue(inner.contains("Remove-Item"))
    }

    @Test
    fun `nodecheck command dispatch follows platform`() {
        val script = "echo hi".toByteArray()
        assertTrue(nodeCheckCommandForPlatform(script, true).contains("-EncodedCommand"))
        assertTrue(nodeCheckCommandForPlatform(script, false).contains(".yao/nodecheck"))
        assertTrue(nodeCheckCommandForPlatform(script, null).contains(".yao/nodecheck"))
    }

    @Test
    fun `nodecheck cache name follows content and platform`() {
        val script = "echo hi\n".toByteArray()
        val linux = nodeCheckCacheFileName(script, false)
        assertTrue(linux.startsWith("nodecheck-"))
        assertTrue(linux.endsWith(".sh"))
        // 同内容同名（命中缓存），内容一变名字就变（自动重传）。
        assertEquals(linux, nodeCheckCacheFileName(script, null))
        assertTrue(linux != nodeCheckCacheFileName("echo bye\n".toByteArray(), false))
        assertTrue(nodeCheckCacheFileName(script, true).endsWith(".ps1"))
        assertEquals(".yao/nodecheck", nodeCheckCacheDirRelative(false))
        assertEquals("AppData/Local/Yao/nodecheck", nodeCheckCacheDirRelative(true))
    }

    @Test
    fun `nodecheck run command is short and carries no script body`() {
        val linux = nodeCheckRunCommand("/home/u/.yao/nodecheck/nodecheck-abc.sh", false)
        assertEquals("bash '/home/u/.yao/nodecheck/nodecheck-abc.sh' --color", linux)
        // 路径里的单引号转义，不拼出可注入的命令。
        assertTrue(nodeCheckRunCommand("/tmp/a'b.sh", null).contains("'\\''"))

        val windows = nodeCheckRunCommand(
            "/C:/Users/u/AppData/Local/Yao/nodecheck/nodecheck-abc.ps1",
            true,
        )
        // SFTP 家目录的 /C:/ 形态规范化为 C:/，且整条命令远低于 cmd 上限。
        assertTrue(windows.contains("-File \"C:/Users/u/AppData/Local/Yao/nodecheck/nodecheck-abc.ps1\""))
        assertTrue(windows.contains("where pwsh"))
        assertTrue(windows.contains("where powershell"))
        assertTrue(windows.contains("-All -NoInstall"))
        assertTrue(windows.length < 1000)
    }

    @Test
    fun `nodecheck transfer percent clamps to range`() {
        assertEquals(0, nodeCheckTransferPercent(0, 100))
        assertEquals(50, nodeCheckTransferPercent(50, 100))
        assertEquals(100, nodeCheckTransferPercent(100, 100))
        assertEquals(100, nodeCheckTransferPercent(150, 100))
        assertEquals(0, nodeCheckTransferPercent(10, 0))
    }

    @Test
    fun `nodecheck cache hit requires identical content not just size`() {
        val script = "echo hi\n".toByteArray()
        assertTrue(nodeCheckCacheContentMatches(script, "echo hi\n".toByteArray()))
        // 同大小、内容不同：不命中，须重新传输覆盖。
        assertFalse(nodeCheckCacheContentMatches(script, "echo by\n".toByteArray()))
        assertFalse(nodeCheckCacheContentMatches(script, "echo hi".toByteArray()))
        assertFalse(nodeCheckCacheContentMatches(script, ByteArray(0)))
    }

    @Test
    fun `bounded byte sink caps collection and flags overflow`() {
        val sink = BoundedByteSink(4)
        sink.write("abcdef".toByteArray())
        assertTrue(sink.overflowed)
        assertEquals("abcd", String(sink.toByteArray()))
        val exact = BoundedByteSink(4)
        exact.write("abcd".toByteArray())
        assertFalse(exact.overflowed)
        assertEquals("abcd", String(exact.toByteArray()))
    }

    @Test
    fun `sftp literal path escapes wildcards`() {
        assertEquals(
            "/home/a\\*b\\?c\\[d\\]/nodecheck",
            "/home/a*b?c[d]/nodecheck".sftpLiteralPath(),
        )
        assertEquals("/home/plain/nodecheck", "/home/plain/nodecheck".sftpLiteralPath())
    }

    @Test
    fun `deleting script removes only its references`() {
        val commands = listOf(
            TerminalQuickCommand("a", "@script:one-123"),
            TerminalQuickCommand("b", "ls -la"),
            TerminalQuickCommand("c", "@script:two-456"),
            TerminalQuickCommand("d", "@script:one-123"),
        )
        assertEquals(
            listOf(commands[1], commands[2]),
            withoutScriptReferences(commands, "one-123"),
        )
        assertEquals(commands, withoutScriptReferences(commands, "missing"))
    }

    @Test
    fun `script reference with path segments never resolves to a file`() {
        val root = java.nio.file.Files.createTempDirectory("quick-root").toFile()
        val outside = java.io.File(root.parentFile, "outside-secret.sh")
        outside.writeText("echo outside")
        try {
            assertNull(quickScriptId("@script:../outside-secret"))
            assertNull(quickScriptId("@script:/etc/passwd"))
            assertNull(quickScriptId("@script:a/b"))
            assertNull(resolveQuickCommandText("@script:../outside-secret", root))
            // Plain commands still pass through untouched.
            assertEquals("ls -la", resolveQuickCommandText("ls -la", root))
            // A generated id resolves normally.
            java.io.File(root, "check-1234abcd.sh").writeText("echo hi")
            assertTrue(
                resolveQuickCommandText("@script:check-1234abcd", root)
                    ?.contains("base64 -d") == true,
            )
        } finally {
            outside.delete()
        }
    }
}
