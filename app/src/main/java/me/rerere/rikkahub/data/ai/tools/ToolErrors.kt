package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.ui.UIMessagePart

/**
 * 工具错误信封的 app 侧门面（v2，JSON-RPC 2.0 对齐）。
 *
 * JSON 构建由 ai 内核层的 `me.rerere.ai.agent.ToolErrorEnvelope` 实现；本对象保留
 * 业务码 → (code, recovery) 映射表与便捷 API。
 *
 * 形状（对齐 JSON-RPC 2.0 §5.1 Error Object，https://www.jsonrpc.org/specification）：
 * ```json
 * {"code": -32602, "message": "x and y are required", "data": {"error": "invalid_argument", "recovery": "fix_param"}}
 * ```
 * - `code`：整数。JSON-RPC 标准码（-32700/-32600/-32601/-32602/-32603）与 MCP 扩展码
 *   （-32000/-32002/-32800/-32801，见 MCP 2024-11-05 规范）。映射不到标准码的归入
 *   -32000（server error，规范保留给实现自定义），细粒度业务码放在 `data.error`。
 * - `message`：一句话人类可读原因。
 * - `data.error`：细粒度业务码（沿用本仓库既有 snake_case 词汇）。
 * - `data.recovery`：`retry` / `fix_param` / `abort`，语义对齐 gRPC status code
 *   （https://grpc.io/docs/guides/status-codes/）：
 *   - `retry` ← UNAVAILABLE / RESOURCE_EXHAUSTED / DEADLINE_EXCEEDED：瞬时故障，可退避重试；
 *   - `fix_param` ← INVALID_ARGUMENT / NOT_FOUND / OUT_OF_RANGE / FAILED_PRECONDITION：
 *     调用方可修复（改参、换标识、先修环境），修好再调，不要无脑重试；
 *   - `abort` ← PERMISSION_DENIED / UNIMPLEMENTED / INTERNAL / CANCELLED / DATA_LOSS /
 *     UNAUTHENTICATED：重试无意义，放弃并上报。
 * - `data.retryable`：由 recovery 派生（`recovery == "retry"`），供调用方直接判读；
 *   recovery 缺省时不产出。保留键，extra 不得覆盖。
 * - `data.hint`：可选，下一步可执行动作（没有就不给）。
 * - `data.next_action`：由 recovery（缺省时由 code）派生的下一步动作枚举
 *   （retry_same_call / fix_parameters_then_retry / choose_another_tool /
 *   reduce_input_then_retry / stop_and_report），保留键，extra 不得覆盖。
 * - 成功结果的 `applied`：实际生效项列表，由装配层包装器为顶层
 *   `success`/`ok` 为 true（或部分成功）的 JSON 结果补入，旧消费者忽略。
 * - `data` 其余键为透传上下文（如 `current`、`available`），不得覆盖保留键。
 *
 * 与 MCP 的对应关系：MCP 规定"工具执行失败"是 `isError: true` 的 result 而非协议层
 * JSON-RPC error（协议 error 调用方无法恢复，工具 error 模型可以自纠）。
 * 本仓库工具为进程内调用、无 JSON-RPC 传输层，因此直接以 JSON-RPC error object
 * 形状作为工具结果返回给模型——模型视角下它就是一次"可自纠的失败"。
 *
 * [categoryFor] / [recoveryFor] 是 snake_case 业务码到（code, recovery）的**唯一映射表**；
 * 迁移脚本从本文件解析该表，保证 Kotlin 与迁移逻辑同源。
 *
 * v2 变更：v1 扁平形状 `{"error","detail","recovery"}` 已整体迁移到本形状——合成输出
 * 不再产扁平形状；`LocalToolOption.appendHumanErrorToToolResult` 仍保留一条扁平输入分支，
 * 只做兼容（给工具自产的扁平输出补 `human_error`），不产新扁平形状。
 *
 * 参考：
 * - JSON-RPC 2.0 Specification §5.1：https://www.jsonrpc.org/specification
 * - MCP 规范（错误码）：https://spec.modelcontextprotocol.io
 * - gRPC Status Codes：https://grpc.io/docs/guides/status-codes/
 * - LangChain 动态工具选择：https://langchain-ai.github.io/langgraph/how-tos/many-tools/
 * - LangChain4j Tool Search：https://docs.langchain4j.dev/tutorials/tools
 */
@Suppress("TooManyFunctions")
object ToolErrors {
    // ---- JSON-RPC 2.0 §5.1 标准码 ----
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603

    // ---- MCP 扩展码 ----
    /** 实现自定义错误的通用桶：映射不到标准码的归入此处，细粒度见 data.error。 */
    const val SERVER_ERROR = -32000
    /** MCP：请求的资源不存在。 */
    const val RESOURCE_NOT_FOUND = -32002
    /** MCP：请求被取消。 */
    const val REQUEST_CANCELLED = -32800
    /** MCP：内容超限。 */
    const val CONTENT_TOO_LARGE = -32801

    // ---- data.error 细粒度业务码（沿用既有 snake_case 词汇） ----
    const val INVALID_ARGUMENT = "invalid_argument"
    const val INVALID_PATH = "invalid_path"
    const val NOT_FOUND = "not_found"
    const val PERMISSION_DENIED = "permission_denied"

