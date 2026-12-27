package me.rerere.rikkahub.data.ai.mcp.server

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.R
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.log.AppLog

/**
 * MCP 工具执行前的审批桥：需要审批时挂起执行，通过系统通知（批准 / 拒绝 action）
 * 把决策交还用户，超时自动拒绝。
 *
 * 与对话消息流中的审批 UI 相互独立——MCP 调用由 Backend serve 发起，App 内没有
 * 对应的 UIMessage 上下文，因此用通知 + 动态广播接收器作为审批通道。但审批
 * 决策与对话路径统一（见 [requireApproval]）：NO_ALWAYS_ALLOW 的工具一律通知
 * 确认；其余先看 YOLO / 持久“总是允许”，再看工具声明。入站调用没有会话上下文，
 * 会话级 💬 不适用。
 */
class LocalApprovalBridge(
    private val context: Context,
    /**
     * 入站调用的自动批准判定（与对话路径同一套：YOLO 开，或工具在持久“总是允许”
     * 里）。null = 不自动批准，一律按工具声明走通知。由调用方注入，与
     * GenerationAgentRun.isToolAutoApproved 同一模式。
     */
    private val isAutoApproved: (suspend (String) -> Boolean)? = null,
) {

    private companion object {
        const val TAG = "LocalApprovalBridge"
        const val CHANNEL_ID = "mcp_approval_requests"
        const val ACTION_APPROVE = "me.rerere.rikkahub.action.MCP_APPROVE"
        const val ACTION_DENY = "me.rerere.rikkahub.action.MCP_DENY"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_APPROVED = "approved"
        const val EXTRA_TOOL_NAME = "tool_name"
        /** 审批等待上限：超时视为拒绝（自动化任务无人应答时不永久挂起）。 */
        const val APPROVAL_TIMEOUT_MS = 120_000L
    }

    private val lock = Any()
    private val pending = mutableMapOf<String, CompletableDeferred<Boolean>>()
    @Volatile private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID) ?: return
            val approved = intent.getBooleanExtra(EXTRA_APPROVED, false)
            val deferred = synchronized(lock) { pending.remove(requestId) }
            deferred?.complete(approved)
            requestId.hashCode().let { notificationId ->
                NotificationManagerCompat.from(context).cancel(notificationId)
            }
        }
    }

    /**
     * 返回 true 表示可以直接执行。决策与对话路径统一：
     *  1. NO_ALWAYS_ALLOW 的工具一律通知确认（YOLO / 持久授权越不过；入站调用
     *     没有会话上下文，会话级 💬 不适用）；
     *  2. 其余工具：YOLO 开或在持久“总是允许”里 → 直接执行；
     *  3. 否则按工具声明 `needsApproval(input)` 决定是否通知。
     */
    suspend fun requireApproval(
        tool: Tool,
        input: JsonElement,
        requestId: String,
        /** 调用方地址（MCP 服务端传来的 remoteHost）：审批通知里展示，供用户分辨来源。 */
        remoteHost: String? = null,
    ): Boolean {
        if (isDirectlyExecutable(tool, input)) return true
        ensureReceiverRegistered()
        val deferred = CompletableDeferred<Boolean>()
        // 同 id 并发调用各占一条登记：后到的加后缀，避免互相覆盖导致先到的
        // 调用永远等不到决策。
        val effectiveId = synchronized(lock) {
            var candidate = requestId
            var suffix = 2
            while (pending.containsKey(candidate)) {
                candidate = "$requestId-$suffix"
                suffix++
            }
            pending[candidate] = deferred
            candidate
        }
        // 先登记再发通知，避免用户极快点击时 onReceive 先于登记执行而丢失决策。
        postApprovalNotification(tool, input, effectiveId, remoteHost)
        try {
            val approved = withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { deferred.await() }
            if (approved == null) {
                // 超时视为拒绝；通知已无决策意义，随登记一起清理。
                NotificationManagerCompat.from(context).cancel(effectiveId.hashCode())
            }
            return approved ?: false
        } finally {
            // 超时/取消时也从登记里移除，否则未完成的 deferred 常驻 map；
            // onReceive 已移除时按值比对，不误删后到的同 id 登记。
            synchronized(lock) { pending.remove(effectiveId, deferred) }
        }
    }

    /** 待决策登记数（仅测试用：超时/取消后登记须清零）。 */
    @VisibleForTesting
    internal fun pendingCount(): Int = synchronized(lock) { pending.size }

    private suspend fun isDirectlyExecutable(tool: Tool, input: JsonElement): Boolean {
        // NO_ALWAYS_ALLOW：YOLO / 持久授权越不过，入站又没有会话级 💬 → 一律通知确认。
        if (!ToolApprovalDefaults.isAutoApprovable(tool.name)) return false
        if (isAutoApproved?.invoke(tool.name) == true) return true
        return !tool.needsApproval(input)
    }

    private fun ensureReceiverRegistered() {
        if (receiverRegistered) return
        synchronized(lock) {
            if (receiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(ACTION_APPROVE)
                addAction(ACTION_DENY)
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private fun ensureNotificationChannel() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.resources.getString(R.string.mcp_approval_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.resources.getString(R.string.mcp_approval_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun postApprovalNotification(
        tool: Tool,
        input: JsonElement,
        requestId: String,
        remoteHost: String? = null,
    ) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.w(TAG, "POST_NOTIFICATIONS not granted; approval gated on timeout-reject")
            return
        }
        ensureNotificationChannel()
        val summary = summarizeInput(tool, input, remoteHost)
        val approveIntent = Intent(ACTION_APPROVE).apply {
            setPackage(context.packageName)
            // Request id in the data (PendingIntent identity), not only
            // in extras, so another request cannot retarget it.
            data = android.net.Uri.Builder().scheme("rikkahub")
                .authority("mcp-approval").appendPath(requestId)
                .appendPath("approve").build()
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_APPROVED, true)
            putExtra(EXTRA_TOOL_NAME, tool.name)
        }
        val denyIntent = Intent(ACTION_DENY).apply {
            setPackage(context.packageName)
            data = android.net.Uri.Builder().scheme("rikkahub")
                .authority("mcp-approval").appendPath(requestId)
                .appendPath("deny").build()
            putExtra(EXTRA_REQUEST_ID, requestId)
            putExtra(EXTRA_APPROVED, false)
            putExtra(EXTRA_TOOL_NAME, tool.name)
        }
        val approvePi = PendingIntent.getBroadcast(
            context,
            requestId.hashCode() and 0x7fffffff,
            approveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val denyPi = PendingIntent.getBroadcast(
            context,
            (requestId.hashCode() and 0x7fffffff) + 1,
            denyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
            .setContentTitle(context.resources.getString(R.string.mcp_approval_title, tool.name))
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            // 审批通知内容是工具入参摘要（锁屏可见即泄露）：必须 PRIVATE，随系统
            // “锁屏隐藏敏感内容”遮蔽；全仓唯一需要改的 PUBLIC，另一处是仅含
            // 标题/艺人的媒体播放通知（良性）。
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, context.resources.getString(R.string.approve), approvePi)
            .addAction(0, context.resources.getString(R.string.deny), denyPi)
            .build()
        runCatching {
            // 通知 id 按 requestId：同工具并发审批各占一条通知，互不覆盖；
            // onReceive 取消时按同一 id 对齐。
            NotificationManagerCompat.from(context).notify(requestId.hashCode(), notification)
        }.onFailure {
            AppLog.w(TAG, "Failed to post approval notification", it)
        }
    }

    private fun summarizeInput(tool: Tool, input: JsonElement, remoteHost: String? = null): String {
        // acp_subagent gets the same dedicated summary as the in-app
        // approval card: destination and command first, task last and
        // truncated, frozen identifiers never shown. The generic
        // first-four-entries summary would let a long task push the
        // command out of the notification.
        if (tool.name == "acp_subagent" && input is JsonObject) {
            mcpAcpApprovalSummary(input)?.let { lines ->
                val body = context.resources.getString(R.string.mcp_approval_body, tool.name, lines)
                return if (remoteHost.isNullOrBlank()) {
                    body
                } else {
                    body + "\n" + context.resources.getString(R.string.mcp_approval_caller, remoteHost)
                }
            }
        }
        val args = try {
            (input as? JsonObject)?.entries?.take(4)?.joinToString(", ") { (k, v) ->
                val raw = v.jsonPrimitive.contentOrNull ?: v.toString()
                "$k=${raw.take(40)}"
            } ?: input.toString().take(200)
        } catch (_: IllegalArgumentException) {
            // jsonPrimitive 对非 JsonPrimitive 元素抛 IllegalArgumentException，是 try 块唯一异常源
            input.toString().take(200)
        }
        val body = context.resources.getString(R.string.mcp_approval_body, tool.name, args)
        return if (remoteHost.isNullOrBlank()) {
            body
        } else {
            body + "\n" + context.resources.getString(R.string.mcp_approval_caller, remoteHost)
        }
    }
}
/**
 * Dedicated MCP notification summary for acp_subagent: endpoint,
 * command, frozen cwd/model (falling back to the raw cwd/model), then
 * the task truncated last. Snapshot identifiers (host_id,
 * target_fingerprint, the prepared marker) are decision-irrelevant
 * and never shown. Null when no displayable field is present, so the
 * caller falls back to the generic summary.
 */
internal fun mcpAcpApprovalSummary(input: JsonObject): String? {
    fun field(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        (input[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
            ?.trim()?.takeIf { it.isNotEmpty() }
    }
    val lines = mutableListOf<String>()
    field("host_endpoint")?.let { lines += "host_endpoint: ${it.take(240)}" }
    field("command")?.let { lines += "command: ${it.take(240)}" }
    field("cwd_frozen", "cwd")?.let { lines += "cwd: ${it.take(240)}" }
    field("model_frozen", "model")?.let { lines += "model: ${it.take(240)}" }
    field("task")?.let { lines += "task: ${it.take(200)}" }
    return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
}
