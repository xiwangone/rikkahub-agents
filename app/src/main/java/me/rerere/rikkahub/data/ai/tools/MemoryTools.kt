package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.model.AssistantMemory

private fun memoryPayload(
    memory: AssistantMemory,
    scopeId: String,
    content: String = memory.content,
) = buildJsonObject {
    put("id", memory.id)
    put("content", content)
    put("tier", memory.tier)
    put("scope_id", scopeId)
}

private const val MEMORY_LIST_SUMMARY_CHARS = 80
private const val MEMORY_SEARCH_MAX_CHARS = 1_500
private const val MEMORY_LIST_DEFAULT_LIMIT = 50
private const val MEMORY_LIST_MAX_LIMIT = 200
private const val MEMORY_SEARCH_DEFAULT_LIMIT = 20
private const val MEMORY_SEARCH_MAX_LIMIT = 100

private fun memorySummaryContent(content: String, maxChars: Int = MEMORY_LIST_SUMMARY_CHARS): String =
    content.take(maxChars) + if (content.length > maxChars) "…" else ""

/** 参数类错误统一走信封 + hint，模型能照 hint 自纠，不必猜缺了什么。 */
private fun memoryError(error: String, message: String, hint: String): List<UIMessagePart> =
    listOf(
        UIMessagePart.Text(
            ToolErrors.envelopeFor(error = error, message = message, hint = hint).toString(),
        ),
    )

private fun memoryToolSchema(): InputSchema.Obj = InputSchema.Obj(
    properties = buildJsonObject {
        put("action", buildJsonObject {
            put("type", "string")
            put("enum", buildJsonArray { add("create"); add("edit"); add("delete"); add("list"); add("get") })
            put("description", "Operation to perform: create, edit, delete, list, or get")
        })
        put("id", buildJsonObject {
            put("type", "integer")
            put("description", "The id of a memory record in the current scope (required for edit/delete/get)")
        })
        put("content", buildJsonObject {
            put("type", "string")
            put("description", "The content of the memory record (required for create/edit)")
        })
        put("tier", buildJsonObject {
            put("type", "string")
            put("enum", buildJsonArray { add("core"); add("conditional") })
            put("description", "Optional memory tier: core (always injected; the default on create) or conditional (retrieved on demand via memory_search). When editing, omitted means keep the existing tier.")
        })
        put("limit", buildJsonObject {
            put("type", "integer")
            put("description", "action=list only: max records to return (default $MEMORY_LIST_DEFAULT_LIMIT, max $MEMORY_LIST_MAX_LIMIT). Ignored by other actions.")
        })
    },
    required = listOf("action"),
)

private fun memoryListPayload(
    memories: List<AssistantMemory>,
    scopeId: String,
    limitParam: Int?,
): JsonObject {
    val limit = (limitParam ?: MEMORY_LIST_DEFAULT_LIMIT)
        .coerceIn(1, MEMORY_LIST_MAX_LIMIT)
    val page = memories.take(limit)
    return buildJsonObject {
        put("action", "list")
        put("scope_id", scopeId)
        put("count", memories.size)
        put("returned", page.size)
        put("truncated", page.size < memories.size)
        if (page.size < memories.size) {
            put(
                "hint",
                "Only the first ${page.size} of ${memories.size} records are shown; " +
                    "raise limit (max $MEMORY_LIST_MAX_LIMIT) or use memory_search / action=get.",
            )
        }
        put("memories", buildJsonArray {
            page.forEach { memory ->
                add(memoryPayload(memory, scopeId, memorySummaryContent(memory.content)))
            }
        })
    }
}