    /**
     * 撞上 agent 安全底线（hardline floor）。**不是权限问题** —— 任何授权/白名单都无法放行，
     * 与 [PERMISSION_DENIED] 区分开，调用方（含模型）才能正确决定「换参数重试」还是「放弃」。
     */
    const val HARDLINE_BLOCKED = "hardline_blocked"
    const val UNSUPPORTED = "unsupported"
    const val TIMEOUT = "timeout"
    const val INTERNAL = "internal_error"

    /** 执行期抛异常时的统一码。 */
    const val TOOL_FAILED = "tool_failed"

    /** 生成失败：模型生成（5xx / 解析失败）中途失败，工具根本没跑。 */
    const val GENERATION_FAILED = "generation_failed"

    /** 工具调用被中断：从未开始，或开始过但结果没回来。 */
    const val INTERRUPTED = "interrupted"

    /** 单次工具执行撞上墙钟预算（未开始 / 执行中被取消）。 */
    const val TOOL_CANCELLED_WALL_CLOCK = "tool_cancelled_wall_clock"

    /** 本轮预算进入收尾窗口，工具在开始前被拦下：明确未执行、无副作用。 */
    const val TURN_BUDGET_EXHAUSTED = "turn_budget_exhausted"

    // ---- data.recovery（gRPC 对齐，见文件头） ----
    const val RECOVERY_RETRY = "retry"
    const val RECOVERY_FIX_PARAM = "fix_param"
    const val RECOVERY_ABORT = "abort"

