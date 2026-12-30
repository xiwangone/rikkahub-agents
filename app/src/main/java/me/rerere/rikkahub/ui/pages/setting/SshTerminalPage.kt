package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.setting.SettingTextField
import android.widget.Toast
import android.content.Context
import android.graphics.Typeface
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.Session
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.font.FontFamily
import me.rerere.rikkahub.data.ai.tools.local.BoundedOutputStream
import me.rerere.rikkahub.data.ai.tools.local.deployCommandFor
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import me.rerere.rikkahub.data.ai.tools.local.VerifyingHostKeyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.HostAuthResolution
import me.rerere.rikkahub.data.ai.tools.local.buildSshProxy
import me.rerere.rikkahub.data.ai.tools.local.RemotePlatform
import me.rerere.rikkahub.data.ai.tools.local.installSshIdentity
import me.rerere.rikkahub.data.ai.tools.local.isAuthFailure
import me.rerere.workspace.ssh.JumpHostProxy
import me.rerere.rikkahub.data.ai.tools.local.knownHostsFile
import me.rerere.rikkahub.data.ai.tools.local.newJSch
import me.rerere.rikkahub.data.ai.tools.local.preferredAuthentications
import me.rerere.rikkahub.data.ai.tools.local.resolveHostAuthDetailed
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.UndecryptableCredentialException
import me.rerere.rikkahub.data.sync.replaceFilePreservingTarget
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX
import me.rerere.rikkahub.data.vault.isVaultReference
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.vault.VaultCredentialPickerDialog
import me.rerere.rikkahub.ui.pages.extensions.workspace.HostKeyConfirmDialog
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionClient
import me.rerere.rikkahub.ui.pages.extensions.workspace.TERMINAL_TRANSCRIPT_ROWS
import me.rerere.rikkahub.ui.pages.extensions.workspace.ShellTerminalTransport
import me.rerere.rikkahub.ui.pages.extensions.workspace.SshTerminalExitRow
import me.rerere.rikkahub.ui.pages.extensions.workspace.TerminalExtraKeysBar
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalViewClient
import me.rerere.rikkahub.data.ai.tools.local.RemotePlatformStore
import me.rerere.rikkahub.data.ai.tools.local.SshHostProbeStore
import me.rerere.rikkahub.data.datastore.SshHostProbeMode
import me.rerere.rikkahub.ui.pages.extensions.workspace.defaultTerminalQuickCommands
import me.rerere.rikkahub.ui.pages.extensions.workspace.deployNodeCheckScript
import me.rerere.rikkahub.ui.pages.extensions.workspace.nodeCheckAssetForPlatform
import me.rerere.rikkahub.ui.pages.extensions.workspace.nodeCheckRunCommand
import me.rerere.rikkahub.ui.pages.extensions.workspace.nodeCheckShellCommand
import me.rerere.rikkahub.ui.pages.extensions.workspace.nodeCheckTransferPercent
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.ssh.SshHostProbe
import me.rerere.rikkahub.ui.pages.extensions.workspace.quickScriptId
import me.rerere.rikkahub.ui.pages.extensions.workspace.resolveQuickCommandText
import me.rerere.rikkahub.ui.pages.extensions.workspace.findTerminalMatches
import me.rerere.rikkahub.ui.pages.extensions.workspace.jumpToTerminalMatch
import me.rerere.rikkahub.ui.pages.extensions.workspace.stepSearchIndex
import me.rerere.rikkahub.ui.pages.extensions.workspace.writeText
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.workspace.ssh.SshHostKey
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * 无凭证报错里显示的引用名：优先取实际在用的 `$$` 引用名。
 *
 * 编辑页已把私钥/证书统一写成 `$$名` 单字段、旧引用字段清掉，再读
 * `vaultCredentialRef` 只会显示 `none`（F2）。顺序与运行时一致：
 * 旧引用字段优先，其次 `$$` 私钥，再次证书（引用字段 / `$$`）。
 */
internal fun credentialRefDisplayName(host: SshHostEntity): String {
    host.vaultCredentialRef?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    host.privateKey?.trim()?.takeIf { isVaultReference(it) }?.let {
        return it.removePrefix(VAULT_REF_PREFIX).trim()
    }
    host.vaultCertificateRef?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    host.certificate?.trim()?.takeIf { isVaultReference(it) }?.let {
        return it.removePrefix(VAULT_REF_PREFIX).trim()
    }
    return "none"
}

/**
 * 终端建连用的单主机读取结果：把仓库的“解不开即抛错”口径收敛到这里，
 * 调用方按结果分支处理，异常不再逃出 [SshTerminalPage] 的建连协程。
 *
 * 凭据解不开（Keystore 密钥丢失，典型是重装/换机后恢复备份）时返回
 * [Undecryptable] 而不是抛错：调用方明示用户重填凭据，不进拨号、不记红。
 */
internal sealed interface TerminalHostLoad {
    data class Ready(val host: SshHostEntity) : TerminalHostLoad
    data object NotFound : TerminalHostLoad
    data class Undecryptable(val hostName: String, val field: String) : TerminalHostLoad
}

internal suspend fun loadTerminalHost(repo: SshHostRepository, name: String): TerminalHostLoad =
    try {
        when (val host = repo.getByName(name)) {
            null -> TerminalHostLoad.NotFound
            else -> TerminalHostLoad.Ready(host)
        }
    } catch (e: UndecryptableCredentialException) {
        TerminalHostLoad.Undecryptable(e.hostName, e.field)
    }

