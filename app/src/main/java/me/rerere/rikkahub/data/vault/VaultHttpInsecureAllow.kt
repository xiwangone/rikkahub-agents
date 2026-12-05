package me.rerere.rikkahub.data.vault

/**
 * 明文 http 目标的进程内允许表（按 host 记）。
 *
 * 取舍：
 * - **私网放行**：本工具每次调用都有审批且不可 Always Allow，硬拒 http 只会把调用方推去
 *   无审批无审计的旁路（shell 注入凭证后手写请求），总安全度反而下降。
 * - **公网仍拒**：那才是真会把凭证暴露到互联网的场景。
 * - **只存内存、按 host 记**：重启清零，避免“一次声明、长期放开明文”；换凭证不必重声明。
 * - **不替代审批**：本表只免掉“重复声明参数”。
 */
object VaultHttpInsecureAllow {

    private val hosts: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun isAllowed(host: String): Boolean = hosts.contains(normalize(host))

    fun allow(host: String) {
        hosts.add(normalize(host))
    }

    /** 进程级清空，供测试与「清空会话状态」类入口使用。 */
    fun clear() {
        hosts.clear()
    }

    fun snapshot(): List<String> = hosts.sorted()

    private fun normalize(host: String): String =
        host.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()

    /**
     * 私网 / 局域网 / 链路本地判定（IPv4 字面量、IPv6 ULA/Link-local、`.local` 类主机名）。
     *
     * 刻意不做 DNS 解析（与 `McpUrlGuard.isLoopback` 同一取舍）：判定要确定，不能依赖解析时的
     * 网络状态；真正的把关是每次调用的审批。`100.64.0.0/10` 必须算私网（CGNAT，组网工具默认用它）。
     */
    fun isPrivateHost(host: String): Boolean {
        val h = normalize(host)
        if (h.isEmpty()) return false
        if (h == "localhost") return true
        if (h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa")) return true
        return if (h.contains(':')) isPrivateIpv6(h) else isPrivateIpv4(h)
    }

    /** 环回（本机）：明文 http 直接放行 —— 凭证不出本机。 */
    fun isLoopbackHost(host: String): Boolean {
        val h = normalize(host)
        if (h == "localhost") return true
        if (h.contains(':')) return isIpv6Loopback(h)
        val parts = h.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        // 127/8 与未指定地址 0.0.0.0 都指向本机
        return a == 127 || h == "0.0.0.0"
    }

    /** IPv6 环回：`::1`、完全展开形态 `0:0:0:0:0:0:0:1`、IPv4-mapped 的 `::ffff:127.x`（带 zone 也认）。 */
    private fun isIpv6Loopback(host: String): Boolean {
        val text = host.removePrefix("[").removeSuffix("]").substringBefore('%')
        if (text == "::1") return true
        for (marker in listOf("::ffff:", "0:0:0:0:0:ffff:")) {
            if (text.startsWith(marker)) {
                val parts = text.removePrefix(marker).split('.')
                return parts.size == 4 && parts[0].toIntOrNull() == 127
            }
        }
        val groups = text.split(':')
        if (groups.size != 8) return false
        val headZero = groups.take(7).all {
            it.isEmpty() || it.trimStart('0').isEmpty() || it.toIntOrNull(16) == 0
        }
        return headZero && groups[7].toIntOrNull(16) == 1
    }

    /**
     * IPv6：ULA fc00::/7、链路本地 fe80::/10、环回 ::1。
     *
     * 按首个 16 位段的取值判断，而不是字符串前缀：fe80::/10 覆盖 fe80–febf，
     * 只匹配 "fe80" 会漏掉 fe90::/fea0::/feb0::（同为链路本地，必须算私网）。
     */
    private fun isPrivateIpv6(h: String): Boolean {
        if (h == "::1") return true
        val first = h.substringBefore(':').substringBefore('%')
        val group = first.takeIf { it.length in 1..4 }?.toIntOrNull(16) ?: return false
        return (group and 0xfe00) == 0xfc00 || (group and 0xffc0) == 0xfe80
    }

    /** IPv4 字面量：只接受四段十进制；段数或取值不符一律按公网处理（宁严不宽）。 */
    private fun isPrivateIpv4(h: String): Boolean {
        val parts = h.split('.')
        if (parts.size != 4) return false
        val nums = parts.mapNotNull { p -> p.toIntOrNull()?.takeIf { it in 0..255 } }
        if (nums.size != 4) return false
        val a = nums[0]
        val b = nums[1]
        return a == 10 ||                                  // 10.0.0.0/8
            (a == 172 && b in 16..31) ||                   // 172.16.0.0/12
            (a == 192 && b == 168) ||                      // 192.168.0.0/16
            (a == 100 && b in 64..127) ||                  // 100.64.0.0/10 (CGNAT / tailnet)
            (a == 169 && b == 254) ||                      // 169.254.0.0/16 (link-local)
            a == 127                                       // 127.0.0.0/8
    }
}
