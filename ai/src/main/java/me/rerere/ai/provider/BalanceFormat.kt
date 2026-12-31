package me.rerere.ai.provider

import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.util.Locale
import me.rerere.common.http.getByKey

/**
 * 把余额接口的响应格式化成展示文本。
 *
 * - [BalanceOption.fields] 非空：逐项求值，按 `标签 单位值后缀` 组装，用 ` · ` 连接
 *   （例：`月度余额 $58.48 · 5h 窗口 $0.42/14`）；
 * - 否则回退到单字段 [BalanceOption.resultPath]（旧配置）：数值保留两位小数。
 *
 * 求值走 common 的 JSON 表达式引擎（支持 `a.b`、`a[0]` 与算术）；单项求值失败只影响该项。
 */
internal fun formatBalance(body: JsonObject, option: BalanceOption): String {
    val fields = option.fields.filter { it.path.isNotBlank() }
    if (fields.isNotEmpty()) {
        return fields.joinToString(" · ") { field ->
            val raw = runCatching { body.getByKey(field.path) }.getOrDefault("")
            val shown = raw.toDoubleOrNull()?.let { "%.2f".format(Locale.US, it) } ?: raw
            listOf(field.label, "${field.unit}$shown${field.suffix}")
                .filter { it.isNotBlank() }
                .joinToString(" ")
        }
    }
    if (option.resultPath.isBlank()) return ""
    val value = runCatching { body.getByKey(option.resultPath) }.getOrDefault("")
    return value.toFloatOrNull()?.let { "%.2f".format(Locale.US, it) } ?: value
}

/** 展开后的余额请求（模板变量已替换，`$$凭证名` 引用留给调用方按请求头口径展开）。 */
internal data class ResolvedBalanceRequest(
    val method: String,
    val url: String,
    val headers: List<CustomHeader>,
    /** POST 请求体；GET 时为 null。 */
    val body: String?,
)

/** 替换 `{{baseUrl}}` / `{{apiKey}}` 模板变量（容忍花括号内空格）。 */
internal fun expandBalanceTemplate(text: String, baseUrl: String, apiKey: String): String =
    text
        .replace(Regex("""\{\{\s*baseUrl\s*\}\}"""), Regex.escapeReplacement(baseUrl))
        .replace(Regex("""\{\{\s*apiKey\s*\}\}"""), Regex.escapeReplacement(apiKey))

/**
 * 把 [BalanceOption] 解析成可直接发出的请求：
 * - 地址：含模板先展开；展开后以 http 开头按绝对地址，否则拼在 baseUrl 后（旧行为）；
 * - 方法：只认 GET / POST（大小写不敏感），其余值按配置错误抛出，不静默改发；
 * - 请求头：自定义头逐项展开模板；同源且没有自定义 Authorization 时补默认 Bearer 头，跨源完整 URL 不自动暗带（显式 header 仍放行），
 *   POST 没有自定义 Content-Type 时补 `application/json`；
 * - 请求体：POST 时展开模板，空白发 `{}`；GET 时忽略。
 */
internal fun resolveBalanceRequest(
    option: BalanceOption,
    baseUrl: String,
    apiKey: String,
): ResolvedBalanceRequest {
    val method = option.method.trim().uppercase(Locale.US).ifBlank { "GET" }
    require(method == "GET" || method == "POST") {
        "Unsupported balance request method: ${option.method} (only GET or POST)"
    }
    val expandedPath = expandBalanceTemplate(option.apiPath.trim(), baseUrl, apiKey)
    val url = if (expandedPath.startsWith("http")) expandedPath else "$baseUrl$expandedPath"
    val headers = option.headers
        .filter { it.name.isNotBlank() }
        .map { CustomHeader(it.name.trim(), expandBalanceTemplate(it.value, baseUrl, apiKey)) }
        .toMutableList()
    if (headers.none { it.name.equals("Authorization", ignoreCase = true) } &&
        isSameOrigin(url, baseUrl)
    ) {
        headers += CustomHeader("Authorization", "Bearer $apiKey")
    }
    if (method == "POST" && headers.none { it.name.equals("Content-Type", ignoreCase = true) }) {
        headers += CustomHeader("Content-Type", "application/json")
    }
    val body = if (method == "POST") {
        expandBalanceTemplate(option.body, baseUrl, apiKey).ifBlank { "{}" }
    } else {
        null
    }
    return ResolvedBalanceRequest(method = method, url = url, headers = headers, body = body)
}

/** scheme/host/有效端口全同才算同源；解析不了按跨源处理（不暗带）。 */
private fun isSameOrigin(url: String, baseUrl: String): Boolean {
    val target = runCatching { URI(url) }.getOrNull() ?: return false
    val base = runCatching { URI(baseUrl) }.getOrNull() ?: return false
    val targetHost = target.host ?: return false
    val baseHost = base.host ?: return false
    fun effectivePort(uri: URI): Int =
        if (uri.port >= 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
    return target.scheme.equals(base.scheme, ignoreCase = true) &&
        targetHost.equals(baseHost, ignoreCase = true) &&
        effectivePort(target) == effectivePort(base)
}