/**
 * SSH 终端页：常驻交互式终端（PTY shell + 终端模拟器）。
 *
 * 建连沿用原来的主机实体凭证与主机密钥确认流程；连上后在同一条连接上开
 * 一个带 PTY 的登录 shell，接到终端模拟器上。键盘输入、Ctrl+C、尺寸变化、
 * ssh 的问答、vim 这类全屏程序都走终端本身，不再按条跑命令。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Suppress("LocalContextGetResourceValueCall")
@Composable
fun SshTerminalPage(hostName: String, initialCwd: String? = null, onBack: (() -> Unit)? = null, dialAddress: String? = null) {
    val hostRepo: SshHostRepository = koinInject()
    val vaultRepo: CredentialVaultRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val appContext = LocalContext.current
    val navController = LocalNavController.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 离开终端页就收键盘：与 WorkspaceTerminalPage.kt 的 hideTerminalKeyboard
    // 同口径（见该文件注释：TerminalView 直调 IMM 弹键盘，导航不自己收；
    // 管理页/设置页不消费 IME inset，键盘留着盖底部 FAB 与列表末行）。
    fun hideTerminalKeyboard() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    val scope = rememberCoroutineScope()

    var connected by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    var connectNonce by remember { mutableStateOf(0) }
    // 列表与终端页标题都用自定义显示标题（为空回落主机名）；进页先按主机名显示，
    // 建连时读到实体后再换成标题（实体只在 connect 里读一次）。
    var hostTitle by remember { mutableStateOf(hostName) }
    // 远端是否 Windows：建连成功后由显式平台（主机设置 > 全局默认）或服务端 banner 算出；
    // null 表示尚未判定，快捷命令栏回退到命令特征判据。
    var isWindowsRemote by remember { mutableStateOf<Boolean?>(null) }
    // 平台未判定时用户在页内手动选一次：快捷命令栏按手动值走。
    // 只有未判定时才显示切换；一旦 banner/显式设置判定出来，就以判定为准。
    var platformOverride by remember { mutableStateOf<Boolean?>(null) }
    // 部署公钥：在当前已连接的会话里直接写命令，不再新开连接——
    // 因此不需要「用哪把凭据登录」这个前置条件（那正是编辑页部署会自锁的地方）。
    var showDeploySheet by remember { mutableStateOf(false) }
    var sshKeyEntries by remember { mutableStateOf<List<VaultCredentialEntity>>(emptyList()) }
    val isWindowsEffective = platformOverride ?: isWindowsRemote
    var pendingHostKey by remember { mutableStateOf<PendingTerminalHostKey?>(null) }
    var terminalFinished by remember { mutableStateOf(false) }
    var shellRejected by remember { mutableStateOf(false) }
    var execCommandInput by remember { mutableStateOf("") }
    // NodeCheck 脚本 SFTP 传输进度（百分比）：null 表示没在传，chip 可点。
    var nodeCheckPercent by remember { mutableStateOf<Int?>(null) }
    var nonInteractiveRunning by remember { mutableStateOf(false) }
    var nonInteractiveOutput by remember { mutableStateOf<String?>(null) }
    var terminalSession by remember { mutableStateOf<TerminalSession?>(null) }
    val terminalSessionRef = remember { AtomicReference<TerminalSession?>(null) }
    val terminalClientRef = remember { AtomicReference<WorkspaceTerminalSessionClient?>(null) }
    val sessionRef = remember { AtomicReference<Session?>(null) }
    // 跳板 session：目标断开后必须显式断它，否则跳板机会残留一条会话
    val jumpSessionRef = remember { AtomicReference<Session?>(null) }
    val viewClient = remember { WorkspaceTerminalViewClient(appContext) }
    var controlDown by remember { mutableStateOf(false) }
    var altDown by remember { mutableStateOf(false) }
    var shiftDown by remember { mutableStateOf(false) }
    viewClient.controlDown = controlDown
    viewClient.altDown = altDown
    viewClient.shiftDown = shiftDown
    // 查找输出：与工作区终端同一套匹配/跳转逻辑（忽略大小写，回滚 2000 行全扫）；
    // 输出一直在涨，输入变化与上下翻时重算。会话已退出时会话对象已清掉，无内容可查。
    var searchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchMatches by remember { mutableStateOf<List<Int>>(emptyList()) }
    var searchIndex by remember { mutableStateOf(0) }

    fun refreshSearchMatches() {
        val session = terminalSession ?: return
        searchMatches = findTerminalMatches(session, searchQuery)
        searchIndex = 0
        searchMatches.firstOrNull()?.let { jumpToTerminalMatch(viewClient.terminalView, session, it) }
    }

    fun stepSearchMatch(step: Int) {
        val session = terminalSession ?: return
        searchMatches = findTerminalMatches(session, searchQuery)
        if (searchMatches.isEmpty()) return
        searchIndex = stepSearchIndex(searchIndex, step, searchMatches.size)
        jumpToTerminalMatch(viewClient.terminalView, session, searchMatches[searchIndex])
    }

    var textSizeSpOverride by remember { mutableStateOf<Int?>(null) }
    val effectiveTextSizeSp = (textSizeSpOverride ?: LocalSettings.current.displaySetting.terminalTextSize).coerceIn(7, 24)

    // 字号 A-/A+：即时反馈走 override（内存值，连点不卡），同时写回设置持久化——
    // 之前只存 override，离开页面就丢，跟设置页「终端字号」滑块互不同步。
    fun adjustTerminalTextSize(delta: Int) {
        val next = (effectiveTextSizeSp + delta).coerceIn(7, 24)
        if (next == effectiveTextSizeSp) return
        textSizeSpOverride = next
        scope.launch {
            settingsStore.update { current ->
                current.copy(displaySetting = current.displaySetting.copy(terminalTextSize = next))
            }
        }
    }

    val terminalTextSizePx = with(LocalDensity.current) {
        effectiveTextSizeSp.sp.roundToPx()
    }
    // 上次已应用到 terminalView 的字号（px）：字号是可变状态而非会话初始化参数，
    // 设置变化时即应用，不必等会话切换。
    var lastAppliedTextSizePx by remember { mutableStateOf(-1) }
    // 终端字体独立于聊天字体：选中条目可用就用它，否则回退内置等宽
    val terminalFontSetting = LocalSettings.current.displaySetting
    val activeTerminalFontPath =
        terminalFontSetting.terminalFonts
            .firstOrNull { it.id == terminalFontSetting.activeTerminalFontId }
            ?.relativePath
    val terminalTypeface =
        remember(appContext, activeTerminalFontPath) {
            activeTerminalFontPath
                ?.takeIf { it.isNotBlank() }
                ?.let { rel ->
                    runCatching { Typeface.createFromFile(File(appContext.filesDir, rel)) }.getOrNull()
                }
                ?: ResourcesCompat.getFont(appContext, R.font.jetbrains_mono)
                ?: Typeface.MONOSPACE
        }

    fun finishTerminalSession() {
        terminalSessionRef.getAndSet(null)?.finishIfRunning()
        terminalClientRef.getAndSet(null)?.let { it.terminalView = null }
        terminalSession = null
        terminalFinished = false
    }

    fun createTerminalSession(jschSession: Session, address: String) {
        finishTerminalSession()
        // 每个终端会话配自己的 client：旧会话的结束回调可能晚于新会话的建立，
        // 回调只认自己绑定的会话，避免旧会话的结束把新会话误判成已退出。
        val holder = AtomicReference<TerminalSession?>(null)
        val client =
            WorkspaceTerminalSessionClient(
                context = appContext,
                onTitleUpdated = {},
                onFinished = {
                    if (terminalSessionRef.get() === holder.get()) {
                        terminalFinished = true
                        connected = false
                    }
                },
            )
        val transport =
            ShellTerminalTransport(address) { columns, rows ->
                try {
                    openSshHostShell(jschSession, columns, rows)
                } catch (e: SshShellRejectedException) {
                    shellRejected = true
                    throw IOException(appContext.getString(R.string.ssh_terminal_shell_rejected), e)
                }
            }
        val terminal = TerminalSession(transport, TERMINAL_TRANSCRIPT_ROWS, client)
        holder.set(terminal)
        terminalClientRef.set(client)
        terminalSessionRef.set(terminal)
        terminalSession = terminal
        val cwd = initialCwd?.trim().orEmpty()
        if (cwd.isNotEmpty()) {
            scope.launch {
                kotlinx.coroutines.delay(1000)
                if (terminalSessionRef.get() === terminal) {
                    terminal.writeText(
                        sshTerminalCdCommand(cwd, isWindowsRemote == true) + "\n",
                    )
                }
            }
        }
    }

    DisposableEffect(hostName) {
        onDispose {
            // 离开终端页就收键盘：前进导航与返回都会走到这里。
            hideTerminalKeyboard()
            finishTerminalSession()
            viewClient.terminalView = null
            runCatching { sessionRef.getAndSet(null)?.disconnect() }
            runCatching { jumpSessionRef.getAndSet(null)?.disconnect() }
        }
    }

    // 建连入口：首次进入时调用；用户在指纹弹窗上点信任后，带上待确认的密钥再调一次，
    // 先把密钥写入 known_hosts 再重连。
    suspend fun connect(trust: PendingTerminalHostKey? = null) {
        withContext(Dispatchers.IO) {
            connectError = null
            connected = false
            terminalFinished = false
            shellRejected = false
            nonInteractiveOutput = null
            finishTerminalSession()
            runCatching { sessionRef.getAndSet(null)?.disconnect() }
            runCatching { jumpSessionRef.getAndSet(null)?.disconnect() }
            val host = when (val loaded = loadTerminalHost(hostRepo, hostName)) {
                is TerminalHostLoad.Ready -> loaded.host
                TerminalHostLoad.NotFound -> {
                    AppLog.w("SshTerm", "connect: host not found $hostName")
                    connectError = appContext.getString(R.string.ssh_terminal_host_not_found, hostName)
                    return@withContext
                }
                is TerminalHostLoad.Undecryptable -> {
                    AppLog.w("SshTerm", "connect: credential undecryptable for ${loaded.hostName} (${loaded.field})")
                    connectError = appContext.getString(R.string.ssh_terminal_credential_undecryptable, loaded.hostName)
                    return@withContext
                }
            }
            hostTitle = host.displayTitle()
            if (trust != null) {
                try {
                    // 待确认的密钥可能属于目标主机，也可能属于跳板机：按记录里的主机名写，
                    // 不能一律写目标主机（跳板密钥会错写到目标名下）。
                    trustHostKey(appContext, trust.host, trust.actual)
                } catch (e: IOException) {
                    connectError = appContext.getString(R.string.ssh_terminal_connect_failed, e.message)
                    AppLog.w("SshTerm", "trust host key failed: ${e.message}")
                    return@withContext
                }
            }
            val authResolution = resolveHostAuthDetailed(host, vaultRepo, appContext)
            val auth = (authResolution as? HostAuthResolution.Ready)?.auth
            AppLog.w(
                "SshTerm",
                "connect: $hostName → " + ((authResolution as? HostAuthResolution.Unusable)?.reason ?: "credential ok"),
            )
            if (auth == null) {
                connectError = appContext.getString(R.string.ssh_terminal_no_credential, credentialRefDisplayName(host))
                return@withContext
            }
            var hostKeyRepo: VerifyingHostKeyRepository? = null
            // 跳板机自己的主机密钥仓库与待确认信息：跳板未知/变更的密钥也走指纹确认弹窗，
            // 与目标主机同一套流程（PendingTerminalHostKey 的 host 按跳板主机名记）。
            var jumpHostKeyRepo: VerifyingHostKeyRepository? = null
            var jumpPendingHost: String? = null
            var jumpPendingAddress: String? = null
            var lastError: JSchException? = null
            var lastDialAddress = "${host.host}:${host.port}"
            var connectedAddress = "${host.host}:${host.port}"
            // 拨号候选：主地址在先，备用地址按序跟后。多个候选时每地址只试一次
            // （失败就换下一条路，不在同一地址上烧两轮）；只有一个地址时保留旧的
            // “失败睡 800ms 再试一次”。
            // 自选地址单独连接：只拨选中的那一个，不自动切其它地址；地址已不在
            // 配置内（被编辑删掉）时显式报错，不静默回落主地址。
            val dialTargets = me.rerere.workspace.ssh.selectDialTargets(
                host.host, host.port, host.fallbackAddresses(), dialAddress,
            ) ?: run {
                connectError = appContext.getString(
                    R.string.ssh_terminal_dial_address_not_configured, dialAddress.orEmpty(),
                )
                return@withContext
            }
            val attemptsPerAddress = if (dialTargets.size > 1) 1 else 2
            dialLoop@ for ((targetHost, targetPort) in dialTargets) {
                val dialAddress = me.rerere.workspace.ssh.SshFallbackAddress(targetHost, targetPort).displayAddress(host.port)
                lastDialAddress = dialAddress
                for (attempt in 0 until attemptsPerAddress) {
                    try {
                        val jsch = newJSch(appContext)
                        val repo = VerifyingHostKeyRepository(jsch.hostKeyRepository, logicalPort = host.port)
                        hostKeyRepo = repo
                        jsch.hostKeyRepository = repo
                        // 跳板（jumpHost 存已保存主机名）：用独立 JSch 连跳板，避免与目标身份互相覆盖；
                        // 目标 session 走跳板 direct-tcpip，按原始 host:port 寻址（不做隧道解析）。
                        val jumpSession = host.jumpHost?.trim()?.takeIf { it.isNotEmpty() }?.let { jh ->
                            // 跳板机就是自己时不建连：工具侧同款拒绝（saved host 'X' jumps to itself），
                            // 否则会经自己连自己，白白多一次握手。
                            if (jh == hostName) throw JSchException("saved host '$hostName' jumps to itself (jump_host = $jh)")
                            val jEntity = when (val loaded = loadTerminalHost(hostRepo, jh)) {
                                is TerminalHostLoad.Ready -> loaded.host
                                TerminalHostLoad.NotFound -> throw JSchException("Jump host '$jh' does not exist")
                                is TerminalHostLoad.Undecryptable -> {
                                    AppLog.w("SshTerm", "connect: credential undecryptable for jump host ${loaded.hostName} (${loaded.field})")
                                    connectError = appContext.getString(R.string.ssh_terminal_credential_undecryptable, loaded.hostName)
                                    return@withContext
                                }
                            }
                            val jAuth = when (val r = resolveHostAuthDetailed(jEntity, vaultRepo, appContext)) {
                                is HostAuthResolution.Ready -> r.auth
                                is HostAuthResolution.Unusable -> throw JSchException("Jump host '$jh': ${r.reason}")
                            }
                            val jumpJsch = newJSch(appContext)
                            val jumpRepo = VerifyingHostKeyRepository(jumpJsch.hostKeyRepository, logicalPort = jEntity.port)
                            jumpJsch.hostKeyRepository = jumpRepo
                            jumpHostKeyRepo = jumpRepo
                            jumpPendingHost = jEntity.host
                            jumpPendingAddress = "${jEntity.user}@${jEntity.host}:${jEntity.port}"
                            val (jhHost, jhPort) = if (!jAuth.proxyCommand.isNullOrBlank()) {
                                jEntity.host to jEntity.port
                            } else {
                                me.rerere.workspace.ssh.TunnelRouter.resolve(jEntity.host, jEntity.port)
                            }
                            val js = jumpJsch.getSession(jEntity.user, jhHost, jhPort)
                            js.setHostKeyAlias(jEntity.host)
                            js.setConfig("StrictHostKeyChecking", "yes")
                            js.setConfig("ServerAliveInterval", "30")
                            // 跳板会话失联也要有明确放弃上限，与目标会话同口径（30 秒 × 3 次）。
                            js.setConfig("ServerAliveCountMax", "3")
                            applyTerminalSshOptions(js, jEntity.sshOptions)
                            jAuth.password?.let { js.setPassword(it) }
                            installSshIdentity(jumpJsch, jAuth)
                            // 跳板机自身配了代理命令时（如经 cloudflared）：与工具侧 openSshSession
                            // 同口径安装代理，否则跳板连接按直连拨号必然失败。
                            if (!jAuth.proxyCommand.isNullOrBlank()) {
                                js.setProxy(buildSshProxy(jAuth.proxyCommand, jEntity.host, jEntity.port))
                            }
                            js.connect(10_000)
                            jumpSessionRef.set(js)
                            js
                        }
                        // 代理命令自己负责寻址：配了 proxyCommand 时不走隧道解析。
                        val proxyCommand = auth.proxyCommand
                        val (dialHost, dialPort) = if (jumpSession != null || !proxyCommand.isNullOrBlank()) {
                            targetHost to targetPort
                        } else {
                            me.rerere.workspace.ssh.TunnelRouter.resolve(targetHost, targetPort)
                        }
                        val session = jsch.getSession(host.user, dialHost, dialPort)
                        if (jumpSession != null) {
                            session.setProxy(JumpHostProxy(jumpSession, 30_000L))
                        }
                        // 拨号地址可能是隧道分配的本地地址，主机密钥仍按用户填的主机名比对，
                        // 否则同一主机的密钥变更会被当成新主机放过。
                        session.setHostKeyAlias(host.host)
                        // 严格校验：只认 known_hosts 里已信任的密钥；未知 / 变更的密钥
                        // 由 VerifyingHostKeyRepository 记下并走指纹确认弹窗，绝不静默信任。
                        session.setConfig("StrictHostKeyChecking", "yes")
                        session.setConfig("ServerAliveInterval", "30")
                        session.setConfig("ServerAliveCountMax", "3")
                        session.setConfig("PreferredAuthentications", preferredAuthentications(auth))
                        applyTerminalSshOptions(session, host.sshOptions)
                        auth.password?.let { session.setPassword(it) }
                        // 证书 / 私钥 / 口令统一走 installSshIdentity：证书先校验（过期、未生效、
                        // 缺私钥都在这里失败），无凭证时不加载任何身份（none 认证）。
                        installSshIdentity(jsch, auth)
                        if (!proxyCommand.isNullOrBlank()) {
                            if (jumpSession != null) {
                                // 跳板与代理命令同时配时跳板优先，代理被忽略（两者都是传输层，
                                // 一个会话只能用一个）：记一条警告，不静默（工具侧同口径）。
                                AppLog.w("SshTerm", "proxy command ignored for ${host.host}: jump host takes precedence")
                            } else {
                                session.setProxy(buildSshProxy(proxyCommand, targetHost, targetPort))
                            }
                        }
                        session.connect(10000)
                        sessionRef.set(session)
                        connected = true
                        // 记下真正拨通的地址：换到备用地址时，终端标题栏不能还显示主地址。
                        connectedAddress = dialAddress
                        // 平台判定：主机显式设置 > 服务端 banner（建连时获取）> 全局默认；决定快捷命令栏用哪套。
                        isWindowsRemote = when (SshPlatform.fromPreference(host.platform)) {
                            SshPlatform.WINDOWS -> true
                            SshPlatform.LINUX -> false
                            else -> RemotePlatform.isWindowsServer(session.serverVersion)
                                ?: when (settingsStore.settingsFlow.value.defaultSshPlatform) {
                                    SshPlatform.WINDOWS -> true
                                    SshPlatform.LINUX -> false
                                    else -> null
                                }
                        }
                        connectError = null
                        AppLog.i("SshTerm", "connected ${host.user}@$dialAddress")
                        lastError = null
                        // 成功即代表该地址连通，记绿（列表状态点用）。
                        runCatching { hostRepo.recordConnectionResult(hostName, ok = true, address = dialAddress) }
                        // 平台自动探测：主机平台为 AUTO 时连接后跑一次只读探针
                        // （uname / 系统标识，缓存优先），结论回写主机平台字段，
                        // 之后快捷命令与 NodeCheck 按平台选套；手动选过的平台不探、
                        // 不覆盖。探针模式 OFF 时跳过，只用 banner 判定。
                        if (SshPlatform.fromPreference(host.platform) == SshPlatform.AUTO &&
                            settingsStore.settingsFlow.value.sshHostProbe != SshHostProbeMode.OFF
                        ) {
                            val probeSession = session
                            val probeHost = host
                            scope.launch(Dispatchers.IO) {
                                // A session that drops after connect makes the
                                // probe exec throw; keep the banner result
                                // instead of crashing the terminal page.
                                val probe = runCatching {
                                    probeHostPlatform(appContext, probeSession, probeHost)
                                }.onFailure { e ->
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    AppLog.w("SshTerm", "platform probe threw: ${e.message}")
                                }.getOrNull()
                                if (probe != null) {
                                    hostRepo.recordDetectedPlatform(hostName, probe)
                                    withContext(Dispatchers.Main) {
                                        if (platformOverride == null) isWindowsRemote = probe
                                    }
                                }
                            }
                        }
                        break@dialLoop
                    } catch (e: JSchException) {
                        lastError = e
                        AppLog.w("SshTerm", "connect attempt ${attempt + 1} failed: ${e.message}")
                        // 本轮失败：断开本轮建的跳板会话。下一轮会重建跳板并覆盖引用，
                        // 不先断开则上一轮已连上的跳板会话被 orphan、永不关闭。
                        runCatching { jumpSessionRef.getAndSet(null)?.disconnect() }
                        // Authentication failures are deterministic; only retry transient network failures once.
                        // 认证失败与主机密钥待确认都是目标本身的问题，换地址也没用，直接退出拨号循环。
                        if (isAuthFailure(e.message)) break@dialLoop
                        // 未知 / 变更的主机密钥走确认弹窗，重试不会改变结果，直接退出循环。
                        // 目标与跳板各记各的仓库，任一有记录即退出（跳板密钥失败时目标仓库还是空的）。
                        val keyPending = hostKeyRepo?.unknownKey != null || hostKeyRepo?.changedKey != null ||
                            jumpHostKeyRepo?.unknownKey != null || jumpHostKeyRepo?.changedKey != null
                        if (keyPending) break@dialLoop
                        if (attempt == 0 && attemptsPerAddress > 1) {
                            runCatching { Thread.sleep(800) }
                        }
                    }
                }
            }
            if (!connected) {
                // 跳板密钥优先：失败发生在跳板建连时，目标仓库里还没有记录；反之用目标的。
                val jumpKeyPending = jumpHostKeyRepo?.unknownKey != null || jumpHostKeyRepo?.changedKey != null
                val unknown = if (jumpKeyPending) jumpHostKeyRepo?.unknownKey else hostKeyRepo?.unknownKey
                val changed = if (jumpKeyPending) jumpHostKeyRepo?.changedKey else hostKeyRepo?.changedKey
                val pendingHost = if (jumpKeyPending) jumpPendingHost ?: host.host else host.host
                val pendingAddress = if (jumpKeyPending) {
                    jumpPendingAddress ?: "${host.user}@${host.host}:${host.port}"
                } else {
                    "${host.user}@${host.host}:${host.port}"
                }
                when {
                    unknown != null -> {
                        pendingHostKey = PendingTerminalHostKey(pendingHost, pendingAddress, unknown, null)
                        AppLog.w("SshTerm", "connect: unknown host key ${unknown.type} ${unknown.fingerprint}")
                    }
                    changed != null -> {
                        pendingHostKey = PendingTerminalHostKey(pendingHost, pendingAddress, changed.second, changed.first)
                        AppLog.w("SshTerm", "connect: host key changed for $pendingHost")
                    }
                    lastError != null -> {
                        connectError = appContext.getString(R.string.ssh_terminal_connect_failed, lastError.message)
                        AppLog.w("SshTerm", "connect failed: ${lastError.message}")
                        // 连接类失败记红（最后试的地址）；认证失败不记（不是连通性问题）。
                        // 主机密钥待确认已在上面两个分支处理，不会走到这里。
                        if (!isAuthFailure(lastError.message)) {
                            runCatching { hostRepo.recordConnectionResult(hostName, ok = false, address = lastDialAddress) }
                        }
                    }
                }
                return@withContext
            }
            // 连接已建立，在主线程建终端会话（终端模拟器只在主线程接管视图）；
            // 离开页面后连接已被清掉时不再建，避免建好的会话无处挂载。
            // 建会话本身不做网络操作（打开 shell 通道在终端的会话线程里进行，
            // 失败时由终端的结束回调走「已退出」浮层），这里不需要再包一层捕获。
            val liveSession = sessionRef.get()
            if (liveSession != null && liveSession.isConnected) {
                withContext(Dispatchers.Main) {
                    if (sessionRef.get() === liveSession) {
                        createTerminalSession(liveSession, "${host.user}@$connectedAddress")
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        sshKeyEntries =
            runCatching { vaultRepo.getAll() }.getOrDefault(emptyList())
                .filter { it.publicKey.trim().let { pk -> listOf("ssh-", "ecdsa-", "sk-").any(pk::startsWith) } }
    }

    LaunchedEffect(hostName, connectNonce) {
        connect()
    }

    fun reconnect() {
        connectError = null
        connected = false
        connectNonce++
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.micro)) {
                        Text(
                            text = "SSH · $hostTitle",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            shape = CircleShape,
                            color =
                                when {
                                    connectError != null -> MaterialTheme.colorScheme.errorContainer
                                    connected -> MaterialTheme.colorScheme.primaryContainer
                                    else -> MaterialTheme.colorScheme.secondaryContainer
                                },
                            contentColor =
                                when {
                                    connectError != null -> MaterialTheme.colorScheme.onErrorContainer
                                    connected -> MaterialTheme.colorScheme.onPrimaryContainer
                                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                                },
                        ) {
                            Text(
                                text =
                                    when {
                                        connectError != null -> stringResource(R.string.ssh_terminal_status_failed)
                                        connected -> stringResource(R.string.ssh_terminal_status_connected)
                                        terminalFinished -> stringResource(R.string.ssh_terminal_exited)
                                        else -> stringResource(R.string.ssh_terminal_status_connecting)
                                    },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                },
                navigationIcon = { BackButton(onBack = onBack) },
                actions = {
                    if (connected) {
                        IconButton(onClick = { showDeploySheet = true }) {
                            Icon(
                                imageVector = HugeIcons.Key01,
                                contentDescription = stringResource(R.string.setting_ssh_deploy_button),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier =
                                    Modifier
                                        .clickable(enabled = effectiveTextSizeSp > 7) {
                                            adjustTerminalTextSize(-2)
                                        }
                                        // 字号钮横向内边距 10dp→6dp：给标题多留 16dp；
                                        // 与工作区终端的字号钮同尺寸。
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "A-",
                                    style = MaterialTheme.typography.labelLarge,
                                    color =
                                        if (effectiveTextSizeSp > 7) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                        },
                                )
                            }
                            Box(
                                modifier =
                                    Modifier
                                        .width(1.dp)
                                        .height(14.dp)
                                        .background(MaterialTheme.colorScheme.outlineVariant),
                            )
                            Box(
                                modifier =
                                    Modifier
                                        .clickable(enabled = effectiveTextSizeSp < 24) {
                                            adjustTerminalTextSize(2)
                                        }
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "A+",
                                    style = MaterialTheme.typography.labelLarge,
                                    color =
                                        if (effectiveTextSizeSp < 24) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                        },
                                )
                            }
                        }
                    }
                    // 查找输出开关：只在有会话时可用（已退出时会话已清掉，无内容可查）。
                    val searchHint = stringResource(R.string.workspace_terminal_search_hint)
                    IconButton(
                        onClick = { searchVisible = !searchVisible },
                        enabled = terminalSession != null,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Search01,
                            contentDescription = searchHint,
                            tint = if (searchVisible) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                        )
                    }
                    if (connected) {
                        IconButton(
                            onClick = {
                                finishTerminalSession()
                                runCatching { sessionRef.getAndSet(null)?.disconnect() }
                                runCatching { jumpSessionRef.getAndSet(null)?.disconnect() }
                                connected = false
                                terminalFinished = true
                            },
                        ) {
                            Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.ssh_terminal_disconnect))
                        }
                    }
                },
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    // 键盘高度作用在整列：一次到位，终端 rows 只变一次、不抖。
                    // 不要在此层加 background —— 会把下方快捷命令栏一起涂黑，深色按钮文字不可读。
                    .windowInsetsPadding(WindowInsets.imeAnimationTarget)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.inline),
        ) {
            if (shellRejected) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                    ) {
                        SettingTextField(
                            value = execCommandInput,
                            onValueChange = { execCommandInput = it },
                            placeholder = { Text(stringResource(R.string.ssh_terminal_exec_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                        ) {
                            OutlinedButton(
                                enabled = !nonInteractiveRunning && sessionRef.get()?.isConnected == true,
                                onClick = {
                                    val session = sessionRef.get() ?: return@OutlinedButton
                                    val cmd = execCommandInput
                                    nonInteractiveRunning = true
                                    scope.launch {
                                        try {
                                            nonInteractiveOutput = withContext(Dispatchers.IO) {
                                                runSshNonInteractiveExec(appContext, session, cmd)
                                            }
                                        } finally {
                                            nonInteractiveRunning = false
                                        }
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.ssh_terminal_exec_run))
                            }
                            OutlinedButton(
                                enabled = !nonInteractiveRunning && sessionRef.get()?.isConnected == true,
                                onClick = {
                                    val session = sessionRef.get() ?: return@OutlinedButton
                                    nonInteractiveRunning = true
                                    scope.launch {
                                        try {
                                            nonInteractiveOutput = withContext(Dispatchers.IO) {
                                                runSshSftpList(appContext, session)
                                            }
                                        } finally {
                                            nonInteractiveRunning = false
                                        }
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.ssh_terminal_sftp_list))
                            }
                        }
                        nonInteractiveOutput?.let { out ->
                            Text(
                                text = out,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                }
            }

            connectError?.let { err ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(
                            onClick = { reconnect() },
                        ) {
                            Text(stringResource(R.string.ssh_terminal_retry))
                        }
                    }
                }
            }

            // 查找栏：输入即搜，上下翻在匹配间跳转（循环），关掉即清空（与工作区终端同口径）。
            if (searchVisible && terminalSession != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { newQuery ->
                            searchQuery = newQuery
                            refreshSearchMatches()
                        },
                        placeholder = { Text(stringResource(R.string.workspace_terminal_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    if (searchQuery.isNotBlank()) {
                        Text(
                            text = if (searchMatches.isEmpty()) {
                                "0/0"
                            } else {
                                "${searchIndex + 1}/${searchMatches.size}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = { stepSearchMatch(-1) },
                        enabled = searchMatches.isNotEmpty(),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowUp01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { stepSearchMatch(1) },
                        enabled = searchMatches.isNotEmpty(),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowDown01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            searchVisible = false
                            searchQuery = ""
                            searchMatches = emptyList()
                        },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                shape = RoundedCornerShape(20.dp),
                color = Color.Black,
            ) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(14.dp),
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { viewContext ->
                            TerminalView(viewContext, null).apply {
                                isFocusable = true
                                isFocusableInTouchMode = true
                                setTextSize(terminalTextSizePx)
                                setTypeface(terminalTypeface)
                                setTerminalViewClient(viewClient)
                                terminalSession?.let { attachSession(it) }
                                terminalClientRef.get()?.terminalView = this
                                viewClient.terminalView = this
                                if (terminalSession != null) {
                                    post { viewClient.focusAndShowKeyboard() }
                                }
                            }
                        },
                        update = { terminalView ->
                            terminalClientRef.get()?.terminalView = terminalView
                            viewClient.terminalView = terminalView
                            val session = terminalSession
                            if (session != null && terminalView.currentSession !== session) {
                                terminalView.setTypeface(terminalTypeface)
                                terminalView.setTerminalViewClient(viewClient)
                                terminalView.attachSession(session)
                                terminalView.onScreenUpdated()
                                terminalView.post { viewClient.focusAndShowKeyboard() }
                            }
                            if (lastAppliedTextSizePx != terminalTextSizePx) {
                                terminalView.setTextSize(terminalTextSizePx)
                                lastAppliedTextSizePx = terminalTextSizePx
                                terminalView.onScreenUpdated()
                            }
                        },
                    )
                    if (terminalSession == null && connectError == null && !terminalFinished) {
                        Text(
                            text = stringResource(R.string.ssh_terminal_status_connecting),
                            style = MaterialTheme.typography.bodyLarge,
                            color = Color.White.copy(alpha = 0.7f),
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                    if (terminalFinished) {
                        SshTerminalExitRow(onReopen = { reconnect() })
                    }
                }
            }

            val terminalLive = terminalSession != null && !terminalFinished
            if (terminalLive) {
                // 平台行常驻：自动探测/banner 判定后仍可手动覆盖（覆盖只影响本页
                // 快捷命令与 NodeCheck 选套，不改主机设置）；未判定时文案明说。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            if (isWindowsEffective == null) {
                                R.string.ssh_terminal_platform_unknown
                            } else {
                                R.string.ssh_terminal_platform_label
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = isWindowsEffective == false,
                        onClick = { platformOverride = false },
                        label = { Text(stringResource(R.string.setting_ssh_platform_linux)) },
                    )
                    FilterChip(
                        selected = isWindowsEffective == true,
                        onClick = { platformOverride = true },
                        label = { Text(stringResource(R.string.setting_ssh_platform_windows)) },
                    )
                }
                // 快捷命令现在是往终端里发文本（带回车），不再按条执行：交互问答
                // 与全屏程序都能继续用。预设与工作区终端共用同一份。
                val quickCommands = defaultTerminalQuickCommands(isWindowsEffective)
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                ) {
                    // NodeCheck 按平台选内嵌脚本：Windows 跑 ps1，Linux/未判定跑 sh，
                    // 两边都显示 chip，不再对 Windows 主机隐藏。脚本经 SFTP 静默
                    // 传到主机缓存（同版本已测过的主机直接命中、不重复传输），
                    // 终端里只发一条短运行命令，不再整段 base64 刷屏；Windows
                    // 整段命令远超 cmd 长度上限、会卡在输入行里，必须走这条路。
                    AssistChip(
                        enabled = nodeCheckPercent == null,
                        onClick = {
                            val isWindows = isWindowsEffective
                            val scriptBytes = runCatching {
                                appContext.assets.open(nodeCheckAssetForPlatform(isWindows))
                                    .use { it.readBytes() }
                            }.getOrNull()
                            if (scriptBytes == null) {
                                Toast.makeText(
                                    appContext,
                                    R.string.terminal_quick_command_nodecheck_failed,
                                    Toast.LENGTH_SHORT,
                                ).show()
                                return@AssistChip
                            }
                            val sshSession = sessionRef.get()
                            // 记住点击时的终端会话：传输期间终端可能退出或被重开
                            // 替换，传完先核对仍是同一个活会话再发运行命令，
                            // 否则明示终端已关闭、历史不记 sent，不静默无反馈。
                            val terminalAtClick = terminalSession
                            nodeCheckPercent = 0
                            scope.launch {
                                var historyResult = "transfer_failed"
                                fun terminalStillLive(): Boolean =
                                    terminalAtClick != null &&
                                        terminalSession === terminalAtClick &&
                                        !terminalFinished
                                try {
                                    val deployed = withContext(Dispatchers.IO) {
                                        val session = sshSession
                                            ?: throw IOException("SSH session is not connected")
                                        deployNodeCheckScript(session, scriptBytes, isWindows) { sent, total ->
                                            val percent = nodeCheckTransferPercent(sent, total)
                                            scope.launch(Dispatchers.Main) {
                                                if (nodeCheckPercent != null) {
                                                    nodeCheckPercent = percent
                                                }
                                            }
                                        }
                                    }
                                    if (!terminalStillLive()) {
                                        historyResult = "terminal_closed"
                                        Toast.makeText(
                                            appContext,
                                            R.string.terminal_quick_command_nodecheck_terminal_closed,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else {
                                        historyResult =
                                            if (deployed.fromCache) "sent_cached" else "sent"
                                        if (deployed.fromCache) {
                                            Toast.makeText(
                                                appContext,
                                                R.string.terminal_quick_command_nodecheck_cached,
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                        terminalAtClick?.writeText(
                                            nodeCheckRunCommand(deployed.remotePath, isWindows) + "\n",
                                        )
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: IOException) {
                                    AppLog.w("SshTerm", "nodecheck deploy failed: ${e.message}")
                                    if (isWindows == true) {
                                        // Windows 没有可用的终端直传兜底（命令超长会卡住），
                                        // 失败就明示原因，不把整段脚本塞进终端。
                                        historyResult = "transfer_failed"
                                        Toast.makeText(
                                            appContext,
                                            appContext.getString(
                                                R.string.terminal_quick_command_nodecheck_transfer_failed,
                                                e.message ?: e.javaClass.simpleName,
                                            ),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else if (!terminalStillLive()) {
                                        historyResult = "terminal_closed"
                                        Toast.makeText(
                                            appContext,
                                            R.string.terminal_quick_command_nodecheck_terminal_closed,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else {
                                        // Linux 兜底走旧的终端直传：能跑，但会刷屏，先说清。
                                        historyResult = "sent_fallback"
                                        Toast.makeText(
                                            appContext,
                                            R.string.terminal_quick_command_nodecheck_transfer_fallback,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        terminalAtClick?.writeText(
                                            nodeCheckShellCommand(scriptBytes) + "\n",
                                        )
                                    }
                                } finally {
                                    nodeCheckPercent = null
                                    me.rerere.rikkahub.data.files.QuickCommandHistoryStore(
                                        java.io.File(appContext.filesDir, "quick-scripts"),
                                    ).append(
                                        me.rerere.rikkahub.data.files.QuickCommandHistoryEntry(
                                            host = hostName,
                                            label = me.rerere.rikkahub.ui.pages.extensions.workspace.NODECHECK_LABEL,
                                            scriptId = "builtin-nodecheck",
                                            time = System.currentTimeMillis(),
                                            result = historyResult,
                                        ),
                                    )
                                }
                            }
                        },
                        label = {
                            Text(
                                text = nodeCheckPercent?.let { percent ->
                                    stringResource(
                                        R.string.terminal_quick_command_nodecheck_transferring,
                                        percent,
                                    )
                                } ?: stringResource(R.string.terminal_quick_command_nodecheck),
                                fontFamily = JetbrainsMono,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                    quickCommands.forEach { preset ->
                        AssistChip(
                            onClick = {
                                val resolved = resolveQuickCommandText(
                                    preset.command,
                                    java.io.File(appContext.filesDir, "quick-scripts"),
                                )
                                val liveSession =
                                    terminalSession?.takeIf { !terminalFinished }
                                me.rerere.rikkahub.data.files.QuickCommandHistoryStore(
                                    java.io.File(appContext.filesDir, "quick-scripts"),
                                ).append(
                                    me.rerere.rikkahub.data.files.QuickCommandHistoryEntry(
                                        host = hostName,
                                        label = preset.label,
                                        scriptId = quickScriptId(preset.command),
                                        time = System.currentTimeMillis(),
                                        result = when {
                                            resolved == null -> "load_failed"
                                            liveSession == null -> "terminal_closed"
                                            else -> "sent"
                                        },
                                    ),
                                )
                                if (resolved != null && liveSession != null) {
                                    liveSession.writeText(resolved + "\n")
                                } else if (resolved != null) {
                                    Toast.makeText(
                                        appContext,
                                        R.string.terminal_quick_command_nodecheck_terminal_closed,
                                        Toast.LENGTH_LONG,
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        appContext,
                                        R.string.terminal_quick_command_nodecheck_failed,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                            label = {
                                Text(
                                    text = preset.label,
                                    fontFamily = JetbrainsMono,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }
                // NodeCheck 传输进度：SFTP 静默传输期间显示百分比，传完自动消失；
                // 命中主机缓存时几乎瞬间完成，只闪一下并有缓存提示。
                nodeCheckPercent?.let { percent ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = stringResource(
                                R.string.terminal_quick_command_nodecheck_transferring,
                                percent,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TerminalExtraKeysBar(
                    controlDown = controlDown,
                    altDown = altDown,
                    shiftDown = shiftDown,
                    onControlToggle = { controlDown = !controlDown },
                    onAltToggle = { altDown = !altDown },
                    onShiftToggle = { shiftDown = !shiftDown },
                    onSendText = { terminalSession?.writeText(it) },
                    customKeys = LocalSettings.current.terminalCustomKeys,
                    onManageCustomKeys = {
                        hideTerminalKeyboard()
                        navController.navigate(Screen.TerminalCustomKeys)
                    },
                )
            }
        }
    }

    if (showDeploySheet) {
        // 只走「已连接的终端」这条路：命令写进当前 shell，写入结果由终端直接回显
        VaultCredentialPickerDialog(
            entries = sshKeyEntries,
            onPick = { entry ->
                showDeploySheet = false
                val pub = entry.publicKey.trim()
                if (pub.isNotEmpty()) {
                    terminalSession?.writeText(deployCommandFor(pub, isWindowsEffective == true) + "\n")
                }
            },
            // 直接粘贴公钥：与凭证库路径同一机制（命令写进当前 shell 直接执行）；
            // 公钥已在对话框里校验过，这里不再重复校验。
            onPickCustomPublicKey = { pub ->
                showDeploySheet = false
                terminalSession?.writeText(deployCommandFor(pub, isWindowsEffective == true) + "\n")
            },
            onDismiss = { showDeploySheet = false },
            initialTypeFilter = "ssh-key",
            titleRes = R.string.setting_ssh_pick_deploy_public_key,
        )
    }

    pendingHostKey?.let { pending ->
        HostKeyConfirmDialog(
            address = pending.address,
            actual = pending.actual,
            expected = pending.expected,
            onConfirm = {
                pendingHostKey = null
                connectError = null
                scope.launch { connect(trust = pending) }
            },
            onDismiss = {
                pendingHostKey = null
                connectError = appContext.getString(R.string.workspace_ssh_host_key_missing)
                AppLog.w("SshTerm", "connect: host key not trusted for ${pending.host}")
            },
        )
    }
}


/** 等待用户确认的主机密钥：[expected] 为 null 表示首次连接，否则是已信任密钥被替换 */
private data class PendingTerminalHostKey(
    val host: String,
    val address: String,
    val actual: SshHostKey,
    val expected: SshHostKey?,
)

