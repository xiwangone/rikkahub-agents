package me.rerere.locallm

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * A download source for HuggingFace-shaped model URLs. The path part of a model URL
 * (`/<repo>/resolve/<rev>/<file>`) is identical across sources; only the host (and an
 * optional path prefix) differs, so switching source is a host replacement, never a
 * rewrite of the repo or file identity.
 *
 * Built-in sources ship in code and cannot be deleted. Custom sources are user-added
 * (name + base URL) and persisted by [LocalRuntimePreferences]. A mirror can serve
 * anything it wants, so integrity does not come from trusting the source: catalog
 * downloads verify size and sha256 after the fact, and manual installs surface the
 * downloaded file's sha256 for the user to check.
 */
@Serializable
data class ModelMirrorSource(
    val id: String,
    val name: String,
    /** Normalised `https://host[:port][/prefix]` with no trailing slash. */
    val baseUrl: String,
    val builtIn: Boolean = false,
)

object ModelMirrors {

    const val OFFICIAL_HOST = "huggingface.co"
    const val HF_MIRROR_HOST = "hf-mirror.com"
    const val OFFICIAL_ID = "official"
    const val HF_MIRROR_ID = "hf-mirror"

    val OFFICIAL = ModelMirrorSource(
        id = OFFICIAL_ID,
        name = "HuggingFace",
        baseUrl = "https://$OFFICIAL_HOST",
        builtIn = true,
    )

    val HF_MIRROR = ModelMirrorSource(
        id = HF_MIRROR_ID,
        name = "hf-mirror.com",
        baseUrl = "https://$HF_MIRROR_HOST",
        builtIn = true,
    )

    val BUILT_INS: List<ModelMirrorSource> = listOf(OFFICIAL, HF_MIRROR)

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Normalises user input into a source base URL, or null when it cannot be one.
     * Accepts a bare host (`mirror.example.com`), a host with port, or a full https
     * URL with an optional path prefix. Plain http is refused: model files are
     * multi-gigabyte executables-in-effect, and the size/sha256 checks only cover
     * catalog entries, so the transport itself must not be downgradable.
     */
    fun normalizeBaseUrl(input: String): String? {
        val trimmed = input.trim().trimEnd('/')
        if (trimmed.isBlank() || trimmed.endsWith(":")) return null
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        if (uri.scheme != "https") return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        // URI parses any numeric port; only the TCP range can ever connect.
        if (uri.port != -1 && uri.port !in 1..65535) return null
        // Punycode labels hide the real glyphs from the user reviewing the source;
        // a mirror that needs one can be added by its plain host instead.
        if (host.split('.').any { it.startsWith("xn--") }) return null
        // Loopback / link-local can never be a download mirror worth trusting with
        // multi-gigabyte files; LAN self-hosted mirrors stay allowed.
        if (isLoopbackOrLinkLocal(host)) return null
        val port = if (uri.port > 0) ":${uri.port}" else ""
        // rawPath keeps percent-encoding intact: the decoded path would embed a
        // literal space for %20 and make the stored base unparseable later.
        val prefix = uri.rawPath.orEmpty().trimEnd('/')
        val bareHost = host.trim('[', ']')
        val hostPart = if (bareHost.contains(':')) "[$bareHost]" else bareHost
        return "https://$hostPart$port$prefix"
    }

    private fun isLoopbackOrLinkLocal(host: String): Boolean {
        val h = host.trim('[', ']').substringBefore('%').lowercase()
        if (h == "localhost" || h.endsWith(".localhost")) return true
        val parts = h.split('.').map { it.toIntOrNull() }
        if (parts.size == 4 && parts.all { it != null && it in 0..255 }) {
            return isBlockedIpv4(parts[0] ?: 0, parts[1] ?: 0, parts[2] ?: 0, parts[3] ?: 0)
        }
        // Only parse numeric IPv6 literals via InetAddress so domain names never trigger DNS.
        if (h.contains(':') && h.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) {
            val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return true
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) return true
            if (addr is Inet4Address) {
                val b = addr.address
                return isBlockedIpv4(b[0].toInt() and 0xff, b[1].toInt() and 0xff, b[2].toInt() and 0xff, b[3].toInt() and 0xff)
            }
            if (addr is Inet6Address) {
                val b = addr.address
                // IPv4-compatible (::a.b.c.d) or IPv4-mapped (::ffff:a.b.c.d)
                val prefixZero = (0..9).all { b[it].toInt() == 0 }
                val isCompat = prefixZero && b[10].toInt() == 0 && b[11].toInt() == 0
                val isMapped = prefixZero && (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff
                if (isCompat || isMapped) {
                    return isBlockedIpv4(b[12].toInt() and 0xff, b[13].toInt() and 0xff, b[14].toInt() and 0xff, b[15].toInt() and 0xff)
                }
            }
        }
        return false
    }