    /**
     * 业务码 → JSON-RPC 分类码。未列出的默认 [SERVER_ERROR]。
     * 注意：本表是 [categoryFor] 的唯一数据源，迁移脚本从此处解析。
     */
    // CATEGORY_MAP_BEGIN
    private val CATEGORY_MAP: Map<String, Int> = mapOf(
        // -- INVALID_PARAMS：参数校验失败 --
        "invalid_argument" to INVALID_PARAMS,
        "invalid_value" to INVALID_PARAMS,
        "invalid_namespace" to INVALID_PARAMS,
        "invalid_package" to INVALID_PARAMS,
        "invalid_mode" to INVALID_PARAMS,
        "invalid_encoding" to INVALID_PARAMS,
        "encoding_unmappable" to INVALID_PARAMS,
        "global_cap_reached" to SERVER_ERROR,
        "acp_background_unavailable" to SERVER_ERROR,
        "invalid_key" to INVALID_PARAMS,
        "invalid_count" to INVALID_PARAMS,
        "invalid_pos" to INVALID_PARAMS,
        "invalid_range" to INVALID_PARAMS,
        "missing_path" to INVALID_PARAMS,
        "missing_required_arg" to INVALID_PARAMS,
        "missing_text" to INVALID_PARAMS,
        "missing_count" to INVALID_PARAMS,
        "missing_pos" to INVALID_PARAMS,
        "missing_start" to INVALID_PARAMS,
        "missing_end" to INVALID_PARAMS,
        "nth_out_of_range" to INVALID_PARAMS,
        "bad_url" to INVALID_PARAMS,
        "bad_request" to INVALID_PARAMS,
        "scheme_not_allowed" to INVALID_PARAMS,
        "backup_password_missing" to INVALID_PARAMS,
        "js_parse_failed" to INVALID_PARAMS,
        "not_a_directory" to INVALID_PARAMS,
        "unsafe_zip_entry" to INVALID_PARAMS,
        "invalid_zip" to INVALID_PARAMS,
        // -- METHOD_NOT_FOUND：未知工具/方法 --
        "unknown_tool" to METHOD_NOT_FOUND,
        "no_handler" to METHOD_NOT_FOUND,
        "bad_method" to METHOD_NOT_FOUND,
        // -- PARSE_ERROR：参数 JSON 解析失败 --
        "invalid_tool_args" to PARSE_ERROR,
        // -- INTERNAL_ERROR：执行期异常 --
        "internal_error" to INTERNAL_ERROR,
        "tool_failed" to INTERNAL_ERROR,
        "tool_exception" to INTERNAL_ERROR,
        "exec_failed" to INTERNAL_ERROR,
        "shizuku_call_failed" to INTERNAL_ERROR,
        "shizuku_bad_response" to INTERNAL_ERROR,
        "termux_run_failed" to INTERNAL_ERROR,
        "send_failed" to INTERNAL_ERROR,
        "launch_failed" to INTERNAL_ERROR,
        "open_failed" to INTERNAL_ERROR,
        "write_failed" to INTERNAL_ERROR,
        "dispatch_failed" to INTERNAL_ERROR,
        "check_failed" to INTERNAL_ERROR,
        // -- RESOURCE_NOT_FOUND：资源不存在 --
        "not_found" to RESOURCE_NOT_FOUND,
        "no_match" to RESOURCE_NOT_FOUND,
        "no_active_window" to RESOURCE_NOT_FOUND,
        "no_clickable_ancestor" to RESOURCE_NOT_FOUND,
        "wrong_foreground_app" to RESOURCE_NOT_FOUND,
        "conversation_not_found" to RESOURCE_NOT_FOUND,
        "package_not_found" to RESOURCE_NOT_FOUND,
        "skill_not_found" to RESOURCE_NOT_FOUND,
        "preset_not_found" to RESOURCE_NOT_FOUND,
        "no_session" to RESOURCE_NOT_FOUND,
        "browser_session_owner_mismatch" to RESOURCE_NOT_FOUND,
        "no_launch_intent" to RESOURCE_NOT_FOUND,
        "source_unreadable" to RESOURCE_NOT_FOUND,
        "parent_missing" to RESOURCE_NOT_FOUND,
        // -- REQUEST_CANCELLED：取消 --
        "user_cancelled" to REQUEST_CANCELLED,
        "tool_cancelled_wall_clock" to REQUEST_CANCELLED,
        "interrupted" to REQUEST_CANCELLED,
        "turn_budget_exhausted" to REQUEST_CANCELLED,
        // -- CONTENT_TOO_LARGE：内容超限 --
        "file_too_large_for_telegram_bot" to CONTENT_TOO_LARGE,
        "skill_file_too_large" to CONTENT_TOO_LARGE,
        // -- SERVER_ERROR：实现自定义桶（无更具体的标准码） --
        "hardline_blocked" to SERVER_ERROR,
        "generation_failed" to SERVER_ERROR,
        "preset_file_corrupted" to SERVER_ERROR,
        // ---- 批量登记：全仓信封助手字面量码扫描补齐（guard test 防漂移） ----
        // -- INVALID_PARAMS：参数校验失败（missing_*/invalid_*/bad_* 等） --
        "ambiguous_action" to INVALID_PARAMS,
        "bad_action" to INVALID_PARAMS,
        "bad_action_shape" to INVALID_PARAMS,
        "bad_base64" to INVALID_PARAMS,
        "bad_condition_shape" to INVALID_PARAMS,
        "bad_extract_mode" to INVALID_PARAMS,
        "bad_posture" to INVALID_PARAMS,
        "bad_posture_json" to INVALID_PARAMS,
        "bad_regex" to INVALID_PARAMS,
        "bad_task_auth" to INVALID_PARAMS,
        "conflicting_args" to INVALID_PARAMS,
        "content_uri_in_batch" to INVALID_PARAMS,
        "credential_type_mismatch" to INVALID_PARAMS,
        "edit_anchor_problem" to INVALID_PARAMS,
        "empty_actions" to INVALID_PARAMS,
        "empty_file" to INVALID_PARAMS,
        "invalid_condition" to INVALID_PARAMS,
        "invalid_cooldown" to INVALID_PARAMS,
        "invalid_daily_cap" to INVALID_PARAMS,
        "invalid_destination" to INVALID_PARAMS, // 目录移入自身子树，目标参数本身不合法
        "invalid_enabled" to INVALID_PARAMS,
        "invalid_header_name" to INVALID_PARAMS,
        "invalid_header_value" to INVALID_PARAMS,
        "invalid_id" to INVALID_PARAMS,
        "invalid_label" to INVALID_PARAMS,
        "invalid_max_trips" to INVALID_PARAMS,
        "invalid_name" to INVALID_PARAMS,
        "invalid_needs_approval" to INVALID_PARAMS,
        "invalid_package_name" to INVALID_PARAMS,
        "invalid_path" to INVALID_PARAMS, // 路径参数本身不合法（缺失/越界形状），归参数错误而非资源不存在
        "invalid_path_entry" to INVALID_PARAMS,
        "invalid_script_path" to INVALID_PARAMS,
        "invalid_state" to INVALID_PARAMS,
        "invalid_task" to INVALID_PARAMS,
        "invalid_timeout" to INVALID_PARAMS,
        "invalid_tool_name" to INVALID_PARAMS,
        "invalid_totp_seed" to INVALID_PARAMS,
        "invalid_transport" to INVALID_PARAMS,
        "invalid_trigger" to INVALID_PARAMS,
        "invalid_url" to INVALID_PARAMS,
        "is_directory" to INVALID_PARAMS,
        "loopback_in_headless_context" to INVALID_PARAMS,
        "missing_action" to INVALID_PARAMS,
        "missing_actions" to INVALID_PARAMS,
        "missing_command" to INVALID_PARAMS,
        "missing_condition_type" to INVALID_PARAMS,
        "missing_content" to INVALID_PARAMS,
        "missing_definition" to INVALID_PARAMS,
        "missing_dst" to INVALID_PARAMS,
        "missing_enabled" to INVALID_PARAMS,
        "missing_host" to INVALID_PARAMS,
        "missing_id" to INVALID_PARAMS,
        "missing_keyword" to INVALID_PARAMS,
        "missing_label" to INVALID_PARAMS,
        "missing_name" to INVALID_PARAMS,
        "missing_new_text" to INVALID_PARAMS,
        "missing_param" to INVALID_PARAMS,
        "missing_paths" to INVALID_PARAMS,
        "missing_phone_number" to INVALID_PARAMS,
        "missing_query" to INVALID_PARAMS,
        "missing_root" to INVALID_PARAMS,
        "missing_script_id" to INVALID_PARAMS,
        "missing_session_id" to INVALID_PARAMS,
        "missing_skill_name" to INVALID_PARAMS,
        "missing_source_url" to INVALID_PARAMS,
        "missing_src" to INVALID_PARAMS,
        "missing_title" to INVALID_PARAMS,
        "missing_to" to INVALID_PARAMS,
        "missing_tool" to INVALID_PARAMS,
        "missing_trigger" to INVALID_PARAMS,
        "missing_trigger_type" to INVALID_PARAMS,
        "missing_url" to INVALID_PARAMS,
        "no_action" to INVALID_PARAMS,
        "not_an_image" to INVALID_PARAMS,
        "not_an_object" to INVALID_PARAMS,
        "not_utf8" to INVALID_PARAMS,
        "offset_out_of_range" to INVALID_PARAMS,
        "path_outside_skill" to INVALID_PARAMS,
        "requires_input" to INVALID_PARAMS,
        "script_not_declared" to INVALID_PARAMS,
        "skill_metadata_invalid" to INVALID_PARAMS,
        "source_equals_destination" to INVALID_PARAMS, // 源与目标同一文件，改目标后重试
        "ssh_certificate_invalid" to INVALID_PARAMS,
        "too_many_actions" to INVALID_PARAMS,
        "too_many_headers" to INVALID_PARAMS,
        "too_many_paths" to INVALID_PARAMS,
        "unsupported_url_scheme" to INVALID_PARAMS,
        // -- METHOD_NOT_FOUND：未知工具（unknown_tool 类） --
        "tool_not_found" to METHOD_NOT_FOUND,
        "unknown_tool_name" to METHOD_NOT_FOUND,
        // -- PARSE_ERROR：参数 JSON 解析失败 --
        "invalid_json" to PARSE_ERROR,
        // -- RESOURCE_NOT_FOUND：资源不存在（*_not_found/unknown_*/ *_missing） --
        "acp_approval_snapshot_missing" to RESOURCE_NOT_FOUND,
        "credential_missing" to RESOURCE_NOT_FOUND,
        "ffmpeg_missing" to RESOURCE_NOT_FOUND,
        "file_not_found" to RESOURCE_NOT_FOUND,
        "memory_record_not_found" to RESOURCE_NOT_FOUND,
        "no_conversation" to RESOURCE_NOT_FOUND,
        "no_history_entry" to RESOURCE_NOT_FOUND,
        "script_not_found" to RESOURCE_NOT_FOUND,
        "secret_not_found" to RESOURCE_NOT_FOUND,
        "session_not_found" to RESOURCE_NOT_FOUND,
        "skill_body_not_found" to RESOURCE_NOT_FOUND,
        "skill_file_not_found" to RESOURCE_NOT_FOUND,
        "unknown_action" to RESOURCE_NOT_FOUND,
        "unknown_condition_type" to RESOURCE_NOT_FOUND,
        "unknown_id" to RESOURCE_NOT_FOUND,
        "unknown_mcp_server_id" to RESOURCE_NOT_FOUND,
        "unknown_preset" to RESOURCE_NOT_FOUND,
        "unknown_trigger_type" to RESOURCE_NOT_FOUND,
        "whisper_model_missing" to RESOURCE_NOT_FOUND,
        // -- CONTENT_TOO_LARGE：内容超限（*_too_large 与解压总量上限） --
        "content_too_large" to CONTENT_TOO_LARGE,
        "data_too_large" to CONTENT_TOO_LARGE,
        "file_too_large" to CONTENT_TOO_LARGE,
        "payload_too_large" to CONTENT_TOO_LARGE,
        "total_cap_reached" to CONTENT_TOO_LARGE,
        "zip_bomb" to CONTENT_TOO_LARGE,
        // -- INTERNAL_ERROR：执行期异常（*_failed/*_error） --
        "acp_connect_failed" to INTERNAL_ERROR,
        "bind_failed" to INTERNAL_ERROR,
        "browser_launch_failed" to INTERNAL_ERROR,
        "clipboard_write_failed" to INTERNAL_ERROR,
        "connect_failed" to INTERNAL_ERROR,
        "create_failed" to INTERNAL_ERROR,
        "decode_failed" to INTERNAL_ERROR,
        "delete_failed" to INTERNAL_ERROR,
        "ffmpeg_conversion_failed" to INTERNAL_ERROR,
        "fileprovider_failed" to INTERNAL_ERROR,
        "http_request_failed" to INTERNAL_ERROR,
        "io_error" to INTERNAL_ERROR,
        "js_error" to INTERNAL_ERROR,
        "js_failed" to INTERNAL_ERROR,
        "js_no_callback" to INTERNAL_ERROR,
        "js_no_result" to INTERNAL_ERROR,
        "keyboard_operation_failed" to INTERNAL_ERROR,
        "list_failed" to INTERNAL_ERROR,
        "mcp_tool_error" to INTERNAL_ERROR,
        "mkdir_failed" to INTERNAL_ERROR,
        "origin_record_failed" to INTERNAL_ERROR,
        "output_failed" to INTERNAL_ERROR,
        "persist_failed" to INTERNAL_ERROR,
        "read_failed" to INTERNAL_ERROR,
        "readability_failed" to INTERNAL_ERROR,
        "save_failed" to INTERNAL_ERROR,
        "screenshot_failed" to INTERNAL_ERROR,
        "script_anomaly" to INTERNAL_ERROR,
        "session_start_failed" to INTERNAL_ERROR,
        "share_launch_failed" to INTERNAL_ERROR,
        "shizuku_bind_failed" to INTERNAL_ERROR,
        "ssh_execution_failed" to INTERNAL_ERROR,
        "termux_error" to INTERNAL_ERROR,
        "trash_failed" to INTERNAL_ERROR, // 移入回收站失败，未删除任何内容
        "unzip_failed" to INTERNAL_ERROR,
        "whisper_failed" to INTERNAL_ERROR,
        "zip_failed" to INTERNAL_ERROR,
        // -- SERVER_ERROR：实现自定义桶：前置条件/授权/状态冲突/服务不可用等无更具体标准码者 --
        "acp_not_configured" to SERVER_ERROR,
        "acp_not_enabled" to SERVER_ERROR,
        "acp_target_changed" to SERVER_ERROR,
        "activity_not_exported" to SERVER_ERROR,
        "ai_automation_mode_disabled" to SERVER_ERROR,
        "already_exists" to SERVER_ERROR, // 目标已存在（前置条件冲突），无标准码归自定义桶，fix_param 见 recovery 表
        "already_in_trash" to SERVER_ERROR,
        "app_api_too_old" to SERVER_ERROR,
        "append_unsupported" to SERVER_ERROR,
        "ask_user_unavailable" to SERVER_ERROR,
        "auth_failed" to SERVER_ERROR,
        "authorization_required" to SERVER_ERROR, // 需先完成授权（前置条件），无标准码归自定义桶，fix_param 见 recovery 表
        "blocked_address" to SERVER_ERROR,
        "blocked_app" to SERVER_ERROR,
        "blocked_by_safety_floor" to SERVER_ERROR,
        "blocked_private_address" to SERVER_ERROR,
        "browser_busy" to SERVER_ERROR,
        "browser_not_open" to SERVER_ERROR,
        "browser_session_lost" to SERVER_ERROR,
        "browser_task_timeout" to SERVER_ERROR,
        "builtin_skill" to SERVER_ERROR,
        "channel_blocked" to SERVER_ERROR,
        "clipboard_unavailable" to SERVER_ERROR,
        "command_timeout" to SERVER_ERROR,
        "credential_unavailable" to SERVER_ERROR,
        "destination_exists" to SERVER_ERROR,
        "destination_unwritable" to SERVER_ERROR,
        "directory_not_granted" to SERVER_ERROR,
        "edit_unsupported" to SERVER_ERROR,
        "empty_extraction" to SERVER_ERROR,
        "empty_transcript" to SERVER_ERROR,
        "entry_exists" to SERVER_ERROR,
        "file_exists" to SERVER_ERROR,
        "hardware_unavailable" to SERVER_ERROR,
        "host_identity_changed" to SERVER_ERROR,
        "host_key_changed" to SERVER_ERROR,
        "id_conflict" to SERVER_ERROR,
        "job_disabled" to SERVER_ERROR,
        "key_not_whitelisted" to SERVER_ERROR,
        "keyboard_api_too_old" to SERVER_ERROR,
        "keyboard_bind_refused" to SERVER_ERROR,
        "keyboard_cert_mismatch" to SERVER_ERROR,
        "keyboard_not_active" to SERVER_ERROR,
        "keyboard_not_enabled" to SERVER_ERROR,
        "keyboard_not_installed" to SERVER_ERROR,
        "keyboard_signature_incompatible" to SERVER_ERROR,
        "keyboard_operation_outcome_unknown" to SERVER_ERROR,
        "launch_did_not_focus" to SERVER_ERROR,
        "listener_unavailable" to SERVER_ERROR,
        "listing_not_supported" to SERVER_ERROR,
        "loop_detected" to SERVER_ERROR,
        "mcp_server_busy" to SERVER_ERROR,
        "name_already_in_use" to SERVER_ERROR,
        "navigation_not_ready" to SERVER_ERROR,
        "network_error" to SERVER_ERROR,
        "no_biometrics_enrolled" to SERVER_ERROR,
        "no_recursion" to SERVER_ERROR,
        "node_not_editable" to SERVER_ERROR,
        "not_empty" to SERVER_ERROR,
        "not_in_trash" to SERVER_ERROR,
        "notification_listener_not_bound" to SERVER_ERROR,
        "op_not_whitelisted" to SERVER_ERROR,
        "partial_delete" to SERVER_ERROR,
        "path_blocked" to SERVER_ERROR,
        "permission_denied" to SERVER_ERROR, // 无 JSON-RPC/MCP 对应码（gRPC PERMISSION_DENIED），归自定义桶，abort 见 recovery 表
        "preset_empty" to SERVER_ERROR,
        "query_unavailable" to SERVER_ERROR,
        "s3_not_configured" to SERVER_ERROR,
        "screenshot_unavailable" to SERVER_ERROR,
        "script_changed_since_approval" to SERVER_ERROR,
        "search_failed" to SERVER_ERROR,
        "server_disabled" to SERVER_ERROR,
        "service_unavailable" to SERVER_ERROR,
        "shizuku_not_installed" to SERVER_ERROR,
        "shizuku_not_running" to SERVER_ERROR,
        "shizuku_permission_denied" to SERVER_ERROR,
        "shizuku_version_too_old" to SERVER_ERROR,
        "skill_not_enabled" to SERVER_ERROR,
        "state_changed" to SERVER_ERROR,
        "target_changed" to SERVER_ERROR,
        "tcp_unreachable" to SERVER_ERROR,
        "termux_not_installed" to SERVER_ERROR,
        "termux_permission_denied" to SERVER_ERROR,
        "termux_permission_not_granted" to SERVER_ERROR,
        "termux_timeout" to SERVER_ERROR,
        "timeout" to SERVER_ERROR, // 无标准超时码（REQUEST_CANCELLED 是取消而非截止），归自定义桶，retry 见 recovery 表
        "token_invalid" to SERVER_ERROR,
        "too_many_sessions" to SERVER_ERROR,
        "tool_schema_not_loaded" to SERVER_ERROR,
        "tool_timeout" to SERVER_ERROR,
        "unsupported" to SERVER_ERROR, // 操作不被支持（gRPC UNIMPLEMENTED），无标准码归自定义桶，abort 见 recovery 表
        "unsupported_transport" to SERVER_ERROR,
        "use_permanent_delete_tool" to SERVER_ERROR,
        "vault_locked" to SERVER_ERROR,
        "vault_not_authorized" to SERVER_ERROR,
        "webdav_not_configured" to SERVER_ERROR,
        "whisper_not_installed" to SERVER_ERROR,
        "workflow_chaining_disabled" to SERVER_ERROR,
    )
    // CATEGORY_MAP_END

