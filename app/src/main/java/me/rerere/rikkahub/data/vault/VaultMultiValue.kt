package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Unified multi-value fields for every credential type.
 *
 * Storage stays in the existing encrypted value column (no schema change).
 * A credential without extra fields keeps its plain stored form byte for
 * byte, so old data and old references keep working. With extra fields the
 * stored form is a versioned envelope carrying the main value plus an
 * ordered field list; each field is independently named and usable on its
 * own (`$$NAME.field`), the main value stays reachable as `$$NAME`.
 *
 * Field order is the editor order (1, 2, 3, ...). It is presentation and
 * export order only; lookup is always by field name, never by position.
 * Field names, expiry dates and biometric flags are mirrored into metadata
 * summaries (names/dates only) so listing never needs to decrypt.
 */
object VaultMultiValue {
    const val VALUE_PREFIX = "vault-multivalue:v1:"
    const val MAX_FIELDS = 32
    const val MAX_FIELD_VALUE_LENGTH = 16_384
    private val FIELD_NAME = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")

    data class Field(
        val name: String,
        val value: String,
        /** Expiry epoch ms; reminder only, never triggers rotation. */
        val expiresAtMs: Long? = null,
        /** Viewing/using this field requires biometric verification. */
        val biometric: Boolean = false,
    )

    data class Parsed(val main: String, val fields: List<Field>) {
        fun field(name: String): Field? = fields.firstOrNull { it.name == name }
        val fieldNames: List<String> get() = fields.map { it.name }
    }

