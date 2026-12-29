package me.rerere.rikkahub.data.ai.transformers

import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import java.io.ByteArrayOutputStream
import java.nio.file.Paths
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import me.rerere.rikkahub.data.log.AppLog

/**
 * 「AGENTS.md 不存在」的提示去重：每个进程、每个路径只提示一次。
 * 多数工作区并没有该文件，属**预期状态**；此前每个请求的每次变换都会打一行，纯噪音。
 */
private val absentInstructionsNotified: MutableSet<String> =
    Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

/**
 * 「工作区级与全局 AGENTS.md 同时存在」的去重（每进程一次）。
 * 两份都注入时先后顺序决定冲突裁决，值得让人看到而不是靠猜。
 */
private val bothPresentNotified: MutableSet<String> =
    Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

/**
 * Workspace 系统提示注入转换器
 *
 * 根据 workspace 状态向系统提示注入不同内容, 让模型"认知"到 workspace 并能在需要时指导用户:
 * - 远程 (SSH) 工作区: 提示按远程环境写, 不提 Rootfs / 挂载点 / 后台任务, 路径前缀取工作区目录。
 * - 已绑定且 shell 就绪: 注入完整 <workspace> 引导 (workspace_* 工具可用)。
 * - 已绑定但 shell 未就绪: 注入 <workspace-setup>, 告知模型如何引导用户让 shell 就绪。
 * - 未绑定但存在至少一个 workspace: 注入 <workspace-setup>, 告知模型如何引导用户绑定。
 * - 完全没有 workspace: 不注入。
 *
 * 工具是否真正提供仍由 ChatToolFactory.createWorkspaceToolsIfReady 决定 (仅 READY 时提供),
 * 本转换器只扩展模型对 workspace 的认知, 不改变工具可用性；
 * shell 就绪时还会附带 AGENTS.md 工作区指令 (见 buildAgentsPrompt)。
 *
 * 注入位置：上下文插在**最后一条 user 消息之前**（不改写 system 消息，见 [injectWorkspaceContext]）。
 */
