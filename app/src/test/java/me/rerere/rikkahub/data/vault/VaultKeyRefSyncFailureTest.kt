package me.rerere.rikkahub.data.vault

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Looper
import java.security.Security
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.ai.util.ProviderKeyRefs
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

/**
 * 引用缓存同步失败时的 fail-closed 契约（Robolectric + 内存 fake DAO，跑真加密）。
 *
 * DB 已变、缓存同步失败时，绝不能留着旧值继续被 `$$引用` 解析出来：
 * - 单条同步失败 → 丢弃该条目缓存（下次刷新补回）；
 * - 全量刷新失败 → 清空整份缓存；
 * - 写入后的同步失败不改变本次 DB 操作的结果（写入/导入照常成功）；
 * - 写入前的同名预查读失败则拒绝新建（读失败不能当条目不存在），缓存同样丢弃。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VaultKeyRefSyncFailureTest {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var securityProvider: SyntheticSettingsSecurityProvider

    @Before
    fun setUp() {
        securityProvider = SyntheticSettingsSecurityProvider()
        Security.insertProviderAt(securityProvider, 1)
        SyntheticSettingsKeyStore.key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SyntheticSettingsKeyStore.unavailable = false
        ProviderCredentialCipher.clearDegradedStateForTest()
    }

    /** Pump Android Main while real DataStore work proceeds on IO. No coroutine implementation is mocked. */
    private fun <T> perform(block: suspend () -> T): T {
        val task = workers.async { block() }
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(task.isCompleted) { "Vault operation timed out" }
        return runBlocking { task.await() }
    }

    private class FakeVaultDao : VaultCredentialDao {
        val store = LinkedHashMap<String, VaultCredentialEntity>()
        private var nextId = 1L
        var failGetByName: Boolean = false
        var failGetAll: Boolean = false
        // 前 N 次 getByName 正常、之后开始失败：区分「同名预查读」与「写入后缓存同步读」。
        var failGetByNameAfterCalls: Int = Int.MAX_VALUE
        private var getByNameCalls: Int = 0

        override suspend fun getAll(): List<VaultCredentialEntity> {
            // 模拟 Room 读失败的现实类型：SQLiteException（锁定/IO/损坏），与生产侧捕的类型一致。
            if (failGetAll) throw SQLiteException("simulated DB read failure")
            return store.values.sortedWith(compareBy({ it.grp }, { it.name }))
        }

        override suspend fun getCredentialNameProjections(): List<me.rerere.rikkahub.data.db.dao.CredentialNameProjection> =
            store.values.map { me.rerere.rikkahub.data.db.dao.CredentialNameProjection(it.name, it.metaJson) }

        override suspend fun getByName(name: String): VaultCredentialEntity? {
            getByNameCalls++
            if (failGetByName || getByNameCalls > failGetByNameAfterCalls) {
                throw SQLiteException("simulated DB read failure")
            }
            return store[name]
        }

        override suspend fun upsert(entry: VaultCredentialEntity): Long {
            val id = if (entry.id == 0L) nextId++ else entry.id
            store[entry.name] = entry.copy(id = id)
            return id
        }

        override suspend fun insertIfAbsent(entry: VaultCredentialEntity): Long {
            check(!store.containsKey(entry.name)) { "UNIQUE constraint failed: vault_credentials.name" }
            return upsert(entry)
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
    }

    private class FakeAuditDao : VaultAuditLogDao {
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
    }

    private fun repository(dao: FakeVaultDao): CredentialVaultRepository =
        CredentialVaultRepository(
            dao = dao,
            auditDao = FakeAuditDao(),
            vaultPreferences = VaultPreferences(context),
            fingerprintKeyProvider = { SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256") },
        )

    @After
    fun tearDown() {
        ProviderKeyRefs.resolve = null
        ProviderKeyRefs.onExpanded = null
        VaultProviderKeyRefs.replaceCacheForTest(emptyMap())
        ProviderCredentialCipher.clearDegradedStateForTest()
        SyntheticSettingsKeyStore.key = null
        SyntheticSettingsKeyStore.unavailable = false
        Security.removeProvider(securityProvider.name)
    }

    @Test
    fun `insertNew drops stale cache entry when sync read fails`() {
        VaultProviderKeyRefs.replaceCacheForTest(mapOf("MY_CRED" to "old-value"))
        // First getByName is the existence check (passes: no row yet); the post-insert
        // cache sync read is the one that fails.
        val dao = FakeVaultDao().apply { failGetByNameAfterCalls = 1 }
        val repo = repository(dao)
        perform {
            repo.insertNew(name = "MY_CRED", value = "new-value-123", description = "", group = "")
        }
        // DB write succeeded despite the cache sync failure.
        assertEquals("new-value-123", repo.decryptValue(dao.store.getValue("MY_CRED")))
        // Stale cached value must not stay resolvable.
        assertFalse(VaultProviderKeyRefs.canResolve("MY_CRED"))
        assertEquals("", VaultProviderKeyRefs.resolveValue("\$\$MY_CRED"))
    }

    @Test
    fun `insertNew refuses and drops cache when existence check read fails`() {
        VaultProviderKeyRefs.replaceCacheForTest(mapOf("MY_CRED" to "old-value"))
        val dao = FakeVaultDao().apply { failGetByName = true }
        val repo = repository(dao)
        // A failed existence check must not be read as "no such entry": the insert is
        // refused outright instead of risking an overwrite, and nothing is written.
        assertThrows(SQLiteException::class.java) {
            perform {
                repo.insertNew(name = "MY_CRED", value = "new-value-123", description = "", group = "")
            }
        }
        assertTrue(dao.store.isEmpty())
        // The cached value cannot be verified against the DB right now, so it must not
        // stay resolvable either.
        assertFalse(VaultProviderKeyRefs.canResolve("MY_CRED"))
        assertEquals("", VaultProviderKeyRefs.resolveValue("\$\$MY_CRED"))
    }

    @Test
    fun `importEntries clears stale cache when refresh fails`() {
        VaultProviderKeyRefs.replaceCacheForTest(mapOf("AAA" to "old-a", "BBB" to "old-b"))
        val dao = FakeVaultDao().apply { failGetAll = true }
        val repo = repository(dao)
        val result = perform {
            repo.importEntries(
                listOf(CredentialImporter.ParsedEntry(name = "CCC", value = "new-c", description = "", group = "")),
            )
        }
        assertEquals(1, result.imported)
        assertFalse(VaultProviderKeyRefs.canResolve("AAA"))
        assertFalse(VaultProviderKeyRefs.canResolve("BBB"))
        assertFalse(VaultProviderKeyRefs.canResolve("CCC"))
    }

    @Test
    fun `insertNew syncs cache on success`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        perform {
            repo.insertNew(name = "MY_CRED", value = "new-value-123", description = "", group = "")
        }
        assertTrue(VaultProviderKeyRefs.canResolve("MY_CRED"))
        assertEquals("new-value-123", VaultProviderKeyRefs.resolveValue("\$\$MY_CRED"))
    }

    @Test
    fun `delete drops the entry from cache`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        perform {
            repo.insertNew(name = "MY_CRED", value = "v", description = "", group = "")
        }
        assertTrue(VaultProviderKeyRefs.canResolve("MY_CRED"))
        val entry = requireNotNull(perform { dao.getByName("MY_CRED") }) { "MY_CRED should exist after insert" }
        perform { repo.delete(entry) }
        assertFalse(VaultProviderKeyRefs.canResolve("MY_CRED"))
    }
}
