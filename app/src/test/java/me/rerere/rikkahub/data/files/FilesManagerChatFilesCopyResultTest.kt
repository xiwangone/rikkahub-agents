package me.rerere.rikkahub.data.files

import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * The copy result partitions every input URI into
 * saved or failed, so the background picker and the chat input bar can show
 * the failed file names instead of dropping them silently.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class FilesManagerChatFilesCopyResultTest {
    private lateinit var db: AppDatabase
    private lateinit var repository: FilesRepository
    private lateinit var activity: ComponentActivity
    private lateinit var filesManager: FilesManager

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        AppLog.clear()
        AppLog.startIfEnabled(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = FilesRepository(db.managedFileDao())
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        filesManager = FilesManager(activity, repository, AppScope())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `unopenable uri lands in failed not in saved`() {
        val uri = Uri.parse("content://com.example.nonexistent/does-not-exist.txt")
        val result = filesManager.createChatFilesByContentsWithResult(listOf(uri))
        assertTrue(result.saved.isEmpty())
        assertEquals(listOf(uri), result.failed)
    }

    @Test
    fun `empty input yields an empty result`() {
        val result = filesManager.createChatFilesByContentsWithResult(emptyList())
        assertTrue(result.saved.isEmpty())
        assertTrue(result.failed.isEmpty())
    }

    @Test
    fun `readable file uri lands in saved and is tracked`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val file = File(context.filesDir, "copy-test.txt").apply { writeText("hello") }
        val uri = Uri.fromFile(file)
        val result = filesManager.createChatFilesByContentsWithResult(listOf(uri))
        assertEquals(1, result.saved.size)
        assertTrue(result.failed.isEmpty())
        // The copy is tracked asynchronously; wait for the row to appear.
        // The tracked relative path includes the folder ("upload/<name>").
        val savedName = result.saved.first().lastPathSegment
        val relativePath = "${FileFolders.UPLOAD}/$savedName"
        val row = runBlocking {
            val deadline = System.currentTimeMillis() + 10_000
            var found = repository.getByPath(relativePath)
            while (found == null && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(100)
                found = repository.getByPath(relativePath)
            }
            found
        }
        assertNotNull(row)
    }
}