class WorkspaceReminderTransformer(
    private val workspaceRepository: WorkspaceRepository,
    /**
     * App 私有目录（通常是 `context.filesDir`）。远程工作区的工作目录在远端，读不到手机上
     * Rootfs 里的 `/workspace/AGENTS.md`；这里额外接受 App 私有目录下的 AGENTS.md，
     * 让「只维护一份通用指令」也能对远程工作区生效。传 null 表示不启用该来源（测试用）。
     *
     * 该文件**可选**：不存在就跳过，不报错、不提示（与其它 AGENTS.md 同口径）。
     */
    private val appFilesDir: java.io.File? = null,
) : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val workspaceId = ctx.assistant.workspaceId?.toString()
        val workspace = workspaceId?.let { workspaceRepository.getById(it) }
        // 绑定集（主区之外的额外绑定）：逐个介绍 label，多区时工具参数必填。
        val excludedIds = ctx.assistant.excludedWorkspaceIds.map { it.toString() }.toSet()
        val extraIds = (ctx.assistant.extraWorkspaceIds + ctx.conversationExtraWorkspaceIds)
            .map { it.toString() }
            .filter { it != workspaceId && it !in excludedIds }
            .distinct()
        val extraWorkspaces = if (extraIds.isEmpty()) {
            emptyList()
        } else {
            workspaceRepository.getAll().filter { it.id in extraIds }
        }
        // 仅在未解析到绑定的 workspace 时才需要查询是否存在其它 workspace (短路避免多余查询)
        val hasAnyWorkspace = workspace != null || workspaceRepository.getAll().isNotEmpty()

        val ready = workspace?.takeIf { it.shellStatus == WorkspaceShellStatus.READY.name && it.id !in excludedIds }
        // layout 不含凭据、也不建连接, 远程工作区用它拿到工作区目录
        val layout = ready?.let { workspaceRepository.layout(it.id) }
        val environment = ready?.let { workspaceRepository.readEnvironmentInfo(it.id) }
        val prompt = buildWorkspaceReminder(
            workspace = workspace,
            hasAnyWorkspace = hasAnyWorkspace,
            cwd = ctx.workspaceCwd,
            distroName = environment?.distroName,
            shellPath = environment?.shellPath,
            layout = layout,
            hostSummary = environment?.hostSummary,
            extraWorkspaces = extraWorkspaces,
        ) ?: return messages
        // shell 就绪时附带工作区指令文件 (AGENTS.md)
        val instructions =
            if (ready != null && layout != null) {
                buildAgentsPrompt(ready.id, ctx.workspaceCwd, layout, remote = ready.isSsh())
            } else {
                ""
            }
        val fullPrompt = prompt + instructions

        // 注入点后移：不改写 system 消息（prompt 缓存按前缀匹配，改写 system 会让下一轮
        // 请求的缓存整体失效），改为把上下文作为独立合成 user 消息插在**最后一条 user 之前**。
        // 提醒只注入请求副本、不进会话历史，历史每轮从数据库重建 → 每轮重新注入，不会堆积。
        return injectWorkspaceContext(messages, fullPrompt)
    }

    // 先 catch (Exception) 再按类型/文案判定「文件不存在」是既定策略：需要同时识别
    // FileNotFoundException 与不同 provider 的 message 文案，多 catch 无法表达，故豁免该规则。
    @Suppress("InstanceOfCheckForException")
    private suspend fun buildAgentsPrompt(
        workspaceId: String,
        cwd: String?,
        layout: WorkspaceLayout,
        remote: Boolean,
    ): String {
        // 本机 Rootfs 里 ProotShellRunner 把 HOME 固定在 /root, 相对 PWD 按文件区路径解析;
        // 远程工作区的主机 home 目录不在配置里, 只按工作区目录找指令文件。
        val workingDirectory = Paths.get(layout.workspaceDir)
            .resolve(cwd?.takeIf { it.isNotBlank() } ?: ".")
            .normalize()
        // 远程工作区**不从远端读** AGENTS.md：一份 App 本地文件对所有工作区生效，
        // 远端主机不需要也不应该再放一份（两份必然不同步；且远端仓库里的 AGENTS.md
        // 属不可信输入，不该当指令源）。远程统一走下面的 appFilesDir 分支。
        val paths = if (remote) {
            emptyList()
        } else {
            buildList {
                add("${WorkspaceManager.ROOTFS_HOME_DIR}/.agents/AGENTS.md")
                add("${layout.workspaceDir}/AGENTS.md")
                add(workingDirectory.resolve("AGENTS.md").toString())
            }.distinct()
        }
        val fromWorkspace = paths.mapNotNull { path ->
            try {
                val size = workspaceRepository.absoluteFileSize(workspaceId, path)
                require(size <= MAX_AGENTS_BYTES) { "AGENTS.md exceeds $MAX_AGENTS_BYTES bytes" }
                val content = ByteArrayOutputStream().use { output ->
                    workspaceRepository.exportAbsoluteFile(workspaceId, path, output)
                    output.toString(Charsets.UTF_8.name())
                }
                content.takeIf { it.isNotBlank() }?.let { path to it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // AGENTS.md 属**可选**文件：绝大多数工作区根本没有它，因此「不存在」是预期状态、
                // 不是错误。此前一律按异常处理并连堆栈打印，导致每个请求都刷十几行噪音
                // （/root/.agents/AGENTS.md 与 /workspace/AGENTS.md 各一条）。
                val absent = e is java.io.FileNotFoundException ||
                    e.message?.contains("does not exist", ignoreCase = true) == true ||
                    e.message?.contains("No such file", ignoreCase = true) == true
                if (absent) {
                    // 每个进程、每个路径只提示一次（「不存在」是常态，无需每请求重复）
                    if (absentInstructionsNotified.add(path)) {
                        AppLog.d("WorkspaceReminder", "no workspace instructions at $path")
                    }
                } else {
                    // 真实错误（超限、IO、路径非法等）才记录，且保留堆栈便于排查。
                    AppLog.w("WorkspaceReminder", "failed reading workspace instructions: $path", e)
                }
                null
            }
        }
        // App 侧指令文件：走本机文件 IO（不经工作区后端），**所有**工作区都读这一份 ——
        // 本地工作区由上面的 paths 覆盖（Rootfs 内 /workspace/AGENTS.md 等），远程工作区
        // 只靠这里的 appFilesDir，从而实现「一份文件全局生效」。
        val appSide = appFilesDir?.let { dir ->
            val file = java.io.File(dir, AGENTS_FILE_NAME)
            if (!file.isFile) {
                null
            } else {
                runCatching {
                    require(file.length() <= MAX_AGENTS_BYTES) { "AGENTS.md exceeds $MAX_AGENTS_BYTES bytes" }
                    file.readText().takeIf { it.isNotBlank() }?.let { file.absolutePath to it }
                }.getOrElse { e ->
                    AppLog.w("WorkspaceReminder", "failed reading app-side instructions: ${file.absolutePath}", e)
                    null
                }
            }
        }
        // 内容去重：同一份指令若既在工作区、又在 App 私有目录，只注入一次（保留先出现的来源标注）
        val seenContents = mutableSetOf<String>()
        val instructions = (fromWorkspace + listOfNotNull(appSide)).filter { (_, content) ->
            seenContents.add(content)
        }
        if (instructions.isEmpty()) return ""
        val orderNote = instructionOrderNote(instructions, appSide?.first, workspaceId)
        return buildString {
            appendLine()
            appendLine()
            appendLine("<workspace_instructions>")
            appendLine("Follow the AGENTS.md instructions below.")
            if (orderNote.isNotEmpty()) appendLine(orderNote)
            instructions.forEach { (path, content) ->
                appendLine()
                appendLine("AGENTS.md source: $path")
                appendLine(content)
            }
            append("</workspace_instructions>")
        }
    }

    private companion object {
        const val MAX_AGENTS_BYTES = 64L * 1024
        const val AGENTS_FILE_NAME = "AGENTS.md"
    }

    /**
     * 多份指令文件共存时的先后说明。
     *
     * 为什么需要：两份同时注入且写法不同时，模型会同时收到矛盾指令。显式告知“靠前的更具体、
     * 冲突时以它为准”，比让模型自己猜靠谱；同时每进程记一次日志，让“两份都在”这件事可见。
     */
    private fun instructionOrderNote(
        instructions: List<Pair<String, String>>,
        appSidePath: String?,
        workspaceId: String,
    ): String {
        if (appSidePath != null) {
            val workspacePaths = instructions.map { it.first }.filterNot { it == appSidePath }
            if (workspacePaths.isNotEmpty() && bothPresentNotified.add(workspaceId)) {
                AppLog.i(
                    "WorkspaceReminder",
                    "both workspace and global AGENTS.md present: $workspacePaths + $appSidePath",
                )
            }
        }
        return if (instructions.size > 1) {
            "Multiple instruction files below: when they conflict, prefer the most specific one " +
                "(working directory > workspace directory > workspace home); the application-level file " +
                "applies to every workspace."
        } else {
            ""
        }
    }
}

