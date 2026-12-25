package me.rerere.rikkahub.skills.js

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import me.rerere.rikkahub.data.crypto.KeystoreAesKey
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "SkillSecretsStore"

/**
 * Phase 18 — encrypted per-skill secret storage. Skills that hit a third-party API
 * (Wikipedia behind auth, OpenWeatherMap, etc.) ask the user for an API key which we
 * persist locally encrypted. The `run_js` tool reads via [get] when the LLM passes
 * `secret_key` in args.
 *
 * Encryption: AES/GCM with an Android-Keystore-backed master key. If the keystore is
 * unavailable the write is refused (no plaintext fallback): a third-party API key
 * written in plaintext to SharedPreferences could be extracted by backup/root. The
 * failure is recorded in the `security_degraded` flag so the Settings UI can warn the
 * user; a later successful write clears the flag again. Entries written by older builds
 * with the plaintext fallback marker are rejected on read for the same reason.
 *
 * Key per (skillName, secretName) so different skills can't read each other's secrets.
 * Backup carries the decrypted values only inside the passphrase-encrypted logical
 * section, and restore re-encrypts them under the new device keystore.
 */
class SkillSecretsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun set(skillName: String, secretName: String, value: String) {
        val (encrypted, iv) = encrypt(value)
        prefs.edit {
            putString(prefKey(skillName, secretName), encrypted)
            putString(ivKey(skillName, secretName), iv)
            // A fresh binding supersedes this pair's legacy record, but only when
            // that record is unambiguously this pair's: an ambiguous legacy key may
            // belong to a different (skill, secret) pair and must not be deleted.
            if (!legacyKeyAmbiguous(skillName, secretName)) {
                remove(legacyPrefKey(skillName, secretName))
                remove(legacyIvKey(skillName, secretName))
                remove(legacyCurrentIvKey(skillName, secretName))
            }
        }
    }

    fun get(skillName: String, secretName: String): String? {
        migrateLegacyIfUnambiguous(skillName, secretName)
        val encrypted = prefs.getString(prefKey(skillName, secretName), null) ?: return null
        val iv = prefs.getString(ivKey(skillName, secretName), null) ?: return null
        return decrypt(encrypted, iv)
    }

    /**
     * Move a pre-v2 record for exactly this pair onto the v2 keys. The legacy key
     * joined the two names with `__` and no encoding, so a record whose joined form
     * contains more than one `__` could belong to a different pair; such a record is
     * left untouched and reads as absent until the user re-binds the secret, rather
     * than handing one skill another skill's value.
     */
    private fun migrateLegacyIfUnambiguous(skillName: String, secretName: String) {
        if (prefs.contains(prefKey(skillName, secretName))) return
        val legacySecret = prefs.getString(legacyPrefKey(skillName, secretName), null) ?: return
        if (legacyKeyAmbiguous(skillName, secretName)) {
            AppLog.w(
                TAG,
                "Legacy secret record for skill $skillName is ambiguous between " +
                    "name pairs; re-binding required, value not handed out",
            )
            return
        }
        val legacyIv = prefs.getString(legacyCurrentIvKey(skillName, secretName), null)
            ?: prefs.getString(legacyIvKey(skillName, secretName), null)
            ?: return
        prefs.edit {
            putString(prefKey(skillName, secretName), legacySecret)
            putString(ivKey(skillName, secretName), legacyIv)
            remove(legacyPrefKey(skillName, secretName))
            remove(legacyIvKey(skillName, secretName))
            remove(legacyCurrentIvKey(skillName, secretName))
        }
    }

    /**
     * Joined legacy key bodies that cannot be attributed to one (skill, secret)
     * pair. Surfaced so the ambiguity is explicit (re-bind required) instead of the
     * record silently vanishing from listings and exports.
     */
    fun ambiguousLegacyEntries(): List<String> =
        prefs.all.keys.mapNotNull { key ->
            if (!key.startsWith(LEGACY_SECRET_PREFIX) || key.startsWith(LEGACY_IV_PREFIX)) {
                return@mapNotNull null
            }
            val rest = key.removePrefix(LEGACY_SECRET_PREFIX)
            rest.takeIf { countDoubleUnderscore(it) > 1 }
        }.sorted()

    fun remove(skillName: String, secretName: String) {
        prefs.edit {
            remove(prefKey(skillName, secretName))
            remove(ivKey(skillName, secretName))
            if (!legacyKeyAmbiguous(skillName, secretName)) {
                remove(legacyPrefKey(skillName, secretName))
                remove(legacyIvKey(skillName, secretName))
                remove(legacyCurrentIvKey(skillName, secretName))
            }
        }
    }

    /** All (skillName, secretName) pairs the user currently has stored. */
    fun list(): List<Pair<String, String>> {
        // Unambiguous legacy records migrate onto v2 keys on sight so listings and
        // exports only ever decode the length-prefixed form. Ambiguous legacy
        // records stay out (see ambiguousLegacyEntries) rather than being guessed.
        val legacyPairs = prefs.all.keys.mapNotNull { key ->
            if (!key.startsWith(LEGACY_SECRET_PREFIX)) return@mapNotNull null
            val rest = key.removePrefix(LEGACY_SECRET_PREFIX)
            if (countDoubleUnderscore(rest) != 1) return@mapNotNull null
            if (key.startsWith(LEGACY_IV_PREFIX)) {
                // A legacy IV key is shaped like the secret key of an `iv_`-named
                // skill; it is an IV only when the secret it belongs to exists.
                val ivRest = key.removePrefix(LEGACY_IV_PREFIX)
                if (prefs.contains(LEGACY_SECRET_PREFIX + ivRest)) return@mapNotNull null
            }
            val sep = rest.indexOf("__")
            if (sep <= 0) return@mapNotNull null
            rest.substring(0, sep) to rest.substring(sep + 2)
        }
        legacyPairs.forEach { (skill, name) -> migrateLegacyIfUnambiguous(skill, name) }
        val ambiguous = ambiguousLegacyEntries()
        if (ambiguous.isNotEmpty()) {
            AppLog.w(TAG, "list: ${ambiguous.size} ambiguous legacy secret record(s) need re-binding")
        }
        return prefs.all.keys.mapNotNull { key ->
            if (!key.startsWith(SECRET_PREFIX)) return@mapNotNull null
            decodeSecretKeyBody(key.removePrefix(SECRET_PREFIX))
        }.distinct()
    }

    /** Names of the secrets bound to one skill; values stay encrypted. */
    fun listForSkill(skillName: String): List<String> = secretNamesFor(list(), skillName)

    /** 全部密钥的明文形态（备份导出）：解不开的条目跳过并记日志，不静默当空。 */
    fun exportEntries(): List<Triple<String, String, String>> =
        exportEntriesWithSkipped().first

    /**
     * 同 [exportEntries]，另返回因解不开被跳过的条数。备份统计必须把这个数
     * 报给用户：只记日志的话，用户会以为技能密钥都进了备份包，换机恢复后
     * 才发现缺失。与凭证库解不开条数同一口径（见备份成功提示文案）。
     */
    fun exportEntriesWithSkipped(): Pair<List<Triple<String, String, String>>, Int> {
        var skipped = 0
        val entries = list().mapNotNull { (skillName, secretName) ->
            val value = get(skillName, secretName)
            if (value == null) {
                skipped++
                AppLog.w(TAG, "exportEntries: undecryptable secret skipped for skill $skillName")
                null
            } else {
                Triple(skillName, secretName, value)
            }
        }
        return entries to skipped
    }

    /**
     * 整份替换全部密钥（备份恢复）：先写入新条目（本机 Keystore 重新加密），
     * 全部成功后再删掉不在新清单里的旧条目；中途失败时旧条目仍在。
     */
    fun restoreEntries(entries: List<Triple<String, String, String>>) {
        val wanted = entries.map { it.first to it.second }.toSet()
        entries.forEach { (skillName, secretName, value) -> set(skillName, secretName, value) }
        list()
            .filter { it !in wanted }
            .forEach { (skillName, secretName) -> remove(skillName, secretName) }
    }

    /** Remove every secret stored for a skill, used when the user uninstalls it. */
    fun removeAllForSkill(skillName: String) {
        val v2SecretPrefix = SECRET_PREFIX + encodeKeyBodyPrefix(skillName)
        val v2IvPrefix = IV_PREFIX + encodeKeyBodyPrefix(skillName)
        val toRemove = prefs.all.keys.filter { key ->
            key.startsWith(v2SecretPrefix) || key.startsWith(v2IvPrefix) ||
                isUnambiguousLegacyKeyFor(key, skillName)
        }
        if (toRemove.isEmpty()) return
        prefs.edit { toRemove.forEach { remove(it) } }
    }

    /**
     * Move every secret of [oldName] onto [newName] keys, raw ciphertext and IV
     * alike, without decrypting. Used by skill rename, where the skill keeps its
     * identity under a new name. A copy must never call this: the copied skill
     * starts with no secrets. Unambiguous legacy records migrate to v2 keys
     * first (via [list]) so only the length-prefixed form moves; ambiguous
     * legacy records stay where they are, unattributed as before.
     */
    fun renameSkill(oldName: String, newName: String) {
        if (oldName == newName) return
        list()
        val moves = prefs.all.entries.mapNotNull { (key, value) ->
            val target = renamedSecretKey(key, oldName, newName) ?: return@mapNotNull null
            Triple(key, target, value as? String ?: return@mapNotNull null)
        }
        if (moves.isEmpty()) return
        prefs.edit {
            moves.forEach { (_, target, value) -> putString(target, value) }
            moves.forEach { (key, _, _) -> remove(key) }
        }
    }

    private fun isUnambiguousLegacyKeyFor(key: String, skillName: String): Boolean {
        val rest = when {
            key.startsWith(LEGACY_IV_PREFIX) -> key.removePrefix(LEGACY_IV_PREFIX)
            key.startsWith(LEGACY_SECRET_PREFIX) -> key.removePrefix(LEGACY_SECRET_PREFIX)
            key.startsWith(LEGACY_CURRENT_IV_PREFIX) -> key.removePrefix(LEGACY_CURRENT_IV_PREFIX)
            else -> return false
        }
        if (countDoubleUnderscore(rest) != 1) return false
        val sep = rest.indexOf("__")
        return sep > 0 && rest.substring(0, sep) == skillName
    }

    // -- crypto -------------------------------------------------------------

    private fun encrypt(plain: String): Pair<String, String> = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        // Keystore 恢复可用：一次成功写入即清除此前的降级标记，否则瞬时故障会永久误报。
        prefs.edit { remove(PREF_KEY_SECURITY_DEGRADED) }
        encode(encrypted) to encode(iv)
    } catch (t: Throwable) {
        // Keystore 不可用时不再把明文（Base64 只是编码不是加密）落盘：
        // 第三方 API key 明文写进 SharedPreferences 会被备份/root 提取。
        // 标记降级并拒绝写入，调用方按异常提示用户。
        prefs.edit { putBoolean(PREF_KEY_SECURITY_DEGRADED, true) }
        AppLog.e(TAG, "Keystore-backed encrypt failed; refusing to store secret in plaintext", t)
        throw IllegalStateException("Skill secret storage unavailable (keystore failure); secret NOT saved", t)
    }

    /** Whether a keystore failure has been observed since the last successful write. */
    fun isSecurityDegraded(): Boolean =
        prefs.getBoolean(PREF_KEY_SECURITY_DEGRADED, false)

    private fun decrypt(encrypted: String, iv: String): String? = try {
        if (iv == FALLBACK_IV_MARKER) {
            // 旧版明文回退条目（Base64 只是编码不是加密）：拒绝解密，调用方按"无密钥"
            // 处理并提示用户重新输入，绝不把明文密钥再交回给技能。
            AppLog.w(TAG, "Rejecting legacy plaintext skill secret entry; re-entry required")
            null
        } else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, decode(iv)))
            String(cipher.doFinal(decode(encrypted)), StandardCharsets.UTF_8)
        }
    } catch (t: Throwable) {
        AppLog.w(TAG, "Decrypt failed", t)
        null
    }

    private fun getOrCreateKey(): SecretKey = KeystoreAesKey.getOrCreate(KEY_ALIAS)

    private fun encode(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    private fun decode(s: String): ByteArray =
        android.util.Base64.decode(s, android.util.Base64.NO_WRAP)

    private fun prefKey(skill: String, name: String): String =
        SECRET_PREFIX + encodeSecretKeyBody(skill, name)
    private fun ivKey(skill: String, name: String): String =
        IV_PREFIX + encodeSecretKeyBody(skill, name)

    // Pre-v2 key shapes, kept only for migration reads: the secret and the split-out
    // IV joined the names with `__`, and the oldest IV lived under the secret prefix.
    private fun legacyPrefKey(skill: String, name: String): String =
        "$LEGACY_SECRET_PREFIX${skill}__${name}"
    private fun legacyCurrentIvKey(skill: String, name: String): String =
        "$LEGACY_CURRENT_IV_PREFIX${skill}__${name}"
    private fun legacyIvKey(skill: String, name: String): String =
        "$LEGACY_IV_PREFIX${skill}__${name}"

    companion object {
        private const val PREFS_NAME = "skill_secrets"
        private const val KEY_ALIAS = "rikkahub_skill_secrets_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val FALLBACK_IV_MARKER = "__no_keystore__"
        private const val PREF_KEY_SECURITY_DEGRADED = "security_degraded"

        // v2 keys length-prefix the skill name (see encodeSecretKeyBody) so two
        // different (skill, secret) pairs can never produce the same key, whatever
        // underscores either name contains. Secrets and IVs stay under disjoint
        // prefixes, and neither v2 prefix is a prefix of a legacy key or vice versa.
        private const val SECRET_PREFIX = "skill_secret_v2_"
        private const val IV_PREFIX = "skill_iv_v2_"
        private const val LEGACY_SECRET_PREFIX = "skill_secret_"
        private const val LEGACY_CURRENT_IV_PREFIX = "skill_iv_"
        private const val LEGACY_IV_PREFIX = "skill_secret_iv_"
    }
}

