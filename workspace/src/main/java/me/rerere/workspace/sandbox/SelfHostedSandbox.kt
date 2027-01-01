package me.rerere.workspace.sandbox

import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.normalizeWorkspacePath

/** 会话标记文件：落在会话目录内，进程重启后据此恢复状态，不靠内存猜。 */
@Serializable
internal data class SandboxSessionMarker(
    val sessionId: String,
    val workspaceId: String,
    val state: String,
    val isolation: String,
    val degradedReason: String? = null,
    val template: String? = null,
    val createdAtMs: Long = 0,
)

/**
 * 自托管沙箱：跑在用户自有机器上，复用既有 SSH 工作区连接配置。
 *
 * 隔离级别按序探测：Docker 容器优先；探不到 Docker 时降级 proot 绑定，
 * 再不行降级为会话目录隔离。降级原因写入会话与标记文件明示，不静默。
 * 文件面走既有 SSH 后端通道（会话目录隔离），命令面按隔离级别包装后
 * 同样走 SSH exec 通道。数据不出自有机器，无按时长计费。
 *
 * @param hostBackend 宿主工作区后端（remoteDir 为宿主目录），负责探针与容器管理命令
 * @param sessionBackendFactory 按会话工作目录构造文件面后端
 */
class SelfHostedSandboxProvider(
    private val hostBackend: WorkspaceBackend,
    private val sessionBackendFactory: (sessionWorkspaceDir: String) -> WorkspaceBackend,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    /** 当前工作区配置（公网开关/反代域名）；热开关后由调用方以新配置重建 provider。 */
    private val config: SandboxConfig = SandboxConfig(
        providerType = SandboxProviderType.SELF_HOSTED,
    ),
    private val tunnels: SandboxTunnelRegistry = SandboxTunnels.registry,
) : CloudSandboxProvider {
    override val type: SandboxProviderType = SandboxProviderType.SELF_HOSTED

    private val sessions = ConcurrentHashMap<String, SandboxSession>()
    private val markers = SandboxMarkerStore(hostBackend) { sessionDir(it) }
    private val configs = ConcurrentHashMap<String, SandboxConfig>()

    /** 宿主目录下会话根：<remoteDir>/.sandbox/<sessionId>/workspace 为会话工作目录。 */
    fun sessionDir(sessionId: String): String {
        require(SESSION_ID_PATTERN.matches(sessionId)) { "Invalid sandbox session id: $sessionId" }
        return normalizeWorkspacePath("${hostBackend.layout.workspaceDir}/.sandbox/$sessionId")
    }

    fun sessionWorkspaceDir(sessionId: String): String = "${sessionDir(sessionId)}/workspace"

    override fun createSession(workspaceId: String, config: SandboxConfig): SandboxSession {
        require(config.providerType == SandboxProviderType.SELF_HOSTED) {
            "Self-hosted provider cannot serve ${config.providerType}"
        }
        val sessionId = idGenerator()
        val workspaceDir = sessionWorkspaceDir(sessionId)
        hostBackend.createAbsoluteFolder(workspaceDir)
        val probe = probeIsolation(sessionId, workspaceDir, config)
        val now = clock()
        val session = SandboxSession(
            id = sessionId,
            workspaceId = workspaceId,
            state = SandboxSessionState.RUNNING,
            isolation = probe.isolation,
            degradedReason = probe.degradedReason,
            createdAtMs = now,
            lastActiveAtMs = now,
        )
        markers.write(session, config.template)
        sessions[sessionId] = session
        configs[sessionId] = config
        return session
    }

    override fun pauseSession(sessionId: String): SandboxSession {
        val current = requireSession(sessionId)
        SandboxSessionTransitions.requireTransition(current.state, SandboxSessionState.PAUSED)
        if (current.state == SandboxSessionState.PAUSED) return current
        if (current.isolation == SandboxIsolation.DOCKER) {
            val result = runHostCommand(
                "docker stop ${quote(containerName(sessionId))}",
                HOST_COMMAND_TIMEOUT_MS,
            )
            if (result.exitCode != 0) {
                if (isNoSuchContainer(result.stderr)) {
                    updateState(current, SandboxSessionState.LOST)
                    throw SandboxLostException(sessionId)
                }
                // 停容器失败不谎报已暂停：状态保持原样，错误明示给调用方重试。
                throw IllegalStateException(
                    "Failed to pause sandbox container $sessionId (exit ${result.exitCode}): " +
                        result.stderr.trim().take(MAX_REASON_CHARS),
                )
            }
        }
        // 暂停即断端口映射：闲置暂停后公网链接失效，不留悬空入口。
        // 断映射失败同样明示，不静默留悬空公网入口还报暂停成功。
        closePortMappings(sessionId)
        return updateState(current, SandboxSessionState.PAUSED)
    }

    override fun resumeSession(sessionId: String): SandboxSession {
        val current = requireSession(sessionId)
        SandboxSessionTransitions.requireTransition(current.state, SandboxSessionState.RUNNING)
        if (current.state == SandboxSessionState.RUNNING) return current
        if (current.isolation == SandboxIsolation.DOCKER) {
            val result = runHostCommand(
                "docker start ${quote(containerName(sessionId))}",
                HOST_COMMAND_TIMEOUT_MS,
            )
            if (result.exitCode != 0) {
                // 容器已被宿主侧删除：会话丢失，明示且不自动重建。
                updateState(current, SandboxSessionState.LOST)
                throw SandboxLostException(sessionId)
            }
        }
        return updateState(current, SandboxSessionState.RUNNING)
    }

    override fun terminateSession(sessionId: String) {
        // 每步都试、失败汇总明示：任一步失败都不删本地记录，
        // 调用方（删工作区 force=false）能看到失败并重试，
        // 不静默留下孤儿容器/目录还报终止成功。
        val failures = mutableListOf<String>()
        runCatching { closePortMappings(sessionId) }
            .onFailure { failures += "close port mappings: ${it.message}" }
        val current = runCatching { requireSession(sessionId) }.getOrNull()
        if (current == null || current.isolation == SandboxIsolation.DOCKER) {
            runCatching {
                runHostCommand("docker rm -f ${quote(containerName(sessionId))}", HOST_COMMAND_TIMEOUT_MS)
            }.onSuccess { result ->
                val alreadyGone = isNoSuchContainer(result.stderr) ||
                    (current == null && result.stderr.contains("command not found"))
                if (result.exitCode != 0 && !alreadyGone) {
                    failures += "docker rm (exit ${result.exitCode}): " +
                        result.stderr.trim().take(MAX_REASON_CHARS)
                }
            }.onFailure { failures += "docker rm: ${it.message}" }
        }
        // 会话目录是本实现创建的隔离目录，终止即整目录删除；
        // 目录已不存在（deleteFile 返回 false）视为已终止，可重复调用。
        runCatching {
            hostBackend.deleteFile(WorkspaceStorageArea.LINUX, sessionDir(sessionId).trimStart('/'), true)
        }.onFailure { failures += "delete session dir: ${it.message}" }
        if (failures.isNotEmpty()) {
            throw IllegalStateException(
                "Failed to terminate sandbox session $sessionId: " + failures.joinToString("; "),
            )
        }
        sessions.remove(sessionId)
        configs.remove(sessionId)
    }

    override fun sessionState(sessionId: String): SandboxSessionState =
        runCatching { requireSession(sessionId).state }
            .getOrElse { e ->
                if (e is SandboxLostException) SandboxSessionState.LOST else throw e
            }

    override fun readFile(sessionId: String, path: String): ByteArray {
        requireRunning(sessionId)
        val backend = sessionBackendFactory(sessionWorkspaceDir(sessionId))
        val out = ByteArrayOutputStream()
        backend.exportFile(WorkspaceStorageArea.FILES, relativeSessionPath(path), out)
        touch(sessionId)
        return out.toByteArray()
    }

    override fun writeFile(sessionId: String, path: String, bytes: ByteArray) {
        requireRunning(sessionId)
        val backend = sessionBackendFactory(sessionWorkspaceDir(sessionId))
        backend.writeAbsoluteBytes(
            "${sessionWorkspaceDir(sessionId)}/${relativeSessionPath(path)}",
            bytes,
            overwrite = true,
        )
        touch(sessionId)
    }

    override fun execute(
        sessionId: String,
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult {
        val session = requireRunning(sessionId)
        // 公网开启且配了自有反代域名时注入 SANDBOX_HOST；关闭/未配域名
        // 时不注入且剔除调用方同名变量（无公网地址，明示而非编造）。
        val effectiveEnv = sandboxCommandEnv(env, config, sessionId)
        tunnels.touch(sessionId, clock())
        val relativeCwd = relativeSessionPath(cwd.ifBlank { "." })
        val result = when (session.isolation) {
            SandboxIsolation.DOCKER -> {
                val workdir = if (relativeCwd.isEmpty()) "/workspace" else "/workspace/$relativeCwd"
                val envArgs = effectiveEnv.entries.joinToString(" ") { (k, v) -> "-e ${quote("$k=$v")}" }
                val stdinFlag = if (stdin != null) "-i " else ""
                runHostCommand(
                    "docker exec $stdinFlag-w ${quote(workdir)} $envArgs " +
                        "${quote(containerName(sessionId))} sh -c ${quote(command)}",
                    timeoutMillis,
                    stdin,
                )
            }

            SandboxIsolation.PROOT -> {
                val bind = "${sessionWorkspaceDir(sessionId)}:/workspace"
                val workdir = if (relativeCwd.isEmpty()) "/workspace" else "/workspace/$relativeCwd"
                runHostCommand(
                    "cd ${quote(sessionWorkspaceDir(sessionId))} && " +
                        "proot -b ${quote(bind)} -w ${quote(workdir)} sh -c ${quote(command)}",
                    timeoutMillis,
                    stdin,
                    effectiveEnv,
                )
            }

            else -> sessionBackendFactory(sessionWorkspaceDir(sessionId))
                .executeCommand(command, relativeCwd, timeoutMillis, stdin, effectiveEnv)
        }
        touch(sessionId)
        return result
    }

    override fun declarePortMapping(sessionId: String, containerPort: Int): SandboxPortMapping {
        val session = requireRunning(sessionId)
        require(containerPort in 1..65535) { "Invalid container port: $containerPort" }
        val host = publicHost(sessionId)
        if (host == null) {
            // 公网关闭、或未配自有反代域名：只登记声明、不产生公网地址。
            // 声明落标记旁可查，不静默丢弃；原因由上层按配置明示。
            val note = "port=$containerPort isolation=${session.isolation} public=false"
            hostBackend.writeAbsoluteText(
                "${sessionDir(sessionId)}/port-$containerPort.txt",
                note,
                overwrite = true,
            )
            return SandboxPortMapping(containerPort = containerPort)
        }
        // 经自有机器反代/隧道登记映射：登记文件落在宿主会话目录，
        // 用户自有反代按 <port>-<sessionId>.<域名> 路由到会话端口，
        // 数据不出自有机器。登记失败记 FAILED 并抛错明示，不假装已映射。
        val mapping = tunnels.open(sessionId, containerPort, SelfHostedTunnelOpener(hostBackend, ::sessionDir, ::publicHost, session?.isolation))
        if (mapping.state != SandboxTunnelState.ACTIVE) {
            throw IllegalStateException(
                "Failed to map sandbox port $containerPort: ${mapping.reason ?: mapping.state}",
            )
        }
        return SandboxPortMapping(
            containerPort = containerPort,
            publicUrl = mapping.publicUrl,
        )
    }

    /** 公网主机后缀；公网关/未配反代域名时为 null，不编造地址。 */
    fun publicHost(sessionId: String): String? =
        sandboxPublicHost(config, sessionId)

    override fun closePortMappings(sessionId: String) {
        val session = runCatching { requireSession(sessionId) }.getOrNull()
        tunnels.closeAll(sessionId, SelfHostedTunnelOpener(hostBackend, ::sessionDir, ::publicHost, session?.isolation))
    }

    /** 关闭单条端口映射（详情页移除端口时，关闭即断）。 */
    fun closePortMapping(sessionId: String, containerPort: Int) {
        val session = runCatching { requireSession(sessionId) }.getOrNull()
        tunnels.close(sessionId, containerPort, SelfHostedTunnelOpener(hostBackend, ::sessionDir, ::publicHost, session?.isolation))
    }

    /** 已有会话的后端视图：文件面走会话目录，命令面走本 provider 的隔离包装。 */
    fun backendFor(sessionId: String): WorkspaceBackend {
        requireSession(sessionId)
        return SelfHostedSandboxBackend(
            provider = this,
            sessionId = sessionId,
            delegate = sessionBackendFactory(sessionWorkspaceDir(sessionId)),
        )
    }

    private data class IsolationProbe(
        val isolation: SandboxIsolation,
        val degradedReason: String?,
    )

    private fun probeIsolation(
        sessionId: String,
        workspaceDir: String,
        config: SandboxConfig,
    ): IsolationProbe {
        val dockerProbe = runHostCommand(
            "command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1 && echo DOCKER_OK || echo NO_DOCKER",
            HOST_COMMAND_TIMEOUT_MS,
        )
        if (dockerProbe.stdout.contains("DOCKER_OK")) {
            val image = config.template ?: DEFAULT_IMAGE
            require(IMAGE_PATTERN.matches(image)) { "Invalid sandbox image name: $image" }
            val run = runHostCommand(
                "docker run -d --name ${quote(containerName(sessionId))} " +
                    "-v ${quote("$workspaceDir:/workspace")} -w /workspace " +
                    "${quote(image)} sleep infinity",
                DOCKER_RUN_TIMEOUT_MS,
            )
            if (run.exitCode == 0) return IsolationProbe(SandboxIsolation.DOCKER, null)
            return degrade(
                sessionId,
                workspaceDir,
                "Docker is present but container start failed (exit ${run.exitCode}): " +
                    run.stderr.trim().take(MAX_REASON_CHARS),
            )
        }
        return degrade(sessionId, workspaceDir, "Docker is not available on the host")
    }

    private fun degrade(sessionId: String, workspaceDir: String, dockerReason: String): IsolationProbe {
        val bind = "$workspaceDir:/workspace"
        val prootProbe = runHostCommand(
            "command -v proot >/dev/null 2>&1 && proot -b ${quote(bind)} -w /workspace sh -c true " +
                "&& echo PROOT_OK || echo NO_PROOT",
            HOST_COMMAND_TIMEOUT_MS,
        )
        return if (prootProbe.stdout.contains("PROOT_OK")) {
            IsolationProbe(
                SandboxIsolation.PROOT,
                "$dockerReason; degraded to proot bind isolation for session $sessionId",
            )
        } else {
            IsolationProbe(
                SandboxIsolation.DIRECTORY,
                "$dockerReason; proot is not available either; " +
                    "degraded to session directory isolation for session $sessionId",
            )
        }
    }

    private fun requireSession(sessionId: String): SandboxSession {
        sessions[sessionId]?.let { return it }
        val marker = markers.read(sessionId) ?: throw SandboxLostException(sessionId)
        val state = runCatching { SandboxSessionState.valueOf(marker.state) }
            .getOrDefault(SandboxSessionState.LOST)
        if (state == SandboxSessionState.LOST || state == SandboxSessionState.TERMINATED) {
            throw SandboxLostException(sessionId)
        }
        val session = SandboxSession(
            id = marker.sessionId,
            workspaceId = marker.workspaceId,
            state = state,
            isolation = runCatching { SandboxIsolation.valueOf(marker.isolation) }.getOrNull(),
            degradedReason = marker.degradedReason,
            createdAtMs = marker.createdAtMs,
            lastActiveAtMs = marker.createdAtMs,
        )
        sessions[sessionId] = session
        return session
    }

    private fun requireRunning(sessionId: String): SandboxSession {
        val session = requireSession(sessionId)
        return when (session.state) {
            SandboxSessionState.RUNNING -> session
            // 暂停的会话首次使用自动唤醒（文件仍在），与闲置暂停语义配套。
            SandboxSessionState.PAUSED -> resumeSession(sessionId)
            else -> throw SandboxLostException(sessionId)
        }
    }

    private fun updateState(session: SandboxSession, state: SandboxSessionState): SandboxSession {
        val updated = session.copy(state = state, lastActiveAtMs = clock())
        markers.write(updated, configs[session.id]?.template)
        sessions[session.id] = updated
        return updated
    }

    private fun touch(sessionId: String) {
        sessions.computeIfPresent(sessionId) { _, session ->
            session.copy(lastActiveAtMs = clock())
        }
    }

    private fun runHostCommand(
        command: String,
        timeoutMillis: Long,
        stdin: ByteArray? = null,
        env: Map<String, String> = emptyMap(),
    ): WorkspaceCommandResult =
        hostBackend.executeCommand(command, "", timeoutMillis, stdin, env)

    private fun isNoSuchContainer(stderr: String): Boolean =
        stderr.contains("No such container", ignoreCase = true)

    private fun containerName(sessionId: String): String =
        "rikka-sandbox-" + sessionId.replace(Regex("[^A-Za-z0-9_.-]"), "-").take(40)

    companion object {
        const val DEFAULT_IMAGE = "debian:stable-slim"
        private const val HOST_COMMAND_TIMEOUT_MS = 30_000L
        private const val DOCKER_RUN_TIMEOUT_MS = 180_000L
        private const val MAX_REASON_CHARS = 300
        private val SESSION_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private val IMAGE_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._/:@-]*")
    }
}


