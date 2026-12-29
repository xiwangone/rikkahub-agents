package me.rerere.rikkahub.subagent

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * Phase 11 — sub-agent run record. Lives in [SubAgentRegistry]'s in-memory map for the
 * lifetime of the app process. Persistence intentionally out of scope for v1: spec says
 * "Background sub-agents survive only as long as the parent process is alive" and
 * documents that user-visibly. WorkManager-backed persistence is a v2 concern.
 *
 * The run is FROZEN once it reaches a terminal status. Mutations are done by replacing
 * the entry in the registry's StateFlow rather than mutating in place.
 */
@Serializable
data class SubAgentRun(
    val id: String,
    val parentChatId: String?,         // the parent assistant chat that dispatched this — used for /stop cascade
    val parentAssistantId: String,
    val label: String,
    val task: String,
    val modelId: String?,              // null = inherited from parent
    val tools: List<String>?,          // null = inherited from parent
    val runInBackground: Boolean,
    val noResult: Boolean = false,   // #78/#79: suppress result text from encodeRun/parent notification
    val timeoutSeconds: Int,
    val maxTrips: Int,
    val status: SubAgentStatus,
    val result: String? = null,
    val error: String? = null,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    /** 输入侧命中缓存的 token 数（命中率 = cached / in）；用于成本判读 */
    val tokensCached: Long = 0,
    val tripCount: Int = 0,
    /** 实际生效的工作区（会话级覆盖解析后）；null = 继承父助手 */
    val workspaceId: String? = null,
    /** 实际生效的工具白名单；null = 继承父助手（未收窄） */
    val toolScope: List<String>? = null,
    /** 本次派发是否属于“提权”（含写/执行类工具，或显式继承全量） */
    val elevated: Boolean = false,
    /** 生效工作区与父会话相同 → 写入可能互相覆盖（互踩风险可见化） */
    val sameWorkspaceAsParent: Boolean = false,
    /** Run family sharing this registry: "subagent" (in-app) or "acp" (external agent on a saved SSH host). */
    val kind: String = "subagent",
    /** Saved SSH host name for kind="acp" runs; null for in-app sub-agents. */
    val hostName: String? = null,
)

@Serializable
enum class SubAgentStatus {
    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    CANCELLED,
}

object SubAgentDefaults {
    const val DEFAULT_TIMEOUT_SECONDS = 300
    const val MAX_TIMEOUT_SECONDS = 1800
    const val DEFAULT_MAX_TRIPS = 12
    const val MAX_MAX_TRIPS = 30
    const val MAX_LABEL_LENGTH = 60
    const val GLOBAL_CONCURRENCY_CAP = 30
    const val MIN_PER_ASSISTANT_CAP = 1
    const val MAX_PER_ASSISTANT_CAP = 8
    const val REGISTRY_LRU_CAP = 50

    /**
     * 子代理**默认**工具集：未显式指定时的最小权限集——**只读/检索 + 在自己的工作区内读写**。
     *
     * 设计动机：headless 会话的工具调用是**自动批准**的
     * （见 [me.rerere.rikkahub.data.ai.tools.HeadlessConversations] 的 auto-approve 集合），
     * 而子代理此前默认“继承父助手全量工具” → 派一个子代理等于交出「全量工具 + 免审批」。
     * 现在默认只给：只读/检索类，加上**工作区沙箱内**的读写类（工作区本身是隔离边界，
     * 写自己的沙箱不越权）；命令执行、SSH、系统文件（write_text_file 等）**不在**默认集内，
     * 要它们必须显式声明（dispatch 的 `tools`、或 profile 里写 `"*"` 继承父助手全量）。
     *
     * ⚠ 名字必须是与工具实际注册名**完全相等**的字符串（过滤是精确匹配，没有通配）。
     */
    val DEFAULT_SAFE_TOOL_SCOPE: List<String> = listOf(
        "workspace_read_file",
        "workspace_read_folder",
        "workspace_list",
        "workspace_search_code",
        "file_info",
        "read_file",
        "list_files",
        "find_files",
        "memory_search",
        "skill_get_content",
        "web_fetch",
        "subagent_list",
        "subagent_get",
        // 工作区内读写：工作区是隔离边界，默认允许子代理在自己的沙箱里产出文件。
        "workspace_write_file",
        "workspace_edit_file",
        "workspace_apply_edits",
        "workspace_create_folder",
        "workspace_move_file",
        "workspace_copy_file",
        // workspace_delete_file 不进默认集: 删除不可逆且默认审批, headless 自动批准
        // 会绕过它; 需要时显式声明。
    )

    /**
     * 出现其中任一工具即视为“提权”派发（回显 elevated）。
     *
     * 口径：**越过工作区沙箱**或**能执行/触达外部**者才算提权——命令执行、后台任务、SSH、
     * 系统文件读写（write_text_file 可写手机任意路径）。**工作区内的读写不算**：那仍在
     * 隔离边界内（互踩风险另有 `workspace_shared_with_parent` 单独标记）。
     */
    val ELEVATED_TOOL_NAMES: Set<String> = setOf(
        "workspace_shell",
        "workspace_run_background",
        "workspace_background_kill",
        "write_text_file",
        "termux_run_command",
        "ssh_exec",
        "ssh_exec_saved",
        "ssh_upload",
        "ssh_download",
    )

