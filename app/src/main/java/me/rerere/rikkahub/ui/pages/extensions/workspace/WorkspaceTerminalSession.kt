package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.core.net.toUri
import com.termux.terminal.LocalPtyTransport
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TerminalTransport
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.workspace.RootfsPatchOptions
import me.rerere.workspace.RootfsPatcher
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountUnavailableException
import java.io.File
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.LogRedactor
import me.rerere.rikkahub.ui.pages.setting.doctor.DnsProbe

/**
 * 本机终端会话: 在 Rootfs 内启动交互式 shell, 让用户可以直接在手机上敲命令。
 *
 * 通过 [extraMounts] 挂进来的目录由调用方保证存在, 不存在时启动直接失败:
 * PRoot 会静默跳过不存在的源目录, 之后对该路径的读写就落回 Rootfs 自身, 文件会写错地方。
 */
internal fun createWorkspaceTerminalSession(
    context: Context,
    root: String,
    client: TerminalSessionClient,
    shellCompatibilityMode: Boolean,
    extraMounts: List<WorkspaceBindMount> = emptyList(),
    /**
     * Proxy environment entries (`KEY=value`) for the shell scope, e.g. `ALL_PROXY=...`.
     * Empty when the shell route is not PROXY or no proxy is configured; a running
     * shell does not pick up later route changes (new terminals do).
     */
    proxyEnv: List<String> = emptyList(),
): TerminalSession {
    val appContext = context.applicationContext
    val workspaceDir = File(File(appContext.filesDir, "workspaces"), root)
    val filesDir = File(workspaceDir, "files")
    val linuxDir = File(workspaceDir, "linux")
    val tempDir = File(workspaceDir, "tmp")
    val shellPath = WorkspaceManager.rootfsShell(linuxDir)
    val skillsDir = File(appContext.filesDir, FileFolders.SKILLS).apply { mkdirs() }
    val nativeLibraryDir = File(appContext.applicationInfo.nativeLibraryDir)
    val proot = File(nativeLibraryDir, "libproot_exec.so")
    val loader = File(nativeLibraryDir, "libproot_loader.so")

    val args =
        mutableListOf(
            "--root-id",
            "--link2symlink",
            "--kill-on-exit",
            "-r",
            linuxDir.absolutePath,
            "-w",
            WORKSPACE_DIR,
            "-b",
            "${filesDir.absolutePath}:$WORKSPACE_DIR",
            "-b",
            "${skillsDir.absolutePath}:$SKILLS_DIR",
        )
    // 挂载点逐一检查, 不存在时直接报错, 不要静默落回 Rootfs
    val unavailable = extraMounts.filterNot { it.source.isDirectory }
    if (unavailable.isNotEmpty()) {
        throw WorkspaceMountUnavailableException(unavailable.map { it.target })
    }
    // 与 ProotShellRunner 同口径：按 target 长度升序（先父后子），保证更深的那层最终生效
    extraMounts.sortedBy { it.target.trimEnd('/').length }.forEach { mount ->
        args += "-b"
        args += "${mount.source.absolutePath}:${mount.target}"
    }
    listOf("/dev", "/proc", "/sys").forEach { path ->
        if (File(path).exists()) {
            args += "-b"
            args += path
        }
    }
    args +=
        listOf(
            "/usr/bin/env",
            "-i",
            "HOME=/root",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            "USER=root",
            "SHELL=$shellPath",
        )
    // Shell route: proxy variables go into the clean env (after /usr/bin/env -i),
    // next to HOME/PATH/TERM and before the shell path — /usr/bin/env treats
    // everything before the command as assignments. Only the entries the caller
    // computed for the current shell route are added; nothing is injected for
    // other routes.
    args += proxyEnv
    args += shellPath

    val env = mutableListOf(
        "PROOT_LOADER=${loader.absolutePath}",
        "PROOT_TMP_DIR=${tempDir.absolutePath}",
        "TMPDIR=${tempDir.absolutePath}",
    )

    if (shellCompatibilityMode) {
        env += "PROOT_NO_SECCOMP=1"
    }

    // 本机 proot shell 默认不打印任何东西：包一层欢迎文本，否则打开就是光秃秃的提示符。
    // 欢迎文本走 TerminalSession.initializeEmulator 的 describeStart 首行通道，
    // 与远程的 [Connecting to ...] 同格式。
    val transport =
        WelcomeTerminalTransport(
            LocalPtyTransport(
                proot.absolutePath,
                filesDir.absolutePath,
                args.toTypedArray(),
                env.toTypedArray(),
            ),
            appContext.getString(R.string.workspace_terminal_welcome),
        )
    return TerminalSession(transport, TERMINAL_TRANSCRIPT_ROWS, client).apply {
        mSessionName = root
    }
}

