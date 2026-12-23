package me.rerere.rikkahub.data.vault

import java.io.IOException
import java.io.OutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 凭证库标准导入导出格式（与 .vault 加密格式并行）。
 *
 * - CSV：最通用明文格式，迁移到任何管理器
 * - Bitwarden JSON：主流管理器兼容格式
 *
 * 导出按字面值写出：秘密中形如 `$VAR` 的文本是值本身，不得在导出时
 * 展开为环境变量，否则往返导入会改写秘密。
 */
object VaultFormats {

    const val FORMAT_VAULT = "vault"      // 加密 .vault（默认）
    const val FORMAT_CSV = "csv"          // 明文 CSV
    const val FORMAT_BITWARDEN = "bitwarden" // 明文 Bitwarden JSON
    const val FORMAT_LOADCREDS = "loadcreds" // load-creds.sh（可与凭证库往返导入）

    /**
     * Write export bytes to a document-provider stream. A null stream means
     * nothing was written and must surface as a failure, never as success.
     */
    fun writeExportBytes(out: OutputStream?, bytes: ByteArray) {
        val stream = out ?: throw IOException("Document provider returned no output stream")
        stream.use { it.write(bytes) }
    }

    // ================= 环境变量插值 =================

    /**
     * 将值中的 ${VAR} / $VAR 替换为环境变量值，未定义的保留原样。
     * 仅供显式选择展开的调用方使用；导出路径不调用（字面值写出）。
     */
    fun interpolateEnv(value: String): String {
        // ${VAR} 形式（raw string，避免 Kotlin 模板/转义问题）
        var result = Regex("""\$\{([A-Za-z_][A-Za-z0-9_]*)\}""").replace(value) { m ->
            System.getenv(m.groupValues[1]) ?: m.value
        }
        // $VAR 形式（非 ${} 的）
        result = Regex("""\$([A-Za-z_][A-Za-z0-9_]*)""").replace(result) { m ->
            // 跳过已被 ${} 处理的部分：$ 后紧跟 { 的不处理
            if (m.value.length > 1 && m.value[1] == '{') m.value
            else System.getenv(m.groupValues[1]) ?: m.value
        }
        return result
    }

    // ================= CSV =================

    /**
     * 导出 CSV：name,value,description,group,meta,type,publicKey（值做 CSV 转义，
     * 按字面值写出）——与 [fromCsv] 对称（导入识别见 [CredentialImporter.detectFormat]）。
     * type/publicKey 为兼容可选列：旧 CSV 无此二列时导入为空。
     */
    fun toCsv(entries: List<VaultExporter.Quad>): String {
        val sb = StringBuilder()
        sb.append("name,value,description,group,meta,type,publicKey\n")
        entries.forEach { e ->
            sb.append(csvEscape(e.name)).append(',')
                .append(csvEscape(e.plaintext)).append(',')
                .append(csvEscape(e.description)).append(',')
                .append(csvEscape(e.group)).append(',')
                .append(csvEscape(e.metaJson)).append(',')
                .append(csvEscape(e.type)).append(',')
                .append(csvEscape(e.publicKey)).append('\n')
        }
        return sb.toString()
    }

    /** 解析 CSV（兼容引号转义与**带换行的引号字段**，如 PEM）——与 [toCsv] 对称。返回 Quad 列表。 */
    fun fromCsv(content: String): List<VaultExporter.Quad> {
        val records = csvRecords(content)
        if (records.isEmpty()) return emptyList()
        // 跳过表头（首列 name；表头由 [toCsv] 写出）
        val header = records.first()
        val start = if (header.substringBefore(',').trim().trim('"').equals("name", ignoreCase = true)) 1 else 0
        return records.drop(start).mapNotNull { record ->
            val cols = csvSplit(record)
            if (cols.size >= 2) {
                VaultExporter.Quad(
                    name = cols[0].trim(),
                    // Value is literal: surrounding spaces can be part of it.
                    plaintext = cols.getOrElse(1) { "" },
                    description = cols.getOrElse(2) { "" }.trim(),
                    group = cols.getOrElse(3) { "" }.trim(),
                    // 第 5 列起为兼容可选列（旧 CSV 无此列 → 空，容错）
                    metaJson = cols.getOrElse(4) { "" }.trim(),
                    type = cols.getOrElse(5) { "" }.trim(),
                    publicKey = cols.getOrElse(6) { "" }.trim(),
                )
            } else null
        }
    }

    /**
     * 按「记录」切分 CSV：引号内的换行不是记录边界。
     * 导出侧会把含换行的值（如 PEM）用引号包住原样写出，故导入必须成对处理。
     */
    private fun csvRecords(content: String): List<String> {
        val records = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        for (c in content) {
            when {
                c == '"' -> { inQuotes = !inQuotes; sb.append(c) }
                (c == '\n' || c == '\r') && !inQuotes -> {
                    if (sb.isNotBlank()) records.add(sb.toString())
                    sb.clear()
                }
                else -> sb.append(c)
            }
        }
        if (sb.isNotBlank()) records.add(sb.toString())
        return records
    }

