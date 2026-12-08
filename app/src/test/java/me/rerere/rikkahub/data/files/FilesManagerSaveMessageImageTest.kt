package me.rerere.rikkahub.data.files

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * Saving an image must fail loudly. Both callers show the success toast
 * only after this returns normally, so a swallowed failure would report a
 * false success.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class FilesManagerSaveMessageImageTest {
    private lateinit var db: AppDatabase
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
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        filesManager = FilesManager(activity, FilesRepository(db.managedFileDao()), AppScope())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `malformed base64 data image throws instead of silently returning`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                filesManager.saveMessageImage(activity, "data:image/png;base64,!!!not-base64!!!")
            }
        }
    }

    // NOTE: the "valid base64 of non-image bytes" case is intentionally not
    // covered here: Robolectric's BitmapFactory returns a non-null bitmap for
    // arbitrary bytes, so the null-bitmap branch cannot be exercised under
    // Robolectric. It is only verifiable on a device or emulator, where
    // BitmapFactory returns null for non-image bytes.

    @Test
    fun `unreachable http image throws instead of silently returning`() {
        try {
            runBlocking {
                withTimeout(30_000) {
                    filesManager.saveMessageImage(activity, "http://127.0.0.1:1/x.png")
                }
            }
            fail("saveMessageImage must throw on an unreachable http URL")
        } catch (e: CancellationException) {
            // A timeout is a test failure, not a swallowed save failure: rethrow.
            throw e
        } catch (_: IOException) {
            // Expected: connection refused surfaces as IOException.
        } catch (_: IllegalStateException) {
            // Expected when a proxy answers with a non-200 status: the code reports it.
        }
    }
}
