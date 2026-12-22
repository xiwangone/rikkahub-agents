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
 * Recycle-bin state transitions: restoring an entry whose only metadata is
 * trashed_at must actually clear the marker, and writing a fresh value under
 * a trashed name must revive the entry instead of hiding the new value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VaultTrashRestoreTest {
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
        check(task.isCompleted) { "VaultTrashRestore operation timed out" }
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

    private fun seedTrashedOnlyMeta() {
        store["TRASHED_CRED"] = VaultCredentialEntity(
            name = "TRASHED_CRED",
            metaJson = CredentialMeta.encode(mapOf("trashed_at" to "1700000000000")),
            valueEncrypted = ProviderCredentialCipher.encrypt("fake-value"),
        )
    }

    @Test
    fun `restore clears marker when trashed_at is the only metadata`() {
        perform {
            seedTrashedOnlyMeta()
            val repository = repository()
            assertTrue(repository.setTrashed("TRASHED_CRED", trashed = false))
            val restored = store.getValue("TRASHED_CRED")
            assertFalse(isVaultEntryTrashed(restored.metaJson))
            assertEquals("", restored.metaJson)
            // Restoring again is a no-op and must report so.
            assertFalse(repository.setTrashed("TRASHED_CRED", trashed = false))
            assertFalse(repository.setTrashed("NO_SUCH_CRED", trashed = false))
        }
    }

    @Test
    fun `trash then restore round trip keeps other metadata`() {
        perform {
            store["KEPT_CRED"] = VaultCredentialEntity(
                name = "KEPT_CRED",
                metaJson = CredentialMeta.encode(mapOf("endpoint" to "https://example.com")),
                valueEncrypted = ProviderCredentialCipher.encrypt("fake-value"),
            )
            val repository = repository()
            assertTrue(repository.setTrashed("KEPT_CRED", trashed = true))
            assertTrue(isVaultEntryTrashed(store.getValue("KEPT_CRED").metaJson))
            assertFalse(repository.setTrashed("KEPT_CRED", trashed = true))
            assertTrue(repository.setTrashed("KEPT_CRED", trashed = false))
            val meta = CredentialMeta.decode(store.getValue("KEPT_CRED").metaJson)
            assertEquals("https://example.com", meta["endpoint"])
            assertFalse(meta.containsKey("trashed_at"))
        }
    }

    @Test
    fun `saving a new value under a trashed name revives the entry`() {
        perform {
            seedTrashedOnlyMeta()
            val repository = repository()
            repository.save(
                name = "TRASHED_CRED",
                value = "new-fake-value",
                description = "",
                group = "Other",
            )
            val saved = store.getValue("TRASHED_CRED")
            assertFalse(isVaultEntryTrashed(saved.metaJson))
            assertEquals("new-fake-value", repository.decryptValue(saved))
        }
    }

    @Test
    fun `insertNew over a trashed name says the name is in trash`() {
        perform {
            seedTrashedOnlyMeta()
            val repository = repository()
            val error = runCatching {
                repository.insertNew(
                    name = "TRASHED_CRED",
                    value = "new-fake-value",
                    description = "",
                    group = "Other",
                )
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertTrue(error!!.message!!.contains("in trash"))
            // The trashed entry is untouched: insertNew never overwrites.
            assertTrue(isVaultEntryTrashed(store.getValue("TRASHED_CRED").metaJson))
        }
    }

    @Test
    fun `provider cache excludes trashed and biometric locked entries`() {
        val entries = listOf(
            VaultCredentialEntity(
                name = "ACTIVE_CRED",
                metaJson = CredentialMeta.encode(mapOf("endpoint" to "https://example.com")),
                valueEncrypted = "",
            ),
            VaultCredentialEntity(
                name = "TRASHED_CRED",
                metaJson = CredentialMeta.encode(
                    mapOf("trashed_at" to "1700000000000", "endpoint" to "https://example.com"),
                ),
                valueEncrypted = "",
            ),
            VaultCredentialEntity(
                name = "LOCKED_CRED",
                metaJson = CredentialMeta.encode(mapOf("biometric_lock" to "true")),
                valueEncrypted = "",
            ),
        )
        val cache = VaultProviderKeyRefs.buildCache(entries) { "value-${it.name}" }
        assertEquals("value-ACTIVE_CRED", cache["ACTIVE_CRED"])
        assertEquals("https://example.com", cache["ACTIVE_CRED.endpoint"])
        assertFalse(cache.containsKey("TRASHED_CRED"))
        assertFalse(cache.containsKey("TRASHED_CRED.endpoint"))
        assertFalse(cache.containsKey("LOCKED_CRED"))
    }
}