    private fun isBlockedIpv4(a: Int, b: Int, c: Int, d: Int): Boolean =
        a == 127 || (a == 169 && b == 254) || (a == 0 && b == 0 && c == 0 && d == 0)

    /** Hosts whose `/resolve/` URLs may be rerouted onto the selected source: the
     *  official host and the built-in mirror. A custom source's own host joins the
     *  set only through [applySource]'s caller passing that source - an arbitrary
     *  third-party host that merely contains `/resolve/` in its path is the user's
     *  explicit choice and must never be silently rerouted or leaked to a mirror. */
    fun isHuggingFaceShaped(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        if (host.equals(OFFICIAL_HOST, ignoreCase = true)) return true
        return host.equals(HF_MIRROR_HOST, ignoreCase = true) &&
            uri.rawPath.orEmpty().contains("/resolve/")
    }

    /**
     * Rewrites [url] onto [source] when it is HuggingFace-shaped; returns it unchanged
     * otherwise (a manually pasted non-HF URL is the user's explicit choice and must
     * not be silently rerouted). Query and fragment are preserved.
     */
    fun applySource(url: String, source: ModelMirrorSource): String {
        if (!isHuggingFaceShaped(url)) return url
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val base = runCatching { URI(source.baseUrl) }.getOrNull() ?: return url
        val prefix = base.rawPath.orEmpty().trimEnd('/')
        if (uri.host.equals(base.host, ignoreCase = true) && uri.port == base.port) {
            // Already on the target host: only the path prefix may still be missing.
            val path = uri.rawPath.orEmpty()
            if (prefix.isEmpty() || path == prefix || path.startsWith("$prefix/")) return url
            val rebuilt = StringBuilder()
            rebuilt.append("https://").append(base.host)
            if (base.port > 0) rebuilt.append(':').append(base.port)
            rebuilt.append(prefix).append(path)
            uri.rawQuery?.let { rebuilt.append('?').append(it) }
            uri.rawFragment?.let { rebuilt.append('#').append(it) }
            return rebuilt.toString()
        }
        val rebuilt = StringBuilder()
        rebuilt.append("https://").append(base.host)
        if (base.port > 0) rebuilt.append(':').append(base.port)
        rebuilt.append(prefix).append(uri.rawPath.orEmpty())
        uri.rawQuery?.let { rebuilt.append('?').append(it) }
        uri.rawFragment?.let { rebuilt.append('#').append(it) }
        return rebuilt.toString()
    }

    /** The official-source form of [url], used as the one-shot fallback when the
     *  selected mirror fails. Null when [url] is not HuggingFace-shaped or already
     *  points at the official host. */
    fun officialForm(url: String): String? {
        if (!isHuggingFaceShaped(url)) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.host.equals(OFFICIAL_HOST, ignoreCase = true)) return null
        return applySource(url, OFFICIAL)
    }

    fun encodeCustom(sources: List<ModelMirrorSource>): String =
        json.encodeToString(ListSerializer(ModelMirrorSource.serializer()), sources)

    /** Decodes the persisted custom list. Corrupt or legacy payloads yield an empty
     *  list rather than crashing settings; built-ins are never read from storage. */
    fun decodeCustom(raw: String?): List<ModelMirrorSource> {
        if (raw.isNullOrBlank()) return emptyList()
        val decoded = runCatching {
            json.decodeFromString(ListSerializer(ModelMirrorSource.serializer()), raw)
        }.getOrDefault(emptyList())
        return decoded
            .filter { !it.builtIn && it.id.isNotBlank() && normalizeBaseUrl(it.baseUrl) != null }
            .distinctBy { it.id }
    }

    /** All selectable sources: built-ins first, then customs in insertion order. */
    fun all(custom: List<ModelMirrorSource>): List<ModelMirrorSource> = BUILT_INS + custom

    /** Resolves the persisted selection; a deleted or unknown id falls back to the
     *  official source instead of stranding downloads on a missing mirror. */
    fun resolveSelected(custom: List<ModelMirrorSource>, selectedId: String?): ModelMirrorSource =
        all(custom).firstOrNull { it.id == selectedId } ?: OFFICIAL

    /** Adds a custom source, or returns null when the name/base is invalid or the
     *  base duplicates an existing source. The id is derived from the host so
     *  re-adding the same mirror is a no-op rather than a duplicate row. */
    fun addCustom(
        custom: List<ModelMirrorSource>,
        name: String,
        baseInput: String,
    ): List<ModelMirrorSource>? {
        val trimmedName = name.trim()
        if (trimmedName.isBlank()) return null
        val base = normalizeBaseUrl(baseInput) ?: return null
        if (all(custom).any { it.baseUrl.equals(base, ignoreCase = true) }) return null
        val host = runCatching { URI(base).host }.getOrNull() ?: return null
        // Host alone collides for same-host sources on different ports/prefixes
        // (and for a-b vs a.b hosts); a short hash of the full base keeps ids
        // stable across re-adds while telling those sources apart.
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(base.lowercase().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            .take(8)
        val id = "custom-" + host.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-') + "-" + digest
        if (all(custom).any { it.id == id }) return null
        return custom + ModelMirrorSource(id = id, name = trimmedName, baseUrl = base)
    }

    /** Removes a custom source by id. Built-ins are not in [custom], so they can
     *  never be removed through this path. */
    fun removeCustom(custom: List<ModelMirrorSource>, id: String): List<ModelMirrorSource> =
        custom.filter { it.id != id }
}

