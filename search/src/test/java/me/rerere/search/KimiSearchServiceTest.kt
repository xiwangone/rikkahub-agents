package me.rerere.search

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline fixture: all calls are intercepted locally; no Kimi credential or API is used. */
class KimiSearchServiceTest {
    private fun params(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `plain query only sends text_query and clamped limit`() {
        val body = KimiSearchService.buildSearchRequestBody(
            params = buildJsonObject { put("query", "kimi k2") },
            resultSize = 50,
        )

        assertEquals("kimi k2", body["text_query"]!!.jsonPrimitive.content)
        assertEquals(20, body["limit"]!!.jsonPrimitive.int)
        assertFalse(body.containsKey("sites"))
        assertFalse(body.containsKey("time_window"))
    }

    @Test
    fun `sites and dates map to api fields`() {
        val body = KimiSearchService.buildSearchRequestBody(
            params = buildJsonObject {
                put("query", "release")
                put("sites", buildJsonArray {
                    add(" moonshot.cn ")
                    add("")
                    add("kimi.com")
                })
                put("start_date", "2026-01")
                put("end_date", " ")
            },
            resultSize = 5,
        )

        assertEquals(
            listOf("moonshot.cn", "kimi.com"),
            body["sites"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val timeWindow = body["time_window"]!!.jsonObject
        assertEquals("2026-01", timeWindow["start"]!!.jsonPrimitive.content)
        assertFalse(timeWindow.containsKey("end"))
    }

    @Test
    fun `search response maps snippet, date and chunks`() {
        val response = SearchService.json.decodeFromString<KimiSearchService.KimiSearchResponse>(
            """
            {
              "search_results": [
                {
                  "authority": "S", "date": "2026-06-01", "icon": "", "mime": "text/html",
                  "site_name": "Kimi", "snippet": "summary", "title": "API",
                  "url": "https://platform.kimi.com/docs/api/overview",
                  "chunks": [{"text": "low", "score": 0.1}, {"text": "high", "score": 1.2}]
                },
                {
                  "authority": "", "date": "", "icon": "", "mime": "", "site_name": "",
                  "snippet": "", "title": "No snippet", "url": "https://example.com",
                  "chunks": [{"text": "a", "score": 0.5}, {"text": "b", "score": 0.9}]
                }
              ]
            }
            """.trimIndent()
        )

        val items = KimiSearchService.mapSearchResult(response).items
        assertEquals("summary", items[0].text)
        assertEquals("2026-06-01", items[0].publishedDate)
        assertEquals(listOf("high", "low"), items[0].highlights)

        assertEquals("b", items[1].text)
        assertEquals(listOf("a"), items[1].highlights)
        assertNull(items[1].publishedDate)
    }

    @Test
    fun `endpoint falls back to default base url and trims slash`() {
        assertEquals(
            "https://api.moonshot.cn/v1/tools/search_pro",
            KimiSearchService.endpoint(SearchServiceOptions.KimiOptions(baseUrl = ""), "tools/search_pro"),
        )
        assertEquals(
            "https://api.moonshot.ai/v1/tools/fetch",
            KimiSearchService.endpoint(
                SearchServiceOptions.KimiOptions(baseUrl = "https://api.moonshot.ai/v1/"),
                "tools/fetch"
            ),
        )
    }

    @Test fun searchRequestHitsSearchProWithBearerKeyAndParsesResult() = runBlocking {
        val previous = SearchService.httpClient
        try {
            SearchService.httpClient = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("https://api.moonshot.cn/v1/tools/search_pro", request.url.toString())
                assertEquals("Bearer test-key", request.header("Authorization"))
                assertTrue(request.body!!.contentType().toString().contains("application/json"))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"search_results":[{"title":"T","url":"https://example.test","snippet":"S","date":"2026-06-01","chunks":[{"text":"h","score":1.0}]}]}""".toResponseBody()).build()
            }.build()
            val result = KimiSearchService.search(params("""{"query":"hello"}"""), SearchCommonOptions(3), SearchServiceOptions.KimiOptions(apiKey = "test-key")).getOrThrow()
            assertEquals("T", result.items.single().title)
            assertEquals("S", result.items.single().text)
            assertEquals("2026-06-01", result.items.single().publishedDate)
            assertEquals(listOf("h"), result.items.single().highlights)
        } finally { SearchService.httpClient = previous }
    }

    @Test fun fetchRequestParsesMarkdownAndTitle() = runBlocking {
        val previous = SearchService.httpClient
        try {
            SearchService.httpClient = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("https://api.moonshot.cn/v1/tools/fetch", request.url.toString())
                assertEquals("Bearer fetch-key", request.header("Authorization"))
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"url":"https://example.test","markdown":"body text","title":"Page"}""".toResponseBody()).build()
            }.build()
            val result = KimiSearchService.scrape(params("""{"url":"https://example.test"}"""), SearchCommonOptions(), SearchServiceOptions.KimiOptions(apiKey = "fetch-key")).getOrThrow()
            assertEquals("body text", result.urls.single().content)
            assertEquals("Page", result.urls.single().metadata!!.title)
        } finally { SearchService.httpClient = previous }
    }

    @Test fun non2xxDoesNotExposeProviderBodyOrConfiguredKey() = runBlocking {
        val previous = SearchService.httpClient
        try {
            SearchService.httpClient = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .body("secret test-key must-not-leak".toResponseBody()).build()
            }.build()
            val result = KimiSearchService.search(params("""{"query":"hello"}"""), SearchCommonOptions(), SearchServiceOptions.KimiOptions(apiKey = "test-key"))
            assertTrue(result.isFailure)
            val error = result.exceptionOrNull()!!.message.orEmpty()
            assertTrue(error.contains("401")); assertFalse(error.contains("test-key")); assertFalse(error.contains("must-not-leak"))
        } finally { SearchService.httpClient = previous }
    }

    @Test fun structuredErrorMessageIsSurfaced() = runBlocking {
        val previous = SearchService.httpClient
        try {
            SearchService.httpClient = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .body("""{"error":{"message":"invalid api key"}}""".toResponseBody()).build()
            }.build()
            val result = KimiSearchService.search(params("""{"query":"hello"}"""), SearchCommonOptions(), SearchServiceOptions.KimiOptions(apiKey = "test-key"))
            assertTrue(result.isFailure)
            val error = result.exceptionOrNull()!!.message.orEmpty()
            assertTrue(error.contains("401")); assertTrue(error.contains("invalid api key"))
        } finally { SearchService.httpClient = previous }
    }

    @Test fun kimiOptionsRegistersInServiceLookup() {
        val created = SearchServiceOptions.create("kimi")
        assertTrue(created is SearchServiceOptions.KimiOptions)
        assertEquals(KimiSearchService.DEFAULT_BASE_URL, (created as SearchServiceOptions.KimiOptions).baseUrl)
        assertEquals("Kimi", SearchServiceOptions.TYPES["kimi"])
        assertEquals(KimiSearchService, SearchService.getService(SearchServiceOptions.KimiOptions()))
    }
}