    /**
     * 业务码 → recovery。未列出的默认 [RECOVERY_FIX_PARAM]
     * （大多数工具错误调用方可修复；瞬时故障与权限/取消类需显式标注）。
     * 注意：本表是 [recoveryFor] 的唯一数据源，迁移脚本从此处解析。
     */
    // RECOVERY_MAP_BEGIN
    private val RECOVERY_MAP: Map<String, String> = mapOf(
        // -- retry：瞬时故障（gRPC UNAVAILABLE / RESOURCE_EXHAUSTED / DEADLINE_EXCEEDED） --
        "timeout" to RECOVERY_RETRY,
        "command_timeout" to RECOVERY_RETRY,
        "tool_timeout" to RECOVERY_RETRY,
        "browser_task_timeout" to RECOVERY_RETRY,
        "network_error" to RECOVERY_RETRY,
        "connect_failed" to RECOVERY_RETRY,
        "tcp_unreachable" to RECOVERY_RETRY,
        "sftp_get_failed" to RECOVERY_RETRY,
        "sftp_put_failed" to RECOVERY_RETRY,
        "browser_busy" to RECOVERY_RETRY,
        "mcp_server_busy" to RECOVERY_RETRY,
        "another_recording_in_progress" to RECOVERY_RETRY,
        "screenshot_unavailable" to RECOVERY_RETRY,
        "launch_did_not_focus" to RECOVERY_RETRY,
        "browser_launch_failed" to RECOVERY_RETRY,
        "tool_schema_not_loaded" to RECOVERY_RETRY,
        "generation_failed" to RECOVERY_RETRY,
        // 收尾窗口拦下的工具从未执行、无副作用，下一轮预算重置后重试安全。
        "turn_budget_exhausted" to RECOVERY_RETRY,
        // -- abort：重试无意义（gRPC PERMISSION_DENIED / UNIMPLEMENTED / INTERNAL /
        // -- CANCELLED / DATA_LOSS / UNAUTHENTICATED） --
        "permission_denied" to RECOVERY_ABORT,
        "hardline_blocked" to RECOVERY_ABORT,
        "NO_PERMISSION" to RECOVERY_ABORT,
        "shizuku_permission_denied" to RECOVERY_ABORT,
        "termux_permission_denied" to RECOVERY_ABORT,
        "termux_permission_not_granted" to RECOVERY_ABORT,
        "key_not_whitelisted" to RECOVERY_ABORT,
        "op_not_whitelisted" to RECOVERY_ABORT,
        "directory_not_granted" to RECOVERY_ABORT,
        "auth_failed" to RECOVERY_ABORT,
        "token_invalid" to RECOVERY_ABORT,
        "host_key_changed" to RECOVERY_ABORT,
        "saved_host_has_no_usable_credentials" to RECOVERY_ABORT,
        "user_cancelled" to RECOVERY_ABORT,
        "tool_cancelled_wall_clock" to RECOVERY_ABORT,
        // "interrupted" 默认 abort（状态未知时盲目重试危险）；从未开始的一路在调用点
        // 显式传 retry（什么都没发生，重试安全），见 abandonUnexecutedTools。
        "interrupted" to RECOVERY_ABORT,
        "loop_detected" to RECOVERY_ABORT,
        "unknown_tool" to RECOVERY_ABORT,
        "no_handler" to RECOVERY_ABORT,
        "bad_method" to RECOVERY_ABORT,
        "internal_error" to RECOVERY_ABORT,
        "tool_failed" to RECOVERY_ABORT,
        "tool_exception" to RECOVERY_ABORT,
        "exec_failed" to RECOVERY_ABORT,
        "shizuku_call_failed" to RECOVERY_ABORT,
        "shizuku_bad_response" to RECOVERY_ABORT,
        "termux_run_failed" to RECOVERY_ABORT,
        "send_failed" to RECOVERY_ABORT,
        "launch_failed" to RECOVERY_ABORT,
        "open_failed" to RECOVERY_ABORT,
        "write_failed" to RECOVERY_ABORT,
        "dispatch_failed" to RECOVERY_ABORT,
        "check_failed" to RECOVERY_ABORT,
        "credential_decrypt_failed" to RECOVERY_ABORT,
        "activity_not_exported" to RECOVERY_ABORT,
        "listing_not_supported" to RECOVERY_ABORT,
        "no_biometrics_enrolled" to RECOVERY_ABORT,
        "ask_user_unavailable" to RECOVERY_ABORT,
        "browser_session_lost" to RECOVERY_ABORT,
        "browser_session_owner_mismatch" to RECOVERY_ABORT,
        "hardware_unavailable" to RECOVERY_ABORT,
        "unsafe_zip_entry" to RECOVERY_ABORT,
        // ---- 批量登记：与分类表同批扫描补齐 ----
        // -- retry：瞬时故障：服务/网络/连接类（*_unavailable、search_failed 等） --
        "acp_connect_failed" to RECOVERY_RETRY,
        "clipboard_unavailable" to RECOVERY_RETRY,
        "clipboard_write_failed" to RECOVERY_RETRY,
        "credential_unavailable" to RECOVERY_RETRY,
        "http_request_failed" to RECOVERY_RETRY,
        "listener_unavailable" to RECOVERY_RETRY,
        "navigation_not_ready" to RECOVERY_RETRY,
        "query_unavailable" to RECOVERY_RETRY,
        "read_failed" to RECOVERY_RETRY,
        "screenshot_failed" to RECOVERY_RETRY,
        "search_failed" to RECOVERY_RETRY,
        "service_unavailable" to RECOVERY_RETRY,
        "session_start_failed" to RECOVERY_RETRY,
        "shizuku_bind_failed" to RECOVERY_RETRY,
        "termux_timeout" to RECOVERY_RETRY,
        // -- abort：重试无意义：安全底线/解压上限/信任不符/内部失败 --
        "bind_failed" to RECOVERY_ABORT,
        "blocked_by_safety_floor" to RECOVERY_ABORT, // 安全底线拦截，任何授权都无法放行，换参数重试无意义
        "create_failed" to RECOVERY_ABORT,
        "fileprovider_failed" to RECOVERY_ABORT,
        "host_identity_changed" to RECOVERY_ABORT,
        "io_error" to RECOVERY_ABORT,
        "js_error" to RECOVERY_ABORT,
        "keyboard_cert_mismatch" to RECOVERY_ABORT,
        "keyboard_signature_incompatible" to RECOVERY_ABORT,
        "list_failed" to RECOVERY_ABORT,
        "mcp_tool_error" to RECOVERY_ABORT,
        "mkdir_failed" to RECOVERY_ABORT,
        "origin_record_failed" to RECOVERY_ABORT,
        "output_failed" to RECOVERY_ABORT,
        "persist_failed" to RECOVERY_ABORT,
        "save_failed" to RECOVERY_ABORT,
        "share_launch_failed" to RECOVERY_ABORT,
        "ssh_execution_failed" to RECOVERY_ABORT,
        "termux_error" to RECOVERY_ABORT,
        "unsupported" to RECOVERY_ABORT,
        "zip_bomb" to RECOVERY_ABORT, // 解压上限拦截，同一归档重试只会再次触发
        // -- fix_param：调用方可修复：已存在冲突、先授权、部分删除后核对剩余项等（显式登记，防默认漂移） --
        "already_exists" to RECOVERY_FIX_PARAM, // 改名或显式 overwrite 后再调
        "authorization_required" to RECOVERY_FIX_PARAM,
        "decode_failed" to RECOVERY_FIX_PARAM,
        "delete_failed" to RECOVERY_FIX_PARAM, // 多为路径/权限问题，核对后改参再调
        "destination_exists" to RECOVERY_FIX_PARAM, // 改名或显式 overwrite 后再调
        "entry_exists" to RECOVERY_FIX_PARAM, // 改名或显式 overwrite 后再调
        "ffmpeg_conversion_failed" to RECOVERY_FIX_PARAM,
        "file_exists" to RECOVERY_FIX_PARAM, // 改名或显式 overwrite 后再调
        "keyboard_operation_failed" to RECOVERY_FIX_PARAM, // 先核对焦点与字段状态，避免重复应用
        "keyboard_operation_outcome_unknown" to RECOVERY_FIX_PARAM, // 远端可能已执行，先核验状态再决定
        "js_failed" to RECOVERY_FIX_PARAM,
        "partial_delete" to RECOVERY_FIX_PARAM, // 已删一部分，先核对剩余项再决定是否续删，勿无脑重试
        "readability_failed" to RECOVERY_FIX_PARAM,
        "trash_failed" to RECOVERY_FIX_PARAM, // 核对权限，或显式 permanent=true 后再调
        "unzip_failed" to RECOVERY_FIX_PARAM,
        "vault_locked" to RECOVERY_FIX_PARAM,
        "whisper_failed" to RECOVERY_FIX_PARAM,
        "zip_failed" to RECOVERY_FIX_PARAM,
        // fix_param 其余默认（INVALID_ARGUMENT / NOT_FOUND / FAILED_PRECONDITION 类）
    )
    // RECOVERY_MAP_END

