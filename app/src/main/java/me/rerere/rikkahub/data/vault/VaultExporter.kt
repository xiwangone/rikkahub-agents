package me.rerere.rikkahub.data.vault

import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Vault 导出包（.vault）——口令加密，供沙箱/ECS 离线解密使用。
 *
 * 协议（见设计文档）：
 * ```
 * {
 *   "format": "rikkahub-vault", "version": 1,
 *   "kdf": {"algo": "PBKDF2-HMAC-SHA256", "iterations": 200000, "salt": "<b64>"},
 *   "entries": {"DEEPSEEK_API_KEY": {"iv": "<b64>", "ct": "<b64>", "desc": "..."}}
 * }
 * ```
 *
 * - 每条凭证独立 AES-256-GCM 加密（随机 IV），GCM tag 校验完整性；
 * - 口令经 PBKDF2-HMAC-SHA256（20 万次迭代）派生密钥；
 * - 导出包不含明文、不含 SSH 私钥。
 */
/**
 * .vault 包解密失败：口令错误或包内容损坏（GCM 校验下两者不可区分）。
 * 调用方据此给明确提示，不把底层加密库的原始报错串直接展示给用户。
 */
class VaultDecryptException(cause: Throwable? = null) :
    Exception("Incorrect password or corrupted .vault package", cause)

object VaultExporter {

    private const val FORMAT = "rikkahub-vault"
    private const val VERSION = 1
    private const val PBKDF2_ITERATIONS = 200_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12
    private const val TAG_LENGTH = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    @Serializable
    data class KdfSpec(
        val algo: String = "PBKDF2-HMAC-SHA256",
        val iterations: Int = PBKDF2_ITERATIONS,
        val salt: String,
    )

    @Serializable
    data class EntrySpec(
        val iv: String,
        val ct: String,
        val desc: String = "",
        val group: String = "",
        val publicKey: String = "",
        val type: String = "",
        /** 非敏感元数据（明文 JSON，键白名单见 CredentialMeta）。 */
        val metaJson: String = "",
    )

    @Serializable
    data class VaultBundle(
        val format: String = FORMAT,
        val version: Int = VERSION,
        val kdf: KdfSpec,
        val entries: Map<String, EntrySpec>,
    )

    /** 导出：明文条目列表 → .vault JSON 字符串。 */
    fun export(
        password: String,
        entries: List<Triple<String, String, String>>, // name, plaintext, description
    ): String = exportWithGroups(password, entries.map { (n, p, d) -> Quad(n, p, d, "") })

    /** 导出（含分组）：name, plaintext, description, group → .vault JSON。 */
    fun exportWithGroups(
        password: String,
        entries: List<Quad>,
    ): String {
        require(password.isNotBlank()) { "Passphrase must not be empty" }
        val salt = ByteArray(SALT_SIZE).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val entryMap = entries.associate { e ->
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ct = cipher.doFinal(e.plaintext.encodeToByteArray())
            e.name to EntrySpec(
                iv = Base64.getEncoder().encodeToString(cipher.iv),
                ct = Base64.getEncoder().encodeToString(ct),
                desc = e.description,
                group = e.group,
                publicKey = e.publicKey,
                type = e.type,
                metaJson = e.metaJson,
            )
        }
        val bundle = VaultBundle(
            kdf = KdfSpec(salt = Base64.getEncoder().encodeToString(salt)),
            entries = entryMap,
        )
        return Json { prettyPrint = true }.encodeToString(bundle)
    }

