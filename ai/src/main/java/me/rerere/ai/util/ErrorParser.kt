package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.log.AppLogger
import okhttp3.Response

private const val TAG = "ErrorParser"

class HttpException(
    message: String,
    val statusCode: Int? = null,
    /** 服务端错误体里的机器可读错误码，如 OpenAI 的 `content_policy_violation`。 */
    val providerErrorCode: String? = null,
    /** 服务端错误体里的错误类型，如 `invalid_request_error`、`ResponsibleAIPolicyViolation`。 */
    val providerErrorType: String? = null,
    /**
     * 服务端 `Retry-After` 要求等待的毫秒数（秒数形式；HTTP-date 形式无法可靠解析时为 null）。
     * 重试退避优先按它等，而不是固定退避。
     */
    val retryAfterMs: Long? = null,
) : RuntimeException(message)

/**
 * 把服务端返回的错误体解析成 [HttpException]。
 *
 * [statusCode] 是产生该错误体的 HTTP 状态码：下游的重试策略要靠它区分「确定性的 4xx」与
 * 「值得重试的 5xx / 无状态码」，不传会让 4xx 也被反复重试，所以能拿到就传。
 *
 * 同时尽量提取服务端的机器可读 `code` / `type`（顶层或 error 对象内）：各平台的内容风控等语义
 * 主要以这两个字段区分（OpenAI/Azure `content_policy_violation`、`content_filter`，
 * 阿里百炼 `data_inspection_failed`），只按文案匹配既容易漏也容易误判。
 */
fun JsonElement.parseErrorDetail(statusCode: Int? = null, retryAfterMs: Long? = null): HttpException {
    // code/type 只在最外层取一次：文案要逐层往下递归，若每层各自重取，递归到 message 标量时就丢光了
    // （顶层可能直接带，如 {"code": "DataInspectionFailed"}；也可能只嵌在 error 里，如 OpenAI/Azure）
    val providerErrorCode = stringField("error", "code") ?: stringField("code")
    val providerErrorType = stringField("error", "type") ?: stringField("type")
    return HttpException(
        message = errorMessageText(),
        statusCode = statusCode,
        providerErrorCode = providerErrorCode,
        providerErrorType = providerErrorType,
        retryAfterMs = retryAfterMs,
    )
}

/**
 * 日志摘要里用的异常文案：`JsonDecodingException` 的 message 自带 "\nJSON input: <原文>" 尾巴，
 * 会把原始错误体贴进日志行；去掉它，只留失败原因本身。SSE 非 JSON 错误体在异常中仍可供
 * 调用方检查，但日志改用响应状态摘要。没有这些情形时消息原样返回。
 */
fun Throwable.logSafeMessage(): String? {
    val metadata = generateSequence(this as Throwable?) { it.cause }
        .filterIsInstance<SseHttpResponseMetadataException>()
        .firstOrNull()
    if (metadata?.redactMessageFromLogs == true) return null
    return metadata?.safeLogMessage ?: message?.substringBefore("\nJSON input:")
}

/**
 * 解析 `Retry-After` 响应头为等待毫秒数。只认秒数形式（各家限流响应最常见的写法）；
 * HTTP-date 形式返回 null，调用方回退到固定退避。
 */
fun parseRetryAfterMs(value: String?): Long? {
    val seconds = value?.trim()?.toLongOrNull() ?: return null
    if (seconds < 0) return null
    // 上限一天：再大的值按一天等，避免秒数 ×1000 溢出成负数。
    return seconds.coerceAtMost(86_400L) * 1_000L
}

/** 读出本次响应的 `Retry-After`（秒数形式），没有或无法解析时为 null。 */
fun Response.retryAfterMs(): Long? = parseRetryAfterMs(header("Retry-After"))

/**
 * 把一次非 2xx 响应转成 [HttpException]：能解析错误体时用 [parseErrorDetail] 只留精简文案
 * 并带上状态码与 `Retry-After`；解析不出时用状态码加截断后的原始体兜底。
 *
 * 注意：会消费 [Response.body]，每个响应只能调一次。调用点已经读过 body 时改调
 * [errorAsHttpException] 的 body 串重载，不要对已消费的响应再调这个版本
 * （第二次读 body 必抛 `IllegalStateException("closed")`，错误详情会被吞成空串）。
 */
fun Response.errorAsHttpException(): HttpException {
    val bodyRaw = runCatching { body.string() }.getOrElse {
        // 读不到错误体时解析只能拿到空串：记一条 w，否则「服务端到底报了什么错」
        // 在时间线里完全消失，调用方只能看到截断后的空兜底文案。
        AppLogger.w(TAG, "errorAsHttpException: failed to read error body (HTTP $code)", it)
        ""
    }
    return errorAsHttpException(bodyRaw)
}

/**
 * 与 [errorAsHttpException] 同义，但用调用方已经读出的 [bodyRaw]，不再次读响应体。
 * 供非流式 generateText 这类“先读 body 再判断成功”的调用点使用。
 */
fun Response.errorAsHttpException(bodyRaw: String): HttpException {
    val retryAfter = retryAfterMs()
    val detail = runCatching {
        Json.parseToJsonElement(bodyRaw).parseErrorDetail(code, retryAfter)
    }.getOrElse {
        // 错误体不是合法 JSON 时解析失败，兜底用原始体截断：记一条 w，否则
        // 「错误体结构异常」这个信号在时间线里消失。
        AppLogger.w(
            TAG,
            "errorAsHttpException: failed to parse error body as JSON " +
                "(HTTP $code, ${bodyRaw.length} bytes), falling back to raw body",
            it,
        )
        null
    }
    if (detail != null) return detail
    return HttpException(
        message = buildString {
            append("Failed to get response (HTTP $code)")
            if (bodyRaw.isNotBlank()) {
                append(": ")
                append(bodyRaw.take(500))
            }
        },
        statusCode = code,
        retryAfterMs = retryAfter,
    )
}

/**
 * 挑出人类可读的报错文案：按 error → detail → message → description 的顺序取第一个存在的字段并逐层递归；
 * 一层都没有时把整个对象序列化当文案（保证服务端原话不丢）。
 */
private fun JsonElement.errorMessageText(): String =
    when (this) {
        is JsonObject -> {
            val errorFields = listOf("error", "detail", "message", "description")
            val foundField = errorFields.firstOrNull { this[it] != null }
            if (foundField != null) {
                this[foundField]!!.errorMessageText()
            } else {
                Json.encodeToString(JsonElement.serializer(), this)
            }
        }

        is JsonArray -> {
            if (this.isEmpty()) "Unknown error: Empty JSON array" else this.first().errorMessageText()
        }

        is JsonPrimitive -> {
            // JsonNull 也是 JsonPrimitive 的子类，它的 content 是字面 "null"：
            // {"error": null} 这类响应不能产出字面 "null" 当报错文案，按无详情处理。
            if (this is JsonNull) "Unknown error" else this.jsonPrimitive.content
        }
    }

/** 按路径取字符串标量；任何一层缺失、为 null 或不是标量都返回 null。 */
private fun JsonElement.stringField(vararg path: String): String? {
    var node: JsonElement = this
    for (key in path) {
        node = (node as? JsonObject)?.get(key) ?: return null
    }
    val primitive = node as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.content
}