    /**
     * Encode main + fields. No fields and no [forceEnvelope] returns [main]
     * unchanged (plain legacy form). [forceEnvelope] records an explicit
     * "fields were edited and are now empty" state so a later main-value
     * update does not resurrect deleted fields.
     */
    fun encode(main: String, fields: List<Field>, forceEnvelope: Boolean = false): String {
        validate(fields)
        if (fields.isEmpty() && !forceEnvelope) return main
        return VALUE_PREFIX + buildJsonObject {
            put("main", main)
            put(
                "fields",
                buildJsonArray {
                    fields.forEach { field ->
                        add(
                            buildJsonObject {
                                put("name", field.name)
                                put("value", field.value)
                                field.expiresAtMs?.let { put("expires_at", it.toString()) }
                                if (field.biometric) put("biometric", "true")
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    fun validate(fields: List<Field>) {
        if (fields.size > MAX_FIELDS) {
            throw VaultTypedException("credential has more than $MAX_FIELDS extra fields")
        }
        val seen = HashSet<String>()
        fields.forEach { field ->
            if (!FIELD_NAME.matches(field.name)) {
                throw VaultTypedException(
                    "field name is invalid: ${field.name} " +
                        "(start with a letter; letters, digits, _ and - only)",
                )
            }
            if (!seen.add(field.name)) {
                throw VaultTypedException("duplicate field name: ${field.name}")
            }
            if (field.value.length > MAX_FIELD_VALUE_LENGTH) {
                throw VaultTypedException(
                    "field ${field.name} is longer than $MAX_FIELD_VALUE_LENGTH characters",
                )
            }
        }
    }

    /**
     * Parse a stored value. Plain values parse as main-only. A malformed
     * envelope throws instead of leaking the envelope text as a secret.
     */
    fun parse(stored: String): Parsed {
        if (!stored.trimStart().startsWith(VALUE_PREFIX)) return Parsed(stored, emptyList())
        val raw = stored.trim().removePrefix(VALUE_PREFIX).trim()
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: throw VaultTypedException("multi-value credential envelope is corrupted")
        val main = (obj["main"] as? JsonPrimitive)?.contentOrNull ?: ""
        val array = obj["fields"] as? JsonArray ?: JsonArray(emptyList())
        if (array.size > MAX_FIELDS) {
            throw VaultTypedException("credential has more than $MAX_FIELDS extra fields")
        }
        val fields = array.map { element ->
            val item = element as? JsonObject
                ?: throw VaultTypedException("multi-value credential envelope is corrupted")
            val name = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val value = (item["value"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            Field(
                name = name,
                value = value,
                expiresAtMs = parseExpiryMs((item["expires_at"] as? JsonPrimitive)?.contentOrNull),
                biometric = (item["biometric"] as? JsonPrimitive)?.contentOrNull
                    ?.lowercase() in setOf("true", "1", "yes"),
            )
        }
        validate(fields)
        return Parsed(main, fields)
    }

    /** Tolerant parse for display/masking paths; null only for a corrupt envelope. */
    fun parseOrNull(stored: String): Parsed? = runCatching { parse(stored) }.getOrNull()

    /** Main value of a stored form; null when the envelope is corrupt. */
    fun mainOf(stored: String): String? = parseOrNull(stored)?.main

    /**
     * Replace the main value while keeping extra fields. An explicit
     * envelope in [newMain] is authoritative (editor save, import of a new
     * export) and is returned as-is; a plain new main keeps the old fields
     * so a tool updating only the main value never silently drops them.
     */
    fun mergeMainUpdate(oldStored: String, newMain: String): String {
        if (newMain.trimStart().startsWith(VALUE_PREFIX)) return newMain
        val old = parseOrNull(oldStored) ?: return newMain
        if (old.fields.isEmpty()) return newMain
        return encode(newMain, old.fields)
    }

    /**
     * Export/injection selection: keep the main value and/or the named
     * fields, in stored order. Unknown names are reported, not ignored.
     * Selecting everything returns the stored form unchanged.
     */
    fun select(stored: String, includeMain: Boolean, fieldNames: Set<String>?): String {
        val parsed = parse(stored)
        if (fieldNames == null) {
            return if (includeMain) stored else encode("", parsed.fields, forceEnvelope = true)
        }
        val unknown = fieldNames - parsed.fieldNames.toSet()
        if (unknown.isNotEmpty()) {
            throw VaultTypedException(
                "unknown field(s): ${unknown.sorted().joinToString(", ")}; " +
                    "available fields: ${parsed.fieldNames.joinToString(", ").ifEmpty { "(none)" }}",
            )
        }
        val kept = parsed.fields.filter { it.name in fieldNames }
        if (includeMain && kept.size == parsed.fields.size) return stored
        return encode(if (includeMain) parsed.main else "", kept, forceEnvelope = true)
    }

    /** Secret parts for masking: main plus every field value. */
    fun secretParts(stored: String): List<String> {
        val parsed = parseOrNull(stored) ?: return listOf(stored)
        return (listOf(parsed.main) + parsed.fields.map { it.value })
            .filter { it.isNotBlank() }
    }

    /**
     * Non-sensitive metadata summary (names/dates/flags only, never values):
     * field order, per-field expiry for reminders, biometric field names.
     */
    fun summaryMeta(stored: String): Map<String, String> {
        val parsed = parseOrNull(stored) ?: return emptyMap()
        if (parsed.fields.isEmpty()) return emptyMap()
        return buildMap {
            put("field_names", parsed.fieldNames.joinToString(","))
            val expiries = parsed.fields.mapNotNull { field ->
                field.expiresAtMs?.let {
                    "${field.name}=${java.time.Instant.ofEpochMilli(it)}"
                }
            }
            if (expiries.isNotEmpty()) put("field_expiries", expiries.joinToString(","))
            val locked = parsed.fields.filter { it.biometric }.map { it.name }
            if (locked.isNotEmpty()) put("field_biometric", locked.joinToString(","))
        }
    }

    /**
     * Injection selection: null or "*" selects every field (batch), a name
     * set selects exactly those (single or batch). Unknown, expired, or
     * biometric-locked selections fail explicitly by name.
     */
    fun selectForInjection(
        fields: List<Field>,
        selection: Set<String>?,
        nowMs: Long,
        blockExpired: Boolean = false,
    ): List<Field> {
        val kept = if (selection == null) {
            fields
        } else {
            val unknown = selection - fields.map { it.name }.toSet()
            if (unknown.isNotEmpty()) {
                throw VaultTypedException(
                    "unknown field(s): ${unknown.sorted().joinToString(", ")}; " +
                        "available fields: " +
                        fields.joinToString(", ") { it.name }.ifEmpty { "(none)" },
                )
            }
            fields.filter { it.name in selection }
        }
        kept.firstOrNull { it.biometric }?.let { field ->
            throw VaultTypedException(
                "field \"${field.name}\" requires biometric verification; " +
                    "use it through a field reference on the device instead",
            )
        }
        if (blockExpired) kept.firstOrNull { it.expiresAtMs != null && nowMs >= it.expiresAtMs }?.let { field ->
            throw VaultTypedException(
                "field \"${field.name}\" expired at " +
                    "${java.time.Instant.ofEpochMilli(field.expiresAtMs ?: 0)}; " +
                    "update that field in the credential editor",
            )
        }
        return kept
    }

}
