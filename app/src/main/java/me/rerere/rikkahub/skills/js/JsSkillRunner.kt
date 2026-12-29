package me.rerere.rikkahub.skills.js

import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import android.content.Context
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.json.JSONObject
import java.io.File
import java.util.UUID
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.LogRedactor

private const val TAG = "JsSkillRunner"

/**
 * Phase 18 — runs a skill's JavaScript inside a hidden WebView and returns the result to
 * the LLM. Mirrors Google AI Edge Gallery's contract exactly so any skill written for
 * Gallery's format (with `window['ai_edge_gallery_get_result'](data, secret)`) works
 * verbatim in this app.
 *
 * Lifecycle: create one WebView per invocation, load the script from the skill's own
 * virtual https origin (see [skillOriginHost]),
 * wait for `onPageFinished`, evaluate the trigger script, await the result via the
 * `AiEdgeGallery.onResultReady(json)` JS-bridge callback, then destroy the WebView.
 *
 * Per-call timeout: 60s wall-clock — matches Gallery's safety net at AgentChatScreen:246.
 *
 * Thread model: WebView is touchable only on the main thread. The runner launches all
 * WebView ops on `Dispatchers.Main` and suspends the calling coroutine on a
 * CompletableDeferred until the JS bridge fires.
 *
 * Result JSON shape (matches Gallery):
 * ```
 * {
 *   "result": "string text the LLM should see",
 *   "image": { "base64": "..." },                      // optional
 *   "webview": { "iframe": true, "url": "...", "aspectRatio": 1.333 }, // optional
 *   "error": "string, if anything failed"              // optional
 * }
 * ```
 */
class JsSkillRunner(private val context: Context) {

    sealed class Result {
        data class Ok(val parsed: ParsedResult) : Result()
        data class Err(val code: String, val detail: String) : Result()
    }

    /**
     * Decoded shape of the JS skill's return value. Any combination of [text], [imageBase64],
     * and [webviewUrl] may be present — Gallery's contract permits a skill to return both an
     * image AND a text summary. The runner exposes whatever the JS produced; the caller
     * decides how to fold it into the chat surface.
     */
    data class ParsedResult(
        val text: String? = null,
        val imageBase64: String? = null,
        val webviewUrl: String? = null,
        val webviewIframe: Boolean = true,
        val webviewAspectRatio: Float = 4f / 3f,
        val error: String? = null,
    )