/**
 * 纯函数: 根据 workspace 状态选择要注入的系统提示, 返回 null 表示不注入。
 * 抽离出来以便单元测试, 不依赖 Android / Repository。
 *
 * - workspace 就绪 (READY): 完整工具引导; 远程工作区按远程环境另写一版。
 * - workspace 已绑定但未就绪: 指导用户安装/修复 rootfs。
 * - 未绑定但存在 workspace: 指导用户绑定。
 * - 其它 (无 workspace): null。
 */
internal fun buildWorkspaceReminder(
    workspace: WorkspaceEntity?,
    hasAnyWorkspace: Boolean,
    cwd: String? = null,
    distroName: String? = null,
    shellPath: String? = null,
    layout: WorkspaceLayout? = null,
    hostSummary: String? = null,
    extraWorkspaces: List<WorkspaceEntity> = emptyList(),
): String? = when {
    workspace != null && workspace.shellStatus == WorkspaceShellStatus.READY.name ->
        (when {
            workspace.isSandbox() -> buildSandboxWorkspacePrompt(workspace, cwd, layout)
            workspace.isSsh() ->
                buildRemoteWorkspacePrompt(workspace, cwd, distroName, shellPath, layout, hostSummary)
            else -> buildWorkspacePrompt(workspace, cwd, distroName, shellPath)
        }) + boundWorkspacesIntro(workspace, extraWorkspaces)

    workspace != null -> buildWorkspaceNotReadyPrompt(workspace)

    hasAnyWorkspace -> buildWorkspaceUnboundPrompt()

    else -> null
}

/**
 * 沙箱工作区提示：写明沙箱类型、计费/数据边界与公网状态。
 * 公网开启时命令环境注入 SANDBOX_HOST，链接拼法 https://<port>-$SANDBOX_HOST，
 * 链接人人可开、闲置暂停即失效；关闭时明示无公网地址、不要编造链接。
 */
