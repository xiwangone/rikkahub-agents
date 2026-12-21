package me.rerere.rikkahub.utils

import java.util.Locale

/**
 * 日志脱敏工具：避免在请求日志 / 应用日志中暴露明文凭证（如 `Authorization: Bearer sk-xxx`）。
 *
 * 策略分三层，全部「前 3 后 3 + ***」脱敏（长度不足 6 时完全隐藏）：
 *  1. 结构化字段：请求头（[maskHeader]）与 URL query（[maskUrl]）按**字段名**判定；
 *  2. 已知前缀 token：`sk-…` / `xai-…` / `gsk_…` / `AIza…` / `ghp_…` / `AKIA…` / JWT 等；
 *  3. 键值形态（[maskText]）：自由文本里 `api_key=…` / `"token": "…"` 这类**带敏感键名**的值。
 *
 * 设计约束（踩坑教训）：启发式必须**保守**——只在「键名明确敏感」或「token 前缀明确」时才掩，
 * 不做通用高熵串猜测，避免把正常日志文本误掩成 *** 反而无法排查。
 */
object LogRedactor {
    /**
     * 请求头日志白名单：只有这些已知不含凭证的头才原样打印，其余一律掩掉。
     * 黑名单列举敏感头名必然漏掉用户自配的自定义凭证头（如网关的
     * `cf-access-client-secret`、自建服务的任意 `x-*-auth`），白名单下
     * 新头名默认不打印。代价是排查时看不到自定义头的原值，可接受。
     */
    private val SAFE_HEADER_KEYS =
        setOf(
            "accept",
            "accept-encoding",
            "accept-language",
            "anthropic-version",
            "cache-control",
            "connection",
            "content-length",
            "content-type",
            "date",
            "etag",
            "expires",
            "host",
            "last-modified",
            "openai-version",
            "pragma",
            "retry-after",
            "server",
            "user-agent",
            "vary",
            "x-request-id",
        )

    /** 限流计数类响应头前缀：只有数值配额，可原样打印。 */
    private val SAFE_HEADER_PREFIXES = listOf("x-ratelimit-", "ratelimit-")

    /**
     * 自由文本中「敏感键名 = 值」形态的键名集合（大小写不敏感，见 [KEYED_SECRET_REGEX]）。
     * 与 ai 侧 JSON 脱敏（`me.rerere.ai.util.isSecretKey`）共用同一张敏感词表：
     * `passphrase` / `credentials?` / `signature` 是本次补齐的缺口 —— 此前
     * `passphrase=…` / `"credentials": "…"` 形态的值会随自由文本日志原样落盘，
     * 而同一值走 JSON 结构日志时已被脱敏。 */
    /** 文本脱敏的字符上限：超大文本直接跳过，避免连续正则替换在堆上复制数份等大字符串。 */
    private const val MAX_REDACT_CHARS = 1024 * 1024

    // code / code_verifier 是 OAuth 授权码与 PKCE 校验值：表单体与回调 query 里以裸键名出现。
    // 裸 code 会误掩长字符串形态的业务 code 字段（数值与短值不满足值长下限、不受影响），
    // 脱敏场景宁可保守，与 query 后缀词表的取舍一致。长键名在前，避免 code 先行截断匹配。
    private const val KEYED_SECRET_KEYS =
        "authorization|proxy-authorization|x-api-key|api[-_]?key|apikey|x-auth-token|x-access-token|" +
            "access[-_]?token|auth[-_]?token|refresh[-_]?token|client[-_]?secret|secret|password|passwd|pwd|" +
            "passphrase|credentials?|signature|private[-_]?key|bearer|seed|totp|" +
            "code[-_]?verifier|authorization[-_]?code|code"