    /**
     * Run [scriptFile] with [data] (and optional [secret] for skills that need an API key).
     * Returns either a [Result.Ok] with parsed return values or [Result.Err] with a stable
     * code the caller can surface to the LLM.
     *
     * Caller must ensure [scriptFile] is inside the skill's directory — JsSkillRunner does
     * NOT path-validate. The `run_js` tool factory does that via SkillManager.
     */
    suspend fun runScript(
        scriptFile: File,
        skillRootDir: File? = null,
        data: String,
        secret: String = "",
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): Result {
        if (!scriptFile.exists() || !scriptFile.isFile) {
            return Result.Err("script_not_found", "no JS skill script at ${scriptFile.absolutePath}")
        }
        if (data.length > MAX_DATA_LENGTH) {
            return Result.Err("data_too_large", "data exceeds ${MAX_DATA_LENGTH / 1024}KB cap")
        }
        val bridgeOutcome = withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<String>()
            var webView: WebView? = null
            try {
                // Root the asset loader at the SKILL ROOT (not the script's immediate parent) so a
                // script in a subdirectory (e.g. scripts/index.html) can still fetch sibling
                // resources elsewhere in the skill (../assets/x, ../lib/y) — matching the skill
                // format. Falls back to the script's parent when the caller didn't supply a root.
                val rootDir = (skillRootDir ?: scriptFile.parentFile)
                    ?: return@withContext BridgeOutcome.Failed(
                        Result.Err("script_not_found", "skill script has no parent directory"),
                    )
                // Path of the script relative to the skill root → the rest of the served URL, so
                // the WebView loads the same file regardless of how deep the script sits. Guard
                // against a script that doesn't resolve under the root (falls back to its name).
                val relPath = runCatching { scriptFile.relativeTo(rootDir).invariantSeparatorsPath }
                    .getOrNull()?.takeIf { it.isNotBlank() && !it.startsWith("..") }
                    ?: scriptFile.name
                // Serve the skill directory over a virtual https origin via WebViewAssetLoader
                // instead of loading it from file://. The asset loader confines reads to THIS
                // skill's subtree, so a malicious skill can no longer fetch arbitrary app-private
                // files (databases/, datastore) the way a file:// page with universal access could.
                //
                // InternalStoragePathHandler derives the response MIME from the file name, so an
                // entry document whose name isn't *.html (e.g. "index.htm" or extensionless) is
                // served as application/octet-stream and the WebView never parses it as HTML;
                // ai_edge_gallery_get_result is then never defined and the run dies with
                // script_timeout. Wrap the handler so ONLY the top-level entry relPath has its
                // response rewritten to text/html; every other resource/subresource keeps the
                // MIME the handler inferred (so scripts, images, CSS still load correctly).
                val storageHandler = WebViewAssetLoader.InternalStoragePathHandler(context, rootDir)
                val htmlEntryHandler = WebViewAssetLoader.PathHandler { path ->
                    val response = storageHandler.handle(path) ?: return@PathHandler null
                    if (path == relPath && response.mimeType != "text/html") {
                        WebResourceResponse(
                            "text/html",
                            response.encoding,
                            response.statusCode,
                            response.reasonPhrase,
                            response.responseHeaders,
                            response.data,
                        )
                    } else {
                        response
                    }
                }
                // Per-skill virtual origin: each skill directory gets its own host so DOM
                // storage (localStorage) is isolated between skills. Skills previously all
                // shared ASSET_DOMAIN, so any skill could read or overwrite another skill's
                // stored state. Legacy WebView storage is left untouched but not migrated:
                // its keys cannot be safely assigned to a skill without risking data leakage.
                val skillHost = skillOriginHost(rootDir.name)
                val assetLoader = WebViewAssetLoader.Builder()
                    .setDomain(skillHost)
                    .addPathHandler(SKILL_PATH, htmlEntryHandler)
                    .build()
                // https://<skill-host>/skill/<relPath> — intercepted by the
                // asset loader and served from the skill root; never touches the network.
                val skillUrl = skillEntryUrl(rootDir.name, relPath)
                val wv = WebView(context.applicationContext).apply {
                    @Suppress("SetJavaScriptEnabled")
                    settings.javaScriptEnabled = true
                    // File access is OFF: the page is now served from https via the asset loader,
                    // not file://, so these flags are no longer needed and would only re-open the
                    // app-private-file exfiltration path.
                    @Suppress("DEPRECATION")
                    settings.allowFileAccess = false
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    settings.allowUniversalAccessFromFileURLs = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.domStorageEnabled = true           // localStorage for skills that store state
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    // COMPATIBILITY (not ALWAYS_ALLOW): on the virtual https origin the WebView
                    // applies standard mixed-content rules. Skills hitting genuinely cross-origin
                    // https APIs (query-wikipedia → fetch) or CDN libs (qr-code → qrcodejs) still
                    // work via normal CORS; skills that relied on universal-access to bypass CORS
                    // must use a CORS-enabled endpoint.
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    layoutParams = ViewGroup.LayoutParams(1, 1)
                }
                // Per-run nonce: the bridge object is visible to every frame in the
                // WebView, so a result is accepted only with the token that was
                // embedded in the trigger script evaluated in the main frame. A
                // subframe (including a remote one) never sees the token.
                val bridgeToken = UUID.randomUUID().toString()
                wv.addJavascriptInterface(BridgeImpl(deferred, bridgeToken), JS_INTERFACE_NAME)
                wv.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        consoleMessage?.let {
                            // JS console text is page content: redact + truncate.
                            AppLog.d(TAG, "[JS console] ${LogRedactor.maskText(it.message().take(500))} (${it.sourceId()}:${it.lineNumber()})")
                        }
                        return true
                    }
                }
                wv.webViewClient = object : WebViewClient() {
                    // 渲染进程失效后脚本不可能再回结果，立即失败而不是等满超时，
                    // 也不让整个 App 跟着退出。
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        AppLog.e(TAG, "onRenderProcessGone: didCrash=${detail.didCrash()}")
                        deferred.completeExceptionally(
                            IllegalStateException("WebView renderer gone (didCrash=${detail.didCrash()})"),
                        )
                        return true
                    }

                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest,
                    ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        // Keep the page on our virtual asset origin; anything else (redirect,
                        // window.open, anchor to external site) is refused outright.
                        val url = request?.url?.toString()
                        if (url?.startsWith("https://$skillHost$SKILL_PATH") == true) return false
                        AppLog.w(TAG, "blocked navigation to $url")
                        return true
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        // Only inject the trigger script (which carries the user's secret) on
                        // our own skill page — a redirect or JS navigation to any other origin
                        // would otherwise receive the secret via evaluateJavascript.
                        if (url != skillUrl && url?.startsWith("$skillUrl?") != true &&
                            url?.startsWith("$skillUrl#") != true
                        ) {
                            AppLog.w(TAG, "skip trigger injection, page finished at foreign url: $url")
                            return
                        }
                        AppLog.d(TAG, "page finished, evaluating trigger script: $url")
                        // The trigger waits up to 10s for the page's
                        // `ai_edge_gallery_get_result` to be defined, then invokes it and
                        // hands the result back via the JS bridge. JSONObject.quote escapes
                        // the data + secret strings safely.
                        val safeData = JSONObject.quote(data)
                        val safeSecret = JSONObject.quote(secret)
                        val safeToken = JSONObject.quote(bridgeToken)
                        val script = """
                            (async function() {
                                var report = function(payload) {
                                    var text = typeof payload === 'string' ? payload : JSON.stringify(payload);
                                    if (text.length > $MAX_RESULT_CHARS) {
                                        text = JSON.stringify({error: "result_too_large: JS skill result exceeds the size cap"});
                                    }
                                    $JS_INTERFACE_NAME.onResultReady(text, $safeToken);
                                };
                                var startTs = Date.now();
                                while (true) {
                                    if (typeof ai_edge_gallery_get_result === 'function') break;
                                    await new Promise(r => setTimeout(r, 100));
                                    if (Date.now() - startTs > 10000) {
                                        report({error: "ai_edge_gallery_get_result not defined within 10s"});
                                        return;
                                    }
                                }
                                try {
                                    var result = await ai_edge_gallery_get_result($safeData, $safeSecret);
                                    report(result);
                                } catch (e) {
                                    report({error: "JS threw: " + (e && e.message ? e.message : String(e))});
                                }
                            })();
                        """.trimIndent()
                        view?.evaluateJavascript(script, null)
                    }
                }
                webView = wv
                AppLog.d(
                    TAG,
                    "loading: $skillUrl (dataChars=${data.length}, " +
                        "secret=${if (secret.isNotEmpty()) "<set>" else "<empty>"})",
                )
                wv.loadUrl(skillUrl)

                // Suspend the calling coroutine until the bridge fires or timeout. We let the
                // 10s within-script wait above handle "page loaded but JS missing"; the outer
                // timeout is a hard wall on infinite loops or unresponsive scripts.
                val resultJson = withTimeout(timeoutMs) { deferred.await() }
                BridgeOutcome.Json(resultJson)
            } catch (_: TimeoutCancellationException) {
                AppLog.w(TAG, "JS skill execution timed out after ${timeoutMs}ms")
                BridgeOutcome.Failed(
                    Result.Err(
                        "script_timeout",
                        "JS skill execution exceeded ${timeoutMs}ms - check for infinite " +
                            "loops or unresponsive network calls",
                    ),
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.w(TAG, "JS skill execution failed", t)
                BridgeOutcome.Failed(
                    Result.Err("script_failed", "${t::class.simpleName}: ${t.message.orEmpty()}"),
                )
            } finally {
                // Drop the bridge before destroying so no late frame callback can
                // complete a later run or outlive this invocation.
                runCatching { webView?.removeJavascriptInterface(JS_INTERFACE_NAME) }
                runCatching { webView?.destroy() }
                    .onFailure { AppLog.w(TAG, "WebView.destroy failed", it) }
            }
        }
        // Parsing (and the size checks inside it) runs off the main thread: the
        // bridge payload can be megabytes and must not stall the UI.
        return when (bridgeOutcome) {
            is BridgeOutcome.Failed -> bridgeOutcome.error
            is BridgeOutcome.Json -> withContext(Dispatchers.Default) {
                Result.Ok(parseResultJson(bridgeOutcome.json))
            }
        }
    }

    private sealed class BridgeOutcome {
        data class Json(val json: String) : BridgeOutcome()
        data class Failed(val error: Result.Err) : BridgeOutcome()
    }

    private fun parseResultJson(json: String): ParsedResult {
        if (json.length > MAX_RESULT_CHARS) {
            return ParsedResult(error = "result_too_large: JS skill result exceeds the size cap")
        }
        val obj = runCatching { Json.parseToJsonElement(json).jsonObjectOrNull }.getOrNull()
            ?: return ParsedResult(
                error = "JS skill returned non-JSON (${json.length} chars): " +
                    json.take(MAX_ERROR_CHARS),
            )
        val errorRaw = obj.optString("error")
        val text = obj.optString("result")
        val imageBase64 = (obj["image"] as? JsonObject)?.optString("base64")
        val webview = obj["webview"] as? JsonObject
        val webviewUrl = webview?.optString("url")
        val webviewIframe = (webview?.get("iframe") as? JsonPrimitive)?.contentOrNull?.toBoolean() ?: true
        val aspectRatio = webview?.get("aspectRatio")?.let {
            runCatching { it.toString().toFloat() }.getOrNull()
        } ?: (4f / 3f)
        if (text != null && text.length > MAX_TEXT_CHARS) {
            return ParsedResult(error = "result_too_large: JS skill text exceeds the size cap")
        }
        if (imageBase64 != null && imageBase64.length > MAX_IMAGE_BASE64_CHARS) {
            return ParsedResult(error = "result_too_large: JS skill image exceeds the size cap")
        }
        return ParsedResult(
            text = text,
            imageBase64 = imageBase64,
            webviewUrl = webviewUrl?.take(MAX_WEBVIEW_URL_CHARS),
            webviewIframe = webviewIframe,
            webviewAspectRatio = aspectRatio,
            error = errorRaw?.take(MAX_ERROR_CHARS),
        )
    }

    /**
     * JS bridge object. The page calls `AiEdgeGallery.onResultReady(json)` to deliver the
     * skill result. We complete the deferred from the Android-bound thread (NOT main) since
     * @JavascriptInterface methods run on a binder thread; CompletableDeferred is safe.
     */
    private class BridgeImpl(
        private val target: CompletableDeferred<String>,
        private val token: String,
    ) {
        @JavascriptInterface
        fun onResultReady(json: String, presentedToken: String) {
            if (presentedToken != token) {
                AppLog.w(TAG, "JS bridge callback with wrong token ignored (${json.length} chars)")
                return
            }
            AppLog.d(TAG, "JS bridge fired: ${json.length} chars")
            if (json.length > MAX_RESULT_CHARS) {
                target.complete(
                    "{\"error\":\"result_too_large: JS skill result exceeds the size cap\"}",
                )
                return
            }
            target.complete(json)
        }
    }

    companion object {
        private const val JS_INTERFACE_NAME = "AiEdgeGallery"
        // WebViewAssetLoader's default reserved domain; never resolves on the real network.
        private const val ASSET_DOMAIN = "appassets.androidplatform.net"
        private const val SKILL_PATH = "/skill/"
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val MAX_TIMEOUT_MS = 5 * 60_000L
        const val MAX_DATA_LENGTH = 64 * 1024  // 64KB cap on the data payload

        // Output caps, symmetric with the input cap: the whole bridge payload, the
        // text field, and the Base64 image (10 MiB decoded) are each bounded, and
        // error detail is truncated instead of echoing unbounded page content.
        const val MAX_RESULT_CHARS = 16 * 1024 * 1024
        const val MAX_TEXT_CHARS = 256 * 1024
        const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        const val MAX_IMAGE_BASE64_CHARS = 14 * 1024 * 1024
        const val MAX_ERROR_CHARS = 2000
        const val MAX_WEBVIEW_URL_CHARS = 8192

        /**
         * Per-skill virtual origin host: `<slug>-<8 hex>.appassets.androidplatform.net`.
         * Deterministic per skill-directory name so a skill keeps its DOM storage across runs;
         * the hash keeps hosts distinct when two names sanitize to the same slug; the slug
         * keeps URLs readable in logs. Label stays within DNS limits (24 + 1 + 8 chars).
         */
        internal fun skillOriginHost(skillDirName: String): String {
            val slug = skillDirName.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(24)
                .trimEnd('-')
                .ifEmpty { "skill" }
            val hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest(skillDirName.toByteArray(Charsets.UTF_8))
                .take(4)
                .joinToString("") { "%02x".format(it) }
            return "$slug-$hash.$ASSET_DOMAIN"
        }

        /**
         * Entry URL actually handed to `WebView.loadUrl` for a skill: the per-skill
         * [skillOriginHost] (never the shared [ASSET_DOMAIN]) plus the skill path and the
         * script's path relative to the skill root.
         */
        internal fun skillEntryUrl(skillDirName: String, relPath: String): String =
            "https://${skillOriginHost(skillDirName)}$SKILL_PATH$relPath"
    }
}