/**
 * 把用户确认过的主机密钥写入持久化 known_hosts：同主机同算法的旧记录替换掉，
 * 其他算法的信任记录保留；先写临时文件再原子替换，避免写一半损坏信任库。
 */
private fun trustHostKey(context: Context, host: String, key: SshHostKey) {
    val knownHosts = knownHostsFile(context)
    val parent = knownHosts.parentFile ?: throw IOException("known_hosts has no parent directory")
    if (!parent.exists() && !parent.mkdirs()) {
        throw IOException("Could not create known_hosts directory ${parent.absolutePath}")
    }
    val kept = if (knownHosts.exists()) {
        knownHosts.readLines(Charsets.UTF_8).filter { line ->
            // known_hosts(5)：[@标记 …] 主机列表 算法 Base64密钥
            val tokens = line.trim().split(Regex("\\s+")).dropWhile { it.startsWith("@") }
            val hosts = tokens.getOrNull(0).orEmpty().split(",")
            val type = tokens.getOrNull(1).orEmpty()
            !(host in hosts && type == key.type)
        }
    } else {
        emptyList()
    }
    val temp = File(parent, "${knownHosts.name}.tmp-${System.nanoTime()}")
    try {
        temp.bufferedWriter(Charsets.UTF_8).use { writer ->
            kept.forEach { writer.appendLine(it) }
            writer.appendLine("$host ${key.type} ${key.key}")
        }
        replaceFilePreservingTarget(temp, knownHosts)
    } finally {
        if (temp.exists()) runCatching { temp.delete() }
    }
}

