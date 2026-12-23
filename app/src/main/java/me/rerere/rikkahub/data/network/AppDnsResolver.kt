package me.rerere.rikkahub.data.network

import me.rerere.common.android.SafeRequestLoggingInterceptor
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.tunnel.TsnetBridge
import me.rerere.rikkahub.data.tunnel.isTailnetMagicDnsHost
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import me.rerere.common.http.CleartextDeniedException
import me.rerere.common.http.addCleartextGate
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.IDN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

private const val QCLASS_IN = 1
private const val QTYPE_CNAME = 5
private const val MAX_TTL_MS = 600_000L
private val DNS_MESSAGE_MEDIA_TYPE = "application/dns-message".toMediaType()

/** 内置 DoH / DoT 域名引导 IP：确保加密 DNS 握手前不依赖系统 DNS。 */
private val WELL_KNOWN_BOOTSTRAP_IPS: Map<String, List<String>> = mapOf(
    "dns.alidns.com" to listOf("223.5.5.5", "223.6.6.6"),
    "doh.pub" to listOf("1.12.12.12", "120.53.53.53", "119.29.29.29"),
    "dot.pub" to listOf("1.12.12.12", "120.53.53.53", "119.29.29.29"),
    "cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1"),
    "one.one.one.one" to listOf("1.1.1.1", "1.0.0.1"),
    "1dot1dot1dot1.cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1"),
    "dns.google" to listOf("8.8.8.8", "8.8.4.4"),
    "dns.quad9.net" to listOf("9.9.9.9", "149.112.112.112"),
    "dns.adguard-dns.com" to listOf("94.140.14.14", "94.140.15.15"),
)

@Volatile
private var cachedDohClient: Pair<List<String>, OkHttpClient>? = null

/**
 * 应用内独立 DNS 解析器：支持 DoH (RFC 8484)、DoT (RFC 7858) 与自定义直连 UDP/TCP DNS (RFC 1035)。
 */
object AppDnsResolver {

    const val QTYPE_A = 1
    const val QTYPE_AAAA = 28

    /** Tailscale 内置 DNS：只经隧道可达，直连永远不通。 */
    const val TAILNET_DNS_SERVER = "100.100.100.100"

    /** 「尾网 DNS」预设 id。 */
    const val TAILNET_PRESET_ID = "tailnet"

    data class DnsPreset(
        val id: String,
        val label: String,
        val dohUrl: String,
        val dotHost: String,
        val bootstrapIps: String,
        /** 只在自定义直连模式下提供：该服务器没有 DoH / DoT 端点。 */
        val customOnly: Boolean = false,
    )

    val PRESETS: List<DnsPreset> = listOf(
        DnsPreset(
            id = "alidns",
            label = "AliDNS (Alibaba)",
            dohUrl = "https://dns.alidns.com/dns-query",
            dotHost = "dns.alidns.com",
            bootstrapIps = "223.5.5.5, 223.6.6.6",
        ),
        DnsPreset(
            id = "dnspod",
            label = "DNSPod (Tencent)",
            dohUrl = "https://doh.pub/dns-query",
            dotHost = "dot.pub",
            bootstrapIps = "119.29.29.29, 1.12.12.12, 120.53.53.53",
        ),
        DnsPreset(
            id = "cloudflare",
            label = "Cloudflare (1.1.1.1)",
            dohUrl = "https://cloudflare-dns.com/dns-query",
            dotHost = "one.one.one.one",
            bootstrapIps = "1.1.1.1, 1.0.0.1",
        ),
        DnsPreset(
            id = "google",
            label = "Google (8.8.8.8)",
            dohUrl = "https://dns.google/dns-query",
            dotHost = "dns.google",
            bootstrapIps = "8.8.8.8, 8.8.4.4",
        ),
        DnsPreset(
            id = "quad9",
            label = "Quad9 (9.9.9.9)",
            dohUrl = "https://dns.quad9.net/dns-query",
            dotHost = "dns.quad9.net",
            bootstrapIps = "9.9.9.9, 149.112.112.112",
        ),
        DnsPreset(
            id = "adguard",
            label = "AdGuard DNS",
            dohUrl = "https://dns.adguard-dns.com/dns-query",
            dotHost = "dns.adguard-dns.com",
            bootstrapIps = "94.140.14.14, 94.140.15.15",
        ),
        DnsPreset(
            id = TAILNET_PRESET_ID,
            label = "Tailnet DNS (100.100.100.100)",
            dohUrl = "",
            dotHost = "",
            bootstrapIps = TAILNET_DNS_SERVER,
            customOnly = true,
        ),
    )

