package me.rerere.rikkahub.data.sync.webdav

import android.util.Xml
import io.ktor.client.HttpClient
import io.ktor.client.request.basicAuth
import io.ktor.client.request.headers
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.util.cio.readChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.readBytesCapped
import me.rerere.rikkahub.data.sync.readSanitizedErrorBody
import me.rerere.rikkahub.data.sync.writeBackupDownloadToFile
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "WebDavClient"

class WebDavClient(
    private val config: WebDavConfig,
    private val httpClient: HttpClient,
) {
    private fun WebDavConfig.buildUrl(vararg segments: String): String {
        // 没写协议的地址默认补 https；显式 http:// 且配了凭据时拒绝发请求：
        // Basic 凭据是 base64 可逆编码，明文发出等于泄露密码。回环地址除外
        // （本机服务不经过网络，不存在嗅探面）。
        val rawBase = url.trimEnd('/')
        val base = when {
            rawBase.isBlank() -> rawBase
            rawBase.startsWith("http://") || rawBase.startsWith("https://") -> rawBase
            else -> "https://$rawBase"
        }
        if (base.startsWith("http://") && (username.isNotBlank() || password.isNotBlank())) {
            val authority = base.removePrefix("http://").substringBefore('/').substringAfterLast('@')
            val bareHost = if (authority.startsWith("[")) {
                authority.substringBefore(']').removePrefix("[")
            } else {
                authority.substringBefore(':')
            }
            if (bareHost != "localhost" && bareHost != "127.0.0.1" && bareHost != "::1") {
                AppLog.e(
                    TAG,
                    "Refusing to send WebDAV credentials over plain http; " +
                        "use https:// or a loopback address ($bareHost)",
                )
                throw WebDavException(
                    "Refusing to send WebDAV credentials over plain http; use https:// or a loopback address",
                    WebDavException.STATUS_PLAIN_HTTP_CREDENTIALS_REFUSED,
                    "",
                )
            }
        }
        val pathSegments = listOfNotNull(
            path.takeIf { it.isNotBlank() }?.trim('/'),
            *segments.map { it.trim('/') }.toTypedArray()
        ).filter { it.isNotEmpty() }

        return if (pathSegments.isEmpty()) {
            base
        } else {
            "$base/${pathSegments.joinToString("/")}"
        }
    }
    suspend fun put(
        path: String,
        data: ByteArray,
        contentType: String = "application/octet-stream",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "PUT: $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Put
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
                headers {
                    append("Content-Type", contentType)
                    append("Content-Length", data.size.toString())
                }
                setBody(data)
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "put failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to put: ${response.status}", response.status.value, errorBody)
            }

            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "put success: $path")
            }
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun put(
        path: String,
        file: File,
        contentType: String = "application/octet-stream",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "PUT (stream file): $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Put
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
                headers {
                    append("Content-Type", contentType)
                    append("Content-Length", file.length().toString())
                }
                // Stream file content to avoid loading the whole backup zip into heap.
                setBody(file.readChannel())
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "put(file) failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to put file: ${response.status}", response.status.value, errorBody)
            }

            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "put(file) success: $path (${file.length()} bytes)")
            }
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun get(path: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "GET: $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Get
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "get failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to get: ${response.status}", response.status.value, errorBody)
            }

            val channel = response.bodyAsChannel()
            readBytesCapped(channel.toInputStream(), MAX_WEBDAV_GET_BYTES, "WebDAV response")
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun getStream(path: String): Result<InputStream> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "GET (stream): $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Get
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "getStream failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to get stream: ${response.status}", response.status.value, errorBody)
            }

            response.bodyAsChannel().toInputStream()
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun downloadToFile(path: String, targetFile: File): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "GET (download to file): $url")
            }

            httpClient.prepareRequest(url) {
                method = HttpMethod.Get
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    val errorBody = response.readSanitizedErrorBody()
                    AppLog.e(TAG, "downloadToFile failed: ${response.status} - $errorBody")
                    throw WebDavException("Failed to download: ${response.status}", response.status.value, errorBody)
                }

                // 下载总量有界：声明长度先验、实际读取再验，超限删半成品。
                writeBackupDownloadToFile(
                    input = response.bodyAsChannel().toInputStream(),
                    targetFile = targetFile,
                    declaredContentLength = response.headers["Content-Length"]?.toLongOrNull(),
                )
                if (Logging.isDebugLoggingEnabled()) {
                    AppLog.d(TAG, "downloadToFile success: downloaded ${targetFile.length()} bytes")
                }
            }
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun delete(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "DELETE: $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Delete
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }

            if (!response.status.isSuccess()) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "delete failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to delete: ${response.status}", response.status.value, errorBody)
            }

            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "delete success: $path")
            }
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun head(path: String): Result<WebDavResourceInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "HEAD: $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Head
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }

            if (!response.status.isSuccess()) {
                throw WebDavException("Resource not found: ${response.status}", response.status.value, "")
            }

            WebDavResourceInfo(
                href = path,
                displayName = path.substringAfterLast("/"),
                contentLength = response.headers["Content-Length"]?.toLongOrNull() ?: 0,
                contentType = response.headers["Content-Type"] ?: "application/octet-stream",
                lastModified = parseLastModified(response.headers["Last-Modified"]),
                isCollection = false,
            )
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun mkcol(path: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "MKCOL: $url")
            }

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod("MKCOL")
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }

            // 201 Created or 405 Method Not Allowed (already exists) are acceptable
            if (!response.status.isSuccess() && response.status != HttpStatusCode.MethodNotAllowed) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "mkcol failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to create collection: ${response.status}", response.status.value, errorBody)
            }

            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "mkcol success: $path")
            }
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun propfind(
        path: String = "",
        depth: Int = 1,
    ): Result<List<WebDavResourceInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "PROPFIND: $url, depth: $depth")
            }

            val propfindBody = """<?xml version="1.0" encoding="UTF-8"?>
                |<D:propfind xmlns:D="DAV:">
                |  <D:prop>
                |    <D:displayname/>
                |    <D:getcontentlength/>
                |    <D:getcontenttype/>
                |    <D:getlastmodified/>
                |    <D:resourcetype/>
                |  </D:prop>
                |</D:propfind>
            """.trimMargin()

            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod("PROPFIND")
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
                headers {
                    append("Content-Type", "application/xml; charset=utf-8")
                    append("Depth", depth.toString())
                }
                setBody(propfindBody)
            }

            if (!response.status.isSuccess() && response.status.value != 207) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "propfind failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to propfind: ${response.status}", response.status.value, errorBody)
            }

            val xmlBytes = readBytesCapped(
                response.bodyAsChannel().toInputStream(),
                MAX_WEBDAV_LIST_BYTES,
                "WebDAV listing",
            )
            parsePropfindResponse(String(xmlBytes, Charsets.UTF_8), url)
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun exists(path: String): Boolean {
        return head(path).isSuccess
    }

    suspend fun ensureCollectionExists(path: String = ""): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val targetUrl = config.buildUrl(path)
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "Ensuring collection exists: $targetUrl")
            }

            // Try propfind first to check if it exists
            val propfindResult = propfind(path, depth = 0)
            if (propfindResult.isSuccess) {
                if (Logging.isDebugLoggingEnabled()) {
                    AppLog.d(TAG, "Collection already exists: $targetUrl")
                }
                return@runCatching
            }

            // Create collection if not exists
            mkcol(path).getOrThrow()
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun list(path: String = ""): Result<List<WebDavResourceInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val collectionUrl = config.buildUrl(path)
            // 按规范化资源路径识别集合自身，不假设它排在第一条：
            // 服务端排序不同时，固定丢弃第一条会吞掉真实备份。
            propfind(path, depth = 1).getOrThrow()
                .filterNot { isWebDavCollectionSelf(collectionUrl, it.href) }
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * 按列表返回的 href 下载：展示名只用于界面，资源标识以 href 为准。
     * href 必须与集合同源且落在集合路径内，否则拒绝（不把凭据发往别处）。
     */
    suspend fun downloadToFileByHref(href: String, targetFile: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = resolveWebDavHref(config.buildUrl(""), href)
                    ?: throw WebDavException("Unsafe WebDAV resource href", -2, "")
                httpClient.prepareRequest(url) {
                    method = HttpMethod.Get
                    basicAuth(
                        config.username,
                        me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                    )
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        val errorBody = response.readSanitizedErrorBody()
                        AppLog.e(TAG, "downloadToFileByHref failed: ${response.status} - $errorBody")
                        throw WebDavException("Failed to download: ${response.status}", response.status.value, errorBody)
                    }
                    writeBackupDownloadToFile(
                        input = response.bodyAsChannel().toInputStream(),
                        targetFile = targetFile,
                        declaredContentLength = response.headers["Content-Length"]?.toLongOrNull(),
                    )
                }
                Unit
            }.onFailure { if (it is CancellationException) throw it }
        }

    /** 按 href 删除，边界校验同 [downloadToFileByHref]。 */
    suspend fun deleteByHref(href: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = resolveWebDavHref(config.buildUrl(""), href)
                ?: throw WebDavException("Unsafe WebDAV resource href", -2, "")
            val response: HttpResponse = httpClient.request(url) {
                method = HttpMethod.Delete
                basicAuth(
                    config.username,
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveValue(config.password),
                )
            }
            if (!response.status.isSuccess()) {
                val errorBody = response.readSanitizedErrorBody()
                AppLog.e(TAG, "deleteByHref failed: ${response.status} - $errorBody")
                throw WebDavException("Failed to delete: ${response.status}", response.status.value, errorBody)
            }
            Unit
        }.onFailure { if (it is CancellationException) throw it }
    }

    private fun parsePropfindResponse(xml: String, baseUrl: String): List<WebDavResourceInfo> {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))

        val resources = mutableListOf<WebDavResourceInfo>()
        var currentHref: String? = null
        var currentDisplayName: String? = null
        var currentContentLength: Long = 0
        var currentContentType: String? = null
        var currentLastModified: Instant? = null
        var currentIsCollection = false
        var currentTag: String? = null
        var inResponse = false

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name.substringAfter(":")
                    when (currentTag) {
                        "response" -> {
                            inResponse = true
                            currentHref = null
                            currentDisplayName = null
                            currentContentLength = 0
                            currentContentType = null
                            currentLastModified = null
                            currentIsCollection = false
                        }
                        "collection" -> {
                            currentIsCollection = true
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    val text = parser.text?.trim() ?: ""
                    if (text.isNotEmpty() && inResponse) {
                        when (currentTag) {
                            "href" -> currentHref = text
                            "displayname" -> currentDisplayName = text
                            "getcontentlength" -> currentContentLength = text.toLongOrNull() ?: 0
                            "getcontenttype" -> currentContentType = text
                            "getlastmodified" -> currentLastModified = parseLastModified(text)
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tagName = parser.name.substringAfter(":")
                    if (tagName == "response" && currentHref != null) {
                        val displayName = sanitizeWebDavDisplayName(
                            currentDisplayName
                                ?: currentHref.trimEnd('/').substringAfterLast("/"),
                        )

                        check(resources.size < MAX_WEBDAV_LIST_RESOURCES) {
                            "WebDAV listing contains too many resources"
                        }
                        resources.add(
                            WebDavResourceInfo(
                                href = currentHref,
                                displayName = displayName,
                                contentLength = currentContentLength,
                                contentType = currentContentType ?: "application/octet-stream",
                                lastModified = currentLastModified,
                                isCollection = currentIsCollection,
                            )
                        )
                        inResponse = false
                    }
                    currentTag = null
                }
            }
            parser.next()
        }

        return resources
    }

    private fun parseLastModified(dateString: String?): Instant? {
        if (dateString.isNullOrBlank()) return null

        return try {
            // RFC 1123 format: "Tue, 15 Nov 1994 08:12:31 GMT"
            ZonedDateTime.parse(dateString, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        } catch (_: DateTimeParseException) {
            try {
                // RFC 850 format: "Tuesday, 15-Nov-94 08:12:31 GMT"
                ZonedDateTime.parse(dateString, DateTimeFormatter.ofPattern("EEEE, dd-MMM-yy HH:mm:ss zzz")).toInstant()
            } catch (_: DateTimeParseException) {
                try {
                    // ISO 8601
                    Instant.parse(dateString)
                } catch (_: DateTimeParseException) {
                    AppLog.w(TAG, "Failed to parse date: $dateString")
                    null
                }
            }
        }
    }
}