    /** 业务码 → JSON-RPC 分类码，未映射的归入 [SERVER_ERROR]。 */
    fun categoryFor(error: String): Int = CATEGORY_MAP[error] ?: SERVER_ERROR

    /** 业务码 → recovery，未映射的默认 [RECOVERY_FIX_PARAM]。 */
    fun recoveryFor(error: String): String = RECOVERY_MAP[error] ?: RECOVERY_FIX_PARAM

    /**
     * 业务码 → 人类可读的一句话（首字母大写的空格分隔形式）。
     * 调用方没有自定义 message 时的兜底；有具体上下文时应优先传自定义 message。
     */
    fun messageFor(error: String): String =
        error.replace('_', ' ').replaceFirstChar {
            if (it.isLowerCase()) it.titlecase() else it.toString()
        }

    /**
     * 从人类可读的错误消息反推业务码（关键词启发式）。
     * 用于存量 `*Err(msg: String)` helper 的迁移；新代码应直接传明确的业务码。
     */
    fun classifyMessage(message: String): String {
        val low = message.lowercase()
        return when {
            "already exists" in low -> "already_exists"
            "not authorized" in low || "unauthorized" in low || "authorization" in low ->
                "authorization_required"
            "not found" in low || "no such" in low || "does not exist" in low -> "not_found"
            "denied" in low || "not granted" in low || "permission" in low -> "permission_denied"
            "timeout" in low || "timed out" in low -> "timeout"
            "unavailable" in low -> "service_unavailable"
            "required" in low || "must" in low -> "invalid_argument"
            "invalid" in low -> "invalid_argument"
            "failed" in low -> "tool_failed"
            else -> "invalid_argument"
        }
    }

