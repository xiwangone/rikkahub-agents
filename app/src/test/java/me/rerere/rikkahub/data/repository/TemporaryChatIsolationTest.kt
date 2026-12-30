package me.rerere.rikkahub.data.repository

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.pages.chat.chatVmKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class TemporaryChatIsolationTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun temporaryFlagIsTransientAndNotSerialized() {
        val tempConv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Secret",
            messageNodes = emptyList(),
            isTemporary = true,
        )
        assertTrue(tempConv.isTemporary)
        val encoded = json.encodeToString(tempConv)
        assertFalse(encoded.contains("isTemporary"))
        val decoded = json.decodeFromString<Conversation>(encoded)
        assertFalse(decoded.isTemporary)
    }

    @Test
    fun chatVmKeyEncodesTemporaryFlagWithoutBreakingPlainKeys() {
        val id = Uuid.random().toString()
        val assistantId = Uuid.random().toString()

        assertEquals(id, chatVmKey(id, null, temporary = false))
        assertEquals("$id|$assistantId", chatVmKey(id, assistantId, temporary = false))
        assertEquals("$id||temp", chatVmKey(id, null, temporary = true))
        assertEquals("$id|$assistantId|temp", chatVmKey(id, assistantId, temporary = true))
    }

    @Test
    fun deleteConversationFilesRemovesOnlyTargetTemporaryDirectory() {
        val fakeCache = Files.createTempDirectory("temp-chat-test").toFile()
        try {
            val convA = Uuid.random()
            val convB = Uuid.random()
            val dirA = TemporaryChatAttachmentStore.conversationDir(fakeCache, convA)
            val dirB = TemporaryChatAttachmentStore.conversationDir(fakeCache, convB)
            assertTrue(dirA.mkdirs())
            assertTrue(dirB.mkdirs())
            File(dirA, "a.png").writeText("a")
            File(dirB, "b.png").writeText("b")

            assertTrue(TemporaryChatAttachmentStore.deleteConversationFiles(fakeCache, convA))
            assertFalse(dirA.exists())
            assertTrue(dirB.exists())
            assertTrue(File(dirB, "b.png").exists())
        } finally {
            fakeCache.deleteRecursively()
        }
    }

    @Test
    fun cleanupSkipsRootThatIsSymbolicLink() {
        val fakeCache = Files.createTempDirectory("temp-chat-link-test").toFile()
        val outside = Files.createTempDirectory("temp-chat-outside").toFile()
        try {
            val conv = Uuid.random()
            val outsideConv = File(outside, conv.toString()).apply { mkdirs() }
            File(outsideConv, "keep.pdf").writeText("keep")
            Files.createSymbolicLink(
                TemporaryChatAttachmentStore.rootDir(fakeCache).toPath(),
                outside.toPath(),
            )

            assertFalse(TemporaryChatAttachmentStore.cleanupAll(fakeCache))
            assertFalse(TemporaryChatAttachmentStore.deleteConversationFiles(fakeCache, conv))
            assertTrue(File(outsideConv, "keep.pdf").exists())
            assertTrue(
                Files.isSymbolicLink(TemporaryChatAttachmentStore.rootDir(fakeCache).toPath()),
            )
        } finally {
            fakeCache.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun cleanupAllWipesTemporaryAttachmentRootOnStartup() {
        val fakeCache = Files.createTempDirectory("temp-chat-startup-test").toFile()
        try {
            val conv = Uuid.random()
            val dir = TemporaryChatAttachmentStore.conversationDir(fakeCache, conv)
            assertTrue(dir.mkdirs())
            File(dir, "leaked.pdf").writeText("temp")

            assertTrue(TemporaryChatAttachmentStore.cleanupAll(fakeCache))
            assertFalse(TemporaryChatAttachmentStore.rootDir(fakeCache).exists())
            // Second call when directory is already absent remains idempotent.
            assertTrue(TemporaryChatAttachmentStore.cleanupAll(fakeCache))
        } finally {
            fakeCache.deleteRecursively()
        }
    }
}
