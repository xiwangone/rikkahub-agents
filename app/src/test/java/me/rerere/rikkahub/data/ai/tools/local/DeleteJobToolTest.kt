package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.db.dao.ScheduledJobDao
import me.rerere.rikkahub.data.db.dao.ScheduledJobRunDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * delete_job must judge by affected rows: deleting a missing id reports
 * not_found instead of unconditional success, and leaves the scheduler and
 * run history untouched.
 */
class DeleteJobToolTest {

    private class FakeScheduledJobDao : ScheduledJobDao {
        val jobs = mutableMapOf<String, ScheduledJobEntity>()

        override suspend fun getAll(): List<ScheduledJobEntity> = jobs.values.toList()
        override fun observeAll(): Flow<List<ScheduledJobEntity>> =
            MutableStateFlow(jobs.values.toList())
        override suspend fun getById(id: String): ScheduledJobEntity? = jobs[id]
        override suspend fun getEnabled(): List<ScheduledJobEntity> =
            jobs.values.filter { it.enabled }
        override suspend fun upsert(job: ScheduledJobEntity) {
            jobs[job.id] = job
        }
        override suspend fun update(job: ScheduledJobEntity) {
            jobs[job.id] = job
        }
        override suspend fun delete(job: ScheduledJobEntity) {
            jobs.remove(job.id)
        }
        override suspend fun deleteById(id: String): Int =
            if (jobs.remove(id) != null) 1 else 0
        override suspend fun listFiltered(
            tag: String?,
            mode: String?,
            enabledOrNull: Boolean?,
        ): List<ScheduledJobEntity> = jobs.values.toList()
    }

    private class FakeScheduledJobRunDao : ScheduledJobRunDao {
        val runs = mutableListOf<ScheduledJobRunEntity>()

        override suspend fun getRecent(jobId: String, limit: Int): List<ScheduledJobRunEntity> =
            runs.filter { it.jobId == jobId }.take(limit)
        override suspend fun getStranded(stalenessMs: Long): List<ScheduledJobRunEntity> =
            runs.filter { it.finishedAtMs == null && it.startedAtMs < stalenessMs }
        override suspend fun insert(row: ScheduledJobRunEntity) {
            runs.removeAll { it.id == row.id }
            runs.add(row)
        }
        override suspend fun update(row: ScheduledJobRunEntity) {
            val idx = runs.indexOfFirst { it.id == row.id }
            if (idx >= 0) runs[idx] = row
        }
        override suspend fun trim(jobId: String, keep: Int) {
            val mine = runs.filter { it.jobId == jobId }
            if (mine.size > keep) runs.removeAll(mine.drop(keep).toSet())
        }
        override suspend fun deleteAllForJob(jobId: String) {
            runs.removeAll { it.jobId == jobId }
        }
        override suspend fun getMostRecent(jobId: String): ScheduledJobRunEntity? =
            runs.lastOrNull { it.jobId == jobId }
        override suspend fun countSuccessful(jobId: String): Int =
            runs.count { it.jobId == jobId && it.outcome == "success" }
    }

    private fun job(id: String) = ScheduledJobEntity(
        id = id,
        name = "job-$id",
        prompt = "do a thing",
        assistantId = "assistant-1",
        scheduleType = "cron",
        cronExpression = "@hourly",
        createdAtMs = 1_000L,
    )

    private fun run(id: String, jobId: String) = ScheduledJobRunEntity(
        id = id,
        jobId = jobId,
        mode = "llm",
        scheduledAtMs = 2_000L,
        startedAtMs = 2_000L,
        finishedAtMs = 2_100L,
        outcome = "success",
    )

    @Test
    fun `deleting an existing job succeeds and cleans scheduler and history`() = runBlocking {
        val jobDao = FakeScheduledJobDao()
        val runDao = FakeScheduledJobRunDao()
        jobDao.upsert(job("job-1"))
        jobDao.upsert(job("job-2"))
        runDao.insert(run("run-1", "job-1"))
        runDao.insert(run("run-2", "job-2"))
        val cancelled = mutableListOf<String>()

        val result = deleteScheduledJob(
            ScheduledJobRepository(jobDao),
            ScheduledJobRunRepository(runDao),
            cancelled::add,
            "job-1",
        )

        val obj = Json.parseToJsonElement(result).jsonObject
        assertEquals(true, obj["success"]?.let { (it as? JsonPrimitive)?.booleanOrNull })
        assertEquals("job-1", obj["id"]?.let { (it as? JsonPrimitive)?.contentOrNull })
        assertNull(jobDao.getById("job-1"))
        assertTrue(jobDao.getById("job-2") != null)
        assertEquals(listOf("job-1"), cancelled)
        assertEquals(listOf("run-2"), runDao.runs.map { it.id })
    }

    @Test
    fun `deleting a missing job reports not_found and touches nothing`() = runBlocking {
        val jobDao = FakeScheduledJobDao()
        val runDao = FakeScheduledJobRunDao()
        jobDao.upsert(job("job-1"))
        runDao.insert(run("run-1", "job-1"))
        val cancelled = mutableListOf<String>()

        val result = deleteScheduledJob(
            ScheduledJobRepository(jobDao),
            ScheduledJobRunRepository(runDao),
            cancelled::add,
            "no-such-job",
        )

        val obj = Json.parseToJsonElement(result).jsonObject
        assertNull(obj["success"])
        val error = obj["data"]?.jsonObject?.get("error")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
        assertEquals("not_found", error)
        assertTrue(cancelled.isEmpty())
        assertTrue(jobDao.getById("job-1") != null)
        assertEquals(listOf("run-1"), runDao.runs.map { it.id })
    }

    @Test
    fun `deleting the same job twice reports not_found the second time`() = runBlocking {
        val jobDao = FakeScheduledJobDao()
        val runDao = FakeScheduledJobRunDao()
        jobDao.upsert(job("job-1"))
        val cancelled = mutableListOf<String>()
        val repo = ScheduledJobRepository(jobDao)
        val runRepo = ScheduledJobRunRepository(runDao)

        val first = deleteScheduledJob(repo, runRepo, cancelled::add, "job-1")
        val second = deleteScheduledJob(repo, runRepo, cancelled::add, "job-1")

        assertTrue(first.contains("\"success\":true"))
        val error = Json.parseToJsonElement(second).jsonObject["data"]?.jsonObject?.get("error")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
        assertEquals("not_found", error)
        assertEquals(listOf("job-1"), cancelled)
    }
}
