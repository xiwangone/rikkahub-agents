package me.rerere.rikkahub.data.files

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 已导入脚本的元数据：内容存同目录 `<id>.sh`，元数据存 `<id>.meta.json`。 */
@Serializable
data class QuickScriptMeta(
    val id: String,
    val name: String,
    /** 来源：paste / file / url / assistant / builtin，URL 来源保留完整地址供核对。 */
    val source: String,
    val createdAt: Long,
    val updatedAt: Long,
    val version: Int = 1,
    val sha256: String = "",
    val sizeBytes: Long = 0,
)

/** 快捷命令执行历史一条：终端是交互会话，结果只记下发状态，不冒充执行结果。 */
@Serializable
data class QuickCommandHistoryEntry(
    val host: String,
    val label: String,
    val scriptId: String? = null,
    val time: Long,
    /** sent = 已写进终端；load_failed = 脚本加载失败未下发。 */
    val result: String,
)

/**
 * 导入脚本的私有目录存储：filesDir/quick-scripts。
 *
 * 编辑/删除前先把旧版备份到 backup/<id>/<时间>.sh（每脚本留最近 5 份），
 * 防手滑与助手误改；删除只删当前版，备份保留可找回。
 */
class QuickScriptStore(private val root: File) {

    private val json = Json { ignoreUnknownKeys = true }

    fun list(): List<QuickScriptMeta> {
        val dir = root.apply { mkdirs() }
        return dir.listFiles { f -> f.name.endsWith(".meta.json") }
            .orEmpty()
            .mapNotNull { runCatching { json.decodeFromString<QuickScriptMeta>(it.readText()) }.getOrNull() }
            .sortedBy { it.name.lowercase() }
    }

    fun get(id: String): QuickScriptMeta? = list().firstOrNull { it.id == id }

    fun readContent(id: String): String? =
        scriptFile(id).takeIf { it.isFile }?.readText()

    /** 新建或更新：id 为空新建；更新时备份旧版并 version+1。返回元数据，校验失败抛 IllegalArgumentException。 */
    fun save(
        id: String?,
        name: String,
        content: String,
        source: String,
        now: Long = System.currentTimeMillis(),
    ): QuickScriptMeta {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= MAX_NAME) { "name must be 1..$MAX_NAME chars" }
        require(content.isNotBlank()) { "content is empty" }
        require(content.toByteArray().size <= MAX_BYTES) { "content exceeds $MAX_BYTES bytes" }
        root.mkdirs()
        val existing = id?.let { get(it) }
        val realId = existing?.id ?: slug(cleanName) + "-" + UUID.randomUUID().toString().take(8)
        if (existing != null) backup(existing.id, now)
        scriptFile(realId).writeText(content)
        val meta = QuickScriptMeta(
            id = realId,
            name = cleanName,
            source = source,
            createdAt = existing?.createdAt ?: now,
            updatedAt = now,
            version = (existing?.version ?: 0) + 1,
            sha256 = sha256(content),
            sizeBytes = content.toByteArray().size.toLong(),
        )
        metaFile(realId).writeText(json.encodeToString(meta))
        return meta
    }

    /** 删除当前版（先备份）；不存在返回 false。 */
    fun delete(id: String, now: Long = System.currentTimeMillis()): Boolean {
        if (get(id) == null) return false
        backup(id, now)
        scriptFile(id).delete()
        metaFile(id).delete()
        return true
    }

    fun backups(id: String): List<File> =
        File(root, "backup/$id").listFiles().orEmpty().sortedByDescending { it.name }

    private fun backup(id: String, now: Long) {
        val current = scriptFile(id)
        if (!current.isFile) return
        val dir = File(root, "backup/$id").apply { mkdirs() }
        current.copyTo(File(dir, "$now.sh"), overwrite = true)
        dir.listFiles().orEmpty().sortedByDescending { it.name }
            .drop(MAX_BACKUPS).forEach { it.delete() }
    }

    private fun scriptFile(id: String) = File(root, "$id.sh")
    private fun metaFile(id: String) = File(root, "$id.meta.json")

    companion object {
        const val MAX_NAME = 40
        const val MAX_BYTES = 256 * 1024
        const val MAX_BACKUPS = 5

        fun slug(name: String): String =
            name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
                .ifBlank { "script" }.take(24)

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}

