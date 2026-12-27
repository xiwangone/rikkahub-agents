package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTransferTest {
    private class FakeMemoryDAO : MemoryDAO {
        private val rows = mutableListOf<MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
        private var nextId = 1

        private fun refresh() {
            flow.value = rows.toList()
        }

        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flow.map { list -> list.filter { it.assistantId == assistantId } }

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.filter { it.assistantId == assistantId }

        override suspend fun getCoreMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.filter { it.assistantId == assistantId && it.tier == "core" }

        override fun getCoreMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flow.map { list -> list.filter { it.assistantId == assistantId && it.tier == "core" } }

        override fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = flow

        override suspend fun getAllMemories(): List<MemoryEntity> = rows.toList()

        override suspend fun getMemoryById(id: Int, assistantId: String): MemoryEntity? =
            rows.find { it.id == id && it.assistantId == assistantId }

        override suspend fun searchConditionalMemories(assistantId: String, keyword: String): List<MemoryEntity> =
            rows.filter { it.assistantId == assistantId && it.tier == "conditional" && it.content.contains(keyword) }

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val entity = memory.copy(id = nextId++)
            rows.add(entity)
            refresh()
            return entity.id.toLong()
        }

        override suspend fun insertMemories(memories: List<MemoryEntity>) {
            memories.forEach { insertMemory(it) }
        }

        override suspend fun updateMemoryContent(id: Int, assistantId: String, content: String, tier: String?): Int {
            val i = rows.indexOfFirst { it.id == id && it.assistantId == assistantId }
            if (i < 0) return 0
            val old = rows[i]
            rows[i] = old.copy(content = content, tier = tier ?: old.tier)
            refresh()
            return 1
        }

        override suspend fun deleteMemory(id: Int, assistantId: String): Int {
            val removed = rows.removeAll { it.id == id && it.assistantId == assistantId }
            refresh()
            return if (removed) 1 else 0
        }

        override suspend fun deleteMemoriesOfAssistant(assistantId: String): Int {
            val removed = rows.count { it.assistantId == assistantId }
            rows.removeAll { it.assistantId == assistantId }
            refresh()
            return removed
        }
    }

    @Test
    fun `export then decode round trips content and tier`() {
        val text = MemoryTransfer.encode(
            listOf(
                AssistantMemory(id = 7, content = "likes tea", tier = "core"),
                AssistantMemory(id = 9, content = "peanut allergy", tier = "conditional"),
            ),
        )

        val decoded = MemoryTransfer.decode(text).getOrThrow()

        assertEquals(listOf("likes tea", "peanut allergy"), decoded.map { it.content })
        assertEquals(listOf("core", "conditional"), decoded.map { it.tier })
    }

    @Test
    fun `plan dedupes by content and keeps tier of new entries`() {
        val existing = listOf(AssistantMemory(id = 1, content = "likes tea", tier = "core"))
        val incoming = listOf(
            MemoryTransferEntry(content = " likes tea ", tier = "conditional"),
            MemoryTransferEntry(content = "peanut allergy", tier = "conditional"),
            MemoryTransferEntry(content = "peanut allergy", tier = "core"),
            MemoryTransferEntry(content = "  ", tier = "core"),
            MemoryTransferEntry(content = "mystery", tier = "unknown"),
        )

        val plan = MemoryTransfer.planImport(existing, incoming)

        assertEquals(5, plan.totalCount)
        assertEquals(2, plan.duplicateCount)
        assertEquals(2, plan.skippedCount)
        assertEquals(listOf("peanut allergy"), plan.toAdd.map { it.content })
        assertEquals(listOf("conditional"), plan.toAdd.map { it.tier })
    }

    @Test
    fun `decode rejects corrupt and foreign files without throwing`() {
        assertTrue(MemoryTransfer.decode("not json").isFailure)
        assertTrue(MemoryTransfer.decode("""{"format":"other","version":1,"memories":[]}""").isFailure)
        assertTrue(MemoryTransfer.decode("""{"format":"yao-memory","version":99,"memories":[]}""").isFailure)
        assertTrue(MemoryTransfer.decode("""{"format":"yao-memory","version":1}""").isSuccess)
    }

    @Test
    fun `repository import merges into scope and re-dedupes at apply time`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        dao.insertMemory(MemoryEntity(assistantId = "a1", content = "likes tea", tier = "core"))
        dao.insertMemory(MemoryEntity(assistantId = "a9", content = "other", tier = "core"))

        val exported = repo.exportMemoriesJson("a1")
        val plan = repo.planMemoryImport("a2", exported).getOrThrow()
        assertEquals(1, plan.toAdd.size)

        // 预览后同内容先被写入目标库，落库时不应重复插入。
        dao.insertMemory(MemoryEntity(assistantId = "a2", content = "likes tea", tier = "conditional"))
        assertEquals(0, repo.applyMemoryImport("a2", plan))
        assertEquals(1, dao.getMemoriesOfAssistant("a2").size)
        assertEquals("conditional", dao.getMemoriesOfAssistant("a2").single().tier)
        assertEquals(listOf("other"), dao.getMemoriesOfAssistant("a9").map { it.content })
    }

    @Test
    fun `repository import applies new entries with tiers preserved`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)
        val text = MemoryTransfer.encode(
            listOf(
                AssistantMemory(id = 1, content = "core note", tier = "core"),
                AssistantMemory(id = 2, content = "scene note", tier = "conditional"),
            ),
        )

        val plan = repo.planMemoryImport(MemoryRepository.GLOBAL_MEMORY_ID, text).getOrThrow()
        assertEquals(2, repo.applyMemoryImport(MemoryRepository.GLOBAL_MEMORY_ID, plan))

        val stored = dao.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID)
        assertEquals(listOf("core note", "scene note"), stored.map { it.content })
        assertEquals(listOf("core", "conditional"), stored.map { it.tier })
    }

    @Test
    fun `corrupt import file plans nothing and stores nothing`() = runBlocking {
        val dao = FakeMemoryDAO()
        val repo = MemoryRepository(dao)

        assertTrue(repo.planMemoryImport("a1", "{broken").isFailure)
        assertTrue(dao.getAllMemories().isEmpty())
    }
}