    private data class CacheEntry(
        val addresses: List<InetAddress>,
        /** Monotonic expiry (System.nanoTime), immune to wall-clock changes. */
        val expiresAtNanos: Long,
    )

    data class DnsParsedPacket(
        val rcode: Int,
        val truncated: Boolean,
        val addresses: List<InetAddress>,
        val minTtlSeconds: Long,
    )

    data class DnsTestOutcome(
        val mode: String,
        val endpoint: String,
        val domain: String,
        val elapsedMs: Long,
        val addresses: List<String>,
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    @Volatile
    private var lastConfigKey: String = ""

    @Volatile
    private var activeNetworkSetting: NetworkSetting = NetworkSetting()

    fun updateNetworkSetting(setting: NetworkSetting) {
        activeNetworkSetting = setting
    }

    /**
     * 供非 OkHttp 调用方（如 JSch SSH 会话探测与直连）优先按当前应用内网络配置解析 IPv4 地址：
     * 1. 用户配置的固定主机映射（`hostAddressOverrides`）；
     * 2. 应用内独立 DNS（DoH / DoT / 自定义 DNS，绕过手机系统 DNS 劫持）。
     * 未命中或未开启独立 DNS 时返回 null，由调用方继续走原有解析流程。
     */
    fun resolvePreferredIpv4(hostname: String): String? {
        val cleanHost = hostname.trim()
        if (cleanHost.isEmpty() || parseFixedAddress(cleanHost) != null) return null
        val setting = activeNetworkSetting
        val overrideIpv4 = setting.hostAddressOverrides
            .asSequence()
            .filter { it.enabled && it.host.trim().equals(cleanHost, ignoreCase = true) }
            .mapNotNull { parseFixedAddress(it.address) }
            .firstOrNull { it is java.net.Inet4Address }
            ?.hostAddress
        if (!overrideIpv4.isNullOrBlank()) return overrideIpv4
        if (setting.dnsMode == NetworkSetting.DNS_MODE_SYSTEM) return null
        // 尾网 MagicDNS 域名（*.ts.net）不发给公共 DNS：除非用户选了「尾网 DNS」预设
        // （100.100.100.100，经隧道 proxy 路由），否则直接跳过，调用方按原主机名走隧道拨号。
        // 与 OkHttp 侧 HostOverrideDns 的守卫同口径。
        if (shouldSkipPublicDnsForTailnetHost(cleanHost, setting)) return null
        // A cleartext refusal propagates: returning null here would
        // send the caller to the system resolver, overriding the
        // decision the user just made.
        return runCatching {
            resolve(cleanHost, setting, fallbackDns = Dns { emptyList() })
                .firstOrNull { it is java.net.Inet4Address }
                ?.hostAddress
        }.onFailure { if (it is CleartextDeniedException) throw it }.getOrNull()
    }

    fun invalidateCache() {
        cache.clear()
    }

    fun parseServerList(raw: String): List<String> =
        raw.split(',', ';', ' ', '\n', '\t')
            .map { it.trim() }
            .mapNotNull { token ->
                if (parseFixedAddress(token) != null) token else stripServerPort(token)
            }
            .distinct()

    fun resolve(
        hostname: String,
        setting: NetworkSetting,
        fallbackDns: Dns = Dns.SYSTEM,
    ): List<InetAddress> {
        val cleanHost = hostname.trim()
        if (cleanHost.isEmpty()) throw UnknownHostException("empty hostname")
        parseFixedAddress(cleanHost)?.let { return listOf(it) }

        val cfgKey = dnsConfigKey(setting)
        if (cfgKey != lastConfigKey) {
            lastConfigKey = cfgKey
            cache.clear()
        }

        val cacheKey = "$cfgKey|${cleanHost.lowercase()}"
        cache[cacheKey]?.let { entry ->
            if (System.nanoTime() < entry.expiresAtNanos && entry.addresses.isNotEmpty()) {
                return entry.addresses
            }
            cache.remove(cacheKey, entry)
        }

        val bootstrapServers = parseServerList(setting.customDnsServers)
            .ifEmpty { listOf("223.5.5.5", "119.29.29.29", "1.1.1.1", "8.8.8.8") }
        val qtypes = if (setting.dnsEnableIpv6) listOf(QTYPE_A, QTYPE_AAAA) else listOf(QTYPE_A)

        // A cleartext refusal is the user's policy decision, not a
        // transient resolution failure: it propagates instead of
        // being folded into the empty result that triggers the
        // system-DNS fallback below.
        val resolved = runCatching {
            resolveByMode(setting, bootstrapServers, cleanHost, qtypes)
        }.onFailure { if (it is CleartextDeniedException) throw it }.getOrNull()

        if (resolved != null && resolved.first.isNotEmpty()) {
            // No TTL floor: a zero-TTL answer is used for this lookup
            // only and never cached, and a short positive TTL expires
            // on schedule instead of serving a stale address.
            val ttlMs = (resolved.second * 1_000L).coerceAtMost(MAX_TTL_MS)
            if (ttlMs > 0) {
                cache[cacheKey] = CacheEntry(
                    resolved.first,
                    System.nanoTime() + ttlMs * 1_000_000L,
                )
            }
            return resolved.first
        }

        if (setting.dnsFallbackToSystem || setting.dnsMode == NetworkSetting.DNS_MODE_SYSTEM) {
            return fallbackDns.lookup(cleanHost)
        }
        throw UnknownHostException("App independent DNS (${setting.dnsMode}) failed to resolve $cleanHost")
    }

    /** 供网络设置页一键测试当前 DNS 配置并返回延迟与解析结果。 */
    fun testResolve(
        domain: String,
        setting: NetworkSetting,
    ): DnsTestOutcome {
        invalidateCache()
        val target = domain.trim().ifEmpty { NetworkSetting.DEFAULT_DNS_TEST_DOMAIN }
        // MagicDNS 域名（*.ts.net）不发给公共 DNS：除非当前配置就是尾网 DNS
        // （自定义模式 + 服务器含 100.100.100.100，此时只问尾网服务器，见
        // resolveViaCustomServers），否则拒绝测试并说明原因；系统模式除外——
        // 系统解析可能经本机隧道解析 MagicDNS，交给系统处理。
        if (isTailnetMagicDnsHost(target) && setting.dnsMode != NetworkSetting.DNS_MODE_SYSTEM &&
            !usesTailnetDns(setting)
        ) {
            throw UnknownHostException(
                "MagicDNS domain $target cannot be tested with public DNS; " +
                    "use Tailnet DNS (${TAILNET_DNS_SERVER}) to resolve tailnet names",
            )
        }
        val start = System.nanoTime()
        val bootstrapServers = parseServerList(setting.customDnsServers)
            .ifEmpty { listOf("223.5.5.5", "119.29.29.29", "1.1.1.1", "8.8.8.8") }
        val qtypes = if (setting.dnsEnableIpv6) listOf(QTYPE_A, QTYPE_AAAA) else listOf(QTYPE_A)
        val endpoint = when (setting.dnsMode) {
            NetworkSetting.DNS_MODE_DOH -> setting.dohUrl.trim().ifEmpty { NetworkSetting.DEFAULT_DOH_URL }
            NetworkSetting.DNS_MODE_DOT -> setting.dotHost.trim().ifEmpty { NetworkSetting.DEFAULT_DOT_HOST }
            NetworkSetting.DNS_MODE_CUSTOM -> bootstrapServers.joinToString(", ")
            else -> "System DNS"
        }
        val resolved = resolveByMode(setting, bootstrapServers, target, qtypes)?.first
        // 与 resolve() 同口径：独立 DNS 无结果时按 dnsFallbackToSystem 回退系统 DNS。
        // 原先 resolveByMode 返回空列表（非 null）时 `?:` 不触发，测试比运行时更严。
        val addresses = if (!resolved.isNullOrEmpty()) {
            resolved
        } else if (setting.dnsFallbackToSystem || setting.dnsMode == NetworkSetting.DNS_MODE_SYSTEM) {
            Dns.SYSTEM.lookup(target)
        } else {
            throw UnknownHostException("No A/AAAA record returned for $target via $endpoint")
        }
        if (addresses.isEmpty()) {
            throw UnknownHostException("No A/AAAA record returned for $target via $endpoint")
        }
        val elapsedMs = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
        return DnsTestOutcome(
            mode = setting.dnsMode,
            endpoint = endpoint,
            domain = target,
            elapsedMs = elapsedMs,
            addresses = addresses.mapNotNull { it.hostAddress }.distinct(),
        )
    }

    internal fun resolveBootstrapAddresses(
        host: String,
        bootstrapServers: List<String>,
    ): List<InetAddress> = resolveDnsBootstrapAddresses(host, bootstrapServers)

    internal fun parseHostPort(spec: String, defaultPort: Int): Pair<String, Int> =
        parseDnsHostPort(spec, defaultPort)

    fun buildQuery(id: Int, domain: String, qtype: Int = QTYPE_A): ByteArray =
        buildDnsWireQuery(id, domain, qtype)

    fun parseResponse(
        expectedId: Int?,
        buf: ByteArray,
        length: Int = buf.size,
        requestedHost: String = "",
    ): DnsParsedPacket? = parseDnsWireResponse(expectedId, buf, length, requestedHost)
}

/** [serverIp] 是否为尾网 DNS 服务器（须经隧道 proxy 路由，不可直连）。 */
internal fun isTailnetDnsServer(serverIp: String): Boolean =
    serverIp.trim() == AppDnsResolver.TAILNET_DNS_SERVER

/** 当前 DNS 配置是否走尾网 DNS（自定义直连模式 + 服务器含 100.100.100.100）。 */
internal fun usesTailnetDns(setting: NetworkSetting): Boolean =
    setting.dnsMode == NetworkSetting.DNS_MODE_CUSTOM &&
        AppDnsResolver.parseServerList(setting.customDnsServers).contains(AppDnsResolver.TAILNET_DNS_SERVER)

/** 尾网 MagicDNS 域名（*.ts.net）是否应跳过公共 DNS 解析。当前配置不是尾网 DNS 时跳过，调用方按原主机名走隧道拨号。 */
internal fun shouldSkipPublicDnsForTailnetHost(host: String, setting: NetworkSetting): Boolean =
    isTailnetMagicDnsHost(host) && !usesTailnetDns(setting)

private fun dnsConfigKey(setting: NetworkSetting): String =
    "${setting.dnsMode}|${setting.dohUrl.trim()}|${setting.dotHost.trim()}|${setting.customDnsServers.trim()}|${setting.dnsEnableIpv6}"

private fun resolveByMode(
    setting: NetworkSetting,
    bootstrapServers: List<String>,
    hostname: String,
    qtypes: List<Int>,
): Pair<List<InetAddress>, Long>? =
    when (setting.dnsMode) {
        NetworkSetting.DNS_MODE_DOH -> resolveViaDoh(
            dohUrl = setting.dohUrl.trim().ifEmpty { NetworkSetting.DEFAULT_DOH_URL },
            bootstrapServers = bootstrapServers,
            hostname = hostname,
            qtypes = qtypes,
        )
        NetworkSetting.DNS_MODE_DOT -> resolveViaDot(
            dotHostSpec = setting.dotHost.trim().ifEmpty { NetworkSetting.DEFAULT_DOT_HOST },
            bootstrapServers = bootstrapServers,
            hostname = hostname,
            qtypes = qtypes,
        )
        NetworkSetting.DNS_MODE_CUSTOM -> resolveViaCustomServers(
            servers = bootstrapServers,
            hostname = hostname,
            qtypes = qtypes,
        )
        else -> null
    }

/**
 * 自定义 DNS 服务器过滤：MagicDNS 域名（*.ts.net）只问尾网 DNS。
 * 用户在自定义服务器里混写 "1.1.1.1, 100.100.100.100" 时，按列表顺序逐个试会把
 * 尾网主机名先发给排在前面的公共 DNS（明文 UDP），公共侧返回任何答案还会被当成真解析结果。
 * 尾网服务器一条都没有时返回空列表，由调用方按“解析失败”处理（不再问公共 DNS）。
 */
/**
 * "100.100.100.100:53" 取 IP 部分：自定义服务器常被写成 `IP:端口`，
 * 原先整条被静默丢弃（parseFixedAddress 只认纯字面量），尾网预设随之无声失效。
 * 查询一律走 53 端口（resolveViaCustomServers 写死），端口后缀只接受写法、不区分端口。
 * IPv6 字面量含冒号，但冒号前部分不是合法地址，自然返回 null，不做剥离。
 */
private fun stripServerPort(token: String): String? {
    val lastColon = token.lastIndexOf(':')
    if (lastColon <= 0) return null
    val hostPart = token.substring(0, lastColon)
    val portPart = token.substring(lastColon + 1)
    val port = portPart.toIntOrNull() ?: return null
    if (port !in 1..65535) return null
    if (parseFixedAddress(hostPart) == null) return null
    return hostPart
}

internal fun effectiveCustomServers(servers: List<String>, hostname: String): List<String> =
    if (isTailnetMagicDnsHost(hostname)) servers.filter { isTailnetDnsServer(it) } else servers

private fun resolveViaCustomServers(
    servers: List<String>,
    hostname: String,
    qtypes: List<Int>,
): Pair<List<InetAddress>, Long> {
    val effectiveServers = effectiveCustomServers(servers, hostname)
    val allAddresses = mutableListOf<InetAddress>()
    var minTtl = 300L
    for (server in effectiveServers) {
        var serverSucceeded = false
        for (qtype in qtypes) {
            val parsed = runCatching { queryDnsUdpOrTcp(server, 53, hostname, qtype) }.getOrNull()
            if (parsed != null && parsed.addresses.isNotEmpty()) {
                allAddresses.addAll(parsed.addresses)
                minTtl = minOf(minTtl, parsed.minTtlSeconds)
                serverSucceeded = true
            }
        }
        if (serverSucceeded && allAddresses.isNotEmpty()) break
    }
    return allAddresses.distinct() to minTtl
}

/**
 * TLS parameters for a DoT connection to [dotHost]. Endpoint identification is
 * always on: a hostname endpoint is matched against the certificate DNS names
 * and an IP endpoint against its IP SANs, so a trusted chain for some other
 * identity is not enough. SNI is only sent for hostname endpoints; an IP
 * literal is not a valid SNI name.
 */
internal fun dotSslParameters(
    dotHost: String,
    params: SSLParameters = SSLParameters(),
): SSLParameters {
    val host = dotHost.trim().removeSurrounding("[", "]").trimEnd('.')
    params.endpointIdentificationAlgorithm = "HTTPS"
    params.serverNames = if (parseFixedAddress(host) == null) {
        listOf(SNIHostName(host))
    } else {
        emptyList()
    }
    return params
}

private fun resolveViaDot(
    dotHostSpec: String,
    bootstrapServers: List<String>,
    hostname: String,
    qtypes: List<Int>,
): Pair<List<InetAddress>, Long> {
    val (rawDotHost, dotPort) = parseDnsHostPort(dotHostSpec, defaultPort = 853)
    // The peer host handed to the socket factory is what endpoint
    // identification checks, so it carries the same normalized form the TLS
    // parameters are built from (no brackets, no trailing root dot).
    val dotHost = rawDotHost.trim().removeSurrounding("[", "]").trimEnd('.')
    val dotAddresses = resolveDnsBootstrapAddresses(dotHost, bootstrapServers)
    if (dotAddresses.isEmpty()) {
        throw UnknownHostException("Cannot bootstrap DoT host: $dotHost")
    }
    val allAddresses = mutableListOf<InetAddress>()
    var minTtl = 300L
    for (dotAddr in dotAddresses) {
        val ok = runCatching {
            Socket().use { rawSocket ->
                rawSocket.soTimeout = 4_000
                rawSocket.connect(InetSocketAddress(dotAddr, dotPort), 4_000)
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (sslFactory.createSocket(rawSocket, dotHost, dotPort, true) as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 4_000
                    sslSocket.sslParameters = dotSslParameters(dotHost, sslSocket.sslParameters)
                    sslSocket.startHandshake()
                    val out = DataOutputStream(sslSocket.outputStream)
                    val input = DataInputStream(sslSocket.inputStream)
                    for (qtype in qtypes) {
                        val txid = Random.nextInt(1, 0xFFFF)
                        val query = buildDnsWireQuery(txid, hostname, qtype)
                        out.writeShort(query.size)
                        out.write(query)
                        out.flush()
                        val respLen = input.readUnsignedShort()
                        if (respLen in 12..65535) {
                            val respBuf = ByteArray(respLen)
                            input.readFully(respBuf)
                            val parsed = parseDnsWireResponse(txid, respBuf, respLen, hostname)
                            if (parsed != null && parsed.addresses.isNotEmpty()) {
                                allAddresses.addAll(parsed.addresses)
                                minTtl = minOf(minTtl, parsed.minTtlSeconds)
                            }
                        }
                    }
                }
            }
        }.isSuccess
        if (ok && allAddresses.isNotEmpty()) break
    }
    return allAddresses.distinct() to minTtl
}

private fun resolveViaDoh(
    dohUrl: String,
    bootstrapServers: List<String>,
    hostname: String,
    qtypes: List<Int>,
): Pair<List<InetAddress>, Long> {
    val client = buildDohClient(bootstrapServers)
    val allAddresses = mutableListOf<InetAddress>()
    var minTtl = 300L
    for (qtype in qtypes) {
        val wireQuery = buildDnsWireQuery(0, hostname, qtype)
        val request = Request.Builder()
            .url(dohUrl)
            .header("Accept", "application/dns-message")
            .post(wireQuery.toRequestBody(DNS_MESSAGE_MEDIA_TYPE))
            .build()
        // A cleartext refusal aborts the whole lookup: asking again
        // for the next qtype would prompt twice for one decision.
        val parsed = runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("DoH HTTP ${response.code}")
                }
                val bytes = response.body?.bytes() ?: return@use null
                parseDnsWireResponse(expectedId = null, buf = bytes, length = bytes.size, requestedHost = hostname)
            }
        }.onFailure { if (it is CleartextDeniedException) throw it }.getOrNull()
        if (parsed != null && parsed.addresses.isNotEmpty()) {
            allAddresses.addAll(parsed.addresses)
            minTtl = minOf(minTtl, parsed.minTtlSeconds)
        }
    }
    return allAddresses.distinct() to minTtl
}