private const val MAX_WEBDAV_GET_BYTES = 64L * 1024 * 1024
private const val MAX_WEBDAV_LIST_BYTES = 8L * 1024 * 1024
private const val MAX_WEBDAV_LIST_RESOURCES = 10_000

/**
 * 把列表 href 解析为可请求 URL：必须与集合同源（scheme/host/端口），且
 * 规范化路径落在集合路径之内。href 可为绝对 URL、绝对路径或相对路径。
 * 不满足时返回 null，调用方拒绝请求。
 */
internal fun resolveWebDavHref(collectionUrl: String, href: String): String? {
    val collection = runCatching { java.net.URI(collectionUrl) }.getOrNull() ?: return null
    val collectionPath = (collection.path ?: "").trimEnd('/')
    val base = runCatching { java.net.URI(collectionUrl.trimEnd('/') + "/") }.getOrNull() ?: return null
    val resolved = runCatching { base.resolve(href.trim()) }.getOrNull()?.normalize() ?: return null
    if (!resolved.scheme.equals(collection.scheme, ignoreCase = true)) return null
    if (!resolved.host.equals(collection.host, ignoreCase = true)) return null
    fun effectivePort(uri: java.net.URI): Int =
        if (uri.port >= 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
    if (effectivePort(resolved) != effectivePort(collection)) return null
    val resolvedPath = (resolved.path ?: "").trimEnd('/')
    if (resolvedPath != collectionPath && !resolvedPath.startsWith("$collectionPath/")) return null
    if (resolvedPath == collectionPath) return null
    return resolved.toString()
}

/** href 是否指向集合自身（路径相等，忽略尾斜杠与编码差异）。 */
internal fun isWebDavCollectionSelf(collectionUrl: String, href: String): Boolean {
    val collection = runCatching { java.net.URI(collectionUrl) }.getOrNull() ?: return false
    val collectionPath = (collection.path ?: "").trimEnd('/')
    val base = runCatching { java.net.URI(collectionUrl.trimEnd('/') + "/") }.getOrNull() ?: return false
    val resolved = runCatching { base.resolve(href.trim()) }.getOrNull()?.normalize() ?: return false
    if (!resolved.host.equals(collection.host, ignoreCase = true)) return false
    return (resolved.path ?: "").trimEnd('/') == collectionPath
}

/**
 * Reduce a server-supplied PROPFIND <displayname> (or href fallback) to a bare filename:
 * strip any path separators and reject "." / "..". Callers that build a local file path out
 * of [WebDavResourceInfo.displayName] (WebDavSync) rely on this to never contain a traversal
 * segment. Top-level so it's testable without constructing a [WebDavClient] (which needs a
 * live [io.ktor.client.HttpClient]).
 */
internal fun sanitizeWebDavDisplayName(raw: String): String {
    val baseName = raw.substringAfterLast('/').substringAfterLast('\\')
    return if (baseName.isBlank() || baseName == "." || baseName == "..") "" else baseName
}

data class WebDavResourceInfo(
    val href: String,
    val displayName: String,
    val contentLength: Long,
    val contentType: String,
    val lastModified: Instant?,
    val isCollection: Boolean,
)

class WebDavException(
    message: String,
    val statusCode: Int,
    val responseBody: String,
) : Exception(message) {
    /** True when the client refused to send credentials over plain http before any request. */
    val isPlainHttpCredentialsRefusal: Boolean
        get() = statusCode == STATUS_PLAIN_HTTP_CREDENTIALS_REFUSED

    companion object {
        /** No HTTP request was made: credentials over plain http were refused. */
        const val STATUS_PLAIN_HTTP_CREDENTIALS_REFUSED = -1
    }
}