/**
 * 映射登记面：经既有 SSH 通道在宿主会话目录写/删登记文件，
 * 供用户自有反代/隧道读取路由。链接拼法与 SANDBOX_HOST 一致。
 */
private class SelfHostedTunnelOpener(
    private val hostBackend: WorkspaceBackend,
    private val sessionDirOf: (String) -> String,
    private val publicHostOf: (String) -> String?,
    private val isolation: SandboxIsolation?,
) : SandboxTunnelOpener {
    override fun open(sessionId: String, containerPort: Int): String {
        val host = publicHostOf(sessionId)
            ?: throw IllegalStateException(
                "Public traffic is off or no public host base is configured",
            )
        val url = sandboxPublicUrl(containerPort, host)
        val note = "port=$containerPort isolation=$isolation public=true url=$url"
        hostBackend.writeAbsoluteText(
            "${sessionDirOf(sessionId)}/port-$containerPort.txt",
            note,
            overwrite = true,
        )
        return url
    }

    override fun close(sessionId: String, containerPort: Int) {
        // 登记文件已不存在时 deleteFile 返回 false 不抛错；真失败往上抛，
        // 不静默留悬空公网入口。
        hostBackend.deleteFile(
            WorkspaceStorageArea.LINUX,
            "${sessionDirOf(sessionId)}/port-$containerPort.txt".trimStart('/'),
            false,
        )
    }
}

