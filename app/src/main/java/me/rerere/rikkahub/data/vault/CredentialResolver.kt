package me.rerere.rikkahub.data.vault

import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog

/**
 * 凭证使用目的。
 *
 * 两个作用：
 * 1. 决定该场景是否需要**会话授权门**（[requiresAuthorization]）——按"AI 能否间接拿到值"分档，
 *    而非一刀切：把值注入子进程环境（AI 可读该环境）的风险，高于"值只在 App 进程内作请求头"。
 * 2. 决定审计记录的 action 名，保持各通道在审计里可区分。
 */
enum class CredentialPurpose(val action: String, val requiresAuthorization: Boolean) {
    /** 注入子进程环境变量（值会进入沙箱进程环境） */
    ENV_INJECT("env_inject", requiresAuthorization = true),

    /** 仅作 HTTP 请求头，AI 只见响应（值不出 App 进程）
     *  ⚠ 仍需会话授权：值不出进程不等于“不要紧”——AI 能借此代用户对任意服务发起请求，
     *  风险面在“凭据会被怎么用”，不在“值会不会被读走”。 */
    HTTP_HEADER("http_exec", requiresAuthorization = true),

    /** SSH 认证（握手在 App 进程内完成）
     *  ⚠ 仍需会话授权：同理，可通过 vault_ssh_exec 在任意已配置主机上执行命令。 */
    SSH_AUTH("ssh_exec", requiresAuthorization = true),

    /** 部署 SSH 公钥到远端
     *  ⚠ 仍需会话授权：往远端 authorized_keys 追加公钥 = 授予一个新登录身份，属授权变更。 */
    SSH_DEPLOY_KEY("deploy_key", requiresAuthorization = true),

    /** 本地 MCP 服务的鉴权令牌 */
    MCP_AUTH("mcp_auth", requiresAuthorization = false),

    /** 导出凭证包（明文或密文），必须过授权门 */
    EXPORT("export_env", requiresAuthorization = true),

    /** 后端通道桥接取用（SSH 隧道等），无 UI 会话授权门 */
    WEB_BRIDGE("web_bridge", requiresAuthorization = false),

    /** 本地签名/加解密取用（GPG 等，值只在 App 进程内使用）
     *  ⚠ 仍需会话授权：不解锁就能无限次用私钥签名/解密 = 一个“签名预言机”，
     *  值虽不出进程，但签名/解密结果会交给 AI。 */
    LOCAL_USE("local_use", requiresAuthorization = true),

    /** 文件型凭证注入为临时文件（vault_export_file），必须过授权门 */
    FILE_EXPORT("export_file", requiresAuthorization = true),
}

/**
 * 解析结果：类型化，避免各调用方重复处理 null 语义（也避免"静默吞掉失败"）。
 */
sealed interface CredentialResolution {

    /** 成功：明文只交给调用方在内存中使用，用完即弃。 */
    data class Granted(
        val value: String,
        val entry: VaultCredentialEntity,
        /** Extra multi-value fields in editor order (empty for plain values). */
        val fields: List<VaultMultiValue.Field> = emptyList(),
    ) : CredentialResolution

    /** 凭证不存在。 */
    data class Missing(val name: String) : CredentialResolution

    /** 未通过会话授权门。 */
    data class NotAuthorized(val name: String) : CredentialResolution

    /** 密文无法解密（密钥变更或密文损坏）。 */
    data class Undecryptable(val name: String) : CredentialResolution

    /**
     * 目的地绑定 / 类型校验拒绝：凭证存在、授权通过、能解密，但本次使用
     * 不在凭证允许的范围内（目的地不在绑定的 endpoint 内，或类型与用途不匹配）。
     * [reason] 是可直接展示的拒绝原因。
     */
    data class Rejected(val name: String, val reason: String) : CredentialResolution

    /**
     * 字段引用（`$$名字.字段`）取不到值：该条目没有这个明文字段，或该字段不允许引用。
     *
     * **不与"字段不存在"区分对外文案**——能分辨两者就等于给了一个"这条凭证里藏了什么"的
     * 探测面（拿 `$$X.a` 与 `$$X.b` 的结果差即可枚举）。
     */
    data class MissingField(
        val name: String,
        val field: String,
        /** Referable field names (names only) so the caller can pick a real one. */
        val available: List<String> = emptyList(),
    ) : CredentialResolution

}

