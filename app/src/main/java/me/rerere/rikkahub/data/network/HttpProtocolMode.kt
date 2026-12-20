package me.rerere.rikkahub.data.network

import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.rikkahub.data.log.AppLog
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response

/**
 * HTTP 协议版本选项的存储键。存在 SharedPreferences 里：共享 OkHttpClient
 * 在启动时就会构建，那时 Settings 可能还没读完，协议列表只能在构建时同步
 * 决定，所以改动后需要重启应用才生效。
 */
const val HTTP_PROTOCOL_MODE_PREFERENCE = "network_http_protocol_mode"

/**
 * 共享网络客户端的协议版本选项。
 *
 * [AUTO] 即 OkHttp 默认的 `[h2, http/1.1]`：TLS 握手时 ALPN 协商，
 * 对端支持 HTTP/2 就用 HTTP/2，不支持自动回落 HTTP/1.1，明文连接用
 * HTTP/1.1。没有单独的「强制 HTTP/2」档：OkHttp 要求协议列表必须包含
 * http/1.1（或 h2_prior_knowledge），只给 `[h2]` 构建时直接抛
 * IllegalArgumentException，ALPN 层面也无法要求对端必须选 h2。
 * [HTTP_1_1] 给部分代理环境用：这类代理对 HTTP/2 大请求兼容性不好，
 * 长对话会报 stream was reset。
 */
enum class HttpProtocolMode(val storageValue: String) {
    AUTO("auto"),
    HTTP_1_1("http1_1"),
    ;

    fun protocols(): List<Protocol> =
        when (this) {
            AUTO -> listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
            HTTP_1_1 -> listOf(Protocol.HTTP_1_1)
        }

    companion object {
        /** 未知或缺失的存储值一律回落 [AUTO]，不让坏值把网络栈带崩。 */
        fun fromStorageValue(value: String?): HttpProtocolMode =
            entries.firstOrNull { it.storageValue == value } ?: AUTO
    }
}

/**
 * 解析 Alt-Svc 响应头，判断对端是否宣告了 HTTP/3（h3 / h3-29 等草案号）。
 * 只做可见性标注：当前网络栈不发 QUIC，宣告了也不会去连。
 */
fun altSvcAdvertisesHttp3(headerValue: String?): Boolean {
    if (headerValue.isNullOrBlank()) return false
    return headerValue.split(',').any { entry ->
        val protocolId = entry.trim().substringBefore('=').trim().lowercase()
        protocolId == "h3" || protocolId.startsWith("h3-")
    }
}

/** 一次真实请求协商出的协议结果，按主机缓存供设置页展示与日志去重。 */
data class HttpProtocolObservation(
    val host: String,
    val protocol: Protocol,
    val altSvcHttp3: Boolean,
    val observedAtMs: Long,
    val http2FailureCount: Int = 0,
    val lastHttp2FailureAtMs: Long? = null,
)

enum class HttpProtocolRecordResult {
    /** 该主机首次观测到，或条目已过期被重新记录。 */
    NEW,

    /** 协商协议或 Alt-Svc 宣告与上次不同。 */
    CHANGED,

    /** 与上次一致，只刷新时间，不重复记日志。 */
    UNCHANGED,
}

/**
 * 协商结果的内存缓存：有界条数 + TTL 过期，不落盘。
 * 观测搭真实请求走，不额外发探测请求，所以不增加首请求延迟，
 * 也不需要对每个请求重复探测——同一主机只在结果变化时记日志。
 */
class HttpProtocolObservationCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val entries = LinkedHashMap<String, HttpProtocolObservation>()

    @Synchronized
    fun record(
        host: String,
        protocol: Protocol,
        altSvcHttp3: Boolean,
    ): HttpProtocolRecordResult {
        val now = clock()
        pruneExpired(now)
        val previous = entries.remove(host)
        val observation = HttpProtocolObservation(
            host = host,
            protocol = protocol,
            altSvcHttp3 = altSvcHttp3,
            observedAtMs = now,
            http2FailureCount = previous?.http2FailureCount ?: 0,
            lastHttp2FailureAtMs = previous?.lastHttp2FailureAtMs,
        )
        entries[host] = observation
        trimToCapacity()
        return when {
            previous == null -> HttpProtocolRecordResult.NEW
            previous.protocol != protocol || previous.altSvcHttp3 != altSvcHttp3 ->
                HttpProtocolRecordResult.CHANGED
            else -> HttpProtocolRecordResult.UNCHANGED
        }
    }

    /** 记录一次 HTTP/2 层面的失败（如 stream reset），返回该主机累计次数。 */
    @Synchronized
    fun recordHttp2Failure(host: String): Int {
        val now = clock()
        pruneExpired(now)
        val previous = entries.remove(host)
        val count = (previous?.http2FailureCount ?: 0) + 1
        entries[host] = HttpProtocolObservation(
            host = host,
            protocol = previous?.protocol ?: Protocol.HTTP_2,
            altSvcHttp3 = previous?.altSvcHttp3 ?: false,
            observedAtMs = previous?.observedAtMs ?: now,
            http2FailureCount = count,
            lastHttp2FailureAtMs = now,
        )
        trimToCapacity()
        return count
    }

    /** 最近观测在前；过期条目不返回。 */
    @Synchronized
    fun snapshot(): List<HttpProtocolObservation> {
        pruneExpired(clock())
        return entries.values.sortedByDescending { it.observedAtMs }
    }

    private fun pruneExpired(now: Long) {
        entries.values.removeAll { now - it.observedAtMs > ttlMs }
    }

    private fun trimToCapacity() {
        while (entries.size > maxEntries) {
            entries.remove(entries.keys.first())
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
        const val DEFAULT_TTL_MS = 30 * 60 * 1000L
    }
}