    /** 显式声明“继承父助手全量工具”的标记（逃生口）。 */
    const val TOOL_SCOPE_INHERIT_ALL = "*"

    /** Default system prompt used when the assistant's per-sub-agent prompt is empty. */
    val DEFAULT_SYSTEM_PROMPT = """
        You are a focused sub-agent dispatched by a parent assistant to complete a single
        task and return a concise summary.

        Rules:
        - Stay tightly scoped to the task you were given. Do not expand scope.
        - Use tools to gather facts before answering when accuracy matters.
        - Do NOT narrate progress step by step and do not emit progress lines. The parent
          only receives your FINAL message; intermediate narration is wasted tokens.
        - End with one short structured summary: what you did, what you found, and where any
          artifacts are (file paths). Aim for 100-500 words unless the task asks otherwise.
        - If the task is impossible, return a single short paragraph explaining why.
        - Do not ask the parent for clarification - make the best judgment call you can
          and proceed.
    """.trimIndent()
}

@Serializable
data class SubAgentRequest(
    val task: String,
    val modelId: String? = null,
    /**
     * #36: name of a configured [SubAgentProfile], resolved case-insensitively by
     * [SubAgentProfileResolver]. `modelId` above wins over the profile's model when both are
     * given; see [SubAgentEngine.executeRun].
     */
    val agentName: String? = null,
    val systemPrompt: String? = null,
    val tools: List<String>? = null,
    val runInBackground: Boolean = false,
    val noResult: Boolean = false,
    val timeoutSeconds: Int = SubAgentDefaults.DEFAULT_TIMEOUT_SECONDS,
    val maxTrips: Int = SubAgentDefaults.DEFAULT_MAX_TRIPS,
    val label: String? = null,
    /**
     * 会话级工作区覆盖（工作区 uuid 字符串）。优先级：request.workspaceId > profile.workspaceId >
     * 父助手的工作区。子代理因此可以跑在与父对话隔离的工作区里（P45/P46 的隔离从惯例变成配置项）。
     */
    val workspaceId: String? = null,
)

object SubAgentRequestValidator {

    sealed class Result {
        data class Ok(val request: SubAgentRequest) : Result()
        data class Reject(val error: String, val detail: String) : Result()
    }

    fun validate(request: SubAgentRequest): Result {
        val task = request.task.trim()
        if (task.isEmpty()) {
            return Result.Reject("invalid_task", "task is required and may not be blank")
        }
        if (request.timeoutSeconds < 1) {
            return Result.Reject(
                "invalid_timeout",
                "timeout_seconds must be at least 1; got ${request.timeoutSeconds}"
            )
        }
        if (request.timeoutSeconds > SubAgentDefaults.MAX_TIMEOUT_SECONDS) {
            return Result.Reject(
                "invalid_timeout",
                "timeout_seconds exceeds max ${SubAgentDefaults.MAX_TIMEOUT_SECONDS}; got ${request.timeoutSeconds}"
            )
        }
        if (request.maxTrips < 1) {
            return Result.Reject(
                "invalid_max_trips",
                "max_trips must be at least 1; got ${request.maxTrips}"
            )
        }
        if (request.maxTrips > SubAgentDefaults.MAX_MAX_TRIPS) {
            return Result.Reject(
                "invalid_max_trips",
                "max_trips exceeds max ${SubAgentDefaults.MAX_MAX_TRIPS}; got ${request.maxTrips}"
            )
        }
        request.label?.let {
            if (it.length > SubAgentDefaults.MAX_LABEL_LENGTH) {
                return Result.Reject(
                    "invalid_label",
                    "label exceeds ${SubAgentDefaults.MAX_LABEL_LENGTH} chars; got ${it.length}"
                )
            }
        }
        return Result.Ok(request.copy(task = task))
    }
}

/**
 * #36: a named, reusable sub-agent configuration - a name, description, custom system
 * prompt and model, defined once in settings so the dispatching model can pick a specialist by
 * NAME instead of memorizing a model uuid. Resolved by [SubAgentProfileResolver]. `modelId` null
 * means the profile itself defers to the parent's model, mirroring the "null = inherit"
 * convention already used by [SubAgentRequest.modelId].
 */
@Serializable
data class SubAgentProfile(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val description: String = "",
    val systemPrompt: String = "",
    val modelId: Uuid? = null,
    val enabled: Boolean = true,
    /** 该 profile 默认使用的工作区；null = 跟随父助手 */
    val workspaceId: Uuid? = null,
    /**
     * 该 profile 默认的工具白名单（只减不增）。
     *
     * null/空 = 落到 [SubAgentDefaults.DEFAULT_SAFE_TOOL_SCOPE]（工作区内读写），**不是**
     * 继承父助手全量；要继承全量请显式写 `["*"]`。
     */
    val toolScope: List<String>? = null,
)