private fun buildSandboxWorkspacePrompt(
    workspace: WorkspaceEntity,
    cwd: String? = null,
    layout: WorkspaceLayout? = null,
): String = buildString {
    val config = runCatching { workspace.sandboxSettings() }.getOrNull()
    val provider = config?.providerType
    val isCloud = provider != null &&
        provider != me.rerere.workspace.sandbox.SandboxProviderType.SELF_HOSTED
    val filesDir = layout?.workspaceDir ?: workspace.workspaceDir() ?: "the workspace directory"
    appendLine("<workspace>")
    appendLine(
        "You have access to a sandbox workspace named \"${workspace.name}\" " +
            "(sandbox type: ${provider?.name ?: "unknown"}).",
    )
    appendLine("- Its label is `${workspace.label()}`; use that label (not the plain name) as the 'workspace' parameter when targeting a workspace explicitly. Use workspace_list to see other workspaces, their sandbox type and public-traffic state.")
    appendLine("- The workspace directory is `$filesDir`. Use it as your working directory; files written there persist while the sandbox session exists.")
    if (isCloud) {
        appendLine("- This sandbox runs on a third-party cloud and is billed by running time. Files, commands and output leave the user's own machines. Idle sessions pause automatically (files kept) and wake on next use.")
    } else {
        appendLine("- This is a self-hosted sandbox on the user's own machine: files and commands stay on that machine, with no per-second billing. Idle sessions may pause automatically (files kept) and wake on next use.")
    }
    appendLine("- If the session is lost (reclaimed by the provider or deleted on the host), tools fail explicitly and nothing is re-run automatically. Tell the user and let them reset the session from the workspace detail page; do not assume files still exist.")
    if (config?.allowPublicTraffic == true) {
        appendLine("- Public port access is ON for this sandbox. Shell commands get a SANDBOX_HOST environment variable; a service listening on port <port> inside the sandbox is reachable at https://<port>-\$SANDBOX_HOST (for example https://8000-\$SANDBOX_HOST). Anyone with the link can open it with no authentication, so never put secrets or admin interfaces behind it, and warn the user before sharing a link. Links stop working when the session pauses (idle timeout) or is reset.")
        if (config.declaredPorts.isNotEmpty()) {
            appendLine("- Declared public ports: ${config.declaredPorts.sorted().joinToString(", ")}.")
        }
    } else {
        appendLine("- Public port access is OFF for this sandbox: there is no public address, SANDBOX_HOST is not set, and services inside the sandbox are not reachable from the internet. Do not invent or guess a public URL. The user can enable public port access in the workspace detail page" + if (isCloud) " (cloud sandboxes apply it at session creation; changing it requires a reset that deletes files)." else " (self-hosted sandboxes apply it immediately).")
    }
    appendLine("- The app skill directory on the phone is not inside this sandbox: reach it with device tools at `/skills/<name>/` (`list_files`, `read_file`, `write_text_file`, `create_directory`) when creating or editing skills, and never write skill files into the sandbox expecting the app to see them.")
    appendLine("- Available tools: `workspace_read_file`, `workspace_write_file` / `workspace_edit_file` / `workspace_apply_edits`, `workspace_delete_file` / `workspace_move_file` / `workspace_copy_file` (inside `$filesDir` only), `diff_files`, `workspace_create_folder`, `workspace_read_folder`, `workspace_search_code`, `workspace_shell`. Background-task tools are NOT available in a sandbox; run long-lived services detached in a single shell command (setsid nohup ... >/tmp/task.log 2>&1 </dev/null &) and check them with pgrep/tail.")
    appendLine("- There is no find/glob tool: locate files by name with `workspace_shell`, e.g. `find $filesDir -name '*.kt' -print` (add `-maxdepth 3` or pipe to `head` for large trees), and delete/move/copy paths outside `$filesDir` with shell `rm`/`mv`/`cp -a` instead of the workspace file tools.")
    if (filesDir.startsWith("/")) appendLine(fileLinksLine(filesDir, canOpen = true, showsImages = false))
    appendLine("- Credential files (`.env`, private keys, `*.p12` / `*.pfx` / `*.jks` / `*.keystore`) come back redacted or with the content withheld: never re-read one through the shell (`cat`, `base64`) to bypass that, and ask the user if the content is genuinely needed.")
    if (!cwd.isNullOrBlank()) {
        appendLine("- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands.")
    }
    append("</workspace>")
}