/** transport 版：远程 SSH 终端由 ShellTerminalTransport 提供，本机仍走上面的 proot 进程版 */
internal fun createWorkspaceTerminalSession(
    transport: TerminalTransport,
    root: String,
    client: TerminalSessionClient,
): TerminalSession = TerminalSession(transport, TERMINAL_TRANSCRIPT_ROWS, client).apply {
    mSessionName = root
}

internal fun prepareWorkspaceTerminalSession(
    context: Context,
    root: String,
) {
    val appContext = context.applicationContext
    val workspaceDir = File(File(appContext.filesDir, "workspaces"), root)
    val linuxDir = File(workspaceDir, "linux")
    File(workspaceDir, "files").mkdirs()
    File(workspaceDir, "tmp").mkdirs()
    File(appContext.filesDir, FileFolders.SKILLS).mkdirs()
    RootfsPatcher().patch(
        linuxDir,
        RootfsPatchOptions(nameservers = DnsProbe.activeServers(appContext)),
    )
}

internal fun workspaceRootfsReady(
    context: Context,
    root: String,
): Boolean {
    val linuxDir = File(File(File(context.applicationContext.filesDir, "workspaces"), root), "linux")
    return WorkspaceManager.isUsableRootfs(linuxDir)
}

internal class WorkspaceTerminalSessionClient(
    private val context: Context,
    private val onTitleUpdated: (String?) -> Unit,
    private val onFinished: () -> Unit,
) : TerminalSessionClient {
    var terminalView: TerminalView? = null

    override fun onTextChanged(changedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {
        onTitleUpdated(changedSession.title)
    }

    override fun onSessionFinished(finishedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
        onFinished()
    }

    override fun onCopyTextToClipboard(
        session: TerminalSession,
        text: String,
    ) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text =
            clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(context)
                ?.toString()
                ?: return
        val bytes = text.toByteArray()
        session.write(bytes, 0, bytes.size)
    }

    override fun onBell(session: TerminalSession) = Unit

    override fun onColorsChanged(session: TerminalSession) {
        terminalView?.invalidate()
    }

    override fun onTerminalCursorStateChange(state: Boolean) {
        terminalView?.invalidate()
    }

    override fun getTerminalCursorStyle(): Int = TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE

    override fun logError(
        tag: String,
        message: String,
    ) {
        AppLog.e(tag, LogRedactor.maskText(message))
    }

    override fun logWarn(
        tag: String,
        message: String,
    ) {
        AppLog.w(tag, LogRedactor.maskText(message))
    }

    override fun logInfo(
        tag: String,
        message: String,
    ) {
        AppLog.d(tag, LogRedactor.maskText(message)) // 终端输出属详单（长命令每块一行），避免挤占重要日志队列
    }

    override fun logDebug(
        tag: String,
        message: String,
    ) {
        AppLog.d(tag, LogRedactor.maskText(message))
    }

    override fun logVerbose(
        tag: String,
        message: String,
    ) {
        Log.v(tag, LogRedactor.maskText(message))
    }

    override fun logStackTraceWithMessage(
        tag: String,
        message: String,
        e: Exception,
    ) {
        AppLog.e(tag, LogRedactor.maskText(message), e)
    }

    override fun logStackTrace(
        tag: String,
        e: Exception,
    ) {
        AppLog.e(tag, "Terminal error", e)
    }
}