/**
 * 连接后平台探针：先读探针缓存，未命中再在已连接会话上跑只读探针脚本
 * （POSIX 先 uname，拿不到信号再试 Windows 系统标识），结论写回探针缓存与
 * 平台缓存。失败写否定缓存（24h 内不再自动重探）并返回 null，调用方保留
 * banner 判定，不静默改平台。
 */
private suspend fun probeHostPlatform(
    context: Context,
    session: Session,
    host: SshHostEntity,
): Boolean? {
    val store = SshHostProbeStore(context)
    runCatching { store.get(host.host, host.port, host.user) }.getOrNull()?.let {
        return it.isWindows
    }
    if (runCatching { store.isNegativeCached(host.host, host.port, host.user) }.getOrDefault(false)) {
        return null
    }
    val probe = SshHostProbe.runProbe(
        exec = { command, timeoutMs -> runSshProbeExec(session, command, timeoutMs) },
        platform = "AUTO",
        execWrapsWindows = false,
    )
    if (probe == null) {
        runCatching { store.putFailure(host.host, host.port, host.user) }
        AppLog.w("SshTerm", "platform probe failed for ${host.host}, keeping banner result")
        return null
    }
    runCatching {
        store.put(host.host, host.port, probe, host.user)
        RemotePlatformStore(context).put(host.host, host.port, probe.isWindows)
    }
    AppLog.i("SshTerm", "platform probe ${host.host}: ${probe.platform}")
    return probe.isWindows
}

