package me.rerere.rikkahub.data.vault

import android.app.Application
import android.content.Context
import android.os.Looper
import java.security.Security
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.datastore.SyntheticSettingsKeyStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsSecurityProvider
import me.rerere.rikkahub.data.db.dao.VaultAuditLogDao
import me.rerere.rikkahub.data.db.dao.VaultCredentialDao
import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Conditional write-back: permanent deletion and OAuth refresh rotation act
 * only on the exact row inspected earlier, and migration import preserves
 * recycle-bin state instead of resurrecting trashed entries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VaultConditionalWriteTest {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var securityProvider: SyntheticSettingsSecurityProvider
    private val store = mutableMapOf<String, VaultCredentialEntity>()

    @Before
    fun setUp() {
        securityProvider = SyntheticSettingsSecurityProvider()
        Security.insertProviderAt(securityProvider, 1)
        SyntheticSettingsKeyStore.key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SyntheticSettingsKeyStore.unavailable = false
        store.clear()
    }

    @After
    fun tearDown() {
        SyntheticSettingsKeyStore.key = null
        SyntheticSettingsKeyStore.unavailable = false
        Security.removeProvider(securityProvider.name)
    }

    private fun <T> perform(block: suspend () -> T): T {
        val task = workers.async { block() }
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(task.isCompleted) { "VaultConditionalWrite operation timed out" }
        return runBlocking { task.await() }
    }

    private fun repository(): CredentialVaultRepository = CredentialVaultRepository(
        dao = object : VaultCredentialDao {
            override suspend fun getAll(): List<VaultCredentialEntity> = store.values.toList()
            override suspend fun getCredentialNameProjections(): List<me.rerere.rikkahub.data.db.dao.CredentialNameProjection> =
                store.values.map { me.rerere.rikkahub.data.db.dao.CredentialNameProjection(it.name, it.metaJson) }
            override suspend fun getByName(name: String): VaultCredentialEntity? = store[name]
            override suspend fun upsert(entry: VaultCredentialEntity): Long {
                store[entry.name] = entry
                return 1L
            }
            override suspend fun insertIfAbsent(entry: VaultCredentialEntity): Long {
                if (store.containsKey(entry.name)) return -1L
                store[entry.name] = entry
                return 1L
            }
            override suspend fun update(entry: VaultCredentialEntity) {
                store[entry.name] = entry
            }
            override suspend fun updateAll(entries: List<VaultCredentialEntity>) {
                entries.forEach { store[it.name] = it }
            }
            override suspend fun delete(entry: VaultCredentialEntity) {
                store.remove(entry.name)
            }
            override suspend fun count(): Int = store.size
            override suspend fun clearAll() = store.clear()
        },
        auditDao = object : VaultAuditLogDao {
            override suspend fun getRecent(limit: Int): List<VaultAuditLogEntity> = emptyList()
            override suspend fun queryAudit(
                credential: String,
                action: String,
                sinceMs: Long,
                limit: Int,
            ): List<VaultAuditLogEntity> = emptyList()
            override suspend fun insert(entry: VaultAuditLogEntity) = Unit
            override suspend fun deleteOlderThan(cutoffMs: Long, protectedActions: List<String>) = Unit
            override suspend fun trimTo(keep: Int, protectedActions: List<String>) = Unit
            override suspend fun count(): Int = 0
            override suspend fun findRollupTarget(
                credentialName: String,
                caller: String,
                action: String,
                conversationId: String?,
                sinceMs: Long,
            ): VaultAuditLogEntity? = null
            override suspend fun bumpCount(id: Long, nowMs: Long): Int = 0
            override suspend fun clearAll() = Unit
        },
        vaultPreferences = VaultPreferences(context),
    )

    private fun seed(name: String, value: String, meta: Map<String, String> = emptyMap()) {
        store[name] = VaultCredentialEntity(
            name = name,
            metaJson = CredentialMeta.encode(meta),
            valueEncrypted = ProviderCredentialCipher.encrypt(value),
            updatedAt = 1000L,
        )
    }

    @Test
    fun `permanent delete removes only the inspected trashed row`() {
        perform {
            seed("TRASHED_CRED", "fake-value", mapOf("trashed_at" to "1700000000000"))
            val repository = repository()
            val snapshot = store.getValue("TRASHED_CRED")
            assertTrue(repository.deleteTrashedIfUnchanged(snapshot))
            assertFalse(store.containsKey("TRASHED_CRED"))
        }
    }

    @Test
    fun `permanent delete aborts after restore or edit`() {
        perform {
            seed("TRASHED_CRED", "fake-value", mapOf("trashed_at" to "1700000000000"))
            val repository = repository()
            val snapshot = store.getValue("TRASHED_CRED")
            // Restored meanwhile: the snapshot no longer matches the live row.
            assertTrue(repository.setTrashed("TRASHED_CRED", trashed = false))
            assertFalse(repository.deleteTrashedIfUnchanged(snapshot))
            assertTrue(store.containsKey("TRASHED_CRED"))
            // An active (never trashed) snapshot is refused outright.
            assertFalse(repository.deleteTrashedIfUnchanged(store.getValue("TRASHED_CRED")))
            assertTrue(store.containsKey("TRASHED_CRED"))
        }
    }

    @Test
    fun `refresh rotation writes back only when the row is unchanged`() {
        perform {
            seed("OAUTH_CRED", "old-refresh")
            val repository = repository()
            val snapshot = store.getValue("OAUTH_CRED")
            assertTrue(
                repository.updateRefreshTokenIfUnchanged(snapshot, "old-refresh", "new-refresh"),
            )
            assertEquals("new-refresh", repository.decryptValue(store.getValue("OAUTH_CRED")))
        }
    }

    @Test
    fun `refresh rotation preserves extra fields and their summary`() {
        perform {
            val expiry = 1_900_000_000_000L
            val stored = VaultMultiValue.encode(
                "old-refresh",
                listOf(
                    VaultMultiValue.Field(
                        "recovery", "fake-recovery",
                        expiresAtMs = expiry, biometric = true,
                    ),
                ),
            )
            seed(
                "OAUTH_FIELDS", stored,
                mapOf(
                    "field_names" to "recovery",
                    "field_biometric" to "recovery",
                ),
            )
            val repository = repository()
            val snapshot = store.getValue("OAUTH_FIELDS")
            assertTrue(
                repository.updateRefreshTokenIfUnchanged(snapshot, "old-refresh", "new-refresh"),
            )
            val updated = store.getValue("OAUTH_FIELDS")
            val parsed = VaultMultiValue.parse(
                repository.decryptStoredValue(updated) ?: error("stored value unreadable"),
            )
            assertEquals("new-refresh", parsed.main)
            assertEquals(1, parsed.fields.size)
            assertEquals("recovery", parsed.fields[0].name)
            assertEquals("fake-recovery", parsed.fields[0].value)
            assertEquals(expiry, parsed.fields[0].expiresAtMs)
            assertTrue(parsed.fields[0].biometric)
            val meta = CredentialMeta.decode(updated.metaJson)
            assertEquals("recovery", meta["field_names"])
            assertEquals("recovery", meta["field_biometric"])
            assertTrue(meta["field_expiries"].orEmpty().contains("recovery="))
        }
    }

    @Test
    fun `refresh rotation leaves a corrupt envelope untouched`() {
        perform {
            seed("OAUTH_CORRUPT", VaultMultiValue.VALUE_PREFIX + "{not-json")
            val repository = repository()
            val snapshot = store.getValue("OAUTH_CORRUPT")
            assertFalse(
                repository.updateRefreshTokenIfUnchanged(snapshot, "old-refresh", "new-refresh"),
            )
            assertEquals(snapshot, store.getValue("OAUTH_CORRUPT"))
        }
    }

    @Test
    fun `refresh rotation never resurrects or overwrites a changed row`() {
        perform {
            val repository = repository()
            // Deleted during the request.
            seed("OAUTH_CRED", "old-refresh")
            var snapshot = store.getValue("OAUTH_CRED")
            store.remove("OAUTH_CRED")
            assertFalse(
                repository.updateRefreshTokenIfUnchanged(snapshot, "old-refresh", "new-refresh"),
            )
            assertFalse(store.containsKey("OAUTH_CRED"))
            // Trashed during the request.
            seed("OAUTH_CRED", "old-refresh")
            snapshot = store.getValue("OAUTH_CRED")
            assertTrue(repository.setTrashed("OAUTH_CRED", trashed = true))
            assertFalse(
                repository.updateRefreshTokenIfUnchanged(snapshot, "old-refresh", "new-refresh"),
            )
            assertEquals("old-refresh", repository.decryptValue(store.getValue("OAUTH_CRED")))
            // Edited during the request (newer value wins).
            seed("OAUTH_CRED", "old-refresh")
            snapshot = store.getValue("OAUTH_CRED")
            repository.save("OAUTH_CRED", "user-edit", "", "Other")
            assertFalse(
                repository.updateRefreshTokenIfUnchanged(snapshot, "old-refresh", "new-refresh"),
            )
            assertEquals("user-edit", repository.decryptValue(store.getValue("OAUTH_CRED")))
        }
    }

    @Test
    fun `migration import preserves trash state from either side`() {
        perform {
            val repository = repository()
            val trashedMeta = CredentialMeta.encode(mapOf("trashed_at" to "1700000000000"))
            // Incoming entry is trashed: stays trashed after migration import.
            repository.importEntries(
                listOf(
                    CredentialImporter.ParsedEntry(
                        name = "INCOMING_TRASHED",
                        value = "fake-value",
                        description = "",
                        group = "Other",
                        metaJson = trashedMeta,
                    ),
                ),
                preserveTrashState = true,
            )
            assertTrue(isVaultEntryTrashed(store.getValue("INCOMING_TRASHED").metaJson))
            // Existing entry is trashed, incoming is active: still trashed.
            seed("LOCAL_TRASHED", "old-value", mapOf("trashed_at" to "1700000000000"))
            repository.importEntries(
                listOf(
                    CredentialImporter.ParsedEntry(
                        name = "LOCAL_TRASHED",
                        value = "new-value",
                        description = "",
                        group = "Other",
                    ),
                ),
                preserveTrashState = true,
            )
            assertTrue(isVaultEntryTrashed(store.getValue("LOCAL_TRASHED").metaJson))
            // A plain import remains an explicit restore.
            repository.importEntries(
                listOf(
                    CredentialImporter.ParsedEntry(
                        name = "LOCAL_TRASHED",
                        value = "new-value",
                        description = "",
                        group = "Other",
                    ),
                ),
            )
            assertFalse(isVaultEntryTrashed(store.getValue("LOCAL_TRASHED").metaJson))
        }
    }

    private fun seedOAuth(name: String) {
        store[name] = VaultCredentialEntity(
            name = name,
            type = CredentialType.OAUTH2_REFRESH,
            metaJson = CredentialMeta.encode(
                mapOf(
                    "client_id" to "fake-client",
                    "token_url" to "https://example.com/token",
                ),
            ),
            valueEncrypted = ProviderCredentialCipher.encrypt("old-refresh-$name"),
            updatedAt = 1000L,
        )
    }

    private suspend fun refreshWith(
        repository: CredentialVaultRepository,
        name: String,
        duringFetch: () -> Unit,
        rotated: String?,
    ): Result<String?> {
        val entry = store.getValue(name)
        return resolveRefreshAccessTokenLocked(
            repository = repository,
            granted = CredentialResolution.Granted("old-refresh-$name", entry),
            credName = name,
            url = "https://example.com/api",
            fetchRefreshToken = { _, _, now ->
                duringFetch()
                OAuth2RefreshResult(
                    cached = OAuth2CachedToken("fake-access", now + 3_600_000L),
                    rotatedRefreshToken = rotated,
                )
            },
        )
    }

    @Test
    fun `refresh rotation persists and returns the access token`() {
        perform {
            seedOAuth("OAUTH_OK")
            val repository = repository()
            val result = refreshWith(repository, "OAUTH_OK", {}, rotated = "new-refresh")
            assertEquals("fake-access", result.getOrNull())
            assertEquals("new-refresh", repository.decryptValue(store.getValue("OAUTH_OK")))
        }
    }

    @Test
    fun `refresh fails when the credential is deleted or trashed during the request`() {
        perform {
            val repository = repository()
            seedOAuth("OAUTH_DELETED")
            val deleted = refreshWith(
                repository, "OAUTH_DELETED",
                duringFetch = { store.remove("OAUTH_DELETED") },
                rotated = "new-refresh",
            )
            assertTrue(deleted.isFailure)
            assertFalse(store.containsKey("OAUTH_DELETED"))

            seedOAuth("OAUTH_TRASHED")
            val trashed = refreshWith(
                repository, "OAUTH_TRASHED",
                duringFetch = {
                    val current = store.getValue("OAUTH_TRASHED")
                    store["OAUTH_TRASHED"] = current.copy(
                        metaJson = CredentialMeta.encode(
                            CredentialMeta.decode(current.metaJson) +
                                ("trashed_at" to "1700000000000"),
                        ),
                        updatedAt = 2000L,
                    )
                },
                rotated = null,
            )
            assertTrue(trashed.isFailure)
            assertTrue(isVaultEntryTrashed(store.getValue("OAUTH_TRASHED").metaJson))
        }
    }

    @Test
    fun `refresh rechecks endpoint binding of the reread record`() {
        perform {
            val repository = repository()
            // 授权时绑定 example.com；等待刷新锁期间同名记录被换成绑定
            // other.example.com 且未配 api_base_url（validateApiTarget 放行）。
            val grantedEntry = VaultCredentialEntity(
                name = "OAUTH_SWAPPED",
                type = CredentialType.OAUTH2_REFRESH,
                metaJson = CredentialMeta.encode(
                    mapOf(
                        "client_id" to "fake-client",
                        "token_url" to "https://example.com/token",
                        "endpoint" to "https://example.com",
                    ),
                ),
                valueEncrypted = ProviderCredentialCipher.encrypt("old-refresh"),
                updatedAt = 1000L,
            )
            store["OAUTH_SWAPPED"] = grantedEntry.copy(
                metaJson = CredentialMeta.encode(
                    mapOf(
                        "client_id" to "fake-client",
                        "token_url" to "https://example.com/token",
                        "endpoint" to "https://other.example.com",
                    ),
                ),
                updatedAt = 2000L,
            )
            var fetched = false
            val result = resolveRefreshAccessTokenLocked(
                repository = repository,
                granted = CredentialResolution.Granted("old-refresh", grantedEntry),
                credName = "OAUTH_SWAPPED",
                url = "https://example.com/api",
                fetchRefreshToken = { _, _, now ->
                    fetched = true
                    OAuth2RefreshResult(
                        cached = OAuth2CachedToken("fake-access", now + 3_600_000L),
                        rotatedRefreshToken = null,
                    )
                },
            )
            assertTrue(result.isFailure)
            assertFalse(fetched)

            // endpoint 不变但 token_url 被换：身份配置变更同样终止。
            store["OAUTH_SWAPPED"] = grantedEntry.copy(
                metaJson = CredentialMeta.encode(
                    mapOf(
                        "client_id" to "fake-client",
                        "token_url" to "https://other.example.com/token",
                        "endpoint" to "https://example.com",
                    ),
                ),
                updatedAt = 3000L,
            )
            val swappedTokenUrl = resolveRefreshAccessTokenLocked(
                repository = repository,
                granted = CredentialResolution.Granted("old-refresh", grantedEntry),
                credName = "OAUTH_SWAPPED",
                url = "https://example.com/api",
                fetchRefreshToken = { _, _, now ->
                    fetched = true
                    OAuth2RefreshResult(
                        cached = OAuth2CachedToken("fake-access", now + 3_600_000L),
                        rotatedRefreshToken = null,
                    )
                },
            )
            assertTrue(swappedTokenUrl.isFailure)
            assertFalse(fetched)
        }
    }
}