/** 绑定集介绍里的类型描述：沙箱带类型与公网状态，不只写 local/ssh。 */
internal fun workspaceKindLabel(workspace: WorkspaceEntity): String = when {
    workspace.isSandbox() -> {
        val config = runCatching { workspace.sandboxSettings() }.getOrNull()
        val provider = config?.providerType?.name ?: "unknown"
        val publicState = if (config?.allowPublicTraffic == true) {
            "public port access ON"
        } else {
            "public port access off"
        }
        "sandbox/$provider, $publicState"
    }

    workspace.isSsh() -> "remote SSH"
    else -> "local"
}

private fun buildWorkspacePrompt(
    workspace: WorkspaceEntity,
    cwd: String? = null,
    distroName: String? = null,
    shellPath: String? = null,
): String = buildString {
    appendLine("<workspace>")
    appendLine("You have access to a persistent Linux workspace named \"${workspace.name}\", running in a sandboxed proot rootfs environment.")
    appendLine("- Its label is `${workspace.label()}`; use that label (not the plain name) as the 'workspace' parameter when targeting a workspace explicitly. Use workspace_list to see other workspaces and their labels.")
    appendLine("- The workspace files area is mounted at `/workspace`. Use it as your working directory; files written there persist across turns of this conversation.")
    distroName?.takeIf { it.isNotBlank() }?.let { appendLine("- Rootfs distribution: $it.") }
    shellPath?.takeIf { it.isNotBlank() }?.let { appendLine("- The selected shell is `$it`; use POSIX-compatible commands when it is `/bin/sh` and do not assume bash-only syntax.") }
    appendLine("- All paths passed to workspace tools must be absolute and inside the Rootfs (for example `/workspace/notes.md`). For files on the Android device outside Rootfs (such as `/sdcard/...` when phone storage mount is off, or `content://` URIs), use device tools (`read_file`, `write_text_file`, `list_files`) instead.")
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine("  - Credential files (`.env`, private keys, `*.p12` / `*.pfx` / `*.jks` / `*.keystore`) come back redacted or with the content withheld: never re-read one through the shell (`cat`, `base64`) to bypass that, and ask the user if the content is genuinely needed.")
    appendLine("  - `workspace_write_file` / `workspace_edit_file` / `workspace_apply_edits`: create files, or make precise edits to existing files.")
    appendLine("  - `workspace_delete_file` / `workspace_move_file` / `workspace_copy_file`: delete, move/rename, or copy files and directories inside `/workspace` (overwrite defaults to false; delete asks for approval and supports dry_run).")
    appendLine("  - `diff_files`: compare two workspace files and return a unified diff.")
    appendLine("  - `workspace_create_folder`: create a directory (and missing parents).")
    appendLine("  - `workspace_read_folder`: recursively list a directory as an indented tree.")
    appendLine("  - `workspace_search_code`: search file contents for matching lines.")
    appendLine("  - `workspace_shell`: run shell commands (the files area is mounted at /workspace).")
    appendLine("- There is no find/glob tool: locate files by name with `workspace_shell`, e.g. `find /workspace -name '*.kt' -print` (add `-maxdepth 3` or pipe to `head` for large trees), and delete/move/copy paths outside `/workspace` (such as `/tmp` or `/skills`) with shell `rm`/`mv`/`cp -a` instead of the workspace file tools.")
    appendLine("  - `workspace_run_background`: start a long-running command that persists across tool calls and survives after the call returns (dev servers, long installs, file watchers, batch jobs); returns a task id. The command runs in the FOREGROUND of its own persistent process, so do NOT append `&`.")
    appendLine("  - `workspace_background_status`: check status and recent output of background tasks (all, or one by task id).")
    appendLine("  - `workspace_background_kill`: stop a background task by task id.")
    appendLine("- Prefer `workspace_shell` for tasks that standard Unix tools handle well, and prefer `workspace_edit_file` for targeted edits over rewriting whole files.")
    appendLine(fileLinksLine("/workspace", canOpen = true, showsImages = true))
    appendLine("- To preview web files in the browser, start a static server with `workspace_run_background` (for example `python3 -m http.server 8000`) and then open it, since file:// breaks ES modules and fetch.")
    appendLine("- The skills directory is mounted at `/skills` in this workspace and is also reachable from device file tools at the same `/skills/...` paths. Each skill is a subdirectory `/skills/<skill-name>/` containing a `SKILL.md` (with `name` and `description` frontmatter) plus any supporting files. Read a skill's `SKILL.md` before using it, and follow its instructions.")
    appendLine("- Files the user uploaded are mounted at `/upload`. Treat `/upload` as READ-ONLY: read uploaded files from `/upload/<file-name>`, but never modify, overwrite, or delete anything there. If you need to change an uploaded file, copy it into `/workspace` first and edit the copy.")
    val storageMounts = workspace.storageMountList()
    if (storageMounts.isNotEmpty()) {
        appendLine(
            "- The user mounted these directories from the phone's shared storage at the same paths, so files there are the user's real files (also visible to other apps). Be careful when modifying or deleting anything there:"
        )
        storageMounts.forEach { mount ->
            appendLine("  - `${mount.path}`")
        }
        // 注意: 共享存储 (FUSE) 拒绝建软链接, PRoot 的 link2symlink 用软链接模拟硬链接, 所以两种链接都会失败;
        // git 建硬链接失败后会改用重命名, 可以正常提交
        appendLine(
            "  These directories are on Android shared storage, which supports neither symbolic nor hard links. `ln` fails there with a permission error. Tools that rely on links (such as package managers that create symlinks) can break there, so run them in `/workspace` and copy the results back."
        )
    }
    if (!cwd.isNullOrBlank()) {
        appendLine("- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands.")
    }
    append("</workspace>")
}

