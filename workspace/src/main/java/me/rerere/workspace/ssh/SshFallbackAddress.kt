package me.rerere.workspace.ssh

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

/** 备用地址上限：主地址之外最多 5 个。再多一次连接要等太久，尾网 + 公网 + V6 + 一个备用的量够了。 */
const val MAX_FALLBACK_ADDRESSES = 5

/**
 * 一台主机的备用拨号地址：与主地址同一台机器、同一套凭据，只是换条路拨号
 * （如尾网 IP 不通时改走公网 IP 或 V6）。
 *
 * [port] 为空时用主机的端口。host 存原始字面量（IPv6 不带方括号，由展示层加）。
 */
@Serializable
data class SshFallbackAddress(
    val host: String,
    val port: Int? = null,
) {
    /** 带端口的展示地址：IPv6 字面量加方括号，如 `[2606:…]:22`。 */
    fun displayAddress(defaultPort: Int): String {
        val p = port ?: defaultPort
        return if (host.contains(":")) "[$host]:$p" else "$host:$p"
    }
}

private val fallbackAddressesJson = Json { ignoreUnknownKeys = true }

/**
 * 解析一行备用地址输入，接受 `host`、`host:port`、`[ipv6]`、`[ipv6]:port` 与
 * 裸 IPv6 字面量（多个 `:`、无端口）。端口越界或格式非法返回 null（调用方丢弃该行）。
 */
fun parseFallbackAddressText(raw: String): SshFallbackAddress? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    if (text.startsWith("[")) {
        val close = text.indexOf(']')
        if (close < 0) return null
        val host = text.substring(1, close).trim()
        if (!isValidFallbackHost(host)) return null
        val rest = text.substring(close + 1)
        val port = when {
            rest.isEmpty() -> null
            rest.startsWith(":") -> rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            else -> return null
        }
        return SshFallbackAddress(host, port)
    }
    val colonCount = text.count { it == ':' }
    if (colonCount > 1) {
        if (!isValidIpv6Literal(text)) return null
        return SshFallbackAddress(text, null)
    }
    if (colonCount == 1) {
        val (h, p) = text.split(":", limit = 2)
        val host = h.trim()
        if (!isValidFallbackHost(host)) return null
        val port = p.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return SshFallbackAddress(host, port)
    }
    if (!isValidFallbackHost(text)) return null
    return SshFallbackAddress(text, null)
}

/** 整表解析可编辑行：空行放行，任一非法非空行整表拒绝，不静默丢行。 */
fun parseFallbackAddressLines(lines: List<String>): List<SshFallbackAddress>? {
    val parsed = ArrayList<SshFallbackAddress>(lines.size)
    for (line in lines) {
        if (line.isBlank()) continue
        parsed += parseFallbackAddressText(line) ?: return null
    }
    return normalizeFallbackAddresses(parsed)
}

/**
 * 主机名字面量校验：空格与非法字符直接拒（拨号时才失败太晚，UI 行内标红靠它）。
 * 域名 / IPv4 走字符集；含 `:` 的走 IPv6 字面量校验。
 */
private fun isValidIpv4Literal(host: String): Boolean {
    val octets = host.split('.')
    return octets.size == 4 && octets.all { octet ->
        octet.isNotEmpty() && octet.all { it in '0'..'9' } &&
            octet.toIntOrNull()?.let { it in 0..255 } == true
    }
}

private fun isValidFallbackHost(host: String): Boolean {
    if (host.isEmpty() || host.any { it.isWhitespace() }) return false
    if (host.contains(':')) return isValidIpv6Literal(host)
    if ('.' in host && host.all { it in '0'..'9' || it == '.' }) return isValidIpv4Literal(host)
    return host.all { it in 'a'..'z' || it in 'A'..'Z' || it.isDigit() || it == '.' || it == '-' || it == '_' }
}

/** IPv6 字面量允许的字符：十六进制数字、冒号与点（点只出现在末组 IPv4 段）。 */
private val ipv6LiteralChars: Set<Char> = buildSet {
    addAll('0'..'9')
    addAll('a'..'f')
    addAll('A'..'F')
    add(':')
    add('.')
}

private fun isIpv6Charset(host: String): Boolean = host.all { it in ipv6LiteralChars }

/** 未压缩的 IPv6 必须恰好 8 组；末组为 IPv4 形式时 7 组。 */
private fun hasFullIpv6Groups(groups: List<String>): Boolean {
    if (groups.size == 8) return true
    return groups.size == 7 && groups.last().contains('.')
}

/** IPv4 段只能出现在末组。 */
private fun hasMisplacedIpv4Group(groups: List<String>): Boolean =
    groups.dropLast(1).any { it.contains('.') }

/** 非 IPv4 组最多 4 个十六进制字符。 */
private fun hasOversizedIpv6Group(groups: List<String>): Boolean =
    groups.any { !it.contains('.') && it.length > 4 }

/** IPv6 不能包含三连冒号，也不能只有单边冒号。 */
private fun hasValidIpv6Boundaries(host: String): Boolean {
    if (":::" in host) return false
    if (host.startsWith(':') && !host.startsWith("::")) return false
    if (host.endsWith(':') && !host.endsWith("::")) return false
    return true
}

/** 嵌入式 IPv4 只能位于末组，且必须占用最后两个 IPv6 组。 */
private fun hasValidIpv4Tail(host: String, groups: List<String>): Boolean {
    val ipv4Tail = groups.lastOrNull()?.takeIf { it.contains('.') }
    if (ipv4Tail == null) return groups.none { it.contains('.') }
    if (!host.endsWith(ipv4Tail)) return false
    return isValidIpv4Literal(ipv4Tail)
}