/**
 * Length-prefixed (skill, secret) key body: `<skill length>:<skill>:<secret>`.
 * The length makes the split point unambiguous for any names, including names
 * containing underscores, colons, or digits.
 */
internal fun encodeSecretKeyBody(skillName: String, secretName: String): String =
    "${skillName.length}:$skillName:$secretName"

/** Key-body prefix matching every secret of one skill, and no other skill. */
internal fun encodeKeyBodyPrefix(skillName: String): String =
    "${skillName.length}:$skillName:"

/** Inverse of [encodeSecretKeyBody]; null for a malformed body. */
internal fun decodeSecretKeyBody(body: String): Pair<String, String>? {
    val colon = body.indexOf(':')
    if (colon <= 0) return null
    val length = body.substring(0, colon).toIntOrNull() ?: return null
    val skillStart = colon + 1
    val skillEnd = skillStart + length
    if (length < 0 || skillEnd >= body.length || body[skillEnd] != ':') return null
    return body.substring(skillStart, skillEnd) to body.substring(skillEnd + 1)
}

/** Occurrences of `__`, counting overlaps (`___` contains two). */
internal fun countDoubleUnderscore(text: String): Int {
    var count = 0
    var index = text.indexOf("__")
    while (index >= 0) {
        count++
        index = text.indexOf("__", index + 1)
    }
    return count
}

