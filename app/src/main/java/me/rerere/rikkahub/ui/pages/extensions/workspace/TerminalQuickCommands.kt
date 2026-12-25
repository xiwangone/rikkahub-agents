package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.files.QuickScriptStore
import me.rerere.rikkahub.data.model.TerminalQuickCommand

/** 环境规格速查：分节输出，一条命令看全 OS/CPU/MEM/DISK/虚拟化。 */
internal const val SYSINFO_POSIX =
    "echo '=== OS ==='; grep '^PRETTY_NAME=' /etc/os-release 2>/dev/null; uname -m; uname -r; " +
        "echo '=== CPU ==='; nproc; grep -m1 'model name' /proc/cpuinfo 2>/dev/null || lscpu | grep -m1 'Model name'; " +
        "echo '=== MEM ==='; free -h | head -2; " +
        "echo '=== DISK ==='; df -h /; " +
        "echo '=== VIRT ==='; systemd-detect-virt 2>/dev/null || echo n/a"

internal const val SYSINFO_WINDOWS =
    "Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version; " +
        "Get-CimInstance Win32_Processor | Select-Object Name,NumberOfCores; " +
        "Get-CimInstance Win32_ComputerSystem | Select-Object TotalPhysicalMemory; " +
        "Get-PSDrive -PSProvider FileSystem"

/** 终端快捷命令的系统预设（POSIX）：SSH 主机终端与工作区终端共用。 */
internal val TERMINAL_QUICK_COMMANDS_POSIX =
    listOf(
        TerminalQuickCommand("ls -la", "ls -la"),
        TerminalQuickCommand("pwd", "pwd"),
        TerminalQuickCommand("df -h", "df -h"),
        TerminalQuickCommand("free -m", "free -m"),
        TerminalQuickCommand("uname -a", "uname -a"),
        TerminalQuickCommand("sysinfo", SYSINFO_POSIX),
    )

/** 终端快捷命令的系统预设（Windows）：SSH 主机终端与工作区终端共用。 */
internal val TERMINAL_QUICK_COMMANDS_WINDOWS =
    listOf(
        TerminalQuickCommand("Get-ComputerInfo", "Get-ComputerInfo"),
        TerminalQuickCommand("Get-PSDrive", "Get-PSDrive"),
        TerminalQuickCommand("Get-Process", "Get-Process"),
        TerminalQuickCommand("Get-Service", "Get-Service"),
        TerminalQuickCommand("Get-Date", "Get-Date"),
        TerminalQuickCommand("sysinfo", SYSINFO_WINDOWS),
    )

/**
 * 按平台取系统预设：Windows 取 Windows 套，其余（Linux、未判定）取 POSIX 套。
 * 与 SSH 主机终端的回退口径一致：未判定时默认给 Linux 命令。
 */
internal fun defaultTerminalQuickCommands(isWindows: Boolean?): List<TerminalQuickCommand> =
    if (isWindows == true) TERMINAL_QUICK_COMMANDS_WINDOWS else TERMINAL_QUICK_COMMANDS_POSIX

/**
 * 某连接实际生效的快捷命令：连接专属套 > 全局默认套 > 系统预设。
 *
 * 专属套以“键在不在表里”区分“自定义过”与“没自定义过”：键在、哪怕是空表，
 * 也是用户清掉后的结果，不再回落；键不在才往下走。全局默认以 null 表示
 * “从未改过”（回落到系统预设），非 null（含空表）即按设定走。
 */
internal fun effectiveTerminalQuickCommands(
    workspaceId: String,
    byWorkspace: Map<String, List<TerminalQuickCommand>>,
    globalDefault: List<TerminalQuickCommand>?,
    isWindows: Boolean?,
): List<TerminalQuickCommand> {
    byWorkspace[workspaceId]?.let { return it }
    globalDefault?.let { return it }
    return defaultTerminalQuickCommands(isWindows)
}