    /**
     * 自由文本里 URL query 形态的敏感参数名（`?key=…` / `&token=…`）。
     * 与 [KEYED_SECRET_KEYS] 分开：query 必须带 `?` / `&` 前缀，这样普通散文里的
     * `key=xxx`（文档示例、缓存键名等）不会被误掩。
     */
    /**
     * URL query 敏感参数名的**后缀词表**。
     *
     * 用后缀而非精确匹配：真实参数名常带前缀或驼峰写法（`tavilyApiKey`、`my_api_key`、`X-Api-Key`），
     * 精确集合会整条漏掩 —— 形如 `?tavilyApiKey=…` 的参数值会随 URL 原样进入日志。
     * 代价是轻微误掩（如 `monkey=`），脱敏场景下宁可保守。
     */
    private const val QUERY_SECRET_SUFFIXES =
        "key|token|secret|password|passwd|pwd|auth|authorization|signature|sign|sig|credential|" +
            "code|verifier"

    /**
     * 已知凭证前缀的 token（覆盖常见厂商），见 [KnownSecretPrefixes]。
     * 注意：**没有固定前缀**的 key（如自建/国内厂商）不在此列，由 [KEYED_SECRET_REGEX] 兜底。
     */
    private val SECRET_PREFIX_REGEX = KnownSecretPrefixes.combinedRegex()

    /**
     * 自由文本中「敏感键名 + 分隔符 + 值」形态：`api_key=xxx`、`"token": "xxx"`、`password: xxx`。
     * 值要求 ≥8 位且不含空白，避免把普通短词误掩。
     */
    private val KEYED_SECRET_REGEX =
        Regex(
            """(?i)(\b(?:$KEYED_SECRET_KEYS)\b["']?\s*[:=]\s*["']?)([A-Za-z0-9._~+/=:@-]{8,})""",
        )

    /** URL query 形态（`?key=…` / `&token=…`）的值脱敏，保留参数名；短 code/signature 同样敏感。 */
    private val QUERY_SECRET_REGEX =
        Regex(
            // 参数名以敏感词**结尾**即视为敏感（覆盖 tavilyApiKey 这类驼峰 / 带前缀写法）
            """(?i)([?&][A-Za-z0-9_.\-]*(?:$QUERY_SECRET_SUFFIXES)=)([^&\s"'<>]*)""",
        )

    private val BEARER_PREFIX_REGEX = Regex("""(?i)^Bearer\s+""")

