package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.search.SearchService
import me.rerere.search.SearchServiceOptions
import me.rerere.rikkahub.data.vault.withResolvedVaultCredentials
import java.time.LocalDate
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val SEARCH_ITEM_TEXT_MAX_CHARS = 4_000

fun createSearchTools(settings: Settings): Set<Tool> {
    return buildSet {
        add(
            Tool(
                name = "search_web",
                description = """
                    Search the web for up-to-date or specific information.
                    Use this when the user asks for the latest news, current facts, or needs verification.
                    Prefer primary sources and inspect each result's title, URL, publication date, and content.
                    Use the optional publication-date and domain filters only when they match the question.
                    If sources conflict or data is missing, run another focused search
                    or use scrape_web to verify before answering.

                    Response format:
                    - retrievedAt is the local retrieval time, never a publication date
                    - items[].id (short id), index, title, url, publishedDate (if supplied), highlights (if supplied), text
                    - images[]: image urls related to the query (may be empty)
                    """.trimIndent(),
                parameters = {
                    val options = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT })
                    val service = SearchService.getService(options)
                    service.parameters(options)
                },
                execute = {
                    val configuredOptions = settings.searchServices.getOrElse(
                        index = settings.searchServiceSelected,
                        defaultValue = { SearchServiceOptions.DEFAULT })
                    val options = configuredOptions.withResolvedVaultCredentials()
                    val service = SearchService.getService(options)
                    val result = service.search(
                        params = (it.jsonObjectOrNull ?: JsonObject(emptyMap())),
                        commonOptions = settings.searchCommonOptions,
                        serviceOptions = options,
                    ).getOrThrow().copy(retrievedAt = Clock.System.now().toString())
                    val results =
                        JsonInstantPretty.encodeToJsonElement(result).jsonObject.let { json ->
                            val map = json.toMutableMap()
                            map["items"] =
                                JsonArray(map["items"]!!.jsonArray.mapIndexed { index, item ->
                                    JsonObject(item.jsonObject.toMutableMap().apply {
                                        put("id", JsonPrimitive(Uuid.random().toString().take(6)))
                                        put("index", JsonPrimitive(index + 1))
                                        // 单条 text 截断：大结果集一次灌满上下文的护栏；
                                        // 全文可用 scrape_web/web_fetch 按 url 取回。
                                        val t = this["text"] as? JsonPrimitive
                                        if (t?.content != null && t.content.length > SEARCH_ITEM_TEXT_MAX_CHARS) {
                                            val cut = t.content.take(SEARCH_ITEM_TEXT_MAX_CHARS)
                                            put("text", JsonPrimitive(cut + "… [truncated ${t.content.length - SEARCH_ITEM_TEXT_MAX_CHARS} chars; use scrape_web with this item's url for full text]"))
                                        }
                                    })
                                })
                            JsonObject(map)
                        }
                    // 今日日期放执行结果而非 description：description 每天变化会打爆
                    // provider 的工具列表缓存前缀；结果里每次返回则天然新鲜。
                    val resultsWithToday = buildJsonObject {
                        put("today", JsonPrimitive(LocalDate.now().toLocalString(true)))
                        results.jsonObject.forEach { (k, v) -> put(k, v) }
                    }
                    listOf(UIMessagePart.Text(resultsWithToday.toString()))
                }
            )
        )

        val options = settings.searchServices.getOrElse(
            index = settings.searchServiceSelected,
            defaultValue = { SearchServiceOptions.DEFAULT })
        val service = SearchService.getService(options)
        if (service.scrapingParameters(options) != null) {
            add(
                Tool(
                    name = "scrape_web",
                    description = """
                        Scrape a URL for detailed page content.
                        Use this when the user requests content from a specific page, when search snippets are insufficient,
                        or when a current claim needs verification against a specific source.
                        Avoid using it for common questions unless the user asks.
                        """.trimIndent(),
                    parameters = {
                        val options = settings.searchServices.getOrElse(
                            index = settings.searchServiceSelected,
                            defaultValue = { SearchServiceOptions.DEFAULT })
                        val service = SearchService.getService(options)
                        service.scrapingParameters(options)
                    },
                    execute = {
                        val configuredOptions = settings.searchServices.getOrElse(
                            index = settings.searchServiceSelected,
                            defaultValue = { SearchServiceOptions.DEFAULT })
                        val options = configuredOptions.withResolvedVaultCredentials()
                        val service = SearchService.getService(options)
                        val result = boundScrapeToolResult(
                            service.scrape(
                                params = (it.jsonObjectOrNull ?: JsonObject(emptyMap())),
                                commonOptions = settings.searchCommonOptions,
                                serviceOptions = options,
                            ).getOrThrow(),
                        ).copy(retrievedAt = Clock.System.now().toString())
                        val payload = JsonInstantPretty.encodeToJsonElement(result).jsonObject
                        listOf(UIMessagePart.Text(payload.toString()))
                    }
                ))
        }
    }
}

private const val SCRAPE_TOOL_MAX_PAGES = 20
private const val SCRAPE_TOOL_MAX_CONTENT_CHARS = 32 * 1024

/**
 * Bound a scrape result before it enters the tool message, whichever
 * service produced it. Truncation is marked in the text itself.
 */
internal fun boundScrapeToolResult(
    result: me.rerere.search.ScrapedResult,
): me.rerere.search.ScrapedResult = result.copy(
    urls = result.urls.take(SCRAPE_TOOL_MAX_PAGES).map { page ->
        page.copy(
            url = page.url.take(2_048),
            content = if (page.content.length > SCRAPE_TOOL_MAX_CONTENT_CHARS) {
                page.content.take(SCRAPE_TOOL_MAX_CONTENT_CHARS) +
                    "\n[truncated ${page.content.length - SCRAPE_TOOL_MAX_CONTENT_CHARS} chars]"
            } else {
                page.content
            },
            metadata = page.metadata?.let { metadata ->
                metadata.copy(
                    title = metadata.title?.take(500),
                    description = metadata.description?.take(2_000),
                    language = metadata.language?.take(35),
                )
            },
        )
    },
)
