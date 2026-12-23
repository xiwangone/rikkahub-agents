package me.rerere.rikkahub.skills

import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.LoggedOkHttpClients
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.withEgressGuard

/**
 * Phase 16 — narrow interface seam over SkillManager so JVM tests can supply a
 * tmp-dir-backed fake without needing an Android Context.
 */
interface SkillSaver {
    fun saveSkill(name: String, content: String): SkillMetadata?

    /** True when a skill with this name is already installed. */
    fun skillExists(name: String): Boolean = false

    /**
     * Snapshot the currently installed copy so an overwrite stays recoverable.
     * Returns false when the snapshot could not be written; the overwrite must
     * then not proceed.
     */
    fun backupExisting(name: String): Boolean = true

    /**
     * Record where an installed skill came from. False means the record could not
     * be persisted and must be reported, not silently dropped.
     */
    fun recordOrigin(name: String, meta: SkillOriginMeta): Boolean = true
}

/**
 * Phase 16 — install a skill from a URL.
 *
 * Accepts three input shapes:
 *  - **Native** — RikkaHub-format markdown with YAML frontmatter (`name:`, `description:`,
 *    optional `allowed-tools:`). Stored as-is.
 *  - **openclaw** — markdown skill with `## When to use` / `## Steps` / `## Tools used`
 *    sections. We synthesise a frontmatter block (`name:` from the first H1, `description:`
 *    from the paragraph beneath the first heading) and run the body through the
 *    tool-name transcoder.
 *  - **Hermes** — JSON-shaped skill packs from the Hermes ecosystem. Detected by a leading
 *    `{"hermes_skill":` or `{"name": "...", "schema_version":` envelope. Body is
 *    transformed: title → name, prompt + steps → markdown body, tool aliases mapped.
 *
 * URL guard: only http(s), no loopback, no `localhost`, no `0.0.0.0`, no IPv4-mapped IPv6.
 * Mirrors the McpUrlGuard pattern from Phase 10. Headless context is irrelevant here
 * (this is always a user-driven action).
 *
 * Source URL is persisted as `source-url:` in the saved skill's frontmatter so the user
 * can audit where each skill came from in Settings.
 */