/** Outcome of decoding a JS skill image into the result cache. */
sealed class SkillImageResult {
    data class Ok(val file: File) : SkillImageResult()
    data class Failed(val detail: String) : SkillImageResult()
}

private const val MAX_CACHED_RESULT_FILES = 50
private const val MAX_CACHED_RESULT_BYTES = 50L * 1024 * 1024

/**
 * Persist the decoded image to app cache, returning the file the chat renderer can
 * show. Decoded size is capped before and after Base64 decoding, failures are
 * explicit, and the cache directory is pruned to a bounded file count and total
 * size so repeated runs cannot grow it without limit.
 */
fun decodeBase64ImageToCacheFile(context: Context, base64: String): SkillImageResult {
    val cleanBase64 = base64.substringAfter(",")  // strip data:image/...;base64, prefix if any
    if (cleanBase64.length > JsSkillRunner.MAX_IMAGE_BASE64_CHARS) {
        return SkillImageResult.Failed("image exceeds the size cap")
    }
    val bytes = try {
        android.util.Base64.decode(cleanBase64, android.util.Base64.DEFAULT)
    } catch (e: IllegalArgumentException) {
        return SkillImageResult.Failed("image is not valid Base64: ${e.message}")
    }
    if (bytes.size > JsSkillRunner.MAX_IMAGE_BYTES) {
        return SkillImageResult.Failed("decoded image exceeds the size cap")
    }
    return try {
        val outDir = File(context.cacheDir, "skill_results").also { it.mkdirs() }
        val out = File(outDir, "${UUID.randomUUID()}.png")
        out.writeBytes(bytes)
        pruneSkillResultCache(outDir, keep = out)
        SkillImageResult.Ok(out)
    } catch (e: java.io.IOException) {
        SkillImageResult.Failed("could not write image to cache: ${e.message}")
    }
}

/** Delete oldest cached result images beyond the count / total-size bounds. */
internal fun pruneSkillResultCache(dir: File, keep: File? = null) {
    val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }
        ?: return
    var totalBytes = files.sumOf { it.length() }
    var remaining = files.size
    for (file in files) {
        if (remaining <= MAX_CACHED_RESULT_FILES && totalBytes <= MAX_CACHED_RESULT_BYTES) break
        if (keep != null && file.absolutePath == keep.absolutePath) continue
        val length = file.length()
        if (file.delete()) {
            totalBytes -= length
            remaining--
        }
    }
}
