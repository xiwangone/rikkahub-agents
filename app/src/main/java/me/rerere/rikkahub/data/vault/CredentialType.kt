package me.rerere.rikkahub.data.vault

/**
 * 凭证类型标识与自动推断。
 *
 * 取值与通用凭据交换格式（CXF）的类型名对齐（`ssh-key` / `api-key` / `basic-auth` /
 * `totp` / `custom-fields`）。这样做有两个好处：
 * 1. 工具与界面用同一套词汇描述"这是什么凭据"，使用方据此选对方式
 *    （SSH 握手 / 请求头注入 / 表单填充），而不是靠名字猜；
 * 2. 将来做跨工具导入导出时不需要再做一层类型映射。
 *
 * 空串表示"未分类"（历史数据），写入时由 [infer] 尽量补全。
 */
internal object CredentialType {

    /** 未分类（历史数据 / 无法判断）。 */
    const val UNCLASSIFIED = ""

    /** SSH 密钥对（公钥在库、私钥用于握手）。 */
    const val SSH_KEY = "ssh-key"

    /** 接口令牌 / API Key / 通用密钥。 */
    const val API_KEY = "api-key"

    /** 用户名口令类。 */
    const val BASIC_AUTH = "basic-auth"

    /** 一次性口令种子。 */
    const val TOTP = "totp"

    /** 自定义字段（兜底）。 */
    const val CUSTOM = "custom-fields"

    /** 云访问密钥（AK/SK）：明文 access_key_id（+ region/account）在元数据，密文 = secret key。 */
    const val CLOUD_AK = "cloud-ak"

    /** 文件型凭证（证书/私钥文件/kubeconfig/云凭证 JSON/PKCS#12）：值带文件标记，见 VaultFileCredential。 */
    const val FILE = "file-credential"

    /**
     * OAuth2 client-credentials：密文 = client_secret，明文元数据带
     * client_id / token_url / scope / api_base_url。vault_http_exec 引用时
     * 在进程内换 Bearer token 再注入，secret 与 token 都不进模型上下文。
     */
    const val OAUTH2_CC = "oauth2-client-credentials"

    /**
     * OAuth2 refresh-token：密文 = refresh token（或 JSON 含 refresh_token 与可选
     * client_secret），明文元数据带 client_id / token_url / scope / api_base_url。
     * vault_http_exec 进程内换 access token；服务端轮换 refresh token 时回写密文。
     */
    const val OAUTH2_REFRESH = "oauth2-refresh-token"

    /**
     * OAuth2 JWT bearer（服务账号）：密文 = 服务账号 JSON 或 PEM 私钥，
     * 明文元数据带 client_email / token_url / scope / api_base_url。
     * vault_http_exec 进程内 RS256 签 JWT 换 Bearer，私钥不进模型上下文。
     */
    const val OAUTH2_JWT = "oauth2-jwt-bearer"

    /**
     * 多字段凭证：密文 = JSON 字段对象（客户号 + apikey + apipassword 这类
     * 多个秘密必须一起注入的形态）；注入姿势（body/header 模板、字段名清单）
     * 在明文元数据，字段值只在进程内拼进请求，见 VaultMultiField。
     */
    const val MULTI = "multi-fields"

    /**
     * mTLS 客户端证书：密文 = 证书+私钥（PEM bundle 或 PKCS#12，见 VaultMtls）；
     * vault_http_exec 在进程内建带客户端证书的 TLS 上下文，不落明文文件。
     */
    const val MTLS = "mtls-client-cert"

    /**
     * SSH 证书：密文 = 私钥 + OpenSSH 用户证书（-cert.pub）配对，
     * vault_ssh_exec 带证书认证；主体/有效期摘要走明文元数据。
     */
    const val SSH_CERT = "ssh-certificate"

    /**
     * Cookie/session：密文 = Cookie 头值；注入 Cookie 头，过期走
     * expires_at 标记。刷新靠人工重新登录后更新值，不自动抓取。
     */
    const val COOKIE = "cookie-session"

    /**
     * SAML 断言：密文 = 断言 XML 或其 base64 形态；注入为表单字段
     * （默认 SAMLResponse）。只做断言承载与注入，不做登录流程编排。
     */
    const val SAML = "saml-assertion"

    /** 已知类型集合（供校验与展示）。 */
    val KNOWN: Set<String> = setOf(
        SSH_KEY, API_KEY, BASIC_AUTH, TOTP, CUSTOM, CLOUD_AK, FILE,
        OAUTH2_CC, OAUTH2_REFRESH, OAUTH2_JWT, MULTI, MTLS, SSH_CERT, COOKIE, SAML,
    )

