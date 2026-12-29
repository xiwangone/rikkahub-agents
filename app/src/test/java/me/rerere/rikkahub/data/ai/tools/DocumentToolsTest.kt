package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.DocumentMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.documentShortId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DocumentToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun document(file: File, mime: String = "text/plain") =
        UIMessagePart.Document(url = file.toURI().toString(), fileName = file.name, mime = mime)

    private fun longDocument(): UIMessagePart.Document {
        val file = tempFolder.newFile("long.txt").apply {
            writeText("---Page 3:\n" + "alpha ".repeat(3_000) + "needle here " + "omega ".repeat(3_000))
        }
        return document(file)
    }

    @Test
    fun `tool is only offered for long visible documents`() = runBlocking {
        val reader = DocumentReader(tempFolder.newFolder("cache"))
        val short = document(tempFolder.newFile("short.txt").apply { writeText("tiny") })
        assertTrue(createDocumentTools(listOf(short), 8_000, reader).isEmpty())
        assertTrue(createDocumentTools(emptyList(), 8_000, reader).isEmpty())
        val tools = createDocumentTools(listOf(short, longDocument()), 8_000, reader)
        assertEquals(listOf(READ_DOCUMENT_TOOL_NAME), tools.map { it.name })
    }

    @Test
    fun `range read pages with next offset and document metadata`() = runBlocking {
        val reader = DocumentReader(tempFolder.newFolder("cache"))
        val doc = longDocument()
        val tool = createDocumentTools(listOf(doc), 8_000, reader).single()
        val first = tool.execute(
            buildJsonObject {
                put("file_id", doc.documentShortId)
                put("offset", 0)
            },
        )
        val firstText = (first.single() as UIMessagePart.Text).text
        assertTrue(firstText.contains("Document: long.txt"))
        assertTrue(firstText.contains("Next offset:"))
        assertEquals(
            "long.txt",
            first.single().metadataAs<DocumentMetadata>()?.documentName,
        )
        val nextOffset = Regex("Next offset: (\\d+)").find(firstText)?.groupValues?.get(1)?.toLong()
        val second = tool.execute(
            buildJsonObject {
                put("file_id", doc.documentShortId)
                put("offset", requireNotNull(nextOffset))
            },
        )
        val secondText = (second.single() as UIMessagePart.Text).text
        assertTrue(secondText.contains("omega") || secondText.contains("needle"))
    }

    @Test
    fun `search finds matches with section and offset`() = runBlocking {
        val reader = DocumentReader(tempFolder.newFolder("cache"))
        val doc = longDocument()
        val tool = createDocumentTools(listOf(doc), 8_000, reader).single()
        val result = tool.execute(
            buildJsonObject {
                put("file_id", doc.documentShortId)
                put("query", "needle here")
            },
        )
        val text = (result.single() as UIMessagePart.Text).text
        assertTrue(text.contains("Matches: 1"))
        assertTrue(text.contains("page 3"))
        assertTrue(text.contains("needle here"))
    }

    @Test
    fun `unknown id lists available documents with recovery`() = runBlocking {
        val reader = DocumentReader(tempFolder.newFolder("cache"))
        val doc = longDocument()
        val tool = createDocumentTools(listOf(doc), 8_000, reader).single()
        val result = tool.execute(buildJsonObject { put("file_id", "deadbeef") })
        val text = (result.single() as UIMessagePart.Text).text
        val parsed = Json.parseToJsonElement(text).toString()
        assertTrue(parsed.contains("not_found"))
        assertTrue(parsed.contains(doc.documentShortId))
        assertTrue(parsed.contains("long.txt"))
    }

    @Test
    fun `invalid offset and overlong query are fixable errors`() = runBlocking {
        val reader = DocumentReader(tempFolder.newFolder("cache"))
        val doc = longDocument()
        val tool = createDocumentTools(listOf(doc), 8_000, reader).single()
        val negative = tool.execute(
            buildJsonObject {
                put("file_id", doc.documentShortId)
                put("offset", -1)
            },
        )
        assertTrue((negative.single() as UIMessagePart.Text).text.contains("invalid_argument"))
        val beyond = tool.execute(
            buildJsonObject {
                put("file_id", doc.documentShortId)
                put("offset", 10_000_000)
            },
        )
        assertTrue((beyond.single() as UIMessagePart.Text).text.contains("beyond the document length"))
        val longQuery = tool.execute(
            buildJsonObject {
                put("file_id", doc.documentShortId)
                put("query", "q".repeat(DOCUMENT_QUERY_MAX_CHARS + 1))
            },
        )
        assertTrue((longQuery.single() as UIMessagePart.Text).text.contains("invalid_argument"))
    }
}