/**
 * True when the legacy joined key for this pair could equally be another pair's
 * key, so the record cannot be safely read, migrated, or deleted as this pair's.
 */
internal fun legacyKeyAmbiguous(skillName: String, secretName: String): Boolean =
    countDoubleUnderscore(skillName + "__" + secretName) > 1

private const val SECRET_KEY_PREFIX = "skill_secret_v2_"
private const val IV_KEY_PREFIX = "skill_iv_v2_"

/**
 * The key [key] moves to when its skill is renamed from [oldName] to [newName],
 * or null when the key is not a v2 secret/IV key of [oldName]. The secret name
 * suffix is carried over verbatim.
 */
internal fun renamedSecretKey(key: String, oldName: String, newName: String): String? {
    val prefix = when {
        key.startsWith(SECRET_KEY_PREFIX) -> SECRET_KEY_PREFIX
        key.startsWith(IV_KEY_PREFIX) -> IV_KEY_PREFIX
        else -> return null
    }
    val body = key.removePrefix(prefix)
    val oldBodyPrefix = encodeKeyBodyPrefix(oldName)
    if (!body.startsWith(oldBodyPrefix)) return null
    return prefix + encodeKeyBodyPrefix(newName) + body.removePrefix(oldBodyPrefix)
}

/**
 * Ambiguous legacy bodies that may belong to [skillName]: the joined body
 * starts with this skill's name and still contains a separator, so it
 * cannot be attributed safely. Surfaced in the skill detail UI so the user
 * can re-bind the secret instead of it silently reading as absent.
 */
internal fun ambiguousLegacyBodiesForSkill(bodies: List<String>, skillName: String): List<String> {
    if (skillName.isBlank()) return emptyList()
    val prefix = skillName + "__"
    return bodies.filter { body ->
        body.startsWith(prefix) &&
            (body.removePrefix(prefix).contains("__") || skillName.contains("__"))
    }
}