/**
 * 远程 (SSH) 工作区的提示词：环境是宿主机而非 Rootfs，所以不提挂载点、技能/上传目录，
 * 也不提只跑在本地 Rootfs 进程里的后台任务，并显式提供 POSIX 后台脱离写法。
 */
private fun buildRemoteWorkspacePrompt(
    workspace: WorkspaceEntity,
    cwd: String?,
    distroName: String?,
    shellPath: String?,
    layout: WorkspaceLayout?,
    hostSummary: String? = null,
): String = buildString {
    val settings = workspace.sshSettings()
    val filesDir = layout?.workspaceDir ?: settings?.remoteDir ?: "the workspace directory"
    val address = settings?.let { "${it.username}@${it.host}:${it.port}" } ?: "a remote host"
    appendLine("<workspace>")
    appendLine("You have access to a persistent workspace named \"${workspace.name}\" on a real machine, reached over SSH as `$address`.")
    appendLine("- Its label is `${workspace.label()}`; use that label (not the plain name) as the 'workspace' parameter when targeting a workspace explicitly. Use workspace_list to see other workspaces and their labels.")
    appendLine("- The workspace directory is `$filesDir`. Use it as your working directory; files written there persist across turns of this conversation.")
    appendLine("- All paths passed to workspace tools must be absolute paths on that remote machine (for example `$filesDir/notes.md`). Local Rootfs mount paths (`/workspace`, `/upload`, `/skills`) do NOT exist on the remote host: chat uploads live on the phone at `/upload/<file>` (read with `read_file` or transfer with `ssh_upload`), the app skill directory on the phone is reachable with device tools at `/skills/<name>/` (`list_files`, `read_file`, `write_text_file`, `create_directory`) regardless of which workspace is bound, enabled skills can also be read with `skill_get_content`, and other device files (`/sdcard`) use device tools (`read_file`, `write_text_file`, `list_files`). Never create skill files on the remote host (for example `~/skills`) expecting the app to see them.")
    appendLine("- This is NOT a sandbox: commands run with the SSH user's real permissions and can affect other data and services on that machine. Do not make destructive or system-wide changes unless the user asks for them.")
    if (shellPath.isNullOrBlank()) {
        appendLine("- The remote machine is not reachable right now, so the workspace tools below will fail. If the user asks you to work in this workspace, tell them it is unreachable instead of retrying.")
    } else {
        distroName?.takeIf { it.isNotBlank() }?.let { appendLine("- The remote operating system is $it.") }
        hostSummary?.takeIf { it.isNotBlank() }?.let { appendLine("- Host probe: $it.") }
        appendLine("- Commands run with `$shellPath`; use POSIX-compatible syntax when it is `/bin/sh` and do not assume bash-only features.")
    }
    appendLine("- Available tools:")
    appendLine("  - `workspace_read_file`: read file contents.")
    appendLine("  - Credential files (`.env`, private keys, `*.p12` / `*.pfx` / `*.jks` / `*.keystore`) come back redacted or with the content withheld: never re-read one through the shell (`cat`, `base64`) to bypass that, and ask the user if the content is genuinely needed.")
    appendLine("  - `workspace_write_file` / `workspace_edit_file` / `workspace_apply_edits`: create files, or make precise edits to existing files.")
    appendLine("  - `workspace_delete_file` / `workspace_move_file` / `workspace_copy_file`: delete, move/rename, or copy files and directories inside `$filesDir` (overwrite defaults to false; delete asks for approval and supports dry_run).")
    appendLine("  - `diff_files`: compare two workspace files and return a unified diff.")
    appendLine("  - `workspace_create_folder`: create a directory (and missing parents).")
    appendLine("  - `workspace_read_folder`: recursively list a directory as an indented tree.")
    appendLine("  - `workspace_search_code`: search file contents for matching lines.")
    appendLine("  - `workspace_shell`: run shell commands on the remote machine (defaults to the workspace directory).")
    appendLine("- There is no find/glob tool: locate files by name with `workspace_shell`, e.g. `find $filesDir -name '*.kt' -print` (add `-maxdepth 3` or pipe to `head` for large trees), and delete/move/copy paths outside `$filesDir` with shell `rm`/`mv`/`cp -a` instead of the workspace file tools.")
    appendLine("- Prefer `workspace_shell` for tasks that standard Unix tools handle well, and prefer `workspace_edit_file` for targeted edits over rewriting whole files.")
    if (filesDir.startsWith("/")) appendLine(fileLinksLine(filesDir, canOpen = true, showsImages = false))
    appendLine("- Background task tools (`workspace_run_background` / `workspace_background_status` / `workspace_background_kill`) are available here and run on the remote machine. Judge completion by `status: exited` plus `exitCode`; do NOT trust `status: running` alone (a zombie process keeps old builds looking alive) — cross-check with `ps -ef | grep '[k]eyword'`. `workspace_background_status` returns the log tail only (see `droppedStdout` for how many bytes were cut); for the full log read the file at `log_path` (returned by status) with `workspace_read_file`, or grep it with `workspace_search_code`.")
    if (!cwd.isNullOrBlank()) {
        appendLine("- Current working directory: `$cwd`. Use this as the default context for file operations and shell commands.")
    }
    append("</workspace>")
}