    private fun csvEscape(s: String): String {
        val hasSpecial = s.contains(',') || s.contains('"') || s.contains('\n')
        val hasEdgeSpace = s.firstOrNull()?.isWhitespace() == true ||
            s.lastOrNull()?.isWhitespace() == true
        if (hasSpecial || hasEdgeSpace) {
            return "\"" + s.replace("\"", "\"\"") + "\""
        }
        return s
    }

    private fun csvSplit(line: String): List<String> {
        val result = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && inQuotes && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
                c == '"' -> inQuotes = !inQuotes
                c == ',' && !inQuotes -> { result.add(sb.toString()); sb.clear() }
                else -> sb.append(c)
            }
            i++
        }
        result.add(sb.toString())
        return result
    }

    // ================= Bitwarden JSON =================

    @Serializable
    data class BitwardenItem(
        val id: String? = null,
        val organizationId: String? = null,
        val folderId: String? = null,
        val type: Int = 1,
        val reprompt: Int = 0,
        val name: String,
        val notes: String? = null,
        val favorite: Boolean = false,
        val login: BitwardenLogin = BitwardenLogin(),
        val fields: List<BitwardenField>? = null,
        val collectionIds: List<String>? = null,
    )

    /** Bitwarden 自定义字段：承载非敏感元数据 JSON（type=0 文本）。 */
    @Serializable
    data class BitwardenField(
        val name: String,
        val value: String = "",
        val type: Int = 0,
    )

    @Serializable
    data class BitwardenLogin(
        val uris: List<BitwardenUri>? = null,
        val username: String? = null,
        val password: String? = null,
        val totp: String? = null,
    )

    @Serializable
    data class BitwardenUri(val match: Int? = null, val uri: String? = null)

    @Serializable
    data class BitwardenFolder(val id: String, val name: String)

    @Serializable
    data class BitwardenExport(
        val encrypted: Boolean = false,
        val folders: List<BitwardenFolder> = emptyList(),
        val items: List<BitwardenItem> = emptyList(),
    )

    /** 导出 Bitwarden JSON（folder 映射 group）——与 [fromBitwarden] 对称。 */
    fun toBitwarden(entries: List<VaultExporter.Quad>): String {
        val groups = entries.map { it.group }.distinct().filter { it.isNotBlank() }
        val folders = groups.map { BitwardenFolder(id = it, name = it) }
        val folderIdByName = folders.associate { it.name to it.id }
        val items = entries.map { e ->
            BitwardenItem(
                name = e.name,
                notes = e.description.ifBlank { null },
                // Named custom fields carry meta/type/publicKey so a round
                // trip through this format loses none of them.
                fields = listOfNotNull(
                    e.metaJson.takeIf { it.isNotBlank() }
                        ?.let { BitwardenField(name = "meta", value = it) },
                    e.type.takeIf { it.isNotBlank() }
                        ?.let { BitwardenField(name = "type", value = it) },
                    e.publicKey.takeIf { it.isNotBlank() }
                        ?.let { BitwardenField(name = "publicKey", value = it) },
                ).takeIf { it.isNotEmpty() },
                login = BitwardenLogin(
                    username = e.name,
                    password = e.plaintext,
                ),
                folderId = folderIdByName[e.group],
            )
        }
        return Json { prettyPrint = true }.encodeToString(BitwardenExport(folders = folders, items = items))
    }

    /** 解析 Bitwarden JSON（兼容 encrypted=false 明文导出）——与 [toBitwarden] 对称。 */
    fun fromBitwarden(content: String): List<VaultExporter.Quad> {
        val json = Json { ignoreUnknownKeys = true }.parseToJsonElement(content).jsonObject
        val folderIdToName = (json["folders"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.content to it.jsonObject["name"]?.jsonPrimitive?.content }
            ?.associate { (id, name) -> id to name }
            ?: emptyMap()
        val items = (json["items"] as? kotlinx.serialization.json.JsonArray) ?: return emptyList()
        return items.mapNotNull { item ->
            val obj = item.jsonObject
            val name = obj["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val login = obj["login"]?.jsonObject
            val password = login?.get("password")?.jsonPrimitive?.content ?: ""
            val notes = obj["notes"]?.jsonPrimitive?.content ?: ""
            val folderId = obj["folderId"]?.jsonPrimitive?.content
            val group = folderId?.let { folderIdToName[it] } ?: ""
            val customFields = (obj["fields"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { field ->
                    val fieldName = field.jsonObject["name"]?.jsonPrimitive?.content
                    val fieldValue = field.jsonObject["value"]?.jsonPrimitive?.content
                    if (fieldName != null && fieldValue != null) fieldName to fieldValue else null
                }?.toMap() ?: emptyMap()
            VaultExporter.Quad(
                name = name,
                plaintext = password,
                description = notes,
                group = group,
                publicKey = customFields["publicKey"] ?: "",
                type = customFields["type"] ?: "",
                metaJson = customFields["meta"] ?: "",
            )
        }
    }
}