/**
 * 工具层可直接展示的统一文案。
 *
 * 写成扩展属性而非接口成员（在接口内定义该属性无法通过本工程工具链的编译）。
 * 语义与原来完全一致，调用方写法不变（`resolution.message`）。
 */
val CredentialResolution.message: String
    get() = when (this) {
        is CredentialResolution.Granted -> ""
        is CredentialResolution.Missing -> "Credential does not exist: $name (use vault_credential_names to list available names)"
        is CredentialResolution.NotAuthorized -> "Credential $name needs session authorization: complete vault authorization first (30 minutes or always valid)"
        is CredentialResolution.Undecryptable -> "Credential decryption failed: $name"
        is CredentialResolution.Rejected -> reason
        is CredentialResolution.MissingField ->
            "Credential $name has no field \"$field\"; " +
                "\$\$name takes the main value and \$\$name.field takes a named field. " +
                "Available fields: " + available.joinToString(", ").ifEmpty { "(none)" }
    }

/**
 * 凭证引用解析器（单点）。
 *
 * 所有需要凭证明文的地方都必须经此解析，以保证以下语义**只有一处实现**：
 * 存在性 → 会话授权（按 purpose 策略）→ 解密 → 目的地绑定 / 类型校验
 * （仅传 `destination` + `use` 的调用方，如 vault_ssh_exec / vault_http_exec）→ 审计（**成功与拒绝都记**）。
 *
 * 约定：
 * - [audit] = false 仅用于"内部分辨"（如连接前探测候选主机是否有可用凭证），
 *   避免探测噪音污染审计；真正取用时必须记。
 * - 返回的明文禁止落盘、禁止进日志。
 * - 库读失败不向上传：授权检查 / 凭证查找读 Room / DataStore 时抛错，
 *   按"解析不到"处理（授权失败 → [CredentialResolution.NotAuthorized]，
 *   查找失败 → [CredentialResolution.Missing]），审计写失败不影响本次
 *   解析结果；真实原因记一条警告日志。取消（[CancellationException]）
 *   原样上抛，不当作解析失败。
 */
private val COMPOSITE_TYPES = setOf(
    CredentialType.MULTI, CredentialType.MTLS, CredentialType.SSH_CERT, CredentialType.SAML,
)