/**
 * 管理页「全局默认」套的显示与编辑起点：已设置过就用设置值；从未设置（null）时固定用
 * POSIX 预设，不随当前连接的平台变——全局默认作用于所有工作区，在 Windows 工作区里
 * 改一下就把 PowerShell 那套写成全局默认，会让所有没自定义过的 Linux 工作区换成 Windows 命令。
 */
internal fun globalTerminalQuickCommandsEditBase(globalDefault: List<TerminalQuickCommand>?): List<TerminalQuickCommand> =
    globalDefault ?: TERMINAL_QUICK_COMMANDS_POSIX

/**
 * 把仓库层决议出的平台字符串映射为 Windows 标志：WINDOWS → true，
 * LINUX → false，AUTO / 未知 → null（未判定，调用方给手动切换）。
 */
internal fun terminalPlatformFlag(resolvedPlatform: String?): Boolean? =
    when (resolvedPlatform) {
        "WINDOWS" -> true
        "LINUX" -> false
        else -> null
    }

/** 内置 NodeCheck 节点体检脚本的 assets 路径：随 App 打包，主机侧无需预装。 */
internal const val NODECHECK_ASSET = "nodecheck.sh"
internal const val NODECHECK_PS1_ASSET = "nodecheck.ps1"
internal const val NODECHECK_LABEL = "nodecheck"

/** 按平台取内置体检脚本的 assets 路径：Windows 取 ps1，其余（Linux、未判定）取 sh。 */
internal fun nodeCheckAssetForPlatform(isWindows: Boolean?): String =
    if (isWindows == true) NODECHECK_PS1_ASSET else NODECHECK_ASSET

/**
 * 主机侧缓存文件名：内容哈希进文件名，脚本一更新文件名就变、自动重传，
 * 同版本已测过的主机凭文件名加大小即可判定命中，不必重复传输。
 * 取 sha256 前 32 位十六进制，碰撞概率可忽略，文件名也不至于过长。
 */
internal fun nodeCheckCacheFileName(scriptBytes: ByteArray, isWindows: Boolean?): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(scriptBytes)
    val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
    return "nodecheck-$hex" + if (isWindows == true) ".ps1" else ".sh"
}

/**
 * 主机侧脚本目录（相对登录家目录）：Linux 放 ~/.yao/nodecheck，Windows 放
 * ~/AppData/Local/Yao/nodecheck。单独目录不放 /tmp——tmp 会被系统清理，
 * 已测过的主机就得重传；单独目录也方便用户整目录删除清理。
 */
internal fun nodeCheckCacheDirRelative(isWindows: Boolean?): String =
    if (isWindows == true) "AppData/Local/Yao/nodecheck" else ".yao/nodecheck"

/** 传输进度百分比：总量未知或为零时按 0，已传超过总量时封顶 100。 */
internal fun nodeCheckTransferPercent(sentBytes: Long, totalBytes: Long): Int =
    if (totalBytes <= 0L) {
        0
    } else {
        (sentBytes.coerceIn(0L, totalBytes) * 100L / totalBytes).toInt()
    }

/**
 * 缓存脚本的短运行命令：脚本本体经 SFTP 静默落到主机缓存后，终端里只发
 * 这一条短命令，不再把整段 base64 写进 PTY——整段写进终端会被回显刷满
 * 屏幕，Windows 侧还远超 cmd 的命令行长度上限、会卡在输入行里执行不了。
 * Windows 保留 cmd 一行式回退链（where pwsh → where powershell → 降级
 * 提示）与 NODECHECK_LAUNCHER=cmd 标注，默认 shell 是 cmd 还是
 * PowerShell 都能直接执行；Bypass 只作用于本次进程。
 */
