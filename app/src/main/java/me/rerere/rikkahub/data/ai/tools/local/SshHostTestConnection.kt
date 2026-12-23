package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.UndecryptableCredentialException
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.workspace.ssh.SshFallbackAddress

private const val TAG_TEST_CONN = "SshTestConnection"

/** 单个地址的测连通性超时（JSch 握手超时；探测另有自己的短超时）。 */
const val TEST_CONNECTION_TIMEOUT_MS = 5_000

/**
 * 一键测连通性的结果（列表页按钮用，不进终端、不执行命令）：
 * - [ok]：握手成功；[address] 是实际拨通的地址，[latencyMs] 是该次握手耗时；
 * - 不通时 [error] 是最后一次失败的原因（原文案，诊断用），[address] 是最后试的地址。
 */
data class SshTestConnectionResult(
    val ok: Boolean,
    val address: String,
    val latencyMs: Long,
    val error: String?,
    val tried: List<String>,
)

/** 单个地址的测连通性尝试结果：成功或认证类失败直接返回，连接类失败换下一个地址。 */
private sealed interface TestAddressOutcome {
    /** 握手成功或认证 / 主机密钥问题：结果已定，直接返回。 */
    data class Finished(val result: SshTestConnectionResult) : TestAddressOutcome

    /** 连接类失败：换下一个地址，error 带给最终结果。 */
    data class Next(val error: String) : TestAddressOutcome
}

/**
 * 单次握手失败的处理：拼失败文案；认证 / 主机密钥问题直接停（返回失败结果），
 * 其余连接类失败返回 [TestAddressOutcome.Next]（调用方换下一个地址）。
 */
private fun dialErrorOutcome(
    e: Exception,
    dialAddress: String,
    start: Long,
    tried: List<String>,
): TestAddressOutcome {
    val message = e.message ?: e.javaClass.simpleName
    AppLog.w(TAG_TEST_CONN, "test connection failed for $dialAddress: $message")
    if (isAuthFailure(message) || isHostKeyChange(message)) {
        return TestAddressOutcome.Finished(
            SshTestConnectionResult(
                ok = false,
                address = dialAddress,
                latencyMs = System.currentTimeMillis() - start,
                error = message,
                tried = tried,
            ),
        )
    }
    return TestAddressOutcome.Next(message)
}