/** 执行历史：filesDir/quick-scripts/history.jsonl，最近 200 条。 */
class QuickCommandHistoryStore(private val root: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val file get() = File(root, "history.jsonl")

    fun append(entry: QuickCommandHistoryEntry) {
        root.mkdirs()
        val all = (list() + entry).takeLast(MAX_ENTRIES)
        file.writeText(all.joinToString("\n") { json.encodeToString(it) } + "\n")
    }

    fun list(): List<QuickCommandHistoryEntry> {
        if (!file.isFile) return emptyList()
        return file.readLines().filter { it.isNotBlank() }
            .mapNotNull { runCatching { json.decodeFromString<QuickCommandHistoryEntry>(it) }.getOrNull() }
    }

    companion object {
        const val MAX_ENTRIES = 200
    }
}

/** 脚本打包清单：随 zip 一起分享，导入时按清单恢复脚本与快捷命令引用。 */
@Serializable
data class QuickScriptPackage(
    val format: Int = 1,
    val scripts: List<QuickScriptMeta> = emptyList(),
    val commands: List<me.rerere.rikkahub.data.model.TerminalQuickCommand> = emptyList(),
)

/** 把全部脚本与快捷命令打成 zip 字节：manifest.json + scripts/<id>.sh。 */
fun QuickScriptStore.exportPackage(
    commands: List<me.rerere.rikkahub.data.model.TerminalQuickCommand>,
): ByteArray {
    val metas = list()
    val out = java.io.ByteArrayOutputStream()
    java.util.zip.ZipOutputStream(out).use { zip ->
        val manifest = QuickScriptPackage(scripts = metas, commands = commands)
        zip.putNextEntry(java.util.zip.ZipEntry("manifest.json"))
        zip.write(kotlinx.serialization.json.Json { prettyPrint = true }
            .encodeToString(manifest).toByteArray())
        zip.closeEntry()
        metas.forEach { meta ->
            val content = readContent(meta.id) ?: return@forEach
            zip.putNextEntry(java.util.zip.ZipEntry("scripts/${meta.id}.sh"))
            zip.write(content.toByteArray())
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

/**
 * 导入打包 zip：逐脚本校验大小与 sha256（清单有值时），同名覆盖走 save 备份路径。
 * 返回 (导入脚本数, 清单里的快捷命令)；格式不对抛 IllegalArgumentException。
 */
fun QuickScriptStore.importPackage(
    bytes: ByteArray,
): Pair<Int, List<me.rerere.rikkahub.data.model.TerminalQuickCommand>> {
    require(bytes.size <= 4 * 1024 * 1024) { "package exceeds 4MB" }
    var manifest: QuickScriptPackage? = null
    val contents = mutableMapOf<String, String>()
    java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            val data = zip.readBytes()
            when {
                entry.name == "manifest.json" ->
                    manifest = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                        .decodeFromString<QuickScriptPackage>(data.decodeToString())
                entry.name.startsWith("scripts/") && entry.name.endsWith(".sh") ->
                    contents[entry.name.removePrefix("scripts/").removeSuffix(".sh")] =
                        data.decodeToString()
            }
            entry = zip.nextEntry
        }
    }
    val pkg = manifest ?: throw IllegalArgumentException("manifest.json missing")
    require(pkg.format == 1) { "unsupported package format ${pkg.format}" }
    var imported = 0
    val idMap = mutableMapOf<String, String>()
    pkg.scripts.forEach { meta ->
        val content = contents[meta.id] ?: return@forEach
        if (meta.sha256.isNotBlank()) {
            require(QuickScriptStore.sha256(content) == meta.sha256) {
                "sha256 mismatch for ${meta.name}"
            }
        }
        val existing = list().firstOrNull { it.name == meta.name }
        val saved = save(existing?.id, meta.name, content, "package")
        idMap[meta.id] = saved.id
        imported++
    }
    val commands = pkg.commands.map { cmd ->
        val ref = cmd.command.removePrefix("@script:")
        if (cmd.command.startsWith("@script:") && idMap.containsKey(ref)) {
            cmd.copy(command = "@script:" + idMap.getValue(ref))
        } else {
            cmd
        }
    }
    return imported to commands
}