class SkillUrlImporter(
    private val skillManager: SkillSaver,
    private val httpClient: OkHttpClient = defaultClient(),
    private val allowProxyResolution: () -> Boolean = { false },
    private val allowBenchmarkingLiteral: () -> Boolean = { false },
) {

    /** Convenience constructor for production wiring — bridges the SkillManager. */
    constructor(skillManager: SkillManager) : this(skillManager.asSaver())

    sealed class Result {
        data class Ok(
            val metadata: SkillMetadata,
            val format: SkillFormat,
            /** Non-fatal problem the caller must still surface (never silent). */
            val warning: String? = null,
        ) : Result()
        data class Err(val code: String, val detail: String) : Result()
    }

    enum class SkillFormat { NATIVE, OPENCLAW, HERMES }

    /**
     * @param expectedName when set (catalog installs), the downloaded body must
     *   declare exactly this name; a body declaring another name is refused before
     *   anything is written, so remote content cannot choose which installed
     *   skill it replaces.
     * @param allowOverwrite the caller has confirmed replacing an installed skill
     *   of the same name; without it an existing name is an explicit error.
     * @param allowPrivateHost the caller has explicitly confirmed this exact host
     *   may be a private / LAN address (self-hosted skill source). Redirects to
     *   any other private host stay blocked.
     */
    suspend fun importFromUrl(
        url: String,
        overrideName: String? = null,
        expectedName: String? = null,
        allowOverwrite: Boolean = false,
        allowPrivateHost: Boolean = false,
    ): Result {
        val urlCheck = checkUrl(url, allowPrivateHost)
        if (urlCheck != null) return Result.Err(urlCheck.first, urlCheck.second)

        val raw = try {
            fetch(url, allowPrivateHost)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: BodyTooLargeException) {
            return Result.Err("body_too_large", e.message ?: "skill body exceeds the size cap")
        } catch (t: Throwable) {
            return Result.Err("fetch_failed", t.message ?: "network error")
        }
        return importFromText(
            raw,
            sourceLabel = url,
            overrideName = overrideName,
            expectedName = expectedName,
            allowOverwrite = allowOverwrite,
        )
    }

    /**
     * Install a skill from raw text the LLM already has in hand. Same format-detect +
     * transcode + persist pipeline as [importFromUrl] but skips the HTTP fetch entirely.
     *
     * **This is what makes private / authenticated skill sources work.** When the user has
     * a server hosting their skills behind auth (HTTP basic, bearer tokens, session cookies,
     * SSH-only access, or any custom scheme), they can compose existing tools to fetch the
     * content first and pass the body to this method:
     *
     *  - `ssh_exec_saved("myserver", "cat ~/skills/morning.md")` → pipe stdout into here
     *  - `termux_run_command("curl -H 'Authorization: Bearer ...' https://api/me/skill")`
     *  - any MCP tool returning a markdown body
     *  - the user pastes the content directly via clipboard / chat
     *
     * [sourceLabel] is whatever identifying string the LLM has — a URL it pretty-printed,
     * an SSH host label, "clipboard", etc. It's persisted as `source-url:` in the saved
     * skill's frontmatter for audit. Pass null and the importer uses "imported".
     */
    fun importFromText(
        rawBody: String,
        sourceLabel: String? = null,
        overrideName: String? = null,
        expectedName: String? = null,
        allowOverwrite: Boolean = false,
    ): Result {
        val raw = rawBody
        if (raw.isBlank()) return Result.Err("empty_body", "skill body is empty")
        // Reject HTML pages early. clawhub.ai and similar landing pages return a full
        // HTML document instead of the raw SKILL.md, and our openclaw fallback parser
        // happily extracted the first non-blank line of <!doctype html>… as the skill
        // name — silently registering a broken skill the LLM then couldn't use_skill on.
        // A real skill body never starts with HTML, so sniff the first non-blank line.
        if (looksLikeHtmlDocument(raw)) {
            return Result.Err(
                "html_response",
                "URL returned HTML, not a skill file. Use the raw SKILL.md URL (e.g. raw.githubusercontent.com path), not the web page URL."
            )
        }
        if (raw.length > MAX_BODY_BYTES) return Result.Err("body_too_large",
            "skill body exceeds ${MAX_BODY_BYTES / 1024}KB cap (got ${raw.length / 1024}KB)")

        val sourceForFrontmatter = sourceLabel?.takeIf { it.isNotBlank() } ?: "imported"
        val format = detectFormat(raw)
        val nativeMd = transcodeToNative(raw, format, sourceForFrontmatter, overrideName)
            ?: return Result.Err(
                "transcode_failed",
                if (format == SkillFormat.HERMES) {
                    "could not parse Hermes skill JSON"
                } else {
                    "could not parse openclaw skill body"
                },
            )

        // Pull name / description out of the (now-canonical) frontmatter for the saved-skill record.
        val frontmatter = SkillFrontmatterParser.parse(nativeMd)
        val declaredName = frontmatter["name"]?.trim()
        val name = (overrideName?.takeIf { it.isNotBlank() } ?: declaredName)?.trim()
            ?: return Result.Err("missing_name", "imported skill has no 'name'")
        // The full metadata contract is checked before anything is written: a body
        // without a description would replace the old directory and only then fail
        // to list, destroying the previous skill for an unusable import.
        importedSkillError(name, frontmatter, expectedName)?.let { return it }
        val exists = skillManager.skillExists(name)
        if (exists && !allowOverwrite) {
            return Result.Err(
                "skill_exists",
                "skill '$name' is already installed; confirm overwriting it explicitly",
            )
        }
        val withSourceUrl = ensureSourceUrl(nativeMd, sourceForFrontmatter)
        // If the user overrode the name, rewrite the frontmatter's `name:` line too — otherwise
        // the saved skill's parsed metadata (which is what the LLM and Settings page see) keeps
        // the source-declared name and the override only changes the directory.
        val finalBody = if (overrideName != null && overrideName.isNotBlank())
            rewriteFrontmatterName(withSourceUrl, name) else withSourceUrl

        if (exists && !skillManager.backupExisting(name)) {
            return Result.Err(
                "backup_failed",
                "could not snapshot the installed '$name' before overwriting; nothing installed",
            )
        }
        val metadata = skillManager.saveSkill(name, finalBody)
            ?: return Result.Err("save_failed", "could not write skill files")
        // Remote installs record their origin app-side so update checks have an
        // address; non-URL labels are classified by the caller (local file,
        // assistant-created, ...), which knows the real origin.
        val warning = recordRemoteOriginWarning(name, sourceForFrontmatter)
        return Result.Ok(metadata, format, warning)
    }

    private fun looksLikeHtmlDocument(raw: String): Boolean {
        val sniff = raw.trimStart().take(256).lowercase()
        return sniff.startsWith("<!doctype") || sniff.startsWith("<html") ||
            sniff.startsWith("<head") || sniff.startsWith("<body") ||
            sniff.startsWith("<?xml")
    }

    private fun transcodeToNative(
        raw: String,
        format: SkillFormat,
        sourceUrl: String,
        overrideName: String?,
    ): String? = when (format) {
        SkillFormat.NATIVE -> raw
        SkillFormat.OPENCLAW ->
            transcodeFromOpenclaw(raw, sourceUrl = sourceUrl, override = overrideName)
        SkillFormat.HERMES ->
            transcodeFromHermes(raw, sourceUrl = sourceUrl, override = overrideName)
    }

    /** Metadata contract error for an imported skill, or null when it may be written. */
    private fun importedSkillError(
        name: String,
        frontmatter: me.rerere.rikkahub.data.files.SkillFrontmatter,
        expectedName: String?,
    ): Result.Err? = when {
        !isValidSkillName(name) -> Result.Err(
            "invalid_name",
            "skill name must be 1..40 chars, [a-z0-9-_] (got '$name')",
        )
        frontmatter["description"].isNullOrBlank() ->
            Result.Err("missing_description", "imported skill has no 'description'")
        expectedName != null && !name.equals(expectedName, ignoreCase = true) -> Result.Err(
            "name_mismatch",
            "downloaded skill declares name '$name', expected '$expectedName'; nothing installed",
        )
        else -> null
    }

    /**
     * Remote installs record their origin app-side so update checks have an
     * address; non-URL labels are classified by the caller (local file,
     * assistant-created, ...), which knows the real origin. Returns a warning
     * when the origin record could not be saved.
     */
    private fun recordRemoteOriginWarning(name: String, source: String): String? {
        if (!source.startsWith("http://") && !source.startsWith("https://")) return null
        val recorded = skillManager.recordOrigin(
            name,
            remoteOriginFor(source, lastEditor = "import"),
        )
        return if (recorded) {
            null
        } else {
            "skill installed but its origin record could not be saved; " +
                "update checks will not see this source"
        }
    }

    private fun readBodyLimited(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_BODY_BYTES) {
                throw BodyTooLargeException(
                    "skill body exceeds ${MAX_BODY_BYTES / 1024}KB cap",
                )
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** Replace the `name: <whatever>` line inside the YAML frontmatter, preserving the rest. */
    private fun rewriteFrontmatterName(body: String, newName: String): String {
        if (!body.startsWith("---")) return body
        // Accept both CRLF (\r\n---) and LF (\n---) end-fence so Windows-exported
        // skill files are handled correctly.
        val end = body.indexOf("\r\n---", startIndex = 3).takeIf { it >= 0 }
            ?: body.indexOf("\n---", startIndex = 3).takeIf { it >= 0 }
            ?: return body
        val frontmatter = body.substring(0, end)
        val rest = body.substring(end)
        val rewritten = frontmatter.lines().joinToString("\n") { line ->
            if (line.trimEnd('\r').startsWith("name:")) "name: $newName" else line
        }
        return rewritten + rest
    }

    private class BodyTooLargeException(message: String) : IOException(message)

    private fun fetch(url: String, allowPrivateHost: Boolean): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "rikkahub-agent/skill-importer")
            .header("Accept", "text/markdown, text/plain, application/json, */*")
            .build()
        // The guarded client checks the resolved address on every hop, so a public
        // URL cannot redirect or rebind onto a private target. An explicitly
        // confirmed private host is exempted by exact host name only.
        val host = runCatching { URI(url).host }.getOrNull()
        val client = httpClient.withEgressGuard(
            allowedPrivateHosts = if (allowPrivateHost && host != null) setOf(host) else emptySet(),
            allowProxyResolution = allowProxyResolution(),
            allowBenchmarkingLiteral = allowBenchmarkingLiteral(),
        )
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw RuntimeException("HTTP ${resp.code}")
            }
            // Stream with a hard byte cap: the size check must happen while reading,
            // not after the whole response is already in memory.
            return resp.body.byteStream().use { input -> readBodyLimited(input) }
        }
    }

    private fun detectFormat(raw: String): SkillFormat {
        val trimmed = raw.trimStart()
        // Hermes — JSON envelope.
        if (trimmed.startsWith("{")) {
            return SkillFormat.HERMES
        }
        // Native — markdown with YAML frontmatter that declares `name:`.
        if (trimmed.startsWith("---")) {
            val frontmatter = SkillFrontmatterParser.parse(trimmed)
            if (frontmatter["name"]?.isNotBlank() == true) return SkillFormat.NATIVE
        }
        // openclaw — only when the body actually carries an openclaw section marker. We used
        // to default *all* unrecognized markdown to OPENCLAW, which ran the tool-name
        // transcoder over it and silently mutated native skills that simply lacked
        // frontmatter. Require a positive signal before transcoding.
        if (OpenclawMarker.containsMatchIn(trimmed)) return SkillFormat.OPENCLAW
        // Unclassifiable markdown — store verbatim as NATIVE. If it has no parseable
        // `name:` the import surfaces an honest `missing_name` error instead of inventing
        // one from prose and rewriting the body.
        return SkillFormat.NATIVE
    }

    // openclaw section markers: the `## When to use` / `## Steps` / `## Tools used` headings
    // that distinguish an openclaw skill from arbitrary markdown.
    private val OpenclawMarker =
        Regex("""(?im)^#{1,6}\s+(when to use|steps|tools used)\b""")

    /**
     * Quote a free-text value for the YAML frontmatter we generate. A plain scalar containing
     * ": " (or another YAML indicator) makes the whole block unparseable — which surfaced as a
     * bogus "missing_name" on import even though the skill was fine.
     */
    private fun yamlQuote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

    private fun transcodeFromOpenclaw(raw: String, sourceUrl: String, override: String?): String? {
        // Pull the first H1 as name (if missing, fall back to first non-blank line).
        val h1Match = Regex("""^#\s+(.+)$""", RegexOption.MULTILINE).find(raw)
        val derivedName = override?.takeIf { it.isNotBlank() }
            ?: h1Match?.groupValues?.get(1)?.trim()
            ?: raw.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: return null

        // Description = first paragraph after H1, capped at 240 chars.
        val descCandidate = h1Match?.range?.let { range ->
            val tail = raw.substring(range.last + 1).trimStart('\r', '\n')
            tail.lineSequence()
                .takeWhile { it.isNotBlank() }
                .joinToString(" ")
                .trim()
                .take(240)
        } ?: "Imported from openclaw."

        val sanitisedName = slugify(derivedName)
        val transcodedBody = ToolNameTranscoder.transcode(raw)
        val frontmatterBlock = buildString {
            appendLine("---")
            appendLine("name: $sanitisedName")
            appendLine("description: ${yamlQuote(descCandidate)}")
            appendLine("source-format: openclaw")
            appendLine("source-url: ${yamlQuote(sourceUrl)}")
            appendLine("---")
        }
        return frontmatterBlock + "\n" + transcodedBody
    }

    private fun transcodeFromHermes(raw: String, sourceUrl: String, override: String?): String? {
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw)
                as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return null
        // Hermes envelope can be top-level or wrapped in {"hermes_skill": {...}}.
        val skill = (obj["hermes_skill"] as? kotlinx.serialization.json.JsonObject) ?: obj
        fun str(key: String) =
            skill[key]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
        val name = override?.takeIf { it.isNotBlank() } ?: str("name") ?: str("title") ?: return null
        val description = str("description") ?: str("summary") ?: "Imported from Hermes."
        val prompt = str("prompt") ?: str("system_prompt") ?: ""
        val steps = (skill["steps"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { it as? kotlinx.serialization.json.JsonPrimitive }
            ?.mapNotNull { it.contentOrNull }
            .orEmpty()

        val sanitisedName = slugify(name)
        val body = buildString {
            appendLine("---")
            appendLine("name: $sanitisedName")
            appendLine("description: ${yamlQuote(description)}")
            appendLine("source-format: hermes")
            appendLine("source-url: ${yamlQuote(sourceUrl)}")
            appendLine("---")
            appendLine()
            appendLine("# $name")
            appendLine()
            if (prompt.isNotBlank()) {
                appendLine("## Operating prompt")
                appendLine()
                appendLine(prompt)
                appendLine()
            }
            if (steps.isNotEmpty()) {
                appendLine("## Steps")
                appendLine()
                for ((i, s) in steps.withIndex()) {
                    appendLine("${i + 1}. $s")
                }
                appendLine()
            }
            appendLine("## Source")
            appendLine()
            appendLine("Imported from Hermes skill at $sourceUrl. Tool names were not transcoded — Hermes references its own tool surface, which doesn't always map 1:1 to RikkaHub Agents'. Edit any tool references manually if the skill misbehaves.")
        }
        return ToolNameTranscoder.transcode(body)
    }

    private fun ensureSourceUrl(nativeMd: String, sourceUrl: String): String {
        val frontmatter = SkillFrontmatterParser.parse(nativeMd)
        if (frontmatter["source-url"]?.isNotBlank() == true) return nativeMd
        // Splice into the existing frontmatter block. The parser ensures it starts with `---`.
        if (!nativeMd.startsWith("---")) return nativeMd  // shouldn't happen — early-return
        // Accept both CRLF (\r\n---) and LF (\n---) end-fence so Windows-exported
        // skill files are handled correctly.
        val end = nativeMd.indexOf("\r\n---", startIndex = 3).takeIf { it >= 0 }
            ?: nativeMd.indexOf("\n---", startIndex = 3).takeIf { it >= 0 }
            ?: return nativeMd
        return nativeMd.substring(0, end) + "\nsource-url: ${yamlQuote(sourceUrl)}" + nativeMd.substring(end)
    }

    /** Public for testability. */
    fun checkUrl(url: String, allowPrivateHost: Boolean = false): Pair<String, String>? {
        if (url.isBlank()) return "invalid_url" to "URL is empty"
        val uri = runCatching { URI(url) }.getOrNull() ?: return "invalid_url" to "URL did not parse"
        val scheme = uri.scheme?.lowercase() ?: return "invalid_url" to "missing scheme"
        if (scheme != "http" && scheme != "https") {
            return "unsupported_url_scheme" to "only http(s) URLs are accepted, got '$scheme'"
        }
        val host = uri.host ?: return "invalid_url" to "missing host"
        if (!allowPrivateHost) {
            if (isLoopback(host)) {
                return "loopback_host_rejected" to
                    "loopback hosts are not allowed for skill imports without explicit confirmation"
            }
            if (hostIsBlockedLiteral(host, allowBenchmarkingLiteral())) {
                return "private_host_rejected" to
                    "private / non-routable hosts are not allowed for skill imports " +
                    "without explicit confirmation"
            }
        }
        return null
    }

    /** Public for testability. */
    fun isLoopback(host: String): Boolean {
        val h = host.lowercase().trimEnd('.')
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h.startsWith("[") && h.endsWith("]")) {
            return isLoopback(h.removePrefix("[").removeSuffix("]"))
        }
        // Only literals are judged here; a hostname is checked against its resolved
        // addresses at connect time by the guarded client, so a resolution failure
        // here can never wave a private target through.
        val isLiteral = h.contains(':') || h.all { it.isDigit() || it == '.' }
        if (!isLiteral) return false
        return runCatching {
            val a = InetAddress.getByName(h)
            a.isLoopbackAddress || a.isAnyLocalAddress
        }.getOrDefault(true)
    }

    private fun isValidSkillName(name: String): Boolean =
        name.length in 1..40 && name.matches(Regex("""^[a-z0-9_-]+$"""))

    /** Lowercase, alphanumerics + hyphens only, hyphenated where source had spaces. */
    private fun slugify(input: String): String {
        val cleaned = input.trim().lowercase()
            .replace(Regex("""[^a-z0-9]+"""), "-")
            .trim('-')
        return if (cleaned.isBlank()) "imported-skill" else cleaned.take(40)
    }

    companion object {
        const val MAX_BODY_BYTES = 256 * 1024  // 256 KB

        fun defaultClient(): OkHttpClient = LoggedOkHttpClients.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
            .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
    }
}

