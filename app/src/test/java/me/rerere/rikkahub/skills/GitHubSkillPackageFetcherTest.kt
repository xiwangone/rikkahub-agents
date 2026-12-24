package me.rerere.rikkahub.skills

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class GitHubSkillPackageFetcherTest {

    @Before
    fun clearCache() {
        GitHubSkillPackageFetcher.clearTreeCacheForTest()
    }

    private val treeJson = """
        {"sha":"abc","truncated":false,"tree":[
          {"path":"SKILL.md","mode":"100644","type":"blob","size":10},
          {"path":"scripts","mode":"040000","type":"tree"},
          {"path":"scripts/run.py","mode":"100644","type":"blob","size":5},
          {"path":"scripts/lib/deep.txt","mode":"100644","type":"blob","size":3},
          {"path":"assets/a b.png","mode":"100644","type":"blob","size":7}
        ]}
    """.trimIndent()

    /** Fake transport: records request URLs, answers tree and raw requests. */
    private class FakeTransport(
        val treeBody: String,
        val treeCode: Int = 200,
        val treeHeaders: Map<String, String> = mapOf("ETag" to "W/\"v1\""),
    ) : Interceptor {
        val urls = mutableListOf<String>()
        val ifNoneMatch = mutableListOf<String?>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            urls += request.url.toString()
            ifNoneMatch += request.header("If-None-Match")
            val isTree = request.url.host == "api.github.com"
            val code = if (isTree && request.header("If-None-Match") != null) {
                304
            } else if (isTree) {
                treeCode
            } else {
                200
            }
            val body = if (isTree) treeBody else "content-of-${request.url.encodedPath}"
            val builder = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("fake")
                .body(body.toResponseBody("text/plain".toMediaType()))
            if (isTree) treeHeaders.forEach { (name, value) -> builder.header(name, value) }
            return builder.build()
        }
    }

    private fun fetcher(transport: FakeTransport) = GitHubSkillPackageFetcher(
        OkHttpClient.Builder().addInterceptor(transport).build(),
    )

    @Test
    fun `folder skill listing is one api request regardless of subdirectories`() {
        val transport = FakeTransport(treeJson)
        val files = fetcher(transport).listFiles("owner/repo", "main", "skills/demo")
        assertEquals(1, transport.urls.size)
        assertTrue(transport.urls.single().contains("/git/trees/main:skills/demo?recursive=1"))
        assertEquals(
            listOf("SKILL.md", "scripts/run.py", "scripts/lib/deep.txt", "assets/a b.png"),
            files.map { it.relativePath },
        )
        assertTrue(files.last().downloadUrl.endsWith("/skills/demo/assets/a%20b.png"))
        assertTrue(files.all { it.downloadUrl.startsWith("https://raw.githubusercontent.com/") })
    }

    @Test
    fun `recheck sends etag and reuses cached listing on 304`() {
        val transport = FakeTransport(treeJson)
        val fetcher = fetcher(transport)
        fetcher.listFiles("owner/repo", "main", "skills/demo")
        val again = fetcher.listFiles("owner/repo", "main", "skills/demo")
        assertEquals(2, transport.urls.size)
        assertEquals("W/\"v1\"", transport.ifNoneMatch.last())
        assertEquals(4, again.size)
    }

    @Test
    fun `package download uses raw host only after the tree request`() {
        val transport = FakeTransport(treeJson)
        val files = fetcher(transport).fetchPackage("owner/repo", "main", "skills/demo")
        assertEquals(4, files.size)
        assertEquals(1, transport.urls.count { it.contains("api.github.com") })
        assertEquals(4, transport.urls.count { it.contains("raw.githubusercontent.com") })
    }

    @Test
    fun `rate limit answer carries reset time instead of generic failure`() {
        val transport = FakeTransport(
            treeBody = """{"message":"API rate limit exceeded"}""",
            treeCode = 403,
            treeHeaders = mapOf(
                "X-RateLimit-Remaining" to "0",
                "X-RateLimit-Reset" to "1798117756",
            ),
        )
        try {
            fetcher(transport).listFiles("owner/repo", "main", "skills/demo")
            fail("expected SkillRateLimitException")
        } catch (e: SkillRateLimitException) {
            assertEquals(1798117756L, e.resetEpochSeconds)
            assertTrue(e.message.orEmpty().contains("rate limit"))
            assertTrue(e.message.orEmpty().contains("resets at"))
        }
    }

    @Test
    fun `plain 403 without quota headers stays a generic failure`() {
        try {
            throwIfRateLimited(403, remainingHeader = "59", resetHeader = null, retryAfterHeader = null)
        } catch (e: SkillRateLimitException) {
            fail("plain 403 must not be reported as rate limit")
        }
    }

    @Test
    fun `symlink and truncated listings are refused explicitly`() {
        val symlink = """
            {"truncated":false,"tree":[
              {"path":"SKILL.md","mode":"100644","type":"blob","size":1},
              {"path":"link","mode":"120000","type":"blob","size":4}
            ]}
        """.trimIndent()
        try {
            parseGitHubTree(symlink, "owner/repo", "main", "")
            fail("expected symlink refusal")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("symbolic link"))
        }
        try {
            parseGitHubTree("""{"truncated":true,"tree":[]}""", "owner/repo", "main", "")
            fail("expected truncated refusal")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("too large"))
        }
    }
}