/**
 * 已绑定 workspace 但 shell 未就绪 (DISABLED / INSTALLING / BROKEN): 工具不可用, 指导用户使其就绪。
 */
private fun buildWorkspaceNotReadyPrompt(workspace: WorkspaceEntity): String = buildString {
    appendLine("<workspace-setup>")
    appendLine("A workspace named \"${workspace.name}\" is bound to this assistant, but its Linux shell is not ready (status: ${workspace.shellStatus}), so the workspace tools (workspace_read_file, workspace_write_file, workspace_edit_file, workspace_create_folder, workspace_read_folder, workspace_shell, workspace_run_background, workspace_background_status, workspace_background_kill) are NOT available right now.")
    val howto = when {
        workspace.isSandbox() ->
            "this is a sandbox workspace whose session is not ready; ask them to open Extensions > Workspace, open this sandbox, check its session state (running/paused/lost) and provider settings, and reset the session there if it is lost (reset deletes files and is never done automatically)."
        workspace.isSsh() ->
            "this is a remote SSH workspace whose connection is not ready; ask them to open Extensions > Workspace, open this SSH workspace, verify the host/credentials, and save/test until the status shows Ready."
        workspace.shellStatus == WorkspaceShellStatus.INSTALLING.name ->
            "the rootfs is currently installing; ask them to wait for the install to finish, then send a new message."
        workspace.shellStatus == WorkspaceShellStatus.BROKEN.name ->
            "the rootfs is broken; ask them to open Extensions > Workspace, open this workspace, and reinstall/repair its rootfs until the shell status shows Ready."
        else ->
            "ask them to open Extensions > Workspace, open this workspace, and install its rootfs until the shell status shows Ready."
    }
    appendLine("If the user wants to use the workspace, explain in the user's language how to make it ready: $howto")
    appendLine("Do not claim to have workspace tools or attempt to call them until the shell status is Ready.")
    append("</workspace-setup>")
}