    /** PEM 私钥块（含多行正文）。 */
    private val PEM_PRIVATE_KEY_REGEX =
        Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""")

    /** Telegram Bot Token（`<bot_id>:<30-40位字母数字下划线短横线>`）。 */
    private val TELEGRAM_BOT_TOKEN_REGEX =
        Regex("""(?:(?<=\bbot)|(?<![A-Za-z0-9_]))\d{8,12}:[A-Za-z0-9_-]{30,40}\b""")

    /** URL 内嵌 userinfo 凭证（`scheme://user:pass@host`），保留 scheme 与用户名、掩掉口令。 */
    private val URL_USERINFO_REGEX =
        Regex("""(?i)\b([a-z][a-z0-9+.\-]*://)([^/\s:@"'<>]+):([^/\s@"'<>]+)@""")

    /** 自由文本中的 Cookie / Set-Cookie 头（行内掩码，避免跨行吞掉正常日志）。 */
    private val COOKIE_HEADER_REGEX =
        Regex("""(?i)(\b(?:set-)?cookie\b\s*[:=]\s*)([^\r\n]+)""")

    /** 自由文本中的 Authorization / Proxy-Authorization: Basic <base64> 凭证。 */
    private val BASIC_AUTH_REGEX =
        Regex("""(?i)(\b(?:proxy-)?authorization\b\s*[:=]\s*Basic\s+)([A-Za-z0-9+/=]+)""")

    /**
     * 对敏感值脱敏：前 3 后 3 + ***；长度不足 6 时完全隐藏。
     */
    fun maskSecret(value: String): String {
        val trimmed = value.trim()
        if (trimmed.length <= 6) return "***"
        return trimmed.take(3) + "***" + trimmed.takeLast(3)
    }

    /** 请求头是否在日志白名单内（大小写不敏感）。 */
    fun isSafeHeader(key: String): Boolean {
        val normalized = key.lowercase(Locale.ROOT)
        return normalized in SAFE_HEADER_KEYS ||
            SAFE_HEADER_PREFIXES.any { normalized.startsWith(it) }
    }

    /**
     * 判断请求头是否敏感（大小写不敏感）：不在白名单内即按敏感处理。
     */
    fun isSensitiveHeader(key: String): Boolean = !isSafeHeader(key)

    /**
     * 单个请求头脱敏：白名单内的原样返回，其余整体掩掉（不保留首尾片段，
     * 自定义凭证头的长度与片段同样不进日志）。
     */
    fun maskHeader(
        key: String,
        value: String,
    ): String = if (isSafeHeader(key)) value else "***"

    /**
     * 对请求头 map 脱敏。
     */
    fun maskHeaders(headers: Map<String, String>): Map<String, String> =
        headers.mapValues { (key, value) -> maskHeader(key, value) }

    /**
     * query 参数名是否敏感：去掉分隔符后**以敏感词结尾**即算。
     * 覆盖 `tavilyApiKey` / `x-api-key` / `my_token` 这类变体（精确集合会整条漏掩）。
     */
    private fun isSensitiveQueryKey(key: String): Boolean {
        val normalized =
            key.lowercase(Locale.ROOT).replace("_", "").replace("-", "").replace(".", "")
        return QUERY_SECRET_SUFFIXES.split("|").any { normalized.endsWith(it) }
    }

    /**
     * 对 URL 脱敏：query 中敏感参数的值替换为 `***`。
     */
    fun maskUrl(url: String): String {
        val scrubbed =
            URL_USERINFO_REGEX.replace(url) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}:***@"
            }
        val queryIndex = scrubbed.indexOf('?')
        if (queryIndex < 0) return scrubbed
        val base = scrubbed.substring(0, queryIndex)
        val query = scrubbed.substring(queryIndex + 1)
        val maskedQuery =
            query.split('&').joinToString("&") { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) {
                    pair
                } else {
                    val key = pair.substring(0, eq)
                    if (isSensitiveQueryKey(key)) {
                        "$key=***"
                    } else {
                        pair
                    }
                }
            }
        return "$base?$maskedQuery"
    }

    /**
     * 对自由文本脱敏：依次替换
     *  1. 已知前缀 token（`sk-…` / `AIza…` / `Bearer …` / JWT 等，见 [KnownSecretPrefixes]）
     *  2. 「敏感键名 = 值」形态的值（覆盖**无固定前缀**的 key）
     * 不改变文本结构，可安全用于 JSON body / 崩溃堆栈 / 日志导出。
     */
    /** 超过该长度不做正则脱敏：多次 replace 会在堆上产生多份等大字符串。 */
    private const val MAX_MASK_TEXT_CHARS = 1_000_000

    fun maskText(text: String): String {
        if (text.length > MAX_MASK_TEXT_CHARS) {
            return "[text too large to redact: ${text.length} chars]"
        }
        if (text.length > MAX_REDACT_CHARS) {
            return "[text too large to redact: ${text.length} chars]"
        }
        var out = PEM_PRIVATE_KEY_REGEX.replace(text, "[REDACTED PRIVATE KEY]")
        out =
            URL_USERINFO_REGEX.replace(out) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}:***@"
            }
        out =
            TELEGRAM_BOT_TOKEN_REGEX.replace(out) { match ->
                maskSecret(match.value)
            }
        out =
            BASIC_AUTH_REGEX.replace(out) { match ->
                match.groupValues[1] + maskSecret(match.groupValues[2])
            }
        out =
            COOKIE_HEADER_REGEX.replace(out) { match ->
                match.groupValues[1] + "***"
            }
        out =
            SECRET_PREFIX_REGEX.replace(out) { match ->
                val raw = match.value
                if (BEARER_PREFIX_REGEX.containsMatchIn(raw)) {
                    "Bearer " + maskSecret(raw.substringAfter(' '))
                } else {
                    maskSecret(raw)
                }
            }
        out =
            QUERY_SECRET_REGEX.replace(out) { match ->
                // group(1) = ?key=（保留），group(2) = 值
                match.groupValues[1] + maskSecret(match.groupValues[2])
            }
        out =
            KEYED_SECRET_REGEX.replace(out) { match ->
                // group(1) = 键名 + 分隔符（保留原样），group(2) = 值
                match.groupValues[1] + maskSecret(match.groupValues[2])
            }
        return out
    }
}