/** Adapter from the existing SkillManager to the narrow [SkillSaver] interface. */
fun SkillManager.asSaver(): SkillSaver = object : SkillSaver {
    override fun saveSkill(name: String, content: String): SkillMetadata? =
        this@asSaver.saveSkill(name, content)

    override fun skillExists(name: String): Boolean =
        this@asSaver.listSkills().any { it.name.equals(name, ignoreCase = true) }

    override fun backupExisting(name: String): Boolean =
        SkillSourceStore(this@asSaver).backupCurrentForOverwrite(name)

    override fun recordOrigin(name: String, meta: SkillOriginMeta): Boolean =
        SkillSourceStore(this@asSaver).recordInstall(name, meta)
}

/**
 * Phase 16 — best-effort tool-name remapper.
 *
 * openclaw uses some tool names that have RikkaHub Agents equivalents but different spellings;
 * Hermes uses an entirely different set. We map those source names to the RikkaHub Agents
 * equivalent — but ONLY where the name appears as a code token, never in free prose.
 *
 * Why: the source names are ordinary English words (Read, Write, Edit, Task, Bash, Grep,
 * screenshot, …). A global word-bounded replace over the whole body corrupted natural
 * language — "Then Read the config" became "Then read_file the config". Skill bodies that
 * genuinely reference a tool do so as a code token: inside a fenced block (```…```), an
 * inline code span (`…`), or an explicit tool-list / allowed-tools line. We rewrite only
 * those regions and leave prose untouched.
 *
 * The mapping keys are case-sensitive and the match inside a code region is still
 * word-bounded, so `bash`-the-word in a sentence is never rewritten even if it slipped into
 * a code span by mistake — only the exact documented tool names map.
 *
 * This is "best effort" — the user is expected to edit the skill markdown post-import if
 * the transcoder missed something.
 */