/**
 * 存在 workspace 但未绑定到当前助手: 工具不可用, 指导用户绑定。
 */
private fun buildWorkspaceUnboundPrompt(): String = buildString {
    appendLine("<workspace-setup>")
    appendLine("The user has a workspace, but none is bound to this assistant, so the workspace tools (workspace_read_file, workspace_write_file, workspace_edit_file, workspace_create_folder, workspace_read_folder, workspace_shell, workspace_run_background, workspace_background_status, workspace_background_kill) are NOT available.")
    appendLine("If the user asks to save files or run shell / Linux commands in a workspace, explain in the user's language how to enable it:")
    appendLine("1. Tap the + button in the chat input bar and select a workspace to bind it to this assistant.")
    appendLine("2. If that workspace's shell is not Ready yet, open Extensions > Workspace, open the workspace, and install its rootfs until the shell status shows Ready.")
    appendLine("Do not claim to have workspace tools or attempt to call them until a workspace is bound and its shell is Ready.")
    append("</workspace-setup>")
}

/**
 * 把 workspace 上下文插到最后一条 user 消息之前（纯函数，便于单测）。
 *
 * - 不改写 system 消息：prompt 缓存按前缀匹配，重写 system 会让下一轮请求的缓存整体失效。
 * - 无 user 消息（极端情况）时追加到末尾。
 * - 合成消息不落库，故无需去重：每轮请求的历史都从数据库重建，注入物不会累积。
 */
internal fun injectWorkspaceContext(
    messages: List<UIMessage>,
    fullPrompt: String,
): List<UIMessage> {
    val injected = UIMessage.user(fullPrompt).copy(isSynthetic = true)
    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    return if (lastUserIndex >= 0) {
        messages.toMutableList().apply { add(lastUserIndex, injected) }
    } else {
        messages + injected
    }
}

/**
 * 告诉模型怎么在回复里引用工作区文件，要和界面实际支持的写法一致。
 *
 * @param canOpen 界面能否打开这个工作区里的文件，目前只有主工作区可以
 * @param showsImages 图片从宿主机文件加载，远程/沙箱工作区没有本地文件，只能给链接
 */
internal fun fileLinksLine(dir: String, canOpen: Boolean, showsImages: Boolean): String {
    if (!canOpen) {
        return "- The user cannot open links to files in this workspace, so do not write any. " +
            "Mention the file path as plain text instead."
    }
    val images = if (showsImages) {
        "Show images inline with `![description]($dir/chart.png)`."
    } else {
        "Images in this workspace cannot be shown inline, so link to them as well."
    }
    return "- To hand a file to the user, link to it in your reply with its absolute path, " +
        "for example `[report.html]($dir/report.html)`. " +
        "The user can tap the link to open the file. " +
        "Put paths that contain spaces in angle brackets: `[my report](<$dir/my report.html>)`. $images"
}

/**
 * 绑定集介绍：主区之外还绑了哪些工作区，逐个给 label。
 *
 * 多区时 workspace_* 工具的 `workspace` 参数必填（enum 为绑定集 label），
 * 模型必须显式选区；不收紧可达范围，绑定集外的 label 仍可传。
 */
internal fun boundWorkspacesIntro(
    main: WorkspaceEntity,
    extraWorkspaces: List<WorkspaceEntity>,
): String {
    val extras = extraWorkspaces.filter { it.id != main.id }.distinctBy { it.id }
    if (extras.isEmpty()) return ""
    return buildString {
        appendLine()
        appendLine("<bound-workspaces>")
        appendLine("This conversation binds ${extras.size + 1} workspaces. The main workspace is `${main.label()}` (${workspaceKindLabel(main)}); the working directory, path completion and terminal follow it.")
        appendLine("Also bound:")
        extras.forEach { ws ->
            appendLine("- `${ws.label()}` (${workspaceKindLabel(ws)}, status: ${ws.shellStatus})")
        }
        appendLine("The 'workspace' parameter of workspace_* tools is REQUIRED while multiple workspaces are bound: always pass the label of the workspace you mean to operate on, never assume the main one. Agent tools without a 'workspace' parameter always operate on the main workspace.")
        appendLine("File links in your reply are only looked up in the main workspace. For files in the other bound workspaces, do not write links; mention the file path as plain text instead.")
        append("</bound-workspaces>")
    }
}
