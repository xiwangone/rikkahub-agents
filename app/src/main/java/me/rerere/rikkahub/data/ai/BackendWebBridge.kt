package me.rerere.rikkahub.data.ai

import android.content.Context
import me.rerere.rikkahub.R
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Logger as JSchLogger
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.local.installHostKeyVerification
import me.rerere.rikkahub.data.ai.tools.local.newJSch
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.LogRedactor
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.CredentialPurpose
import me.rerere.rikkahub.data.vault.isVaultReference
import me.rerere.rikkahub.data.vault.resolveLiteralOrReference
import me.rerere.rikkahub.data.vault.CredentialResolution
import me.rerere.rikkahub.data.vault.CredentialResolver
import me.rerere.rikkahub.service.WebServerService

/**
 * Backend Web 桥 — 把 RikkaHub Agents 手机端 Web 服务反向隧道到远端主机，供接入的后端服务访问。
 *
 * 原理：手机主动出站 SSH 到远端主机，建立反向隧道
 *   `ssh -R <remotePort>:localhost:<localPort> root@<remote-host>`，
 *   远端主机上的后端服务即可通过 `http://127.0.0.1:<remotePort>` 访问手机 Web API。
 *
 * 生命周期：
 * - [start]：启动 Web 服务 + 建立反向隧道（前台服务持有，防止被杀）
 * - [stop]：断开隧道 + 停止 Web 服务
 * - 状态通过 [state] 暴露（用于配置页展示）
 */