internal fun nodeCheckRunCommand(remotePath: String, isWindows: Boolean?): String =
    if (isWindows == true) {
        // SFTP 给的家目录是 /C:/Users/... 形态，PowerShell -File 认 C:/...，
        // 先把盘符前的斜杠去掉再引用。
        val windowsPath = remotePath.replace(Regex("^/([A-Za-z]:/)"), "$1")
        val quoted = "\"" + windowsPath.replace("\"", "") + "\""
        "cmd /c \"set NODECHECK_LAUNCHER=cmd&& " +
            "where pwsh >nul 2>nul && " +
            "(pwsh -NoProfile -ExecutionPolicy Bypass -File $quoted -All -NoInstall) || " +
            "(where powershell >nul 2>nul && " +
            "(powershell -NoProfile -ExecutionPolicy Bypass -File $quoted -All -NoInstall) || " +
            "echo NodeCheck: no PowerShell found - install PowerShell 7 or enable Windows PowerShell 5.1)\""
    } else {
        "bash '" + remotePath.replace("'", "'\\''") + "' --color"
    }

/**
 * 把内置体检脚本拼成一条可写进终端的命令：base64 解码落到主机单独目录（~/.yao/nodecheck，与 SFTP 缓存同目录）下的随机名文件后执行，
 * 跑完删除。不落 /tmp 固定名：tmp 会被系统清理，固定名还会让并发两次体检互相覆盖、也给同机其他用户预置同名软链的机会。脚本只在本机与目标主机之间传输，不经第三方；报告默认打码 IP。
 * base64 字母表不含引号，单引号包裹安全。主机需有 bash、python3、base64，
 * 缺失时终端会直接报错，不静默。
 *
 * 终端 chip 的主路径已改为 SFTP 静默传输加缓存（见 nodeCheckRunCommand），
 * 这里只作 SFTP 不可用时的 Linux 兜底：能跑，但整段 base64 会被终端回显。
 */
internal fun nodeCheckShellCommand(scriptBytes: ByteArray): String =
    remoteScriptShellCommand(
        scriptBytes,
        "yao-nodecheck.sh",
        "--color",
        dirRelative = nodeCheckCacheDirRelative(false),
    )

/**
 * Windows 版内置体检命令：cmd 一行式回退链 where pwsh → where powershell →
 * 降级提示，并设 NODECHECK_LAUNCHER=cmd 让脚本报告标注启动档位。
 * 脚本 base64 内嵌，解码落到 %LOCALAPPDATA%\Yao\nodecheck（与 SFTP 缓存同目录）下的随机名文件后以 Bypass 跑 ps1，跑完删除；不落 %TEMP% 固定名，理由与 sh 版相同（清理、并发覆盖、同名预置）。
 * 内层用 -EncodedCommand（UTF-16LE base64）包装，远端默认 shell 是 cmd
 * 还是 PowerShell 都能直接执行；Bypass 只作用于本次进程，不改系统执行策略。
 * 默认跑 IP 面（-All）且不自动装依赖（-NoInstall），与 sh 版 chip 同口径。
 */
internal fun nodeCheckPowerShellCommand(scriptBytes: ByteArray, args: String = "-All -NoInstall"): String {
    val encoded = java.util.Base64.getEncoder().encodeToString(scriptBytes)
    val suffix = if (args.isBlank()) "" else " $args"
    val token = java.util.UUID.randomUUID().toString().replace("-", "")
    val inner = "\$d = Join-Path \$env:LOCALAPPDATA 'Yao\\nodecheck'; " +
        "New-Item -ItemType Directory -Force -Path \$d | Out-Null; " +
        "\$p = Join-Path \$d 'yao-nodecheck-$token.ps1'; " +
        "[IO.File]::WriteAllBytes(\$p, [Convert]::FromBase64String('$encoded')); " +
        "try { \$exe = if (Get-Command pwsh -ErrorAction SilentlyContinue) { 'pwsh' } else { 'powershell' }; " +
        "& \$exe -NoProfile -ExecutionPolicy Bypass -File \$p$suffix; exit \$LASTEXITCODE } " +
        "finally { Remove-Item \$p -ErrorAction SilentlyContinue }"
    val outer = java.util.Base64.getEncoder()
        .encodeToString(inner.toByteArray(Charsets.UTF_16LE))
    return "cmd /c \"set NODECHECK_LAUNCHER=cmd&& " +
        "where pwsh >nul 2>nul && (pwsh -NoProfile -ExecutionPolicy Bypass -EncodedCommand $outer) || " +
        "(where powershell >nul 2>nul && " +
        "(powershell -NoProfile -ExecutionPolicy Bypass -EncodedCommand $outer) || " +
        "echo NodeCheck: no PowerShell found - install PowerShell 7 or enable Windows PowerShell 5.1)\""
}