/** 会话标记文件读写：落在宿主会话目录，进程重启后据此恢复状态。 */
private class SandboxMarkerStore(
    private val hostBackend: WorkspaceBackend,
    private val sessionDirOf: (String) -> String,
) {
    private fun markerPath(sessionId: String): String =
        "${sessionDirOf(sessionId)}/session.json"

    fun write(session: SandboxSession, template: String?) {
        val marker = SandboxSessionMarker(
            sessionId = session.id,
            workspaceId = session.workspaceId,
            state = session.state.name,
            isolation = (session.isolation ?: SandboxIsolation.DIRECTORY).name,
            degradedReason = session.degradedReason,
            template = template,
            createdAtMs = session.createdAtMs,
        )
        hostBackend.writeAbsoluteText(
            markerPath(session.id),
            markerJson.encodeToString(SandboxSessionMarker.serializer(), marker),
            overwrite = true,
        )
    }

    fun read(sessionId: String): SandboxSessionMarker? {
        val out = ByteArrayOutputStream()
        try {
            hostBackend.exportAbsoluteFile(markerPath(sessionId), out)
        } catch (_: java.io.FileNotFoundException) {
            return null
        } catch (_: java.nio.file.NoSuchFileException) {
            return null
        } catch (e: IllegalArgumentException) {
            if (isMissingMarkerMessage(e.message)) return null
            throw e
        } catch (e: java.io.IOException) {
            if (isMissingMarkerMessage(e.message)) return null
            throw e
        }
        return runCatching {
            markerJson.decodeFromString(
                SandboxSessionMarker.serializer(),
                out.toString(Charsets.UTF_8.name()),
            )
        }.getOrNull()
    }

    private fun isMissingMarkerMessage(raw: String?): Boolean {
        val msg = raw.orEmpty()
        return msg.contains("no such file", ignoreCase = true) ||
            msg.contains("not found", ignoreCase = true) ||
            msg.contains("does not exist", ignoreCase = true)
    }

    private companion object {
        val markerJson = Json { ignoreUnknownKeys = true }
    }
}

/** 会话内相对路径规范化：拒绝绝对路径与上级越界，空路径表示会话根。 */
internal fun relativeSessionPath(path: String): String {
    val trimmed = path.trim()
    require(!trimmed.startsWith("/")) { "Sandbox path must be relative: $path" }
    val segments = mutableListOf<String>()
    trimmed.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> require(segments.isNotEmpty()) { "Sandbox path escapes the session: $path" }
                .also { segments.removeLast() }

            else -> segments.add(segment)
        }
    }
    return segments.joinToString("/")
}

private fun quote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

/**
 * 自托管沙箱的 WorkspaceBackend 视图：文件面委托会话目录后端，
 * 命令面改走 provider 的隔离包装（docker exec / proot / 目录）。
 */
class SelfHostedSandboxBackend(
    private val provider: SelfHostedSandboxProvider,
    private val sessionId: String,
    private val delegate: WorkspaceBackend,
) : WorkspaceBackend by delegate {
    override val layout: WorkspaceLayout = delegate.layout

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult = provider.execute(sessionId, command, cwd, timeoutMillis, stdin, env)

    // 文件面保持委托实现；此处仅声明以满足接口的显式覆写检查工具。
    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry =
        delegate.writeText(path, text, overwrite)
}
