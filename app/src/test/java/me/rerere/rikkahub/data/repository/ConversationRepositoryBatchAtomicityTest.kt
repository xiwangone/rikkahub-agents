package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ConversationRepositoryBatchAtomicityTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        // Deliberately no FTS tables: the batch commit must fail as a whole and
        // roll back the conversation and node rows written before the index step.
        repository = ConversationRepository(
            conversationDAO = db.conversationDao(),
            messageNodeDAO = db.messageNodeDao(),
            favoriteDAO = db.favoriteDao(),
            database = db,
            filesManager = FilesManager(context, FilesRepository(db.managedFileDao()), AppScope()),
            messageFtsManager = MessageFtsManager(db),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `batch insert rolls back when index storage is unavailable`() = runBlocking {
        val imported = Conversation(
            id = uuid(901),
            assistantId = uuid(902),
            title = "synthetic batch import",
            messageNodes = listOf(
                MessageNode(
                    id = uuid(903),
                    messages = listOf(
                        UIMessage(
                            id = uuid(904),
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Text("synthetic rollback probe")),
                        ),
                    ),
                ),
            ),
        )
        val second = imported.copy(id = uuid(905), title = "second synthetic import")

        val failure = runCatching {
            repository.insertConversationsAtomically(listOf(imported, second))
        }.exceptionOrNull()

        assertNotNull("missing index storage must fail the batch commit", failure)
        assertEquals(null, db.conversationDao().getConversationById(imported.id.toString()))
        assertEquals(null, db.conversationDao().getConversationById(second.id.toString()))
        assertTrue(db.messageNodeDao().getNodesOfConversation(imported.id.toString()).isEmpty())
    }

    private fun uuid(value: Int): Uuid =
        Uuid.parse("0195e2a1-0000-7000-8000-${value.toString().padStart(12, '0')}")
}
