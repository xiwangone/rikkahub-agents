package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.common.js.injectFetch
import me.rerere.search.SearchService.Companion.httpClient
import me.rerere.search.SearchService.Companion.json
import me.rerere.search.net.withEgressGuard

object CustomJsSearchService : SearchService<SearchServiceOptions.CustomJsOptions> {
    override val name: String = "Custom JS"

    @Composable
    override fun Description() {
        Text(stringResource(R.string.custom_js_desc))
    }

    override fun parameters(options: SearchServiceOptions.CustomJsOptions): InputSchema? =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", SEARCH_QUERY_DESCRIPTION)
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.CustomJsOptions): InputSchema? {
        if (options.scrapeScript.isBlank()) return null
        return InputSchema.Obj(
            properties = buildJsonObject {
                put("urls", buildJsonObject {
                    put("type", "array")
                    put("description", "urls to scrape")
                    put("items", buildJsonObject {
                        put("type", "string")
                    })
                })
            },
            required = listOf("urls")
        )
    }

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.CustomJsOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val query = (params["query"] as? JsonPrimitive)?.contentOrNull
                ?: error("query is required and must be a string")
            require(query.length <= MAX_QUERY_CHARS) {
                "query exceeds $MAX_QUERY_CHARS characters"
            }
            val script = serviceOptions.searchScript.ifBlank { error("Search script is empty") }
            val resultSize = commonOptions.resultSize.coerceIn(1, MAX_RESULT_ITEMS)

            val resultJson = executeScript(
                userScript = script,
                invocation = "search(${JsonPrimitive(query)}, $resultSize)"
            )

            boundSearchResult(json.decodeFromString<SearchResult>(resultJson), resultSize)
        }.onFailure { if (it is CancellationException) throw it }
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.CustomJsOptions
    ): Result<ScrapedResult> = withContext(Dispatchers.IO) {
        runCatching {
            val script = serviceOptions.scrapeScript.ifBlank { error("Scrape script is empty") }
            val urls = validateScrapeUrls(params["urls"])
            val urlsJson = JsonArray(urls.map { JsonPrimitive(it) }).toString()

            val resultJson = executeScript(
                userScript = script,
                invocation = "scrape($urlsJson)"
            )

            boundScrapedResult(json.decodeFromString<ScrapedResult>(resultJson))
        }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun executeScript(userScript: String, invocation: String): String =
        withTimeoutOrNull(30_000) {
            quickJs(Dispatchers.IO) {
                memoryLimit = 64L * 1024 * 1024
                maxStackSize = 256L * 1024
                evaluationTimeoutMillis = 30_000
                // The previous runtime supplied console even without a log listener.
                evaluate<Unit>("globalThis.console = { log() {}, info() {}, warn() {}, error() {}, debug() {} }; void 0;")
                injectFetch(httpClient.withEgressGuard())
                evaluate<Unit>(userScript + "\n;void 0;")

                // Await async functions too, and serialize inside the interruptible engine.
                val serialized = evaluate<String?>("JSON.stringify(await $invocation)")
                    ?: error("Function returned null or undefined")
                require(serialized.length <= MAX_RESULT_JSON_CHARS) {
                    "Script result exceeds $MAX_RESULT_JSON_CHARS characters; " +
                        "return fewer or shorter results"
                }
                serialized
            }
        } ?: error("JavaScript search execution timed out after 30s")
}

/** Input and result budgets for custom-script search and scraping. */
internal const val MAX_QUERY_CHARS = 2_000
internal const val MAX_SCRAPE_URLS = 20
internal const val MAX_SCRAPE_URL_CHARS = 2_048
internal const val MAX_RESULT_ITEMS = 50
internal const val MAX_RESULT_JSON_CHARS = 1_000_000
internal const val MAX_SCRAPED_CONTENT_CHARS = 32 * 1024
internal const val MAX_SEARCH_TEXT_CHARS = 4_000

/**
 * Validate the scrape batch before it reaches the script: an array of
 * absolute http(s) URL strings, bounded in count and per-URL length.
 */
internal fun validateScrapeUrls(raw: kotlinx.serialization.json.JsonElement?): List<String> {
    val array = raw as? JsonArray
        ?: error("urls is required and must be an array of URL strings")
    require(array.isNotEmpty()) { "urls must contain at least one URL" }
    require(array.size <= MAX_SCRAPE_URLS) {
        "urls contains ${array.size} entries; at most $MAX_SCRAPE_URLS are accepted per call"
    }
    return array.map { element ->
        val url = requireNotNull((element as? JsonPrimitive)?.contentOrNull?.trim()) {
            "every entry in urls must be a URL string"
        }
        require(url.length <= MAX_SCRAPE_URL_CHARS) {
            "a URL in urls exceeds $MAX_SCRAPE_URL_CHARS characters"
        }
        require(
            url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true),
        ) { "every entry in urls must be an absolute http(s) URL" }
        url
    }
}

/** Bound a scraped result page by page, marking any truncation in the text. */
internal fun boundScrapedResult(result: ScrapedResult): ScrapedResult =
    result.copy(
        urls = result.urls.take(MAX_SCRAPE_URLS).map { page ->
            val content = if (page.content.length > MAX_SCRAPED_CONTENT_CHARS) {
                page.content.take(MAX_SCRAPED_CONTENT_CHARS) +
                    "\n[truncated ${page.content.length - MAX_SCRAPED_CONTENT_CHARS} chars]"
            } else {
                page.content
            }
            page.copy(
                url = page.url.take(MAX_SCRAPE_URL_CHARS),
                content = content,
                metadata = page.metadata?.copy(
                    title = page.metadata.title?.take(500),
                    description = page.metadata.description?.take(2_000),
                    language = page.metadata.language?.take(35),
                ),
            )
        },
    )

/** Bound a search result to the requested item count and per-field budgets. */
internal fun boundSearchResult(result: SearchResult, resultSize: Int): SearchResult =
    result.copy(
        answer = result.answer?.take(MAX_SEARCH_TEXT_CHARS),
        items = result.items.take(resultSize.coerceIn(1, MAX_RESULT_ITEMS)).map { item ->
            item.copy(
                title = item.title.take(500),
                url = item.url.take(MAX_SCRAPE_URL_CHARS),
                text = if (item.text.length > MAX_SEARCH_TEXT_CHARS) {
                    item.text.take(MAX_SEARCH_TEXT_CHARS) +
                        " [truncated ${item.text.length - MAX_SEARCH_TEXT_CHARS} chars]"
                } else {
                    item.text
                },
                highlights = item.highlights.take(10).map { it.take(1_000) },
            )
        },
        images = result.images.take(20).map { it.take(MAX_SCRAPE_URL_CHARS) },
    )