private fun buildDohClient(bootstrapServers: List<String>): OkHttpClient {
    cachedDohClient?.let { (servers, client) ->
        if (servers == bootstrapServers) return client
    }
    val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .dns { dohHost ->
            val list = resolveDnsBootstrapAddresses(dohHost, bootstrapServers)
            if (list.isEmpty()) throw UnknownHostException("Cannot bootstrap DoH host: $dohHost")
            list
        }
        // 最小请求日志：只记 host + 状态码 + 耗时。DoH 的 body/query 含域名明文，
        // 完整拦截器会把查询的域名记进日志。
        .addCleartextGate()
        .addInterceptor(SafeRequestLoggingInterceptor())
        .build()
    cachedDohClient = bootstrapServers to client
    return client
}

private fun resolveDnsBootstrapAddresses(
    host: String,
    bootstrapServers: List<String>,
): List<InetAddress> {
    val clean = host.trim().removeSurrounding("[", "]").trimEnd('.').lowercase()
    parseFixedAddress(clean)?.let { addr ->
        return listOf(InetAddress.getByAddress(clean, addr.address))
    }
    WELL_KNOWN_BOOTSTRAP_IPS[clean]?.let { ips ->
        val resolved = ips.mapNotNull { ip ->
            parseFixedAddress(ip)?.let { InetAddress.getByAddress(clean, it.address) }
        }
        if (resolved.isNotEmpty()) return resolved
    }
    for (server in bootstrapServers) {
        val parsed = runCatching { queryDnsUdpOrTcp(server, 53, clean, AppDnsResolver.QTYPE_A) }.getOrNull()
        if (parsed != null && parsed.addresses.isNotEmpty()) {
            return parsed.addresses
        }
    }
    return emptyList()
}

