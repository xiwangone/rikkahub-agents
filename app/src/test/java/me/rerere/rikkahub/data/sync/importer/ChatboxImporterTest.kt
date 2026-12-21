package me.rerere.rikkahub.data.sync.importer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.CRC32
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class ChatboxImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `imports backup v2 providers resources and message forks`() = runBlocking {
        val backup = temporaryFolder.newFile("chatbox.zip")
        val imageBytes = byteArrayOf(1, 2, 3, 4)
        ZipOutputStream(backup.outputStream()).use { zip ->
            zip.writeEntry(
                "manifest.json",
                """
                {
                  "format": "chatbox-backup",
                  "formatVersion": 2,
                  "data": {"settings": {"path": "settings.json"}},
                  "sessions": [{
                    "id": "test-session",
                    "path": "sessions/test-session/session.json",
                    "meta": {"name": "Manifest title", "createdAt": 1000, "starred": true}
                  }],
                  "resources": [{
                    "id": "resource-1",
                    "path": "sessions/test-session/resources/resource-1.png",
                    "mimeType": "image/png",
                    "kind": "image",
                    "originalStorageKeys": ["picture:test"]
                  }]
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry(
                "settings.json",
                """
                {
                  "providers": {
                    "deepseek": {
                      "apiKey": "test-key",
                      "models": [{
                        "modelId": "deepseek-test",
                        "nickname": "DeepSeek Test",
                        "capabilities": ["vision", "tool_use", "reasoning"]
                      }, {
                        "modelId": "sora-2-test",
                        "nickname": "Sora 2 Test",
                        "type": "video"
                      }]
                    }
                  }
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry(
                "sessions/test-session/session.json",
                """
                {
                  "id": "test-session",
                  "name": "Session name",
                  "threadName": "Thread title",
                  "settings": {"provider": "deepseek", "modelId": "deepseek-test"},
                  "messages": [
                    {"id": "system", "role": "system", "contentParts": [{"type": "text", "text": "Be helpful"}]},
                    {"id": "user", "role": "user", "timestamp": 2000, "contentParts": [
                      {"type": "text", "text": "Describe this"},
                      {"type": "image", "storageKey": "picture:test"}
                    ]},
                    {"id": "current", "role": "assistant", "timestamp": 3000, "aiProvider": "deepseek", "contentParts": [
                      {"type": "text", "text": "Current answer"}
                    ]}
                  ],
                  "messageForksHash": {
                    "user": {
                      "position": 1,
                      "lists": [
                        {"id": "old-fork", "messages": [{"id": "alternative", "role": "assistant", "timestamp": 2500, "contentParts": [{"type": "text", "text": "Alternative answer"}]}]},
                        {"id": "current-fork", "messages": []}
                      ]
                    }
                  }
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry("sessions/test-session/resources/resource-1.png", imageBytes)
        }

        var importedConversation: Conversation? = null
        var savedImage: ChatboxImageResource? = null
        val result = ChatboxImporter.importStreaming(
            file = backup,
            assistantId = Uuid.random(),
            providers = emptyList(),
            saveImage = { resource ->
                savedImage = resource
                "file:///imported/resource-1.png"
            },
            onConversations = { importedConversation = it.single() },
        )

        assertEquals(1, result.providers.size)
        assertEquals(1, result.parsedConversations)
        assertEquals(1, result.importedImageParts)
        assertEquals(0, result.skippedImageParts)
        assertArrayEquals(imageBytes, savedImage?.bytes)

        // type 字段映射：video 模型进 VIDEO，缺省进 CHAT
        val openAI = result.providers.single() as ProviderSetting.OpenAI
        assertEquals(ModelType.VIDEO, openAI.models.single { it.modelId == "sora-2-test" }.type)
        assertEquals(ModelType.CHAT, openAI.models.single { it.modelId == "deepseek-test" }.type)

        val conversation = assertNotNull(importedConversation).let { importedConversation!! }
        assertEquals("Thread title", conversation.title)
        assertEquals("Be helpful", conversation.customSystemPrompt)
        assertTrue(conversation.isPinned)
        assertEquals(2, conversation.messageNodes.size)
        assertTrue(conversation.messageNodes[0].messages.single().parts[1] is UIMessagePart.Image)

        val assistantNode = conversation.messageNodes[1]
        assertEquals(2, assistantNode.messages.size)
        assertEquals(1, assistantNode.selectIndex)
        assertEquals("Alternative answer", (assistantNode.messages[0].parts.single() as UIMessagePart.Text).text)
        assertEquals("Current answer", (assistantNode.currentMessage.parts.single() as UIMessagePart.Text).text)
        assertNotNull(assistantNode.currentMessage.modelId)
    }

    @Test
    fun `later malformed session does not partially save earlier conversation or attachment`() =
        runBlocking {
            val backup = createTwoSessionBackup(secondSessionJson = "{")
            var savedImages = 0
            var importedConversations = 0

            val failure = runCatching {
                ChatboxImporter.importStreaming(
                    file = backup,
                    assistantId = Uuid.random(),
                    providers = emptyList(),
                    saveImage = {
                        savedImages++
                        "file:///synthetic/image.png"
                    },
                    onConversations = { importedConversations += it.size },
                )
            }.exceptionOrNull()

            assertNotNull("malformed second session must be rejected", failure)
            assertEquals(0, savedImages)
            assertEquals(0, importedConversations)
        }

    @Test
    fun `corrupt attachment data does not partially commit its conversation`() = runBlocking {
        val backup = createTwoSessionBackup(
            secondSessionJson = "{\"id\":\"second\",\"messages\":[{\"role\":\"user\",\"content\":\"later\"}]}",
        )
        val archiveBytes = backup.readBytes()
        val imageBytes = byteArrayOf(9, 8, 7, 6)
        val imageOffset = archiveBytes.indexOfSubsequence(imageBytes)
        assertTrue("stored image bytes must be present", imageOffset >= 0)
        archiveBytes[imageOffset] = 0
        backup.writeBytes(archiveBytes)

        var savedImages = 0
        var importedConversations = 0
        val failure = runCatching {
            ChatboxImporter.importStreaming(
                file = backup,
                assistantId = Uuid.random(),
                providers = emptyList(),
                saveImage = {
                    savedImages++
                    "file:///synthetic/image.png"
                },
                onConversations = { importedConversations += it.size },
            )
        }.exceptionOrNull()

        assertNotNull("corrupt attachment must be rejected", failure)
        assertEquals(0, savedImages)
        assertEquals(0, importedConversations)
    }

    @Test
    fun `cancellation while validating later session leaves callbacks untouched`() = runBlocking {
        val backup = createTwoSessionBackup(
            secondSessionJson = "{\"id\":\"second\",\"messages\":[{\"role\":\"user\",\"content\":\"later\"}]}",
        )
        var checks = 0
        var savedImages = 0
        var importedConversations = 0
        val importJob = launch {
            ChatboxImporter.importStreaming(
                file = backup,
                assistantId = Uuid.random(),
                providers = emptyList(),
                shouldImportConversation = {
                    checks++
                    if (checks == 2) throw CancellationException("synthetic cancellation")
                    true
                },
                saveImage = {
                    savedImages++
                    "file:///synthetic/image.png"
                },
                onConversations = { importedConversations += it.size },
            )
        }
        importJob.join()

        assertTrue(importJob.isCancelled)
        assertEquals(2, checks)
        assertEquals(0, savedImages)
        assertEquals(0, importedConversations)
    }

    @Test
    fun `batch commit failure rolls back saved attachment and propagates`() = runBlocking {
        val backup = createTwoSessionBackup(
            secondSessionJson = "{\"id\":\"second\",\"messages\":[{\"role\":\"user\",\"content\":\"later\"}]}",
        )
        val savedImages = mutableListOf<String>()
        val rolledBackImages = mutableListOf<String>()
        val savedFiles = linkedMapOf<String, java.io.File>()
        var batchCalls = 0
        val failure = runCatching {
            ChatboxImporter.importStreaming(
                file = backup,
                assistantId = Uuid.random(),
                providers = emptyList(),
                saveImage = { resource ->
                    val file = temporaryFolder.root.resolve("stored-${resource.fileName}")
                    file.writeBytes(resource.bytes)
                    val url = file.toURI().toString()
                    savedFiles[url] = file
                    url.also(savedImages::add)
                },
                rollbackImage = { url ->
                    rolledBackImages += url
                    assertTrue(savedFiles.getValue(url).delete())
                },
                onConversations = { conversations ->
                    batchCalls++
                    assertEquals(2, conversations.size)
                    throw IllegalStateException("synthetic commit failure")
                },
            )
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(1, batchCalls)
        assertEquals(savedImages, rolledBackImages)
        assertFalse(savedFiles.values.any { it.exists() })
    }

    private fun createTwoSessionBackup(secondSessionJson: String): java.io.File {
        val backup = temporaryFolder.newFile("synthetic-two-session.zip")
        ZipOutputStream(backup.outputStream()).use { zip ->
            zip.writeEntry(
                "manifest.json",
                """
                {
                  "format":"chatbox-backup",
                  "formatVersion":2,
                  "sessions":[
                    {"id":"first","path":"sessions/first/session.json"},
                    {"id":"second","path":"sessions/second/session.json"}
                  ],
                  "resources":[{
                    "path":"resources/image.png",
                    "mimeType":"image/png",
                    "kind":"image",
                    "originalStorageKeys":["synthetic:image"]
                  }]
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry(
                "sessions/first/session.json",
                """
                {
                  "id":"first",
                  "messages":[{"role":"user","contentParts":[
                    {"type":"text","text":"first valid session"},
                    {"type":"image","storageKey":"synthetic:image"}
                  ]}]
                }
                """.trimIndent().encodeToByteArray(),
            )
            zip.writeEntry("sessions/second/session.json", secondSessionJson.encodeToByteArray())
            zip.writeStoredEntry("resources/image.png", byteArrayOf(9, 8, 7, 6))
        }
        return backup
    }

    private fun ZipOutputStream.writeStoredEntry(path: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }.value
        putNextEntry(
            ZipEntry(path).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                this.crc = crc
            },
        )
        write(bytes)
        closeEntry()
    }

    private fun ByteArray.indexOfSubsequence(target: ByteArray): Int {
        if (target.isEmpty()) return 0
        for (start in 0..(size - target.size)) {
            if (target.indices.all { this[start + it] == target[it] }) return start
        }
        return -1
    }

    private fun ZipOutputStream.writeEntry(path: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(path))
        write(bytes)
        closeEntry()
    }
}
