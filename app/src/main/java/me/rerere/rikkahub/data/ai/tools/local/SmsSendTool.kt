package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "SmsSendTool"

private val SMS_RECIPIENT_REGEX = Regex("^[+]?[0-9 \\-()]+$")
private const val SMS_MAX_BODY = 4096

/** 等待系统发送结果的上限；超时记为未知，不自动重发。 */
private const val SMS_SENT_RESULT_TIMEOUT_MS = 30_000L
private const val EXTRA_SMS_PART_INDEX = "sms_part_index"

/** Structural validation shared with the unit test. Returns null when ok. */
internal fun validateSmsArgs(recipient: String?, body: String?): String? = when {
    recipient.isNullOrBlank() -> "recipient is required"
    !SMS_RECIPIENT_REGEX.matches(recipient) -> "recipient must be a phone number"
    body.isNullOrEmpty() -> "body is required"
    body.length > SMS_MAX_BODY -> "body must be <= $SMS_MAX_BODY characters"
    else -> null
}

/**
 * 汇总各分段的系统发送结果。null 表示该段在等待上限内没有结果（未知，
 * 不等于失败）。只有全部分段确认发送才报 sent。
 */
internal fun smsSendOutcomePayload(results: List<Int?>): JsonObject {
    val sent = results.count { it == Activity.RESULT_OK }
    val failed = results.count { it != null && it != Activity.RESULT_OK }
    val unknown = results.count { it == null }
    val status = when {
        unknown > 0 -> "unknown"
        failed == 0 -> "sent"
        sent > 0 -> "partial_failure"
        else -> "failed"
    }
    return buildJsonObject {
        put("success", status == "sent")
        put("status", status)
        put("parts_total", results.size)
        put("parts_sent", sent)
        put("parts_failed", failed)
        put("parts_unknown", unknown)
        val errorCodes = results.filterNotNull().filter { it != Activity.RESULT_OK }
        if (errorCodes.isNotEmpty()) {
            put("error_codes", buildJsonArray { errorCodes.forEach { add(it) } })
        }
        if (unknown > 0) {
            put(
                "note",
                "Some parts produced no send result within the wait limit; " +
                    "their delivery state is unknown. Do not resend automatically.",
            )
        }
    }
}

private fun smsErr(msg: String) =
    listOf(
        UIMessagePart.Text(
            me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
                error = me.rerere.rikkahub.data.ai.tools.ToolErrors.classifyMessage(msg),
                message = msg,
            ).toString()
        )
    )

/**
 * `send_sms` — send an SMS message programmatically via SmsManager. Requires the
 * SEND_SMS runtime permission (re-checked defensively at execute time). Bodies longer
 * than 160 chars are auto-split via SmsManager.divideMessage + sendMultipartTextMessage.
 * Each part carries a sent-result PendingIntent; the tool waits for the system
 * results instead of reporting "sent" as soon as the call returns.
 */
fun smsSendTool(context: Context): Tool = Tool(
    name = "send_sms",
    description = """
        Send an SMS text message to a single recipient programmatically. Requires the
        SEND_SMS permission. Messages longer than 160 characters are automatically split
        into multiple parts. One recipient per call. Waits for the system send result
        per part and returns {success, status: sent|partial_failure|failed|unknown,
        parts_total, parts_sent, parts_failed, parts_unknown}. status=unknown means
        no result arrived in time — delivery is unconfirmed, do not resend automatically.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("recipient", buildJsonObject {
                    put("type", "string")
                    put("description", "Phone number of the recipient")
                })
                put("body", buildJsonObject {
                    put("type", "string")
                    put("description", "Message text (max 4096 characters)")
                })
            },
            required = listOf("recipient", "body"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val recipient = obj.optString("recipient")
        val body = obj.optString("body")
        validateSmsArgs(recipient, body)?.let { return@Tool smsErr(it) }

        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.SEND_SMS))) {
            return@Tool smsErr("permission SEND_SMS not granted")
        }

        val smsManager = try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
        } catch (e: Throwable) {
            AppLog.e(TAG, "SmsManager acquisition failed", e)
            null
        } ?: return@Tool smsErr("feature unavailable")

        val parts = try {
            smsManager.divideMessage(body)
        } catch (e: Throwable) {
            return@Tool smsErr("send_failed: ${e.message ?: e::class.simpleName}")
        }

        // 每段一个发送结果回调：action 带随机后缀隔离并发调用，接收器在发送前
        // 注册、等待结束或超时后注销。
        val action = "me.rerere.rikkahub.SMS_SENT.${UUID.randomUUID()}"
        val results = ConcurrentHashMap<Int, Int>()
        val allDone = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val index = intent.getIntExtra(EXTRA_SMS_PART_INDEX, -1)
                if (index in parts.indices) {
                    results[index] = resultCode
                    if (results.size >= parts.size) allDone.complete(Unit)
                }
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        try {
            val sentIntents = ArrayList(parts.indices.map { index ->
                PendingIntent.getBroadcast(
                    context,
                    index,
                    Intent(action).setPackage(context.packageName)
                        .putExtra(EXTRA_SMS_PART_INDEX, index),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            })
            try {
                if (parts.size > 1) {
                    smsManager.sendMultipartTextMessage(recipient, null, parts, sentIntents, null)
                } else {
                    smsManager.sendTextMessage(recipient, null, body, sentIntents.single(), null)
                }
            } catch (e: Throwable) {
                return@Tool smsErr("send_failed: ${e.message ?: e::class.simpleName}")
            }
            withTimeoutOrNull(SMS_SENT_RESULT_TIMEOUT_MS) { allDone.await() }
            val perPart = parts.indices.map { results[it] }
            listOf(UIMessagePart.Text(smsSendOutcomePayload(perPart).toString()))
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    },
)