class BackendWebBridge(
    private val context: Context,
    private val vaultRepository: CredentialVaultRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var sshSession: Session? = null
    private val _state = MutableStateFlow(BridgeState())
    val state: StateFlow<BridgeState> = _state.asStateFlow()

    data class BridgeState(
        val webServerRunning: Boolean = false,
        val tunnelConnected: Boolean = false,
        val message: String = "",
    )

    /**
     * 启动 Web 桥：
     * 1. 启动手机 Web 服务（复用 WebServerService，端口取设置，默认 8080）
     * 2. 建立 SSH 反向隧道（JSch 保持连接）
     */
    /**
     * 私钥位 / 密码位本身也可以填 `$$引用`：解析出真值；不是引用则返回 null（走原有处理）。
     * 抽成独立函数是为了让 connectTunnel 主流程保持可读（detekt 圈复杂度）。
     */
    private suspend fun resolveBridgeSecret(raw: String, caller: String): String? =
        if (!isVaultReference(raw)) {
            null
        } else {
            resolveLiteralOrReference(raw, CredentialPurpose.WEB_BRIDGE, vaultRepository, caller = caller)
                ?.takeIf { it.isNotBlank() }
        }

    suspend fun start(
        ecsHost: String,
        ecsPort: Int = 22,
        ecsUser: String = "root",
        remoteTunnelPort: Int = 8080,
        localWebPort: Int = 8080,
        privateKeyPath: String = "",
        password: String = "",
        credentialRef: String = "",
    ): Boolean = withContext(Dispatchers.Default) {
        AppLog.d(TAG, "start: host=$ecsHost remote=$remoteTunnelPort local=$localWebPort key=${if (privateKeyPath.isNotBlank()) "path" else "none"}")
        // 1. 启动 Web 服务（前台服务，通知常驻）
        runCatching {
            val intent =
                android.content.Intent(context, WebServerService::class.java)
                    .setAction(WebServerService.ACTION_START)
                    .putExtra(WebServerService.EXTRA_PORT, localWebPort)
                    .putExtra(WebServerService.EXTRA_LOCALHOST_ONLY, true)
            context.startForegroundService(intent)
        }.onSuccess {
            _state.value = _state.value.copy(webServerRunning = true)
        }.onFailure { e ->
            AppLog.e(TAG, "Failed to start web server", e)
            _state.value = _state.value.copy(message = context.getString(R.string.web_bridge_start_failed, e.message))
        }

        // 2. 建立 SSH 反向隧道
        val ok = connectTunnel(
            ecsHost = ecsHost,
            ecsPort = ecsPort,
            ecsUser = ecsUser,
            remoteTunnelPort = remoteTunnelPort,
            localWebPort = localWebPort,
            privateKeyPath = privateKeyPath,
            password = password,
            credentialRef = credentialRef,
        )
        // 成功时清空上次失败的 message（避免「✅已连接 + 红字残留」矛盾显示）
        _state.value = _state.value.copy(tunnelConnected = ok, message = if (ok) "" else _state.value.message)
        AppLog.d(TAG, "start 完成: tunnelConnected=$ok")
        ok
    }

    /** 建立反向隧道：本地 Web 端口 → 远端的 remoteTunnelPort */
    // 隧道建立涉及多层错误分支，复杂度已达阈值（与仓内既有先例同口径）。
    @Suppress("CyclomaticComplexMethod")
    private suspend fun connectTunnel(
        ecsHost: String,
        ecsPort: Int,
        ecsUser: String,
        remoteTunnelPort: Int,
        localWebPort: Int,
        privateKeyPath: String,
        password: String,
        credentialRef: String,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val jsch = newJSch(context)
            // Vault 凭证引用优先：按名从密钥库取私钥/密码，免明文落库、免私钥落盘
            var vaultPrivateKey: ByteArray? = null
            var vaultPassword: String? = null
            if (credentialRef.isNotBlank()) {
                val value = try {
                    (CredentialResolver(vaultRepository)
                        .resolve(credentialRef, CredentialPurpose.WEB_BRIDGE, caller = "web-bridge")
                        as? CredentialResolution.Granted)?.value
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) { null }
                if (value.isNullOrBlank()) {
                    AppLog.e(TAG, "Vault credential unavailable: $credentialRef")
                    _state.value = _state.value.copy(message = context.getString(R.string.web_bridge_credential_missing, credentialRef))
                    return@withContext false
                }
                if (value.contains("-----BEGIN")) {
                    vaultPrivateKey = value.toByteArray()
                } else {
                    vaultPassword = value
                }
                AppLog.i(TAG, "Loaded SSH ${if (vaultPrivateKey != null) "private key" else "password"} from vault: $credentialRef")
            }
            // 兼容写法：私钥位 / 密码位本身也可以直接填 `$$引用`（与引用位等价）——
            // 这样就不必再区分“路径”与“引用”两套语义，旧数据照旧可用。
            if (vaultPrivateKey == null) {
                resolveBridgeSecret(privateKeyPath, "web-bridge-key")?.let { vaultPrivateKey = it.toByteArray() }
            }
            if (vaultPassword == null) {
                resolveBridgeSecret(password, "web-bridge-password")?.let { vaultPassword = it }
            }
            if (vaultPrivateKey != null) {
                jsch.addIdentity("vault:$credentialRef", vaultPrivateKey, null, null)
            } else if (privateKeyPath.isNotBlank() && !isVaultReference(privateKeyPath)) {
                val keyFile = java.io.File(privateKeyPath)
                if (!keyFile.exists()) {
                    AppLog.e(TAG, "SSH private key file not found: $privateKeyPath")
                    _state.value = _state.value.copy(message = context.getString(R.string.web_bridge_keyfile_missing, privateKeyPath))
                    return@withContext false
                }
                if (keyFile.length() == 0L) {
                    AppLog.e(TAG, "SSH private key file is empty: $privateKeyPath")
                    _state.value = _state.value.copy(message = context.getString(R.string.web_bridge_keyfile_empty, privateKeyPath))
                    return@withContext false
                }
                jsch.addIdentity(privateKeyPath)
                AppLog.i(TAG, "Loaded SSH private key: $privateKeyPath (${keyFile.length()} bytes)")
            }
            // JSch 握手/认证过程接到 App 日志（AppLog），开启「设置→日志→应用层日志」即可查看。
            // 只开 INFO 以上，避免 DEBUG 逐包刷屏撑爆日志 buffer
            JSch.setLogger(object : JSchLogger {
                override fun isEnabled(level: Int): Boolean = level >= JSchLogger.INFO
                override fun log(level: Int, message: String) {
                    // JSch internals can echo host/user/key material: redact first.
                    AppLog.d(TAG, "[jsch] ${LogRedactor.maskText(message)}")
                }
            })
            val (dialHost, dialPort) = me.rerere.workspace.ssh.TunnelRouter.resolve(ecsHost, ecsPort)
            val session: Session = jsch.getSession(ecsUser, dialHost, dialPort).apply {
                setHostKeyAlias(ecsHost)
                (vaultPassword ?: password.takeIf { it.isNotBlank() })?.let(::setPassword)
            }
            // 与 ssh_exec 一致：首次连接信任并写入共用的 known_hosts，主机密钥变更则拒绝连接
            // （AcceptNewHostKeyRepository；JSch 本身没有 "accept-new"）。
            // 本桥是设置页按钮触发的后台连接，无指纹确认弹窗的接入点，故不用逐次确认模式。
            installHostKeyVerification(jsch, session, ecsPort)
            session.setConfig("ServerAliveInterval", "30")
            session.setConfig("ServerAliveCountMax", "3")
            // RSA-2048 私钥走 rsa-sha2-256/512 签名（SshKeyGenerator 默认输出，
            // mwiede/jsch 0.2.x 与 OpenSSH 8.8+ 均默认支持），无需额外算法配置。
            session.connect(15_000)

            // 反向隧道：远端的 remoteTunnelPort → 手机的 localhost:localWebPort
            // 4 参数重载：setPortForwardingR(bind_address, bind_port, host, port)
            // 只绑远端环回：后端服务在本机访问 127.0.0.1，不向公网暴露手机 Web 端口。
            sshSession = session
            session.setPortForwardingR("127.0.0.1", remoteTunnelPort, "127.0.0.1", localWebPort)
            AppLog.i(TAG, "SSH reverse tunnel established: remote:$remoteTunnelPort -> local:$localWebPort")
            true
        } catch (e: CancellationException) {
            // 取消不能当成「隧道失败」：否则切页/退出会把状态改成失败且不可恢复。
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, "SSH tunnel failed", e)
            _state.value = _state.value.copy(message = context.getString(R.string.web_bridge_tunnel_failed, e.message))
            false
        }
    }

    /** 断开隧道 + 停止 Web 服务 */
    fun stop() {
        scope.launch {
            runCatching {
                sshSession?.disconnect()
                sshSession = null
            }.onSuccess {
                _state.value = _state.value.copy(tunnelConnected = false)
            }.onFailure { error ->
                // 停止失败不能静默：状态保持"已连接"（停止结果未知，不谎报已断开），
                // 原因记日志，界面上的"仍在运行"本身就是给用户的可见信号。
                AppLog.e(TAG, "stop: SSH disconnect failed", error)
            }
            runCatching {
                val intent =
                    android.content.Intent(context, WebServerService::class.java)
                        .setAction(WebServerService.ACTION_STOP)
                        .putExtra(WebServerService.EXTRA_STOP_FROM_BRIDGE, true)
                context.startService(intent)
            }.onSuccess {
                _state.value = _state.value.copy(webServerRunning = false)
            }.onFailure { error ->
                AppLog.e(TAG, "stop: WebServerService stop failed", error)
            }
        }
    }

    fun release() {
        scope.cancel()
    }

    companion object {
        private const val TAG = "BackendWebBridge"
    }
}
