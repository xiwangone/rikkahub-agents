package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DocumentMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optLong
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.DocumentTextResult
import me.rerere.rikkahub.data.files.documentShortId

internal const val READ_DOCUMENT_TOOL_NAME = "read_document"
internal const val DOCUMENT_READ_MAX_CHARS = 20_000
internal const val DOCUMENT_SEARCH_MAX_RESULTS = 20
internal const val DOCUMENT_QUERY_MAX_CHARS = 512

/**
 * On-demand reader for long attachments in the current conversation slice.
 *
 * The tool is only offered when at least one visible attachment exceeds the
 * inline threshold, so ordinary turns keep the same tool surface. It can only
 * address documents handed to it by the caller; there is no path parameter.
 */
internal suspend fun createDocumentTools(
    documents: List<UIMessagePart.Document>,
    inlineLimitChars: Int,
    reader: DocumentReader,
): List<Tool> {
    val visible = documents.distinctBy { it.documentShortId }
    if (visible.isEmpty()) return emptyList()
    val hasLongDocument = withContext(Dispatchers.IO) {
        visible.any { document -> reader.hasLongText(document, inlineLimitChars) }
    }
    if (!hasLongDocument) return emptyList()
    return listOf(readDocumentTool(visible, reader))
}

private fun readDocumentTool(
    documents: List<UIMessagePart.Document>,
    reader: DocumentReader,
): Tool = Tool(
    name = READ_DOCUMENT_TOOL_NAME,
    description = """
        Read a long uploaded document on demand. Long attachments are shown as a
        preview with an id in the conversation; use this tool instead of asking
        for the file again. Without query, returns up to $DOCUMENT_READ_MAX_CHARS
        characters starting at offset (default 0); call again with the reported
        next offset to continue. With query, searches the whole document
        (literal text, not a regular expression; case-insensitive; whitespace
        may span lines) and returns matching snippets with their offsets.
        Only documents attached in this conversation can be read.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("file_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Document id shown in the attachment preview")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put(
                        "description",
                        "Character offset to start reading or searching from (default 0)",
                    )
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Optional literal search text, at most $DOCUMENT_QUERY_MAX_CHARS characters",
                    )
                })
            },
            required = listOf("file_id"),
        )
    },
    execute = { args ->
        val params = args.jsonObjectOrNull
        val fileId = params?.optString("file_id")?.trim().orEmpty()
        val offset = params?.optLong("offset") ?: 0L
        val query = params?.optString("query")?.trim().orEmpty()
        when {
            fileId.isEmpty() -> ToolErrors.partsFor(
                error = ToolErrors.INVALID_ARGUMENT,
                message = "file_id is required",
                hint = "Use the id shown in the attachment preview.",
                extra = ToolErrors.extraOf("available" to availableDocuments(documents)),
            )
            offset < 0 -> ToolErrors.partsFor(
                error = ToolErrors.INVALID_ARGUMENT,
                message = "offset must not be negative",
                hint = "Retry with offset 0 or a next offset reported by this tool.",
            )
            query.length > DOCUMENT_QUERY_MAX_CHARS -> ToolErrors.partsFor(
                error = ToolErrors.INVALID_ARGUMENT,
                message = "query exceeds $DOCUMENT_QUERY_MAX_CHARS characters",
                hint = "Shorten the query to a distinctive phrase and retry.",
            )
            else -> {
                val document = documents.firstOrNull { it.documentShortId == fileId }
                if (document == null) {
                    ToolErrors.partsFor(
                        error = ToolErrors.NOT_FOUND,
                        message = "No document with id '$fileId' in this conversation",
                        hint = "Use one of the available document ids.",
                        extra = ToolErrors.extraOf("available" to availableDocuments(documents)),
                    )
                } else {
                    executeReadDocument(document, offset, query, reader)
                }
            }
        }
    },
)

private fun availableDocuments(documents: List<UIMessagePart.Document>) = buildJsonArray {
    documents.forEach { document ->
        add(
            buildJsonObject {
                put("file_id", document.documentShortId)
                put("name", document.fileName)
            },
        )
    }
}

private suspend fun executeReadDocument(
    document: UIMessagePart.Document,
    offset: Long,
    query: String,
    reader: DocumentReader,
): List<UIMessagePart> = withContext(Dispatchers.IO) {
    val text = if (query.isEmpty()) {
        when (val result = reader.readRange(document, offset, DOCUMENT_READ_MAX_CHARS)) {
            is DocumentTextResult.Success -> {
                val range = result.value
                if (offset >= range.totalChars && range.totalChars > 0) {
                    return@withContext ToolErrors.partsFor(
                        error = ToolErrors.INVALID_ARGUMENT,
                        message = "offset $offset is beyond the document length ${range.totalChars}",
                        hint = "Retry with an offset below ${range.totalChars}.",
                    )
                }
                buildString {
                    append("Document: ").append(document.fileName)
                    append(" (id ").append(document.documentShortId).append(")\n")
                    append("Characters ").append(range.startOffset)
                    append('-').append(range.endOffset)
                    append(" of ").append(range.totalChars).append('\n')
                    if (range.endOffset < range.totalChars) {
                        append("Next offset: ").append(range.endOffset).append('\n')
                    }
                    append('\n').append(range.text)
                }
            }
            DocumentTextResult.Binary -> return@withContext binaryDocumentError(document)
            is DocumentTextResult.Unreadable -> return@withContext unreadableDocumentError(
                document,
                result.reason,
            )
        }
    } else {
        when (
            val result = reader.search(
                document,
                query,
                offset,
                DOCUMENT_SEARCH_MAX_RESULTS,
            )
        ) {
            is DocumentTextResult.Success -> {
                val search = result.value
                if (offset >= search.totalChars && search.totalChars > 0) {
                    return@withContext ToolErrors.partsFor(
                        error = ToolErrors.INVALID_ARGUMENT,
                        message = "offset $offset is beyond the document length ${search.totalChars}",
                        hint = "Retry with an offset below ${search.totalChars}.",
                    )
                }
                buildString {
                    append("Document: ").append(document.fileName)
                    append(" (id ").append(document.documentShortId).append(")\n")
                    append("Search: ").append(query).append('\n')
                    append("Matches: ").append(search.totalMatches)
                    append(" in ").append(search.totalChars).append(" characters\n")
                    if (search.nextOffset != null) {
                        append("More matches from offset ").append(search.nextOffset)
                        append("; call again with that offset to continue.\n")
                    }
                    search.matches.forEach { match ->
                        append('\n').append('[').append(match.offset)
                        match.section?.let { section -> append(", ").append(section) }
                        append("] ").append(match.snippet).append('\n')
                    }
                    if (search.matches.isEmpty()) {
                        append("\nNo matches. Try a shorter or different phrase.\n")
                    }
                }
            }
            DocumentTextResult.Binary -> return@withContext binaryDocumentError(document)
            is DocumentTextResult.Unreadable -> return@withContext unreadableDocumentError(
                document,
                result.reason,
            )
        }
    }
    listOf(
        UIMessagePart.Text(
            text = text,
            metadata = DocumentMetadata(documentName = document.fileName).toMetadata(),
        ),
    )
}

private fun binaryDocumentError(document: UIMessagePart.Document): List<UIMessagePart> =
    ToolErrors.partsFor(
        error = ToolErrors.UNSUPPORTED,
        message = "Document '${document.fileName}' is binary and has no readable text",
        hint = "Use the app-side file tools at its /upload path if the raw bytes are needed.",
    )

private fun unreadableDocumentError(
    document: UIMessagePart.Document,
    reason: String,
): List<UIMessagePart> = ToolErrors.partsFor(
    error = ToolErrors.NOT_FOUND,
    message = "Document '${document.fileName}' could not be read: $reason",
    hint = "Ask the user to attach the file again if it is still needed.",
)
