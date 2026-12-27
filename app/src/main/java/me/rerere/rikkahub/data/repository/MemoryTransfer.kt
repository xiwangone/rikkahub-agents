package me.rerere.rikkahub.data.repository

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.AssistantMemory

/** 单条可迁移记忆：只带内容与分层，不带本机自增 id。 */
@Serializable
data class MemoryTransferEntry(
    val content: String,
    val tier: String = MemoryRepository.TIER_CORE,
)

/**
 * 记忆导出文件格式。明文 JSON，只承载单个记忆库（助手或全局），
 * 与整机加密备份是两条独立通道，互不替代。
 */
@Serializable
data class MemoryExportFile(
    val format: String = FORMAT,
    val version: Int = VERSION,
    val memories: List<MemoryTransferEntry> = emptyList(),
) {
    companion object {
        const val FORMAT = "yao-memory"
        const val VERSION = 1
    }
}

/** 导入合并计划：预览与落库共用同一份计数，避免两处口径漂移。 */
data class MemoryImportPlan(
    val toAdd: List<MemoryTransferEntry>,
    val duplicateCount: Int,
    val skippedCount: Int,
    val totalCount: Int,
)

object MemoryTransfer {
    /** 导入文件字节上限，读取侧与解析侧共用。 */
    const val MAX_IMPORT_BYTES = 1024L * 1024L

    /** 单文件条目上限，超出整文件拒绝，避免异常文件把记忆库撑爆。 */
    const val MAX_IMPORT_ENTRIES = 10_000

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    fun encode(memories: List<AssistantMemory>): String =
        json.encodeToString(
            MemoryExportFile(
                memories = memories.map { MemoryTransferEntry(content = it.content, tier = it.tier) },
            ),
        )

    /**
     * 解析导出文件。格式不对、版本不支持、条目超限时返回 failure，
     * 调用方明示失败即可，不抛异常穿透 UI。
     */
    fun decode(text: String): Result<List<MemoryTransferEntry>> = runCatching {
        val file = json.decodeFromString<MemoryExportFile>(text)
        require(file.format == MemoryExportFile.FORMAT) { "Unknown memory export format: ${file.format}" }
        require(file.version == MemoryExportFile.VERSION) { "Unsupported memory export version: ${file.version}" }
        require(file.memories.size <= MAX_IMPORT_ENTRIES) { "Too many memories: ${file.memories.size}" }
        file.memories
    }

    /**
     * 按内容去重合并：内容（去首尾空白后）已存在于当前库或文件内重复的计为重复，
     * 不改动已有条目的分层；空白内容与未知分层计为跳过；其余保留原分层待新增。
     */
    fun planImport(
        existing: List<AssistantMemory>,
        incoming: List<MemoryTransferEntry>,
    ): MemoryImportPlan {
        val seen = existing.mapTo(mutableSetOf()) { it.content.trim() }
        val toAdd = mutableListOf<MemoryTransferEntry>()
        var duplicates = 0
        var skipped = 0
        for (entry in incoming) {
            val key = entry.content.trim()
            when {
                key.isEmpty() -> skipped++
                entry.tier != MemoryRepository.TIER_CORE &&
                    entry.tier != MemoryRepository.TIER_CONDITIONAL -> skipped++
                !seen.add(key) -> duplicates++
                else -> toAdd += entry.copy(content = key)
            }
        }
        return MemoryImportPlan(
            toAdd = toAdd,
            duplicateCount = duplicates,
            skippedCount = skipped,
            totalCount = incoming.size,
        )
    }
}