private fun parseDnsHostPort(spec: String, defaultPort: Int): Pair<String, Int> {
    val trimmed = spec.trim()
    if (trimmed.contains("://")) {
        val uri = runCatching { URI(trimmed) }.getOrNull()
        if (uri != null && !uri.host.isNullOrBlank()) {
            val port = if (uri.port in 1..65535) uri.port else defaultPort
            return uri.host.removeSurrounding("[", "]") to port
        }
    }
    if (trimmed.startsWith("[")) {
        val closeIdx = trimmed.indexOf(']')
        if (closeIdx > 0) {
            val host = trimmed.substring(1, closeIdx)
            val rest = trimmed.substring(closeIdx + 1)
            val port = if (rest.startsWith(":")) rest.drop(1).toIntOrNull() ?: defaultPort else defaultPort
            return host to port
        }
    }
    val colonCount = trimmed.count { it == ':' }
    if (colonCount == 1) {
        val host = trimmed.substringBefore(':')
        val port = trimmed.substringAfter(':').toIntOrNull() ?: defaultPort
        return host to port
    }
    return trimmed to defaultPort
}

private fun queryDnsUdpOrTcp(
    serverIp: String,
    port: Int = 53,
    domain: String,
    qtype: Int = AppDnsResolver.QTYPE_A,
    timeoutMs: Int = 2_500,
): AppDnsResolver.DnsParsedPacket? {
    val serverAddr = parseFixedAddress(serverIp) ?: return null
    // 尾网 DNS 只经隧道可达：直连 100.100.100.100 永远不通，须经隧道 proxy 路由。
    if (isTailnetDnsServer(serverIp)) {
        return queryDnsViaTailnetProxy(domain, qtype, timeoutMs)
    }
    val txid = Random.nextInt(1, 0xFFFF)
    val query = buildDnsWireQuery(txid, domain, qtype)
    val udpResult = runCatching {
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            socket.connect(serverAddr, port)
            socket.send(DatagramPacket(query, query.size))
            val buf = ByteArray(4_096)
            val packet = DatagramPacket(buf, buf.size)
            socket.receive(packet)
            parseDnsWireResponse(txid, buf, packet.length, domain)
        }
    }.getOrNull()
    if (udpResult != null && !udpResult.truncated) {
        return udpResult
    }
    return runCatching {
        queryDnsTcp(serverAddr, port, txid, query, domain, timeoutMs)
    }.getOrNull() ?: udpResult
}

