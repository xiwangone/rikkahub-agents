package me.rerere.rikkahub.data.vault

import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 文件型凭证导出形态：环境变量名、伴随说明与 zip 导出包。 */
object VaultFileExportFormat {
    /** 注入后指向临时文件的环境变量名：调用方显式指定优先，否则按种类给惯例名。 */
    fun envVarName(kind: VaultFileCredential.Kind?, override: String? = null): String? {
        val explicit = override?.trim().orEmpty()
        if (explicit.isNotEmpty()) {
            return explicit.takeIf { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }?.uppercase()
        }
        return when (kind) {
            VaultFileCredential.Kind.KUBECONFIG -> "KUBECONFIG"
            VaultFileCredential.Kind.CLOUD_CREDENTIALS -> "GOOGLE_APPLICATION_CREDENTIALS"
            VaultFileCredential.Kind.CERTIFICATE, VaultFileCredential.Kind.CERT_CHAIN -> "SSL_CERT_FILE"
            VaultFileCredential.Kind.PRIVATE_KEY -> "VAULT_PRIVATE_KEY_FILE"
            VaultFileCredential.Kind.PKCS12 -> "VAULT_PKCS12_FILE"
            VaultFileCredential.Kind.CSR -> "VAULT_CSR_FILE"
            VaultFileCredential.Kind.PUBLIC_KEY -> "VAULT_PUBLIC_KEY_FILE"
            null -> "VAULT_CREDENTIAL_FILE"
        }
    }

    /**
     * 伴随说明（.md）：裸文件导出/注入不丢上下文——原文件名、凭证名、描述、类型、
     * 种类、大小、证书过期与导出时间。描述是用户自填文本，随导出一并带出并注明。
     */
    fun metadataMarkdown(
        entryName: String,
        description: String,
        type: String,
        meta: Map<String, String>,
        exportedAtMs: Long,
    ): String {
        val notAfter = meta["file_not_after"]?.toLongOrNull()
        return buildString {
            appendLine("# " + entryName)
            appendLine()
            appendLine("- Credential name: " + entryName)
            if (description.isNotBlank()) appendLine("- Description: " + description)
            appendLine("- Type: " + type.ifBlank { CredentialType.FILE })
            meta["file_kind"]?.let { appendLine("- File kind: " + it) }
            meta["file_name"]?.let { appendLine("- Original file name: " + it) }
            meta["file_size"]?.let { appendLine("- Size: " + it + " bytes") }
            if (notAfter != null) {
                appendLine("- Certificate not after: " + Instant.ofEpochMilli(notAfter).toString())
                if (notAfter < exportedAtMs) appendLine("- WARNING: certificate already expired at export time")
            }
            appendLine("- Exported at: " + Instant.ofEpochMilli(exportedAtMs).toString())
            appendLine()
            appendLine("Plaintext credential file exported from the vault. Store it carefully and delete it when no longer needed.")
        }
    }

    /** 导出包：原文件（原文件名）+ 伴随说明 .md，打成 zip，裸文件不丢上下文。 */
    fun exportZipBytes(originalFileName: String, bytes: ByteArray, metadataMarkdown: String): ByteArray {
        val safeName = originalFileName.substringAfterLast('/').substringAfterLast('\\').trim()
            .ifBlank { "credential-file" }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(safeName))
            zip.write(bytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(safeName + ".md"))
            zip.write(metadataMarkdown.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    /** 导出建议文件名：优先原文件名（只取 basename，防路径穿越），否则按凭证名 + 种类扩展名。 */
    fun suggestedFileName(entryName: String, meta: Map<String, String>): String {
        val original = meta["file_name"]?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        if (original.isNotBlank() && original != "." && original != "..") return original
        val ext = when (VaultFileExportFormat.kindOf(meta)) {
            VaultFileCredential.Kind.KUBECONFIG -> "yaml"
            VaultFileCredential.Kind.CLOUD_CREDENTIALS -> "json"
            VaultFileCredential.Kind.PKCS12 -> "p12"
            VaultFileCredential.Kind.CSR -> "csr"
            else -> "pem"
        }
        return "${entryName.lowercase()}.$ext"
    }

    /** 从元数据读种类；未知/缺失返回 null。 */
    fun kindOf(meta: Map<String, String>): VaultFileCredential.Kind? =
        VaultFileCredential.Kind.entries.firstOrNull { it.id == meta["file_kind"] }

}