/** 探针专用 exec：有界输出 + 超时断通道，退出码原样返回供探针解析判定。 */
private fun runSshProbeExec(session: Session, command: String, timeoutMs: Long): WorkspaceCommandResult {
    val channel = session.openChannel("exec") as ChannelExec
    channel.setCommand(command)
    val stdout = BoundedOutputStream(32 * 1024)
    val stderr = BoundedOutputStream(16 * 1024)
    channel.outputStream = stdout
    channel.setErrStream(stderr)
    channel.connect(10_000)
    try {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!channel.isClosed && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L)
        }
        val timedOut = !channel.isClosed
        return WorkspaceCommandResult(
            exitCode = if (timedOut) -1 else channel.exitStatus,
            stdout = stdout.snapshot(),
            stderr = stderr.snapshot(),
            timedOut = timedOut,
        )
    } finally {
        runCatching { channel.disconnect() }
    }
}

private fun runSshNonInteractiveExec(
    context: Context,
    session: Session,
    command: String,
): String = runCatching {
    val channel = session.openChannel("exec") as ChannelExec
    channel.setCommand(command)
    val stdout = BoundedOutputStream(32 * 1024)
    val stderr = BoundedOutputStream(16 * 1024)
    channel.outputStream = stdout
    channel.setErrStream(stderr)
    channel.connect(10_000)
    try {
        val deadline = System.currentTimeMillis() + 15_000L
        while (!channel.isClosed && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L)
        }
        val outText = stdout.snapshot().trim()
        val errText = stderr.snapshot().trim()
        val combined = listOfNotNull(
            outText.takeIf { it.isNotEmpty() },
            errText.takeIf { it.isNotEmpty() }?.let { "[stderr]\n$it" },
        ).joinToString("\n")
        combined.ifEmpty { context.resources.getString(R.string.ssh_terminal_exec_empty_output, channel.exitStatus) }
    } finally {
        runCatching { channel.disconnect() }
    }
}.getOrElse { e -> context.resources.getString(R.string.ssh_terminal_exec_failed, e.message ?: e::class.java.simpleName) }