/** 未压缩 IPv6 用满全部 8 组；压缩 IPv6 至少要压掉一组。 */
private fun hasValidIpv6GroupCount(compressionSegments: Int, groups: List<String>): Boolean =
    when (compressionSegments) {
        1 -> hasFullIpv6Groups(groups)
        2 -> groups.size + (if (groups.lastOrNull()?.contains('.') == true) 1 else 0) <= 7
        else -> false
    }

/** IPv6 字面量校验（只拦明显非法：非法字符、`:::`、单边冒号、组数超限）。 */
private fun isValidIpv6Literal(host: String): Boolean {
    if (host.isEmpty() || !isIpv6Charset(host)) return false
    if (!hasValidIpv6Boundaries(host)) return false
    val compressed = host.split("::")
    val groups = host.replace("::", ":").split(':').filter { it.isNotEmpty() }
    if (hasMisplacedIpv4Group(groups)) return false
    if (!hasValidIpv4Tail(host, groups)) return false
    if (hasOversizedIpv6Group(groups)) return false
    if (!hasValidIpv6GroupCount(compressed.size, groups)) return false
    return groups.isNotEmpty() || host == "::"
}

/**
 * 归一化备用地址列表：去空白、去重、截到上限。UI 保存与落盘前都走这里，
 * 保证存量里不会出现超限或重复行。
 */
fun normalizeFallbackAddresses(input: List<SshFallbackAddress>): List<SshFallbackAddress> {
    val seen = LinkedHashSet<Pair<String, Int?>>()
    val out = ArrayList<SshFallbackAddress>()
    for (entry in input) {
        val host = entry.host.trim()
        if (!isValidFallbackHost(host)) continue
        // 端口同样要拦住越界值：JSON 列可能来自导入的备份或手改的工作区配置，
        // 0 / 65536 之类会一路带到 JSch 拨号，报出的错与「不通」难分辨。
        if (entry.port != null && entry.port !in 1..65535) continue
        // 去重键用小写 host：DNS 与 IPv6 字面量不区分大小写，
        // `EXAMPLE.com` 与 `example.com` 是同一台机器，只留先出现的一行。
        // 存的值保持原样（只 trim），展示不改。
        if (!seen.add(host.lowercase() to entry.port)) continue
        out += SshFallbackAddress(host, entry.port)
        if (out.size >= MAX_FALLBACK_ADDRESSES) break
    }
    return out
}

/**
 * 解析备用地址 JSON（Room 列 / 工作区配置共用格式）：对象数组 `[{"host","port"}]`；
 * 兼容历史纯字符串数组 `["host-b","host-c"]`（端口取主机的）。损坏直接当空，
 * 不抛错（坏一行配置不能拖垮整台主机）。
 */
fun parseFallbackAddressesJson(raw: String?): List<SshFallbackAddress> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val array = fallbackAddressesJson.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
        array.mapNotNull { item ->
            when (item) {
                is JsonObject -> runCatching {
                    fallbackAddressesJson.decodeFromJsonElement<SshFallbackAddress>(item)
                }.getOrNull()?.takeIf { isValidFallbackHost(it.host) && (it.port == null || it.port in 1..65535) }
                is JsonPrimitive -> item.contentOrNull?.let { parseFallbackAddressText(it) }
                else -> null
            }
        }
    }.getOrDefault(emptyList())
}

/** 编码备用地址列表：空表存 null（列保持空，与“未配置”同一口径）。 */
fun encodeFallbackAddresses(list: List<SshFallbackAddress>): String? {
    val normalized = normalizeFallbackAddresses(list)
    if (normalized.isEmpty()) return null
    return fallbackAddressesJson.encodeToString(
        ListSerializer(SshFallbackAddress.serializer()),
        normalized,
    )
}

/**
 * 拨号候选顺序：主地址在先，备用地址按配置顺序跟后（端口缺省取主端口），
 * 与主地址重复的行去掉。调用方按序尝试，通一个即用。
 *
 * 与主地址比对同样不区分大小写：归一化只去备选之间的重，备选与主地址
 * 仅大小写不同（如主 `example.com`、备选 `EXAMPLE.com`）仍会在这里撞上。
 */
fun fallbackAddressTargets(
    primaryHost: String,
    primaryPort: Int,
    fallbacks: List<SshFallbackAddress>,
): List<Pair<String, Int>> {
    val out = ArrayList<Pair<String, Int>>()
    val seen = LinkedHashSet<Pair<String, Int>>()
    out += primaryHost to primaryPort
    seen += primaryHost.lowercase() to primaryPort
    for (fb in normalizeFallbackAddresses(fallbacks)) {
        val target = fb.host to (fb.port ?: primaryPort)
        if (!seen.add(target.first.lowercase() to target.second)) continue
        out += target
    }
    return out
}

/**
 * 按用户/助手自选地址收窄拨号候选：[requested] 为空返回全部候选（主地址在先、
 * 备用按序，失败自动切换且调用方记录实际地址）；非空时只返回与之匹配的那一个
 * （单独连接，不自动切其它地址），匹配不上返回 null 由调用方显式报错，
 * 不静默回落到主地址。地址写法同 [parseFallbackAddressText]，端口缺省取主端口。
 */
fun selectDialTargets(
    primaryHost: String,
    primaryPort: Int,
    fallbacks: List<SshFallbackAddress>,
    requested: String?,
): List<Pair<String, Int>>? {
    val all = fallbackAddressTargets(primaryHost, primaryPort, fallbacks)
    val text = requested?.trim().orEmpty()
    if (text.isEmpty()) return all
    val parsed = parseFallbackAddressText(text) ?: return null
    val wantedPort = parsed.port ?: primaryPort
    return all.filter { it.first.equals(parsed.host, ignoreCase = true) && it.second == wantedPort }
        .takeIf { it.isNotEmpty() }
}