private fun queryDnsTcp(
    serverAddr: InetAddress,
    port: Int,
    txid: Int,
    query: ByteArray,
    domain: String,
    timeoutMs: Int,
): AppDnsResolver.DnsParsedPacket? {
    Socket().use { socket ->
        socket.soTimeout = timeoutMs
        socket.connect(InetSocketAddress(serverAddr, port), timeoutMs)
        val out = DataOutputStream(socket.getOutputStream())
        val input = DataInputStream(socket.getInputStream())
        out.writeShort(query.size)
        out.write(query)
        out.flush()
        val respLen = input.readUnsignedShort()
        if (respLen !in 12..65535) return null
        val buf = ByteArray(respLen)
        input.readFully(buf)
        return parseDnsWireResponse(txid, buf, respLen, domain)
    }
}

/**
 * 经隧道 proxy 向尾网 DNS 发 TCP 查询（与诊断 1.6b 同口径：2 字节长度前缀 + [AppDnsResolver.buildQuery] / [AppDnsResolver.parseResponse]）。
 * 隧道未运行时返回 null，由调用方走下一服务器 / 回退。代理端口不主动关闭：DNS 查询高频，
 * 复用已建端口（隧道停止时缓存随之清空）。
 */
private fun queryDnsViaTailnetProxy(
    domain: String,
    qtype: Int,
    timeoutMs: Int,
): AppDnsResolver.DnsParsedPacket? {
    val localPort = TsnetBridge.proxyToBlocking(AppDnsResolver.TAILNET_DNS_SERVER, 53) ?: return null
    val txid = Random.nextInt(1, 0xFFFF)
    val query = buildDnsWireQuery(txid, domain, qtype)
    val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    return runCatching {
        queryDnsTcp(loopback, localPort, txid, query, domain, timeoutMs)
    }.getOrNull()
}