private fun runSshSftpList(context: Context, session: Session): String = runCatching {
    val channel = session.openChannel("sftp") as ChannelSftp
    channel.connect(10_000)
    try {
        val entries = channel.ls(".")
            .filter { it.filename != "." && it.filename != ".." }
            .sortedWith(compareBy<ChannelSftp.LsEntry> { !it.attrs.isDir }.thenBy { it.filename.lowercase() })
        if (entries.isEmpty()) context.resources.getString(R.string.ssh_terminal_sftp_empty_directory)
        else entries.take(80).joinToString("\n") { entry ->
            if (entry.attrs.isDir) "${entry.filename}/" else "${entry.filename} (${entry.attrs.size} B)"
        }
    } finally {
        runCatching { channel.disconnect() }
    }
}.getOrElse { e -> context.resources.getString(R.string.ssh_terminal_sftp_failed, e.message ?: e::class.java.simpleName) }

/** Apply saved-host ssh_options to a terminal session, same rules as tool sessions. */
private fun applyTerminalSshOptions(
    session: com.jcraft.jsch.Session,
    extraOptions: String?,
) {
    extraOptions?.lineSequence()?.forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
        val sp = trimmed.indexOf(' ')
        if (sp <= 0) return@forEach
        val key = trimmed.substring(0, sp)
        if (me.rerere.rikkahub.data.ai.tools.local.isProtectedSshOption(key)) return@forEach
        session.setConfig(key, trimmed.substring(sp + 1).trim())
    }
    me.rerere.rikkahub.data.ai.tools.local.sshOptionInt(extraOptions, "ServerAliveInterval")
        ?.let { session.serverAliveInterval = it * 1000 }
    me.rerere.rikkahub.data.ai.tools.local.sshOptionInt(extraOptions, "ServerAliveCountMax")
        ?.let { session.serverAliveCountMax = it }
}

/** Initial-directory command for a terminal opened from another page. */
internal fun sshTerminalCdCommand(cwd: String, isWindows: Boolean): String =
    if (isWindows) {
        "Set-Location -LiteralPath '" + cwd.replace("'", "''") + "'"
    } else {
        "cd '" + cwd.replace("'", "'\\''") + "'"
    }