object ToolNameTranscoder {
    private val Mappings: List<Pair<String, String>> = listOf(
        // openclaw → RikkaHub Agents. Keys are case-sensitive; the lowercase common-English
        // duplicates (bash/shell/ssh/notify/send_message-in-prose) were dropped because
        // they collide with ordinary words.
        "Bash" to "termux_run_command",
        "Read" to "read_file",
        "Write" to "write_text_file",
        "Edit" to "write_text_file",
        "Glob" to "find_files",
        "Grep" to "find_files",
        "ListDir" to "list_files",
        "list_dir" to "list_files",
        "Task" to "subagent_dispatch",
        "TodoWrite" to "telegram_send_message",
        "WebFetch" to "ssh_exec",          // closest analogue if user has an SSH proxy
        "Notify" to "post_notification",
        // Hermes-style → RikkaHub Agents. These are snake_case identifiers that don't occur as
        // English words, so they're safe within code regions.
        "send_message" to "telegram_send_message",
        "open_app" to "launch_app",
        "screenshot" to "take_screenshot",
        "vibrate_phone" to "vibrate",
    )

    // Fenced code block (```…```) or inline code span (`…`). Fenced is matched first (and
    // greedily across newlines) so a multi-line block isn't shredded into stray backticks.
    private val CodeRegion = Regex("""```[\s\S]*?```|`[^`\n]+`""")

    /**
     * Rewrite tool names ONLY inside code regions of [body]; prose between regions is
     * returned verbatim. Each matched region has its inner tokens mapped, word-bounded.
     */
    fun transcode(body: String): String =
        CodeRegion.replace(body) { match -> mapTokens(match.value) }

    private fun mapTokens(region: String): String {
        var out = region
        for ((from, to) in Mappings) {
            out = out.replace(Regex("""\b${Regex.escape(from)}\b"""), to)
        }
        return out
    }
}