/** GPU offload preference for the llama.cpp runtime. */
enum class LocalGpuMode {
    /** GPU when the device is Adreno-class, CPU otherwise. */
    AUTO,

    /** Never offload. */
    CPU,

    /** Always attempt GPU offload; failure falls back to CPU with a visible notice. */
    GPU,
    ;

    companion object {
        /** Unknown or legacy persisted values read back as [AUTO] instead of crashing. */
        fun fromStored(raw: String?): LocalGpuMode =
            entries.firstOrNull { it.name == raw } ?: AUTO
    }
}

object LocalGpuDecision {

    /** Layers to offload for "all of them": llama.cpp clamps anything past the model's
     *  layer count, so a large constant means full offload without knowing the model. */
    const val ALL_LAYERS = 999

    /**
     * Whether this device is Adreno-class, from the SoC identity strings. The OpenCL
     * backend is tuned and verified for Adreno; other GPUs keep the CPU path by
     * default. Qualcomm SoC manufacturer is the primary signal, the hardware/board
     * strings are the fallback for devices that report an empty manufacturer.
     */
    fun isAdrenoClass(
        socManufacturer: String?,
        socModel: String?,
        hardware: String?,
        board: String? = null,
    ): Boolean {
        val manufacturer = socManufacturer.orEmpty().trim()
        if (manufacturer.equals("Qualcomm", ignoreCase = true) ||
            manufacturer.equals("QTI", ignoreCase = true)
        ) {
            return true
        }
        val model = socModel.orEmpty().trim().lowercase()
        if (Regex("^(sm|sdm|qcm|qcs)\\d").containsMatchIn(model) ||
            model.contains("snapdragon")
        ) {
            return true
        }
        // Pre-API-31 devices report no SoC strings; HARDWARE/BOARD carry the
        // platform codename instead (kona, lahaina, ...). Exact-token match so a
        // codename substring inside an unrelated string cannot claim Adreno.
        val tokens = (hardware.orEmpty() + " " + board.orEmpty())
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }
            .toSet()
        if ("qcom" in tokens || "adreno" in tokens) return true
        if (tokens.any { Regex("^(sm|sdm|qcm|qcs)\\d").containsMatchIn(it) }) return true
        return tokens.any { it in QUALCOMM_PLATFORMS }
    }

    private val QUALCOMM_PLATFORMS = setOf(
        "kona", "lahaina", "lito", "bengal", "holi", "taro", "kalama", "pineapple",
        "sun", "msmnile", "atoll", "trinket", "waipio", "cape", "crow", "ravelin",
        "parrot", "ukee", "blair", "volcano", "pitti", "yupik", "diwali",
    )

    /** n_gpu_layers for [mode] on this device. Pure so the default policy is unit-testable. */
    fun gpuLayers(mode: LocalGpuMode, isAdreno: Boolean): Int = when (mode) {
        LocalGpuMode.CPU -> 0
        LocalGpuMode.GPU -> ALL_LAYERS
        LocalGpuMode.AUTO -> if (isAdreno) ALL_LAYERS else 0
    }
}