internal class WorkspaceTerminalViewClient(
    private val context: Context,
) : TerminalViewClient {
    var terminalView: TerminalView? = null
    var controlDown: Boolean = false
    var altDown: Boolean = false
    var shiftDown: Boolean = false

    override fun onScale(scale: Float): Float = scale.coerceIn(0.55f, 1.6f)

    override fun onSingleTapUp(e: MotionEvent) {
        if (openUrlAtTap(e)) return
        focusAndShowKeyboard()
    }

    /**
     * 检测点击位置是否落在一个 URL 上, 是则用浏览器打开并返回 true.
     * TerminalView 0.118.0 没有内置链接点击, 这里基于 getColumnAndRow() + 屏幕缓冲文本自行实现,
     * 并通过 getLineWrap() 还原被软换行拆开的长 URL.
     */
    private fun openUrlAtTap(e: MotionEvent): Boolean {
        val view = terminalView ?: return false
        if (view.isSelectingText) return false
        val emulator = view.mEmulator ?: return false
        val screen = emulator.getScreen()
        val columns = emulator.mColumns
        val columnAndRow = view.getColumnAndRow(e, true)
        val column = columnAndRow[0]
        val row = columnAndRow[1]
        val rows = emulator.mRows
        val minAccessibleRow = -screen.activeTranscriptRows
        val maxAccessibleRow = rows - 1
        if (column < 0 || column >= columns) return false
        if (row < minAccessibleRow || row > maxAccessibleRow) return false

        // 向上/向下扩展到完整逻辑行(被软换行拆开的行 mLineWrap 为 true).
        // 限制最多扩展 URL_MAX_WRAP_ROWS 行: 真实 URL 跨不了这么多行, 同时避免连续无换行的
        // 长输出导致单次点击遍历整个 transcript.
        val minRow = (row - URL_MAX_WRAP_ROWS).coerceAtLeast(minAccessibleRow)
        val maxRow = (row + URL_MAX_WRAP_ROWS).coerceAtMost(maxAccessibleRow)
        var startRow = row
        while (startRow > minRow && screen.getLineWrap(startRow - 1)) startRow--
        var endRow = row
        while (endRow < maxRow && screen.getLineWrap(endRow)) endRow++

        val line = StringBuilder()
        var tapIndex = -1
        for (r in startRow..endRow) {
            if (r == row) {
                // 用 [0, column] 这段文本的长度精确换算点击字符在本行内的下标, 避免宽字符错位
                tapIndex = line.length + (screen.getSelectedText(0, r, column, r).length - 1).coerceAtLeast(0)
            }
            line.append(screen.getSelectedText(0, r, columns - 1, r))
        }
        if (tapIndex < 0) return false

        val match = URL_REGEX.findAll(line).firstOrNull { tapIndex in it.range } ?: return false
        val url = match.value.trimEnd { it in URL_TRAILING_TRIM }
        return runCatching {
            val intent =
                Intent(Intent.ACTION_VIEW, url.toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse {
            AppLog.w("WorkspaceTerminal", "Failed to open url: $url", it)
            false
        }
    }

    fun focusAndShowKeyboard() {
        val view = terminalView ?: return
        val inputMethodManager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        view.post {
            view.requestFocus()
            inputMethodManager.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false

    override fun shouldEnforceCharBasedInput(): Boolean = true

    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false

    override fun isTerminalViewSelected(): Boolean = true

    override fun copyModeChanged(copyMode: Boolean) = Unit

    override fun onKeyDown(
        keyCode: Int,
        e: KeyEvent,
        session: TerminalSession,
    ): Boolean = false

    override fun onKeyUp(
        keyCode: Int,
        e: KeyEvent,
    ): Boolean = false

    override fun onLongPress(event: MotionEvent): Boolean = false

    override fun readControlKey(): Boolean = controlDown

    override fun readAltKey(): Boolean = altDown

    override fun readShiftKey(): Boolean = shiftDown

    override fun readFnKey(): Boolean = false

    override fun onCodePoint(
        codePoint: Int,
        ctrlDown: Boolean,
        session: TerminalSession,
    ): Boolean = false

    override fun onEmulatorSet() = Unit

    override fun logError(
        tag: String,
        message: String,
    ) {
        AppLog.e(tag, LogRedactor.maskText(message))
    }

    override fun logWarn(
        tag: String,
        message: String,
    ) {
        AppLog.w(tag, LogRedactor.maskText(message))
    }

    override fun logInfo(
        tag: String,
        message: String,
    ) {
        AppLog.d(tag, LogRedactor.maskText(message)) // 终端输出属详单（长命令每块一行），避免挤占重要日志队列
    }

    override fun logDebug(
        tag: String,
        message: String,
    ) {
        AppLog.d(tag, LogRedactor.maskText(message))
    }

    override fun logVerbose(
        tag: String,
        message: String,
    ) {
        Log.v(tag, LogRedactor.maskText(message))
    }

    override fun logStackTraceWithMessage(
        tag: String,
        message: String,
        e: Exception,
    ) {
        AppLog.e(tag, LogRedactor.maskText(message), e)
    }

    override fun logStackTrace(
        tag: String,
        e: Exception,
    ) {
        AppLog.e(tag, "Terminal view error", e)
    }
}

private const val WORKSPACE_DIR = "/workspace"
private const val SKILLS_DIR = "/skills"

// 一个 URL 最多还原跨越的软换行行数(向上/向下各算), 足够覆盖任意真实 URL
private const val URL_MAX_WRAP_ROWS = 50

private val URL_REGEX =
    Regex("""(https?|ftp)://[\w\-._~:/?#\[\]@!$&'()*+,;=%]+""", RegexOption.IGNORE_CASE)

// 终端里 URL 后面常跟标点(行尾句号、被括号包裹等), 打开前去掉这些结尾字符
private val URL_TRAILING_TRIM = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')