fun buildMemoryTools(
    scopeId: String,
    onCreation: suspend (String, String) -> AssistantMemory,
    onUpdate: suspend (Int, String, String?) -> AssistantMemory,
    onDelete: suspend (Int) -> Unit,
    onSearch: suspend (String) -> List<AssistantMemory>,
    onListAll: suspend () -> List<AssistantMemory>,
): List<Tool> = listOf(
    Tool(
        name = "memory_tool",
        description = """
            Manage long-term memories only within the current assistant's configured memory scope (global or assistant-isolated): create, edit, delete, list, or get.
            action=list returns summaries only (content truncated to $MEMORY_LIST_SUMMARY_CHARS chars, at most `limit` records, default $MEMORY_LIST_DEFAULT_LIMIT); use action=get with an id for a record's full content.
            Prefer editing a related record over creating a duplicate. Core memories are injected every turn and are the default tier on create; conditional memories are retrieved only on demand via memory_search.
        """.trimIndent(),
        parameters = { memoryToolSchema() },
        execute = {
            val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
            val action = params.optString("action")
                ?: return@Tool memoryError(
                    "missing_action",
                    "action is required",
                    "Pass action as one of create, edit, delete, list, get.",
                )
            val tier = params.optString("tier")
            val payload = when (action) {
                "list" -> memoryListPayload(onListAll(), scopeId, params.optInt("limit"))
                "create" -> {
                    val content = params.optString("content")
                        ?: return@Tool memoryError(
                            "missing_content",
                            "content is required for action=create",
                            "Pass the memory text as content; tier defaults to core.",
                        )
                    memoryPayload(onCreation(content, tier ?: "core"), scopeId)
                }
                "edit" -> {
                    val id = params.optInt("id")
                        ?: return@Tool memoryError(
                            "missing_id",
                            "id is required for action=edit",
                            "Call memory_tool with action=list to see valid record ids in this scope.",
                        )
                    val content = params.optString("content")
                        ?: return@Tool memoryError(
                            "missing_content",
                            "content is required for action=edit",
                            "Pass the full replacement text as content; omitted tier keeps the existing tier.",
                        )
                    memoryPayload(onUpdate(id, content, tier), scopeId)
                }
                "get" -> {
                    val id = params.optInt("id")
                        ?: return@Tool memoryError(
                            "missing_id",
                            "id is required for action=get",
                            "Call memory_tool with action=list to see valid record ids in this scope.",
                        )
                    val memory = onListAll().firstOrNull { it.id == id }
                        ?: return@Tool listOf(
                            UIMessagePart.Text(
                                ToolErrors.envelopeFor(
                                    error = "memory_record_not_found",
                                    message = "Memory record $id does not exist in current scope",
                                    hint = "Call memory_tool with action=list to see valid record ids in this scope",
                                    extra = mapOf("id" to JsonPrimitive(id)),
                                ).toString(),
                            ),
                        )
                    memoryPayload(memory, scopeId, memory.content)
                }
                "delete" -> {
                    val id = params.optInt("id")
                        ?: return@Tool memoryError(
                            "missing_id",
                            "id is required for action=delete",
                            "Call memory_tool with action=list to see valid record ids in this scope.",
                        )
                    onDelete(id)
                    buildJsonObject {
                        put("success", true)
                        put("id", id)
                        put("scope_id", scopeId)
                    }
                }
                else -> return@Tool memoryError(
                    "unknown_action",
                    "unknown action: $action",
                    "action must be one of create, edit, delete, list, get.",
                )
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    ),
    memorySearchTool(scopeId, onSearch),
)

private fun memorySearchTool(
    scopeId: String,
    onSearch: suspend (String) -> List<AssistantMemory>,
): Tool = Tool(
    name = "memory_search",
    description = """
        Search conditional memories (details not injected every turn) by keyword, only within the current assistant's configured memory scope. Use when a task needs details absent from <memories>.
        Returns at most `limit` records (default $MEMORY_SEARCH_DEFAULT_LIMIT), each truncated to $MEMORY_SEARCH_MAX_CHARS chars; use memory_tool action=get for a record's full content.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("keyword", buildJsonObject {
                    put("type", "string")
                    put("description", "Keyword to search memory content (e.g. 'PC', 'ECS', 'credential', 'Backend')")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max records to return (default $MEMORY_SEARCH_DEFAULT_LIMIT, max $MEMORY_SEARCH_MAX_LIMIT)")
                })
            },
            required = listOf("keyword"),
        )
    },
    execute = {
        val params = it.jsonObjectOrNull
        val keyword = params?.optString("keyword")
            ?: return@Tool memoryError(
                "missing_keyword",
                "keyword is required",
                "Pass a short keyword that likely appears verbatim in the memory text.",
            )
        val limit = (params.optInt("limit") ?: MEMORY_SEARCH_DEFAULT_LIMIT)
            .coerceIn(1, MEMORY_SEARCH_MAX_LIMIT)
        val results = onSearch(keyword)
        val page = results.take(limit)
        val payload = buildJsonObject {
            put("keyword", keyword)
            put("scope_id", scopeId)
            put("count", results.size)
            put("returned", page.size)
            if (results.isEmpty()) {
                put(
                    "hint",
                    "No conditional memory matched '$keyword' in this scope. Try a shorter or " +
                        "different keyword, or call memory_tool with action=list to browse summaries.",
                )
            } else if (page.size < results.size) {
                put(
                    "hint",
                    "Only the first ${page.size} of ${results.size} matches are shown; " +
                        "raise limit (max $MEMORY_SEARCH_MAX_LIMIT) or narrow the keyword.",
                )
            }
            put("results", buildJsonArray {
                page.forEach { memory ->
                    add(memoryPayload(memory, scopeId, memorySummaryContent(memory.content, MEMORY_SEARCH_MAX_CHARS)))
                }
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