private fun buildDnsWireQuery(
    id: Int,
    domain: String,
    qtype: Int,
): ByteArray {
    val asciiDomain = runCatching {
        IDN.toASCII(domain.trim().trimEnd('.'))
    }.getOrDefault(domain.trim().trimEnd('.'))
    val out = ByteArrayOutputStream(64)
    out.write((id shr 8) and 0xFF)
    out.write(id and 0xFF)
    out.write(byteArrayOf(0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
    for (label in asciiDomain.split('.')) {
        if (label.isEmpty()) continue
        val bytes = label.toByteArray(Charsets.US_ASCII)
        require(bytes.size <= 63) { "DNS label too long: $label" }
        out.write(bytes.size)
        out.write(bytes)
    }
    out.write(0)
    out.write((qtype shr 8) and 0xFF)
    out.write(qtype and 0xFF)
    out.write((QCLASS_IN shr 8) and 0xFF)
    out.write(QCLASS_IN and 0xFF)
    return out.toByteArray()
}

private fun parseDnsWireResponse(
    expectedId: Int?,
    buf: ByteArray,
    length: Int,
    requestedHost: String,
): AppDnsResolver.DnsParsedPacket? {
    if (length < 12 || length > buf.size) return null
    val txid = readU16(buf, 0)
    if (expectedId != null && txid != expectedId) return null
    val flags = readU16(buf, 2)
    if (flags and 0x8000 == 0) return null
    val qdCount = readU16(buf, 4)
    val anCount = readU16(buf, 6)

    val answerStart = skipQuestionSection(buf, qdCount, length)
    if (answerStart < 0) return null

    val addresses = mutableListOf<InetAddress>()
    var minTtl = Long.MAX_VALUE
    val hostForAddress = requestedHost.trim().takeIf { it.isNotEmpty() }
    var offset = answerStart

    repeat(anCount) {
        val nextOffset = decodeAnswerRecord(buf, offset, length, hostForAddress, addresses) { ttl ->
            if (ttl < minTtl) minTtl = ttl
        }
        if (nextOffset < 0) return null
        offset = nextOffset
    }

    return AppDnsResolver.DnsParsedPacket(
        rcode = flags and 0x000F,
        truncated = (flags and 0x0200) != 0,
        addresses = addresses,
        // No floor: TTL 0 stays 0 so the caller does not cache the
        // answer. Only the upper bound is enforced here.
        minTtlSeconds = if (minTtl == Long.MAX_VALUE) 120L else minTtl.coerceAtMost(600L),
    )
}

private fun skipQuestionSection(buf: ByteArray, qdCount: Int, length: Int): Int {
    var offset = 12
    repeat(qdCount) {
        offset = skipDnsName(buf, offset, length)
        if (offset < 0 || offset + 4 > length) return -1
        offset += 4
    }
    return offset
}

private inline fun decodeAnswerRecord(
    buf: ByteArray,
    startOffset: Int,
    length: Int,
    hostForAddress: String?,
    outAddresses: MutableList<InetAddress>,
    onTtl: (Long) -> Unit,
): Int {
    val offset = skipDnsName(buf, startOffset, length)
    if (offset < 0 || offset + 10 > length) return -1
    val rrType = readU16(buf, offset)
    val rrClass = readU16(buf, offset + 2)
    val ttl = readU32(buf, offset + 4)
    val rdLength = readU16(buf, offset + 8)
    val rdataOffset = offset + 10
    if (rdataOffset + rdLength > length) return -1
    val isIpRecord = (rrType == AppDnsResolver.QTYPE_A && rdLength == 4) ||
        (rrType == AppDnsResolver.QTYPE_AAAA && rdLength == 16)
    // A CNAME hop bounds how long the chain's addresses may be
    // cached: a short-lived alias must not keep serving the target
    // it pointed at after the alias itself has expired.
    if (rrClass == QCLASS_IN && rrType == QTYPE_CNAME) {
        onTtl(ttl)
    }
    if (rrClass == QCLASS_IN && isIpRecord) {
        val rawBytes = buf.copyOfRange(rdataOffset, rdataOffset + rdLength)
        runCatching {
            if (hostForAddress != null) {
                InetAddress.getByAddress(hostForAddress, rawBytes)
            } else {
                InetAddress.getByAddress(rawBytes)
            }
        }.getOrNull()?.let { addr ->
            outAddresses.add(addr)
            onTtl(ttl)
        }
    }
    return rdataOffset + rdLength
}

private fun skipDnsName(buf: ByteArray, startOffset: Int, length: Int): Int {
    var i = startOffset
    var steps = 0
    while (i < length) {
        if (++steps > 128) return -1
        val b = buf[i].toInt() and 0xFF
        when {
            b == 0 -> return i + 1
            (b and 0xC0) == 0xC0 -> return if (i + 1 < length) i + 2 else -1
            (b and 0xC0) != 0 -> return -1
            else -> i += 1 + b
        }
    }
    return -1
}

private fun readU16(buf: ByteArray, offset: Int): Int =
    ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

private fun readU32(buf: ByteArray, offset: Int): Long =
    ((buf[offset].toLong() and 0xFFL) shl 24) or
        ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
        ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
        (buf[offset + 3].toLong() and 0xFFL)