/** 协商结果的进程内登记处：设置页订阅 [observations] 展示，变化记 AppLog。 */
object HttpProtocolObservations {
    private val cache = HttpProtocolObservationCache()
    private val _observations = MutableStateFlow<List<HttpProtocolObservation>>(emptyList())
    val observations: StateFlow<List<HttpProtocolObservation>> = _observations.asStateFlow()

    fun record(
        host: String,
        protocol: Protocol,
        altSvcHttp3: Boolean,
        mode: HttpProtocolMode,
        isHttps: Boolean,
    ) {
        val result = cache.record(host, protocol, altSvcHttp3)
        if (result != HttpProtocolRecordResult.UNCHANGED) {
            val altSvcNote = if (altSvcHttp3) ", alt-svc advertises http/3 (not used)" else ""
            // 自动档下 https 协商出 http/1.1 说明对端或中间代理没给 h2，
            // 这是回落不是故障，但要可见，不能静默。
            val fallbackNote =
                if (mode == HttpProtocolMode.AUTO && isHttps && protocol == Protocol.HTTP_1_1) {
                    " (negotiated fallback from http/2)"
                } else {
                    ""
                }
            AppLog.i(
                "HttpProtocol",
                "host=$host negotiated=${protocolLabel(protocol)}$fallbackNote$altSvcNote",
            )
        }
        _observations.value = cache.snapshot()
    }

    fun recordHttp2Failure(
        host: String,
        error: IOException,
    ) {
        val count = cache.recordHttp2Failure(host)
        AppLog.w(
            "HttpProtocol",
            "host=$host http/2 failure #$count: ${error.message ?: error.javaClass.simpleName}; " +
                "if this repeats, forcing HTTP/1.1 in network settings may help",
        )
        _observations.value = cache.snapshot()
    }
}

fun protocolLabel(protocol: Protocol): String =
    when (protocol) {
        Protocol.HTTP_2 -> "HTTP/2"
        Protocol.HTTP_1_1 -> "HTTP/1.1"
        Protocol.HTTP_1_0 -> "HTTP/1.0"
        Protocol.H2_PRIOR_KNOWLEDGE -> "HTTP/2 (prior knowledge)"
        Protocol.QUIC -> "QUIC"
        Protocol.HTTP_3 -> "HTTP/3"
        Protocol.SPDY_3 -> "SPDY/3.1"
    }

/** 是否 HTTP/2 层面的失败（流重置、协议错误），区别于 DNS/连接类失败。 */
fun isHttp2Failure(error: IOException): Boolean {
    val message = error.message?.lowercase() ?: return false
    return "stream was reset" in message ||
        "protocol_error" in message ||
        "http/2" in message && "error" in message
}

/**
 * 网络拦截器：记录每个真实请求实际协商出的协议与 Alt-Svc 宣告。
 * 放在网络层才能拿到重定向每一跳的真实协议；只读响应元数据，
 * 不碰请求/响应体，不改变任何请求行为。响应体读取阶段的流重置
 * 不经过这里，由上层流式重试处理。
 */
class HttpProtocolObservationInterceptor(
    private val mode: HttpProtocolMode,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            if (mode == HttpProtocolMode.AUTO && isHttp2Failure(e)) {
                HttpProtocolObservations.recordHttp2Failure(request.url.host, e)
            }
            throw e
        }
        HttpProtocolObservations.record(
            host = request.url.host,
            protocol = response.protocol,
            altSvcHttp3 = altSvcAdvertisesHttp3(response.header("Alt-Svc")),
            mode = mode,
            isHttps = request.url.isHttps,
        )
        return response
    }
}