/** 按平台拼内置体检命令：Windows 走 ps1，其余走 sh；[scriptBytes] 须与平台资产对应。 */
internal fun nodeCheckCommandForPlatform(scriptBytes: ByteArray, isWindows: Boolean?): String =
    if (isWindows == true) nodeCheckPowerShellCommand(scriptBytes) else nodeCheckShellCommand(scriptBytes)

/**
 * 删除脚本后清掉引用它的快捷命令：只删 command 恰为 `@script:<id>` 的条目，
 * 其余原样保留。管理页与助手工具删除共用同一口径，避免删了脚本留悬空 chip。
 */
internal fun withoutScriptReferences(
    commands: List<TerminalQuickCommand>,
    scriptId: String,
): List<TerminalQuickCommand> =
    commands.filterNot { quickScriptId(it.command) == scriptId }

/** 导入脚本在快捷命令 command 字段里的哨兵前缀：`@script:<id>`，内容存 App 私有目录。 */
internal const val QUICK_SCRIPT_PREFIX = "@script:"

internal fun quickScriptId(command: String): String? =
    command.removePrefix(QUICK_SCRIPT_PREFIX).takeIf {
        command.startsWith(QUICK_SCRIPT_PREFIX) && QuickScriptStore.isValidId(it)
    }

/**
 * 把脚本拼成一条可写进终端的命令：base64 解码落到主机家目录下单独目录（dirRelative，缺省 ~/.yao/scripts）的随机名文件后用 bash 执行，
 * 跑完删除。不落 /tmp 固定名：tmp 会被系统清理，固定名还会让并发执行互相覆盖、也给同机其他用户预置同名软链的机会。脚本只在本机与目标主机之间传输，不经第三方。
 * base64 字母表不含引号，单引号包裹安全。主机缺 bash/base64 时终端直接报错，不静默。
 */
internal fun remoteScriptShellCommand(
    scriptBytes: ByteArray,
    fileName: String,
    args: String = "",
    dirRelative: String = ".yao/scripts",
): String {
    val encoded = java.util.Base64.getEncoder().encodeToString(scriptBytes)
    val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "-")
    val safeDir = dirRelative.split('/')
        .filter { it.isNotEmpty() && it != "." && it != ".." }
        .joinToString("/") { it.replace(Regex("[^A-Za-z0-9._-]"), "-") }
        .ifEmpty { ".yao/scripts" }
    val token = java.util.UUID.randomUUID().toString().replace("-", "")
    val suffix = if (args.isBlank()) "" else " $args"
    return "d=\"\$HOME/$safeDir\"; f=\"$token-$safeName\"; mkdir -p \"\$d\" && " +
        "printf %s '$encoded' | base64 -d > \"\$d/\$f\" && " +
        "bash \"\$d/\$f\"$suffix; rm -f \"\$d/\$f\""
}

/**
 * 把快捷命令解析成实际写进终端的文本：普通命令原样；`@script:<id>` 读私有目录
 * 脚本内容拼成远程执行命令，读不到返回 null（调用方提示，不静默）。
 */
internal fun resolveQuickCommandText(command: String, scriptRoot: java.io.File): String? {
    if (!command.startsWith(QUICK_SCRIPT_PREFIX)) return command
    val id = quickScriptId(command) ?: return null
    val file = java.io.File(scriptRoot, "$id.sh")
    // Defense in depth: the resolved file must stay directly inside scriptRoot.
    if (file.canonicalFile.parentFile != scriptRoot.canonicalFile) return null
    if (!file.isFile) return null
    return remoteScriptShellCommand(file.readBytes(), "yao-$id.sh")
}
