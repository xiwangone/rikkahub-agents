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
import me.rerere.rikkahub.data.db.entity.CompressedArchiveEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.createMessageFtsTables
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ConversationRepositoryFtsConsistencyTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            createMessageFtsTables(db.openHelper.writableDatabase)
        } catch (failure: Exception) {
            if (failure.message?.contains("no such module: fts5") == true) {
                org.junit.Assume.assumeTrue("Robolectric SQLite does not provide FTS5", false)
            }
            throw failure
        }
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
    fun `insert indexes messages in the same transaction`() = runBlocking {
        repository.insertConversation(conversation(node(201, 301, "insertedneedle")))
        assertEquals(setOf(uuid(301).toString()), indexedMessageIds("insertedneedle"))
    }

    @Test
    fun `ordinary update replaces indexed message text`() = runBlocking {
        val original = conversation(node(202, 302, "beforeneedle"))
        repository.insertConversation(original)

        repository.updateConversation(
            original.copy(messageNodes = listOf(node(202, 302, "afterneedle"))),
        )

        assertTrue(indexedMessageIds("beforeneedle").isEmpty())
        assertEquals(setOf(uuid(302).toString()), indexedMessageIds("afterneedle"))
    }

    @Test
    fun `partial snapshot indexes saved nodes without dropping omitted nodes`() = runBlocking {
        val original = conversation(
            node(203, 303, "firstbeforeneedle"),
            node(204, 304, "omittednode needle"),
        )
        repository.insertConversation(original)

        val partial = original.copy(
            messageNodes = listOf(
                node(203, 303, "firstafterneedle"),
                node(205, 305, "newpartialneedle"),
            ),
            skippedNodeCount = 1,
        )
        repository.updateConversation(partial)

        assertTrue(indexedMessageIds("firstbeforeneedle").isEmpty())
        assertEquals(setOf(uuid(303).toString()), indexedMessageIds("firstafterneedle"))
        assertEquals(setOf(uuid(304).toString()), indexedMessageIds("omittednode"))
        assertEquals(setOf(uuid(305).toString()), indexedMessageIds("newpartialneedle"))
    }

    @Test
    fun `clear removes only this conversation messages archives and search index while preserving shell settings`() = runBlocking {
        val original = conversation(node(207, 307, "clearcontextneedle")).copy(
            title = "retained conversation title",
            isPinned = true,
            customSystemPrompt = "retained prompt",
            chatModelId = uuid(308),
            folderId = uuid(309),
        )
        val other = conversation(node(210, 310, "otherconversationneedle")).copy(id = uuid(211))
        repository.insertConversation(original)
        repository.insertConversation(other)
        db.compressedArchiveDao().insert(
            CompressedArchiveEntity(
                conversationId = original.id.toString(),
                compressedAtMs = 1L,
                archiveJson = "original archive",
            ),
        )
        db.compressedArchiveDao().insert(
            CompressedArchiveEntity(
                conversationId = other.id.toString(),
                compressedAtMs = 2L,
                archiveJson = "other archive",
            ),
        )

        repository.clearConversationContext(
            original.copy(messageNodes = emptyList(), chatSuggestions = emptyList(), preview = ""),
        )

        assertTrue(db.messageNodeDao().getNodesOfConversation(original.id.toString()).isEmpty())
        assertTrue(db.compressedArchiveDao().listByConversation(original.id.toString()).isEmpty())
        assertTrue(indexedMessageIds("clearcontextneedle").isEmpty())
        assertEquals(1, db.messageNodeDao().getNodesOfConversation(other.id.toString()).size)
        assertEquals(1, db.compressedArchiveDao().listByConversation(other.id.toString()).size)
        assertEquals(setOf(uuid(310).toString()), indexedMessageIds("otherconversationneedle"))

        val stored = db.conversationDao().getConversationById(original.id.toString())
            ?: throw AssertionError("clear must retain the conversation row")
        assertEquals(original.title, stored.title)
        assertEquals(original.assistantId.toString(), stored.assistantId)
        assertTrue(stored.isPinned)
        assertEquals(original.customSystemPrompt, stored.customSystemPrompt)
        assertEquals(original.chatModelId.toString(), stored.chatModelId)
        assertEquals(original.folderId.toString(), stored.folderId)
        assertEquals("", stored.preview)
    }

    @Test
    fun `index failure rolls back conversation and node changes`() = runBlocking {
        val original = conversation(node(206, 306, "stablebeforefailure"))
        repository.insertConversation(original)
        db.openHelper.writableDatabase.execSQL("DROP TABLE message_fts_rowid")

        val updated = original.copy(
            title = "must roll back",
            messageNodes = listOf(node(206, 306, "uncommittedafterfailure")),
        )
        val failure = runCatching { repository.updateConversation(updated) }.exceptionOrNull()

        assertTrue("index write should fail", failure != null)
        assertEquals(
            original.title,
            db.conversationDao().getConversationById(original.id.toString())?.title,
        )
        val stored = db.messageNodeDao().getNodesOfConversation(original.id.toString())
        assertEquals(1, stored.size)
        assertTrue(stored.single().messages.contains("stablebeforefailure"))
    }

    private fun indexedMessageIds(keyword: String): Set<String> =
        db.openHelper.readableDatabase
            .query(
                "SELECT message_id FROM message_fts WHERE text MATCH ?",
                arrayOf(keyword),
            ).use { cursor ->
                buildSet {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }

    private fun conversation(vararg nodes: MessageNode): Conversation = Conversation(
        id = uuid(101),
        assistantId = uuid(102),
        title = "synthetic conversation",
        messageNodes = nodes.toList(),
    )

    private fun node(nodeId: Int, messageId: Int, text: String): MessageNode = MessageNode(
        id = uuid(nodeId),
        messages = listOf(
            UIMessage(
                id = uuid(messageId),
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text(text)),
            ),
        ),
    )

    private fun uuid(value: Int): Uuid =
        Uuid.parse("0195e2a1-0000-7000-8000-${value.toString().padStart(12, '0')}")
}