/** 试一个拨号地址：先探测再单次握手，只做握手、不执行命令。 */
private suspend fun tryTestAddress(
    context: Context,
    repo: SshHostRepository,
    host: SshHostEntity,
    auth: SshAuth,
    jumpSpec: JumpSpec?,
    dialHost: String,
    dialPort: Int,
    perAddressTimeoutMs: Int,
    tried: MutableList<String>,
): TestAddressOutcome {
    val dialAddress = SshFallbackAddress(dialHost, dialPort).displayAddress(host.port)
    tried += dialAddress
    // 先探测：跳板场景探跳板主机（隧道由跳板代达），直连探拨号地址。
    // 探测不到不算“试过握手”，直接换下一个地址。
    val (probeHost, probePort) = if (jumpSpec != null) jumpSpec.host to jumpSpec.port else dialHost to dialPort
    val outcome = probeReachability(context, probeHost, probePort)
    if (outcome.winningNetwork == null && outcome.failures.isNotEmpty()) {
        AppLog.w(TAG_TEST_CONN, "probe failed for $dialAddress, trying next address")
        return TestAddressOutcome.Next("unreachable: $probeHost:$probePort")
    }
    val start = System.currentTimeMillis()
    try {
        val connection = connectSshOnce(
            context,
            SshConnectTarget(dialHost, dialPort, host.user, auth, host.sshOptions, host.host, host.port),
            perAddressTimeoutMs,
            outcome.winningNetwork, jumpSpec,
        )
        runCatching { connection.session.disconnect() }
        runCatching { connection.tunnel?.close() }
        val latency = System.currentTimeMillis() - start
        repo.recordConnectionResult(host.name, ok = true, address = dialAddress)
        return TestAddressOutcome.Finished(
            SshTestConnectionResult(
                ok = true,
                address = dialAddress,
                latencyMs = latency,
                error = null,
                tried = tried,
            ),
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: com.jcraft.jsch.JSchException) {
        return dialErrorOutcome(e, dialAddress, start, tried)
    } catch (e: java.io.IOException) {
        return dialErrorOutcome(e, dialAddress, start, tried)
    } catch (e: InterruptedException) {
        return dialErrorOutcome(e, dialAddress, start, tried)
    } catch (e: android.database.sqlite.SQLiteException) {
        return dialErrorOutcome(e, dialAddress, start, tried)
    } catch (e: IllegalStateException) {
        return dialErrorOutcome(e, dialAddress, start, tried)
    }
}

/**
 * 测一台已保存主机的连通性：主地址 → 备用地址逐个拨，只做握手、不执行命令。
 * 每地址最多 [perAddressTimeoutMs]；认证失败 / 主机密钥变更直接停（目标本身的
 * 问题，换地址也没用）；其余连接类失败换下一个地址。成功与连接类失败都记到
 * 主机的连接记录（列表状态点用）；认证失败 / 主机密钥问题不记（不是连通性问题）。
 */
suspend fun testSshHostConnection(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    host: SshHostEntity,
    perAddressTimeoutMs: Int = TEST_CONNECTION_TIMEOUT_MS,
): SshTestConnectionResult {
    // 列表实体是宽容读取：解不开的字段保留密文原文，绝不能把它当密码发出去。
    // 先严格读一次：解不开就明示、不拨号、不记红；主机已被删也一样，不拿旧实体拨号。
    // 与仓库的分层口径一致（连接用途必须走单主机读取），其余调用点均已严格读，
    // 这里是唯一直接拿宽容实体当认证材料的入口。
    val resolvedHost = try {
        repo.getByName(host.name)
    } catch (e: UndecryptableCredentialException) {
        AppLog.w(TAG_TEST_CONN, "test connection: credential undecryptable for ${e.hostName} (${e.field})")
        return SshTestConnectionResult(
            ok = false,
            address = SshFallbackAddress(host.host, host.port).displayAddress(host.port),
            latencyMs = 0,
            error = "Credential for host '${e.hostName}' cannot be decrypted (the key may be lost). Re-enter the credentials for this host.",
            tried = emptyList(),
        )
    } ?: return SshTestConnectionResult(
        ok = false,
        address = SshFallbackAddress(host.host, host.port).displayAddress(host.port),
        latencyMs = 0,
        error = "Host not found: ${host.name}",
        tried = emptyList(),
    )
    val auth = when (val r = resolveHostAuthDetailed(resolvedHost, vaultRepository, context)) {
        is HostAuthResolution.Ready -> r.auth
        is HostAuthResolution.Unusable -> return SshTestConnectionResult(
            ok = false,
            address = SshFallbackAddress(resolvedHost.host, resolvedHost.port).displayAddress(resolvedHost.port),
            latencyMs = 0,
            error = r.reason,
            tried = emptyList(),
        )
    }
    val jumpSpec = when (val jr = resolveJump(resolvedHost, repo, vaultRepository, context)) {
        is JumpResolution.Ready -> jr.spec
        JumpResolution.NotConfigured -> null
        is JumpResolution.Unusable -> return SshTestConnectionResult(
            ok = false,
            address = SshFallbackAddress(resolvedHost.host, resolvedHost.port).displayAddress(resolvedHost.port),
            latencyMs = 0,
            error = jr.reason,
            tried = emptyList(),
        )
    }
    val tried = ArrayList<String>()
    var lastError: String? = null
    var lastAddress = SshFallbackAddress(resolvedHost.host, resolvedHost.port).displayAddress(resolvedHost.port)
    for ((dialHost, dialPort) in resolvedHost.dialTargets()) {
        val dialAddress = SshFallbackAddress(dialHost, dialPort).displayAddress(resolvedHost.port)
        lastAddress = dialAddress
        when (val outcome = tryTestAddress(context, repo, resolvedHost, auth, jumpSpec, dialHost, dialPort, perAddressTimeoutMs, tried)) {
            is TestAddressOutcome.Finished -> return outcome.result
            is TestAddressOutcome.Next -> lastError = outcome.error
        }
    }
    // 全部地址都失败：记红（最后试的地址 + 失败原因可见，不静默吞掉）。
    // 记红本身失败不影响结果（落盘失败不该把“已知的连通性结论”改成崩溃）。
    runCatching { repo.recordConnectionResult(resolvedHost.name, ok = false, address = lastAddress) }
    return SshTestConnectionResult(
        ok = false,
        address = lastAddress,
        latencyMs = 0,
        error = lastError,
        tried = tried,
    )
}
