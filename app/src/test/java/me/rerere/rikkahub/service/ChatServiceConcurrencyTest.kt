package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.cleanupStaleCacheArtifacts
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.sync.cleanupStaleBackupTemps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import kotlin.uuid.Uuid

class ChatServiceConcurrencyTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `send admission queues for hydration before busy or direct send`() {
        assertEquals(
            SendAdmission.QUEUE_FOR_HYDRATION,
            decideSendAdmission(isInitialized = false, isGenerating = false, hasPendingTools = false),
        )
        assertEquals(
            SendAdmission.QUEUE_FOR_HYDRATION,
            decideSendAdmission(isInitialized = false, isGenerating = true, hasPendingTools = true),
        )
        assertEquals(
            SendAdmission.QUEUE_BUSY,
            decideSendAdmission(isInitialized = true, isGenerating = true, hasPendingTools = false),
        )
        assertEquals(
            SendAdmission.QUEUE_BUSY,
            decideSendAdmission(isInitialized = true, isGenerating = false, hasPendingTools = true),
        )
        assertEquals(
            SendAdmission.SEND_NOW,
            decideSendAdmission(isInitialized = true, isGenerating = false, hasPendingTools = false),
        )
    }

    @Test
    fun `queued send waits for hydration and keeps stored metadata and nodes`() = runTest {
        val conversationId = Uuid.random()
        val storedAssistantId = Uuid.random()
        val storedFolderId = Uuid.random()
        val existingMessage = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("existing history")),
        )
        val stored = Conversation(
            id = conversationId,
            assistantId = storedAssistantId,
            title = "persisted title",
            folderId = storedFolderId,
            messageNodes = listOf(MessageNode(messages = listOf(existingMessage))),
        )
        val session = ConversationSession(
            id = conversationId,
            initial = Conversation.ofId(conversationId, assistantId = Uuid.random()),
            scope = backgroundScope,
        ) { }
        val hydrationStarted = CompletableDeferred<Unit>()
        val finishHydration = CompletableDeferred<Unit>()

        val hydration = launch {
            session.initMutex.withLock {
                hydrationStarted.complete(Unit)
                finishHydration.await()
                session.state.value = stored
                session.markInitialized()
            }
        }
        hydrationStarted.await()

        val send = async {
            awaitConversationInitialization(session)
            val outgoing = UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("new message")),
            )
            session.state.value = session.state.value.copy(
                messageNodes = session.state.value.messageNodes + outgoing.toMessageNode(),
            )
        }
        yield()
        assertFalse("send must wait while hydration owns the session gate", send.isCompleted)

        finishHydration.complete(Unit)
        hydration.join()
        send.await()

        val final = session.state.value
        assertEquals("persisted title", final.title)
        assertEquals(storedAssistantId, final.assistantId)
        assertEquals(storedFolderId, final.folderId)
        assertEquals(2, final.messageNodes.size)
        assertEquals("existing history", final.messageNodes.first().currentMessage.toText())
        assertEquals("new message", final.messageNodes.last().currentMessage.toText())
    }

    @Test
    fun `orphaned reasoning parts get a finished time and closed parts stay unchanged`() {
        val createdAt = kotlin.time.Instant.fromEpochMilliseconds(1_000L)
        val closedAt = kotlin.time.Instant.fromEpochMilliseconds(2_500L)
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode(
                    messages = listOf(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Reasoning(
                                    reasoning = "interrupted",
                                    createdAt = createdAt,
                                    finishedAt = null,
                                ),
                                UIMessagePart.Reasoning(
                                    reasoning = "done",
                                    createdAt = createdAt,
                                    finishedAt = closedAt,
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            updateAt = Instant.ofEpochMilli(5_000L),
        )

        val fixed = closeOrphanedReasoningParts(conversation)
        val parts = fixed.messageNodes.single().messages.single().parts
            .filterIsInstance<UIMessagePart.Reasoning>()

        assertEquals(2, parts.size)
        assertNotNull(parts[0].finishedAt)
        assertEquals(kotlin.time.Instant.fromEpochMilliseconds(5_000L), parts[0].finishedAt)
        assertEquals(closedAt, parts[1].finishedAt)
    }

    @Test
    fun `stale cache cleanup removes known artifacts and keeps fresh and rollback files`() {
        val cacheDir = temporaryFolder.newFolder("cache")
        val nowMs = System.currentTimeMillis()
        val staleTime = nowMs - 3L * 60L * 60L * 1000L
        val freshTime = nowMs - 10L * 60L * 1000L

        fun file(parent: File, name: String, modifiedMs: Long): File =
            File(parent, name).apply {
                parentFile?.mkdirs()
                writeText(name)
                setLastModified(modifiedMs)
            }

        val staleBugReport = file(File(cacheDir, "bug_reports"), "old.zip", staleTime)
        val freshBugReport = file(File(cacheDir, "bug_reports"), "fresh.zip", freshTime)
        val stalePreview = file(File(cacheDir, "workspace_preview"), "a.png", staleTime)
        val staleCamera = file(cacheDir, "shortcut_camera_image_123.jpg", staleTime)
        val staleSafeMode = file(cacheDir, "safe-mode-export123.zip", staleTime)
        val staleRollback = file(cacheDir, "migration_rollback_123.zip", staleTime)
        val unrelated = file(cacheDir, "keep-me.bin", staleTime)

        cleanupStaleCacheArtifacts(cacheDir, maxAgeMs = 2L * 60L * 60L * 1000L, nowMs = nowMs)
        cleanupStaleBackupTemps(cacheDir, maxAgeMs = 2L * 60L * 60L * 1000L)

        assertFalse(staleBugReport.exists())
        assertTrue(freshBugReport.exists())
        assertFalse(stalePreview.exists())
        assertFalse(staleCamera.exists())
        assertFalse(staleSafeMode.exists())
        assertTrue(staleRollback.exists())
        assertTrue(unrelated.exists())
    }
}
