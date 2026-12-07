package me.rerere.rikkahub.ui.pages.extensions.workspace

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