    /**
     * 导入（离线）：.vault JSON + 口令 → 明文条目列表（含分组）。
     * 口令错/数据被篡改 → 解密失败抛出异常。
     */
    fun import(
        vaultJson: String,
        password: String,
    ): List<Quad> = try {
        val bundle = Json { ignoreUnknownKeys = true }.decodeFromString<VaultBundle>(vaultJson)
        require(bundle.format == FORMAT) { "Not a rikkahub-vault format" }
        val salt = Base64.getDecoder().decode(bundle.kdf.salt)
        val key = deriveKey(password, salt)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        bundle.entries.map { (name, entry) ->
            val iv = Base64.getDecoder().decode(entry.iv)
            val ct = Base64.getDecoder().decode(entry.ct)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH, iv))
            val plaintext = cipher.doFinal(ct).decodeToString()
            Quad(name, plaintext, entry.desc, entry.group, entry.publicKey, entry.type, metaJson = entry.metaJson)
        }
    } catch (e: java.security.GeneralSecurityException) {
        // 口令错（GCM tag 校验失败）或包被篡改
        throw VaultDecryptException(e)
    } catch (e: IllegalArgumentException) {
        // 格式不对 / base64 损坏 / 包截断
        throw VaultDecryptException(e)
    } catch (e: SerializationException) {
        // JSON 结构损坏（截断等）
        throw VaultDecryptException(e)
    }

    /**
     * 导入：.vault JSON + 口令 → 统一的导入条目（与导出 [exportWithGroups] 对称，供「从文件导入」使用）。
     * 解密与格式校验由 [import] 完成，这里只把结果映射为导入模型 [CredentialImporter.ParsedEntry]。
     */
    fun importEntries(
        vaultJson: String,
        password: String,
    ): List<CredentialImporter.ParsedEntry> =
        import(vaultJson, password).map { it.toParsedEntry() }

    /** 导出条目（name, plaintext, description, group）——导出与导入（[importEntries]）共用。 */
    data class Quad(
        val name: String,
        val plaintext: String,
        val description: String,
        val group: String,
        val publicKey: String = "",
        val type: String = "",
        /** 非敏感元数据（明文 JSON，键白名单见 CredentialMeta）。 */
        val metaJson: String = "",
    )

    private fun deriveKey(password: String, salt: ByteArray): javax.crypto.SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    // ================= load-creds.sh 导出 =================

    /**
     * 生成 load-creds.sh 风格导出（与 [me.rerere.rikkahub.data.vault.CredentialImporter.parse] 完全对称）：
     * - 分组头注释 `# ============ 分组名 ============`
     * - 描述注释 `# 描述`（在 export 前一行）
     * - 公钥注释 `# SSH公钥: ssh-ed25519 ...`（在描述前，公开信息）
     * - export KEY="多行值"（PEM 等长值原样保留）
     * 往返（导入→导出）不丢 description/group/publicKey。
     */
    fun toLoadCreds(entries: List<Quad>): String {
        val sb = StringBuilder()
        sb.append("#!/bin/bash\n")
        sb.append("# load-creds.sh — exported from the RikkaHub Agents credential vault (vault_export_loadcreds / UI), can be imported back into the vault\n")
        sb.append("# Format: group header comments + description comments + public key comments + export variables. Re-import after editing to sync the vault.\n")
        val byGroup = entries.groupBy { it.group.ifBlank { "Other" } }
        val sortedGroups = byGroup.keys.sorted()
        var first = true
        for (group in sortedGroups) {
            if (!first) sb.append('\n')
            first = false
            sb.append("# ============ $group ============\n")
            byGroup.getValue(group).sortedBy { it.name }.forEach { e ->
                if (e.type.isNotBlank()) sb.append("# type: ${e.type}\n")
                if (e.metaJson.isNotBlank()) sb.append("# meta: ${e.metaJson}\n")
                if (e.description.isNotBlank()) sb.append("# ${e.description}\n")
                if (e.publicKey.isNotBlank()) sb.append("# SSH公钥: ${e.publicKey}\n")
                val quoted = shellDoubleQuote(e.plaintext)
                sb.append("export ${e.name}=\"$quoted\"\n")
            }
        }
        return sb.toString()
    }

    /** 双引号转义 + 保留多行（shell 双引号内换行合法）。 */
    private fun shellDoubleQuote(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\$", "\\\$").replace("`", "\\`")
}

/**
 * 通用条目 → 导入模型（供「从文件导入」统一走 [CredentialImporter.ParsedEntry]）。
 *
 * 与 [VaultExporter.Quad] 完全对称：CSV / Bitwarden 解析结果（同为 Quad）也复用本映射，
 * 因此新增字段时只需改这一处。
 */
/**
 * 实体 → 导出条目的**单点映射**：所有导出入口（界面备份 / 四格式导出 / 工具导出）
 * 都走这里，字段增减只改一处，不会再出现某个入口漏传 meta 的情况。
 *
 * meta 经 [CredentialMeta.sanitize] 归一化并去掉本机指纹 `value_fp`
 * （指纹与设备密钥绑定，导出到别处无意义，导入时按值重算）。
 */
fun me.rerere.rikkahub.data.db.entity.VaultCredentialEntity.toQuad(plaintext: String): VaultExporter.Quad =
    VaultExporter.Quad(
        name = name,
        plaintext = plaintext,
        description = description,
        group = grp,
        publicKey = publicKey,
        type = type,
        metaJson = CredentialMeta.sanitize(metaJson, stripValueFp = true),
    )

fun VaultExporter.Quad.toParsedEntry(): CredentialImporter.ParsedEntry =
    CredentialImporter.ParsedEntry(
        name = name,
        value = plaintext,
        description = description,
        group = group,
        publicKey = publicKey,
        type = type,
        metaJson = metaJson,
    )
