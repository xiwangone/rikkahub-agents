package me.rerere.rikkahub.qa

import android.content.Context
import android.util.Log
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.koin.core.context.GlobalContext

/**
 * 脱敏单行 JSON `logcat` 事件流（tag = `YAO_QA_EVENT`），供自动化巡检与回归脚本监听。
 *
 * 仅在 debug / testOnly 构建或用户手动开启「AI 自动化模式（实验）」时输出；
 * 普通正式包默认静默，且所有字段都会经过敏感凭据脱敏与长度截断。
 */
object QaEventLogger {
    const val TAG = "YAO_QA_EVENT"
    private const val MAX_FIELD_LEN = 120

    private val secretPatterns =
        listOf(
            Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]{8,}"""),
            Regex("""\bsk-[A-Za-z0-9_\-]{12,}"""),
            Regex("""(?i)\b(api[_-]?key|token|password|passwd|secret)\s*[:=]\s*[^\s,;'"}\]]+"""),
        )

    fun emit(
        event: String,
        fields: Map<String, Any?> = emptyMap(),
        context: Context? = null,
    ) {
        if (!isEnabled(context)) return
        val line = formatEventLine(event = event, fields = fields)
        runCatching { Log.i(TAG, line) }
    }

    internal fun formatEventLine(
        event: String,
        fields: Map<String, Any?>,
        tsMillis: Long = System.currentTimeMillis(),
    ): String {
        val obj =
            buildJsonObject {
                put("ts", JsonPrimitive(tsMillis))
                put("event", JsonPrimitive(event))
                for ((k, v) in fields) {
                    when (v) {
                        null -> Unit
                        is Boolean -> put(k, JsonPrimitive(v))
                        is Number -> put(k, JsonPrimitive(v))
                        else -> put(k, JsonPrimitive(redactSensitive(v.toString())))
                    }
                }
            }
        return obj.toString()
    }

    internal fun redactSensitive(raw: String): String {
        var sanitized = raw.replace('\n', ' ').replace('\r', ' ').trim()
        for (pattern in secretPatterns) {
            sanitized = pattern.replace(sanitized, "[REDACTED]")
        }
        return if (sanitized.length > MAX_FIELD_LEN) {
            sanitized.take(MAX_FIELD_LEN) + "…"
        } else {
            sanitized
        }
    }

    private fun isEnabled(context: Context?): Boolean {
        val koin = GlobalContext.getOrNull()
        val resolvedContext = context ?: koin?.getOrNull<Context>()
        val isTest = resolvedContext?.let { QaBuildPolicy.isTestBuild(it) } ?: false
        if (isTest) return true
        val aiAuto =
            koin?.getOrNull<SettingsStore>()?.settingsFlow?.value?.aiAutomationModeEnabled ?: false
        return QaBuildPolicy.isEventLoggingEnabled(
            isTestBuild = false,
            aiAutomationModeEnabled = aiAuto,
        )
    }
}
