package me.rerere.rikkahub.workflow.db

import android.app.Application
import android.content.Context
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * C5 regression: `trim` kept only the newest 100 rows, and SKIPPED_* rows
 * occupy slots. After 100 consecutive skips the last SUCCESS row was deleted,
 * `lastActualFireAtMs` returned null, and the cooldown gate saw "never fired".
 * Trim now always keeps the most recent SUCCESS/FAILED row on top of [keep].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WorkflowRunTrimTest {

    private lateinit var db: AppDatabase

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun runEntity(
        workflowId: String,
        firedAtMs: Long,
        status: String,
    ) = WorkflowRunEntity(
        workflowId = workflowId,
        firedAtMs = firedAtMs,
        status = status,
        durationMs = 0,
    )

    @Test
    fun `trim keeps most recent SUCCESS past one hundred skips`() = runBlocking {
        val dao = db.workflowRunDao()
        val wf = "wf-trim-keeps-success"
        dao.insert(runEntity(wf, 1_000L, "SUCCESS"))
        repeat(150) { i ->
            dao.insert(runEntity(wf, 2_000L + i, "SKIPPED_COOLDOWN"))
        }
        dao.trim(wf, 100)
        assertEquals(1_000L, dao.lastActualFireAtMs(wf))
        // Newest 100 rows plus the retained SUCCESS row: history stays bounded.
        assertEquals(101, dao.lastN(wf, 1_000).size)
    }

    @Test
    fun `trim keeps most recent FAILED when there is no SUCCESS`() = runBlocking {
        val dao = db.workflowRunDao()
        val wf = "wf-trim-keeps-failed"
        dao.insert(runEntity(wf, 1_000L, "FAILED"))
        repeat(150) { i ->
            dao.insert(runEntity(wf, 2_000L + i, "SKIPPED_CONDITIONS"))
        }
        dao.trim(wf, 100)
        assertEquals(1_000L, dao.lastActualFireAtMs(wf))
    }

    @Test
    fun `trim without any actual fire still bounds history`() = runBlocking {
        val dao = db.workflowRunDao()
        val wf = "wf-trim-skips-only"
        repeat(150) { i ->
            dao.insert(runEntity(wf, 1_000L + i, "SKIPPED_COOLDOWN"))
        }
        dao.trim(wf, 100)
        assertNull(dao.lastActualFireAtMs(wf))
        assertEquals(100, dao.lastN(wf, 1_000).size)
    }

    @Test
    fun `trim keeps the newest SUCCESS when several exist`() = runBlocking {
        val dao = db.workflowRunDao()
        val wf = "wf-trim-newest-success"
        dao.insert(runEntity(wf, 1_000L, "SUCCESS"))
        dao.insert(runEntity(wf, 2_000L, "SUCCESS"))
        repeat(150) { i ->
            dao.insert(runEntity(wf, 3_000L + i, "SKIPPED_DAILY_CAP"))
        }
        dao.trim(wf, 100)
        assertEquals(2_000L, dao.lastActualFireAtMs(wf))
    }
}