class CredentialResolver(
    private val repository: CredentialVaultRepository,
    /**
     * 会话授权检查；按凭证名过滤（见 [VaultSessionManager.hasActiveAuthorization]）。
     * null 表示**拒绝**（fail-closed）：调用方必须显式传入检查——无 UI 上下文或单测
     * 场景下传 null 意味着"该场景不启用授权门"已不再成立；df5ad9c71 把 SSH_AUTH /
     * HTTP_HEADER / SSH_DEPLOY_KEY / LOCAL_USE 改为必须授权后，未传检查的解析一律
     * 返回 NotAuthorized（而不是静默放行）。不要把 null 读成"不检查"。
     */
    private val isAuthorized: (suspend (String) -> Boolean)? = null,
    /**
     * 单条生物识别锁（meta biometric_lock）的验证回调：带锁条目在使用前必须
     * 经此验证通过。null 表示本路径无法弹验证窗——此时带锁条目一律拒绝
     * （fail-closed），而不是把锁标记当摆设放行。
     */
    private val biometricGate: (suspend (VaultCredentialEntity) -> Boolean)? = null,
) {

    /**
     * 库读守卫：Room / DataStore 出错时返回 null（调用方按"解析不到"处理），
     * 异常只记一条警告日志。取消（[CancellationException]）必须原样上抛，
     * 不能把协程取消吞成"解析不到"。
     */
    private suspend fun <T> safeVaultRead(what: String, block: suspend () -> T): T? =
        runCatching { block() }
            .onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w("CredentialResolver", "$what failed: ${e.message}", e)
            }.getOrNull()

    /**
     * 按名查库：精确查不到时按归一化名再查一次。
     *
     * 背景：归一前的历史名字（如 `PC ED25519 KEY`）入库时存的是归一前形态，
     * 库里实际名字是归一后的 `PC_ED25519_KEY`；引用字段分支（SshHostsTool）
     * 早就有这层重试，`$$` 分支之前没有——编辑页把旧引用字段转成 `$$旧名`
     * 后，私钥会直接解析不到，连接退到 none 认证报通用 `Auth fail`（F1）。
     * 只在归一化结果与原名不同时多查一次，不递归；两个名字都查不到时
     * 返回 null（调用方按 Missing 处理，名字仍报原名）。
     */
    /**
     * 授权门：purpose 需要授权时按规范名查，历史原样名（小写/带空格旧名）再兜底一次，避免误拒。
     * 未授权返回 [CredentialResolution.NotAuthorized]（已记审计），放行返回 null。
     * 抽成独立函数是为了把 [resolve] 的圈复杂度压在阈值内。
     */
    private suspend fun authorizationRejection(
        trimmed: String,
        rawName: String,
        purpose: CredentialPurpose,
        caller: String,
        audit: Boolean,
    ): CredentialResolution.NotAuthorized? {
        if (!purpose.requiresAuthorization) return null
        val authorized = safeVaultRead("authorization check") {
            isAuthorized?.invoke(trimmed) == true ||
                (rawName.trim() != trimmed && isAuthorized?.invoke(rawName.trim()) == true)
        } == true
        if (authorized) return null
        if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
        return CredentialResolution.NotAuthorized(trimmed)
    }

    /**
     * 放行前校验：文件型凭证禁止当文本注入；给了 destination 时校验目的地绑定
     * （use 为空 = 只校验目的地，两者都有 = 目的地 + 类型）。
     * 拒绝返回 [CredentialResolution.Rejected]（已记审计），放行返回 null。
     */
    private suspend fun valueRejection(
        trimmed: String,
        entry: VaultCredentialEntity,
        value: String,
        purpose: CredentialPurpose,
        destination: CredentialDestination?,
        use: CredentialUse?,
        caller: String,
        audit: Boolean,
    ): CredentialResolution.Rejected? {
        // 文件型凭证的值是标记 + Base64，不是可注入的文本：除导出类用途外一律拒绝，
        // 避免标记串被塞进请求头/环境变量后静默失效。文件注入走 vault_export_file。
        val effectiveType = CredentialBinding.effectiveType(entry, value)
        // Composite typed values (multi-field JSON, mTLS bundle, SSH
        // certificate pairing, SAML assertion) are not plain text secrets:
        // outside their dedicated injection channels and export, refuse
        // instead of leaking the whole bundle into a header/env slot.
        // Cookie values are plain header text and stay referenceable.
        val dedicatedChannel = purpose in setOf(
            CredentialPurpose.EXPORT, CredentialPurpose.FILE_EXPORT,
            CredentialPurpose.HTTP_HEADER, CredentialPurpose.SSH_AUTH,
        )
        if (effectiveType in COMPOSITE_TYPES && !dedicatedChannel) {
            if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
            return CredentialResolution.Rejected(
                trimmed,
                "Credential $trimmed is a $effectiveType credential; use it through " +
                    "vault_http_exec/vault_ssh_exec so its fields are injected in-process",
            )
        }
        if (effectiveType == CredentialType.FILE &&
            purpose != CredentialPurpose.EXPORT && purpose != CredentialPurpose.FILE_EXPORT
        ) {
            if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
            return CredentialResolution.Rejected(
                trimmed,
                "Credential $trimmed is a file credential; inject it as a file with vault_export_file instead of using it as a text value",
            )
        }
        if (destination == null) return null
        val rejection = if (use != null) {
            CredentialBinding.check(entry, value, use, destination)
        } else {
            CredentialBinding.checkEndpoint(entry, destination)
        }
        if (rejection == null) return null
        if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
        return CredentialResolution.Rejected(trimmed, rejection)
    }

    private suspend fun lookupByName(name: String): VaultCredentialEntity? {
        safeVaultRead("credential lookup") { repository.getByName(name) }?.let { return it }
        // 引用侧大小写不敏感：名段大写后再查（入库名强制大写蛇形）。
        val upper = name.uppercase()
        if (upper != name) {
            safeVaultRead("credential lookup (upper)") { repository.getByName(upper) }?.let { return it }
        }
        val normalized = CredentialNameNormalizer.normalizeName(name)
        if (normalized == name || normalized == upper) return null
        return safeVaultRead("credential lookup (normalized)") { repository.getByName(normalized) }
    }

    suspend fun resolve(
        name: String,
        purpose: CredentialPurpose,
        caller: String = "app",
        audit: Boolean = true,
        /**
         * 本次使用的目的地 + 用途（仅 vault_ssh_exec / vault_http_exec 传）。
         * 两者都传 = 目的地绑定 + 类型校验；只传 destination = 只校验目的地绑定（已保存 SSH 主机）；
         * 都不传 = 不做检查（其余调用方行为不变）。
         * 校验在解密之后、放行之前：拒绝时记 `${purpose.action}_denied` 审计，值不出进程。
         */
        destination: CredentialDestination? = null,
        use: CredentialUse? = null,
    ): CredentialResolution {
        // 单一规范化口径：trim、剥可选 $$、名段大写。裸名与 $$名都认，
        // 大小写不敏感——只存引用名的字段回填 $$名 时也能解析。
        val trimmed = normalizeVaultRefKey(name) ?: return CredentialResolution.Missing(name.trim())

        // 授权门本身读会话 DataStore：查不到授权 = 拒绝（fail-closed），
        // 授权检查自己抛错同样按拒绝处理，不把库错变成调用链上的原始异常。
        authorizationRejection(trimmed, name, purpose, caller, audit)?.let { return it }

        // 库读失败按"解析不到"处理：调用方只按 Granted / 非 Granted 分支，
        // 库错不该变成调用链上的原始异常（见 [resolveLiteralOrReference] 的
        // "从不抛异常"约定）。真实原因记一条警告日志，不静默。
        val entry = lookupByName(trimmed)
        if (entry == null) {
            if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_missing")
            return CredentialResolution.Missing(trimmed)
        }

        // 回收站条目不参与任何使用路径（$$ 引用 / http / ssh / 导出都经这里）：
        // 删除的语义是「不再能用」，不是「列表里藏起来但还能解析」。
        if (isVaultEntryTrashed(entry.metaJson)) {
            if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
            return CredentialResolution.Rejected(
                trimmed,
                "Credential $trimmed is in the recycle bin and cannot be used; " +
                    "restore it first (vault_credential_trash action=restore)",
            )
        }

        // Destination binding is checked before the biometric prompt: a
        // mismatched destination must not trigger a verification window.
        // The full value/type check still runs after decryption below.
        if (destination != null) {
            CredentialBinding.checkEndpoint(entry, destination)?.let { rejection ->
                if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
                return CredentialResolution.Rejected(trimmed, rejection)
            }
        }

        // 单条生物识别锁：验证回调缺失或未通过都拒绝，不静默放行。
        if (isVaultEntryBiometricLocked(entry.metaJson)) {
            val verified = safeVaultRead("biometric gate") {
                biometricGate?.invoke(entry) == true
            } == true
            if (!verified) {
                if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_denied")
                return CredentialResolution.Rejected(
                    trimmed,
                    "Credential $trimmed requires biometric verification before use " +
                        "(biometric_lock); verify on the device when prompted, or remove " +
                        "the lock in the credential editor",
                )
            }
        }

        val stored = repository.decryptStoredValue(entry)
        val value = stored?.let { VaultMultiValue.mainOf(it) }
        if (stored == null || value == null) {
            if (audit) repository.logAccess(trimmed, caller, "${purpose.action}_undecryptable")
            return CredentialResolution.Undecryptable(trimmed)
        }

        valueRejection(trimmed, entry, value, purpose, destination, use, caller, audit)?.let { return it }

        if (audit) repository.logAccess(trimmed, caller, purpose.action)
        return CredentialResolution.Granted(value, entry, secretFieldsOf(entry, stored))
    }

    /**
     * 解析**引用串本体**（已去掉 `$$` 前缀）：`名字` 取主值、`名字.字段` 取明文元数据字段。
     *
     * 与 [resolve] 的分工：
     * - 不含 `.` 的引用**原样转给 [resolve]**，主值路径的授权门 / 解密 / 审计一字未动
     *   —— 现存所有引用走的就是这条路；
     * - 含 `.` 时**先按"整个串就是凭证名"查一次库**，命中仍按主值取（历史脏数据兜底：
     *   名字校验收紧前入库的带点名字，行为不能从"有值"变成"null"）；查不到才走字段路径。
     *
     * 字段路径**不过会话授权门**：这些键本来就是明文，且 `vault_credential_meta` 早已无门打印
     * 全部元数据（`VaultTools.kt` 的元数据段）。给字段单独加门只会自相矛盾——同一条信息，
     * 用工具读不要授权、用引用要。审计仍照记（`<action>_field` / `<action>_field_missing`），
     * 且**只记凭证名，不记字段值**。
     */
    suspend fun resolveRef(
        rawRef: String,
        purpose: CredentialPurpose,
        caller: String = "app",
        audit: Boolean = true,
        /** Destination binding check (see [resolve]); plaintext metadata fields are unaffected, secret fields are checked the same way. */
        destination: CredentialDestination? = null,
    ): CredentialResolution {
        var whole = rawRef.trim()
        if (whole.startsWith(VAULT_REF_PREFIX)) whole = whole.removePrefix(VAULT_REF_PREFIX).trim()
        val ref = parseVaultRef(whole)
        if (ref.field == null) return resolve(ref.name, purpose, caller, audit, destination = destination)
        // 整名优先：带点的串若能对上库里某条名字，按老语义取主值
        // （库读失败按查不到处理，与 [resolve] 同口径）。
        if (whole.isNotEmpty() && safeVaultRead("credential lookup") { repository.getByName(whole) } != null) {
            return resolve(whole, purpose, caller, audit, destination = destination)
        }
        if (ref.name.isEmpty()) return CredentialResolution.Missing(whole)

        val entry = lookupByName(ref.name)
        val metaResolution = fieldResolution(entry, ref.name, ref.field)
        // Plaintext metadata fields keep the no-gate path. A named secret
        // field (listed in the field_names summary) goes through the same
        // authorization and biometric gates as the main value.
        val resolution = if (metaResolution is CredentialResolution.MissingField &&
            entry != null && ref.field in secretFieldNames(entry)
        ) {
            secretFieldUse(entry, ref.name, ref.field, purpose, caller, audit, destination)
        } else {
            metaResolution
        }
        if (audit) {
            val action = if (resolution is CredentialResolution.Granted) {
                "${purpose.action}_field"
            } else {
                "${purpose.action}_field_missing"
            }
            repository.logAccess(ref.name, caller, action)
        }
        return resolution
    }

    /** Secret-field use: authorization, endpoint binding, biometric (entry or field), expiry. */
    private suspend fun secretFieldUse(
        entry: VaultCredentialEntity,
        name: String,
        field: String,
        purpose: CredentialPurpose,
        caller: String,
        audit: Boolean,
        destination: CredentialDestination? = null,
    ): CredentialResolution {
        authorizationRejection(name, name, purpose, caller, audit)?.let { return it }
        // A secret field is credential material like the main value: the
        // endpoint binding applies before any biometric prompt or decryption.
        if (destination != null) {
            CredentialBinding.checkEndpoint(entry, destination)?.let { rejection ->
                if (audit) repository.logAccess(name, caller, "${purpose.action}_denied")
                return CredentialResolution.Rejected(name, rejection)
            }
        }
        val meta = CredentialMeta.decode(entry.metaJson)
        val fieldLocked = field in meta["field_biometric"].orEmpty()
            .split(',').map { it.trim() }
        if (isVaultEntryBiometricLocked(entry.metaJson) || fieldLocked) {
            val verified = safeVaultRead("biometric gate") {
                biometricGate?.invoke(entry) == true
            } == true
            if (!verified) {
                if (audit) repository.logAccess(name, caller, "${purpose.action}_denied")
                return CredentialResolution.Rejected(
                    name,
                    "Credential $name field \"$field\" requires biometric verification " +
                        "before use; verify on the device when prompted, or remove the " +
                        "lock in the credential editor",
                )
            }
        }
        val stored = repository.decryptStoredValue(entry)
            ?: return CredentialResolution.Undecryptable(name)
        return secretFieldResolution(entry, stored, name, field, System.currentTimeMillis())
    }

    companion object {
        /** Secret field names from the metadata summary (names only). */
        internal fun secretFieldNames(entry: VaultCredentialEntity): List<String> =
            CredentialMeta.decode(entry.metaJson)["field_names"].orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** All referable field names: secret fields plus plaintext meta keys. */
        internal fun availableFieldNames(entry: VaultCredentialEntity): List<String> =
            (secretFieldNames(entry) +
                CredentialMeta.referenceableFields(entry.metaJson).keys).distinct()

        /**
         * Secret fields carried by a stored value: envelope extra fields for
         * every type, plus the field object of a multi-fields main value.
         */
        internal fun secretFieldsOf(
            entry: VaultCredentialEntity,
            stored: String,
        ): List<VaultMultiValue.Field> {
            val parsed = VaultMultiValue.parseOrNull(stored) ?: return emptyList()
            if (parsed.fields.isNotEmpty()) return parsed.fields
            if (CredentialType.normalize(entry.type) == CredentialType.MULTI) {
                return runCatching { VaultMultiField.parseFields(parsed.main) }
                    .getOrDefault(emptyMap())
                    .map { (name, value) -> VaultMultiValue.Field(name, value) }
            }
            return emptyList()
        }

        /** Pure secret-field verdict (no gates): value, expiry, or missing. */
        internal fun secretFieldResolution(
            entry: VaultCredentialEntity,
            stored: String,
            name: String,
            field: String,
            nowMs: Long,
        ): CredentialResolution {
            if (isVaultEntryTrashed(entry.metaJson)) {
                return CredentialResolution.Rejected(
                    name,
                    "Credential $name is in the recycle bin and cannot be used; " +
                        "restore it first (vault_credential_trash action=restore)",
                )
            }
            val found = secretFieldsOf(entry, stored).firstOrNull { it.name == field }
                ?: return CredentialResolution.MissingField(
                    name, field, availableFieldNames(entry),
                )
            val expiry = found.expiresAtMs
            if (expiry != null && nowMs >= expiry &&
                CredentialMeta.decode(entry.metaJson)["expiry_block"] == "true"
            ) {
                return CredentialResolution.Rejected(
                    name,
                    "Credential $name field \"$field\" expired at " +
                        "${java.time.Instant.ofEpochMilli(expiry)}; update that field " +
                        "in the credential editor (rotation is manual, reminder only)",
                )
            }
            return CredentialResolution.Granted(found.value, entry)
        }

        /**
         * 字段引用的取值判定：**不碰库、不过门、不写审计**，只做"这条目的这个字段能不能引用"。
         *
         * 单测钉住的就是这一处（凭证库带 DataStore/Room 依赖，测试里构造不出来，也没装 mockk）。
         */
        internal fun fieldResolution(
            entry: VaultCredentialEntity?,
            name: String,
            field: String,
        ): CredentialResolution {
            if (entry == null) return CredentialResolution.Missing(name)
            // 字段引用与主值同口径：回收站条目的明文字段同样不可引用。
            if (isVaultEntryTrashed(entry.metaJson)) {
                return CredentialResolution.Rejected(
                    name,
                    "Credential $name is in the recycle bin and cannot be used; " +
                        "restore it first (vault_credential_trash action=restore)",
                )
            }
            val value = CredentialMeta.resolveField(CredentialMeta.decode(entry.metaJson), field)
                ?: return CredentialResolution.MissingField(
                    name, field, availableFieldNames(entry),
                )
            return CredentialResolution.Granted(value, entry)
        }
    }
}
