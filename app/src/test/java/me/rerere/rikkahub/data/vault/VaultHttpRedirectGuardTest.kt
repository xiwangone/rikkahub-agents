package me.rerere.rikkahub.data.vault

import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * vault_http_exec 的重定向守门：凭证头（尤其 header_name ≠ Authorization 时）不得跟随跨源重定向。
 * 用 JDK 自带 HttpServer 起两个 127.0.0.1 不同端口当「两个源」，不引入新测试依赖。
 */
class VaultHttpRedirectGuardTest {

    private lateinit var origin: HttpServer
    private lateinit var other: HttpServer
    private var originPort = 0
    private var otherPort = 0
    private val otherHits = AtomicInteger(0)
    private val tenantBHits = AtomicInteger(0)
    private val leakedHeader = AtomicReference<String?>(null)
    private val executor = Executors.newCachedThreadPool()

    @Before
    fun setUp() {
        other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        otherPort = other.address.port
        other.createContext("/steal") { ex ->
            otherHits.incrementAndGet()
            leakedHeader.set(ex.requestHeaders.getFirst("X-Api-Key"))
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        other.executor = executor
        other.start()

        origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        originPort = origin.address.port
        // /cross → 另一个源（不同端口即不同 origin）；/a → 同源 /b；/b 回显是否收到凭证头
        origin.createContext("/cross") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:$otherPort/steal")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        origin.createContext("/a") { ex ->
            ex.responseHeaders.add("Location", "http://127.0.0.1:$originPort/b")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        origin.createContext("/b") { ex ->
            val got = ex.requestHeaders.getFirst("X-Api-Key")
            val body = "header=$got".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        // /tenant-a/start → 同源 /tenant-b/receive（越出绑定路径）；
        // /tenant-a/ok → /tenant-a/b（绑定路径内）
        origin.createContext("/tenant-a/start") { ex ->
            ex.responseHeaders.add("Location", "/tenant-b/receive")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        origin.createContext("/tenant-a/ok") { ex ->
            ex.responseHeaders.add("Location", "/tenant-a/b")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        origin.createContext("/tenant-a/b") { ex ->
            val got = ex.requestHeaders.getFirst("X-Api-Key")
            val body = "header=$got".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        origin.createContext("/tenant-b/receive") { ex ->
            tenantBHits.incrementAndGet()
            leakedHeader.set(ex.requestHeaders.getFirst("X-Api-Key"))
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        origin.executor = executor
        origin.start()
    }

    @After
    fun tearDown() {
        origin.stop(0)
        other.stop(0)
        executor.shutdownNow()
    }

    private fun client(guarded: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
        // 与 runVaultHttpExec 一致：关掉自动跟随，由守门拦截器逐跳判断后手动跟随
        if (guarded) {
            builder.followRedirects(false).followSslRedirects(false)
            builder.addInterceptor(SameOriginRedirectGuard("http://127.0.0.1:$originPort/a".toHttpUrl()))
        }
        return builder.build()
    }

    private fun get(path: String, guarded: Boolean) =
        client(guarded).newCall(
            Request.Builder()
                .url("http://127.0.0.1:$originPort$path")
                .header("X-Api-Key", "top-secret")
                .build(),
        ).execute()

    @Test
    fun crossOriginRedirectIsBlockedAndCredentialNeverReachesTarget() {
        get("/cross", guarded = true).use { resp ->
            assertEquals(403, resp.code)
            val body = resp.body.string()
            assertTrue(body, body.contains("different origin"))
            assertTrue(body, body.contains("was blocked"))
            assertTrue(body, body.contains(":$otherPort/steal"))
        }
        assertEquals("second origin must never be contacted", 0, otherHits.get())
        assertNull(leakedHeader.get())
    }

    @Test
    fun sameOriginRedirectIsFollowedWithHeader() {
        get("/a", guarded = true).use { resp ->
            assertEquals(200, resp.code)
            assertEquals("header=top-secret", resp.body.string())
        }
        assertEquals(0, otherHits.get())
    }

    private fun getBound(path: String) =
        OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .addInterceptor(
                SameOriginRedirectGuard("http://127.0.0.1:$originPort$path".toHttpUrl()) { target ->
                    vaultRedirectTargetAllowed(
                        "http://127.0.0.1:$originPort/tenant-a", null, target,
                    )
                },
            )
            .build()
            .newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$originPort$path")
                    .header("X-Api-Key", "top-secret")
                    .build(),
            ).execute()

    @Test
    fun sameOriginRedirectOutsideBoundPathIsBlocked() {
        getBound("/tenant-a/start").use { resp ->
            assertEquals(403, resp.code)
            val body = resp.body.string()
            assertTrue(body, body.contains("outside the credential bound path"))
            assertTrue(body, body.contains("/tenant-b/receive"))
        }
        assertEquals("bound-outside path must never be contacted", 0, tenantBHits.get())
        assertNull(leakedHeader.get())
    }

    @Test
    fun sameOriginRedirectInsideBoundPathIsFollowed() {
        getBound("/tenant-a/ok").use { resp ->
            assertEquals(200, resp.code)
            assertEquals("header=top-secret", resp.body.string())
        }
        assertEquals(0, tenantBHits.get())
    }

    @Test
    fun redirectTargetAllowedChecksEndpointAndApiBase() {
        val inside = "https://api.example.com/tenant-a/x".toHttpUrl()
        val outside = "https://api.example.com/tenant-b/x".toHttpUrl()
        assertTrue(vaultRedirectTargetAllowed("https://api.example.com/tenant-a", null, inside))
        assertFalse(vaultRedirectTargetAllowed("https://api.example.com/tenant-a", null, outside))
        // api_base_url 约束同样逐跳生效；两者都未绑定时不额外限制。
        assertFalse(vaultRedirectTargetAllowed(null, "https://api.example.com/tenant-a", outside))
        assertTrue(vaultRedirectTargetAllowed(null, null, outside))
        assertTrue(vaultRedirectTargetAllowed("", " ", outside))
    }

    @Test
    fun withoutGuardOkHttpForwardsCustomCredentialHeaderAcrossOrigins() {
        // 对照组，同时是 OkHttp 行为的护栏：OkHttp 跨源重定向只剥 Authorization，
        // 自定义头名的凭证会原样跟到另一源 —— 守门存在的原因。若某次 OkHttp 升级后此用例失败，
        // 说明上游改了行为，SameOriginRedirectGuard 的 KDoc 需要同步更新（守门本身可保留）。
        get("/cross", guarded = false).use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals(1, otherHits.get())
        assertEquals("top-secret", leakedHeader.get())
    }
}