    /**
     * 历史/外部写法别名 → 现行类型名。导入与写入时归一，库里只存现行名；
     * 读到别名（旧备份、外部工具导出）也能识别，不当未知类型拒绝。
     */
    private val ALIASES: Map<String, String> = mapOf(
        "multi" to MULTI, "multi-field" to MULTI, "multi-value" to MULTI,
        "multi-values" to MULTI, "composite" to MULTI,
        "mtls" to MTLS, "client-cert" to MTLS, "client-certificate" to MTLS,
        "tls-client-cert" to MTLS,
        "ssh-cert" to SSH_CERT, "openssh-certificate" to SSH_CERT,
        "cookie" to COOKIE, "session-cookie" to COOKIE, "session" to COOKIE,
        "saml" to SAML, "saml-response" to SAML,
        "oauth2" to OAUTH2_CC, "jwt-bearer" to OAUTH2_JWT,
        "gcp-service-account" to OAUTH2_JWT, "service-account" to OAUTH2_JWT, "ssh" to SSH_KEY, "password" to BASIC_AUTH,
        "api_key" to API_KEY, "custom" to CUSTOM,
    )

    /**
     * 类型名归一：大小写/下划线/别名收敛到现行名；未知值原样返回（小写连字符
     * 形态），由调用方按未知类型兜底展示/拒绝，不抛异常、不静默改义。
     */
    fun normalize(type: String): String {
        val key = type.trim().lowercase().replace('_', '-')
        if (key.isEmpty()) return UNCLASSIFIED
        return ALIASES[key] ?: key
    }

    /**
     * 推断类型：只看名称与值的**结构性**特征，不依赖任何外部元数据。
     *
     * 顺序有意为之——先判私钥/公钥结构（最确定的信号），再看名称后缀。
     */
    fun infer(name: String, value: String, publicKey: String = ""): String {
        inferTypedStructure(value, publicKey)?.let { return it }
        val n = name.uppercase()
        if (publicKey.isNotBlank() || value.contains("PRIVATE KEY-----")) return SSH_KEY
        inferNameHint(n)?.let { return it }
        // 云 AK/SK：名字带 AK / ACCESS_KEY 的，值通常是配套 secret（标识而非常规 token）
        if (n.endsWith("_AK") || n.endsWith("_ACCESS_KEY_ID") || n.contains("ACCESS_KEY")) return CLOUD_AK
        // OAuth2 客户端密钥名字带 OAUTH2/CLIENT_SECRET，先于通用 SECRET 判据
        return inferTokenLike(n) ?: CUSTOM
    }

    /** 带类型标记/结构特征的值：信号最确定，先于名称判据。 */
    private fun inferTypedStructure(value: String, publicKey: String): String? = when {
        VaultMultiField.isMultiValue(value) -> MULTI
        VaultMtls.isMtlsValue(value) -> MTLS
        VaultSshCertValue.isCertValue(value) -> SSH_CERT
        VaultFileCredential.isFileValue(value) -> FILE
        // PEM bundle 同时带证书与私钥 = mTLS 材料；证书行配私钥 = SSH 证书。
        value.contains("-----BEGIN CERTIFICATE-----") &&
            value.contains("PRIVATE KEY-----") -> MTLS
        VaultSshCertValue.looksLikeCertificateLine(publicKey) ||
            VaultSshCertValue.looksLikeCertificateLine(value) -> SSH_CERT
        value.trimStart().startsWith("<") && value.contains("Assertion") -> SAML
        else -> null
    }

    private fun inferNameHint(n: String): String? = when {
        "COOKIE" in n -> COOKIE
        "SAML" in n -> SAML
        "MTLS" in n || "CLIENT_CERT" in n -> MTLS
        "SSH_CERT" in n -> SSH_CERT
        n.endsWith("_TOTP") || n.endsWith("_OTP") || n.contains("_2FA") -> TOTP
        n.endsWith("_PWD") || n.endsWith("_PASS") || n.contains("PASSWORD") -> BASIC_AUTH
        else -> null
    }

    private fun inferTokenLike(n: String): String? = when {
        "REFRESH_TOKEN" in n -> OAUTH2_REFRESH
        listOf("OAUTH2", "_CLIENT_SECRET").any { it in n } -> OAUTH2_CC
        n.endsWith("_TOKEN") || n.endsWith("_API_KEY") || n.endsWith("_KEY") ||
            n.contains("APIKEY") || n.contains("SECRET") -> API_KEY
        else -> null
    }

    /** 是否是可以落库的类型值（空串表示未分类，允许；别名归一后判定）。 */
    fun isValid(type: String): Boolean = type.isBlank() || normalize(type) in KNOWN
}