    /**
     * 显式 code 版：调用方明确知道 JSON-RPC 分类码时使用。
     * 输出 `{"code","message","data":{"error","recovery","hint",...extra}}`。
     * JSON 构建走 ai 内核层 `me.rerere.ai.agent.ToolErrorEnvelope`。
     */
    fun envelope(
        code: Int,
        message: String,
        error: String? = null,
        recovery: String? = null,
        hint: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject = me.rerere.ai.agent.ToolErrorEnvelope.envelope(
        code = code,
        message = message,
        error = error,
        recovery = recovery,
        hint = hint,
        extra = extra,
    )

    /**
     * 业务码版：code/recovery 从 [categoryFor]/[recoveryFor] 推导。
     * 适用于 275 处存量迁移与未来新增工具——调用方只需给业务码与人类可读 message。
     */
    fun envelopeFor(
        error: String,
        message: String,
        recovery: String? = null,
        hint: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): JsonObject = envelope(
        code = categoryFor(error),
        message = message,
        error = error,
        recovery = recovery ?: recoveryFor(error),
        hint = hint,
        extra = extra,
    )

    fun parts(
        code: Int,
        message: String,
        error: String? = null,
        recovery: String? = null,
        hint: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): List<UIMessagePart> =
        listOf(UIMessagePart.Text(envelope(code, message, error, recovery, hint, extra).toString()))

    /** 便捷：把「String / Boolean / Number / JsonElement / null」裸值对转成 `Map<String, JsonElement>`（省去逐处写 JsonPrimitive）。 */
    fun extraOf(vararg pairs: Pair<String, Any?>): Map<String, JsonElement> =
        extraOf(pairs.asIterable())

    /** [extraOf] 的集合版：已有 List 时直接传，避免展开运算符拷贝。 */
    fun extraOf(pairs: Iterable<Pair<String, Any?>>): Map<String, JsonElement> =
        pairs.associate { (k, v) ->
            k to when (v) {
                null -> JsonNull
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        }

    fun partsFor(
        error: String,
        message: String,
        recovery: String? = null,
        hint: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): List<UIMessagePart> =
        listOf(UIMessagePart.Text(envelopeFor(error, message, recovery, hint, extra).toString()))

    fun text(
        code: Int,
        message: String,
        error: String? = null,
        recovery: String? = null,
        hint: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): String = envelope(code, message, error, recovery, hint, extra).toString()

    fun textFor(
        error: String,
        message: String,
        recovery: String? = null,
        hint: String? = null,
        extra: Map<String, JsonElement> = emptyMap(),
    ): String = envelopeFor(error, message, recovery, hint, extra).toString()

    /**
     * One-line summary when [text] is a tool error result, else null.
     * Recognises the current envelope shape
     * (`{"code","message","data":{"error",...}}`), the legacy flat shape
     * (`{"error": "..."}`) and explicit `ok`/`success` false payloads.
     * Plain text and ordinary JSON results return null, so callers that
     * record run outcomes can tell an explicit tool failure apart from a
     * successful result instead of counting any non-empty output as success.
     */
    fun errorSummary(text: String): String? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return null
        val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }
            .getOrNull() ?: return null
        fun str(key: String): String? =
            (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?.takeIf { it.isNotBlank() }
        val data = obj["data"] as? JsonObject
        val dataError = (data?.get("error") as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
        val code = (obj["code"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (dataError != null && code != null) {
            return listOfNotNull(dataError, str("message")).joinToString(": ").take(500)
        }
        str("error")?.let { error ->
            val detail = str("message") ?: str("detail") ?: str("reason")
            return listOfNotNull(error, detail).joinToString(": ").take(500)
        }
        val okFalse = listOf("ok", "success").any { key ->
            (obj[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == false
        }
        if (okFalse) {
            return (str("message") ?: str("detail") ?: str("reason") ?: "tool reported ok=false")
                .take(500)
        }
        return null
    }

    /** First [errorSummary] among the text parts of a tool result, else null. */
    fun errorSummaryIn(parts: List<UIMessagePart>): String? =
        parts.filterIsInstance<UIMessagePart.Text>()
            .firstNotNullOfOrNull { errorSummary(it.text) }
}
