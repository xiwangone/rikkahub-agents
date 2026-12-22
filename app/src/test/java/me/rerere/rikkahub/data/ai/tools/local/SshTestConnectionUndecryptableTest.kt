package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.content.Context
import java.security.Security
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.datastore.SyntheticSettingsKeyStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsSecurityProvider
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.dao.VaultAuditLogDao
import me.rerere.rikkahub.data.db.dao.VaultCredentialDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * F2：测连通不把不可解密的密文原文当口令发出去。
 * - 宽容读取的实体（口令栏是解不开的 `enc:v1:…` 密文）点测连通：严格重读抛错 →
 *   直接返回失败结果，不拨号（tried 为空）、不记红；
 * - 正常主机仍按原流程拨号（阳性对照：闭合的本地端口，tried 非空、失败记红）；
 * - 列表里的主机已被删 → 返回 not found，不拿旧实体拨号。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SshTestConnectionUndecryptableTest {
    private lateinit var securityProvider: SyntheticSettingsSecurityProvider
    private lateinit var dao: FakeSshHostDao
    private lateinit var repo: SshHostRepository
    private lateinit var vaultRepo: CredentialVaultRepository
    private lateinit var context: Context

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Before
    fun setUp() {
        securityProvider = SyntheticSettingsSecurityProvider()
        Security.insertProviderAt(securityProvider, 1)
        SyntheticSettingsKeyStore.key = newKey()
        SyntheticSettingsKeyStore.unavailable = false
        ProviderCredentialCipher.clearDegradedStateForTest()
        dao = FakeSshHostDao()
        repo = SshHostRepository(dao)
        context = RuntimeEnvironment.getApplication()
        vaultRepo = CredentialVaultRepository(FakeVaultCredentialDao(), FakeVaultAuditLogDao(), VaultPreferences(context))
    }

    @After
    fun tearDown() {
        SyntheticSettingsKeyStore.key = null
        SyntheticSettingsKeyStore.unavailable = false
        Security.removeProvider(securityProvider.name)
    }

    @Test
    fun `undecryptable password returns failure without dialing and without recording`() = runBlocking {
        dao.upsert(SshHostEntity(name = "bad-host", host = "127.0.0.1", port = 59999, user = "tester", createdAtMs = 0L, password = "enc:v1:!!!not-base64!!!"))
        // 列表实体是宽容读取：解不开的口令栏保留密文原文
        val lenient = repo.getAll().first { it.name == "bad-host" }
        assertTrue(lenient.password!!.startsWith("enc:v1:"))
        val result = testSshHostConnection(context, repo, vaultRepo, lenient, perAddressTimeoutMs = 1000)
        assertFalse(result.ok)
        assertTrue(result.tried.isEmpty())
        assertTrue(result.error!!.contains("cannot be decrypted"))
        assertFalse(result.error.contains("enc:v1:"))
        assertTrue(dao.recordCalls.isEmpty())
    }

    @Test
    fun `normal host still attempts dial`() = runBlocking {
        repo.upsert(SshHostEntity(name = "plain-host", host = "127.0.0.1", port = 59999, user = "tester", createdAtMs = 0L, password = "plain-pw-2003"))
        val lenient = repo.getAll().first { it.name == "plain-host" }
        val result = testSshHostConnection(context, repo, vaultRepo, lenient, perAddressTimeoutMs = 1000)
        // 闭合的本地端口：握手失败，但必须走到拨号阶段（tried 非空），失败记红
        assertFalse(result.ok)
        assertTrue(result.tried.isNotEmpty())
        assertEquals(listOf("127.0.0.1:59999"), result.tried)
        assertEquals(1, dao.recordCalls.size)
        assertFalse(dao.recordCalls.single().second)
    }

    @Test
    fun `deleted host returns not-found without dialing`() = runBlocking {
        val stale = SshHostEntity(name = "gone-host", host = "127.0.0.1", port = 59999, user = "tester", createdAtMs = 0L, password = "plain-pw-2004")
        val result = testSshHostConnection(context, repo, vaultRepo, stale, perAddressTimeoutMs = 1000)
        assertFalse(result.ok)
        assertTrue(result.tried.isEmpty())
        assertTrue(result.error!!.contains("not found"))
        assertTrue(dao.recordCalls.isEmpty())
    }

    private class FakeSshHostDao : SshHostDao {
        private val store = LinkedHashMap<String, SshHostEntity>()
        val recordCalls = ArrayList<Triple<String, Boolean, String>>()
        override suspend fun getAll(): List<SshHostEntity> = store.values.sortedBy { it.name }
        override suspend fun getByName(name: String): SshHostEntity? = store[name]
        override suspend fun getById(id: String): SshHostEntity? = store.values.firstOrNull { it.id == id }
        override suspend fun getByHost(host: String): SshHostEntity? = store.values.firstOrNull { it.host == host }
        override suspend fun getByHostAndPort(host: String, port: Int): SshHostEntity? = store.values.firstOrNull { it.host == host && it.port == port }
        override suspend fun upsert(host: SshHostEntity) {
            // 主键是稳定 id、name 唯一：同 id 改名时旧名键必须消失；
            // name 撞上另一行时像唯一索引一样抛错，不覆盖对方。
            check(store.values.none { it.name == host.name && it.id != host.id }) {
                "name conflict: ${host.name}"
            }
            store.entries.removeAll { it.value.id == host.id && it.key != host.name }
            store[host.name] = host
        }


        override suspend fun deleteByName(name: String): Int =
            if (store.remove(name) != null) 1 else 0

        override suspend fun recordConnectionResult(name: String, atMs: Long, address: String, ok: Boolean): Int {
            recordCalls += Triple(name, ok, address)
            val existed = store.containsKey(name)
            store[name]?.let {
                store[name] = it.copy(lastConnectedAtMs = atMs, lastConnectedAddress = address, lastConnectionOk = ok)
            }
            return if (existed) 1 else 0
        }
    }

    // 测连通的严格重读在碰到 vault 之前就返回；这两个 fake 只为凑齐构造参数，不会被调用。
    private class FakeVaultCredentialDao : VaultCredentialDao {
        override suspend fun getAll(): List<VaultCredentialEntity> = emptyList()
        override suspend fun getCredentialNameProjections(): List<me.rerere.rikkahub.data.db.dao.CredentialNameProjection> = emptyList()
        override suspend fun getByName(name: String): VaultCredentialEntity? = null
        override suspend fun upsert(entry: VaultCredentialEntity): Long = 0L
        override suspend fun insertIfAbsent(entry: VaultCredentialEntity): Long = 0L
        override suspend fun update(entry: VaultCredentialEntity) = Unit
        override suspend fun updateAll(entries: List<VaultCredentialEntity>) = Unit
        override suspend fun delete(entry: VaultCredentialEntity) = Unit
        override suspend fun count(): Int = 0
        override suspend fun clearAll() = Unit
    }

    private class FakeVaultAuditLogDao : VaultAuditLogDao {
        override suspend fun getRecent(limit: Int): List<VaultAuditLogEntity> = emptyList()
        override suspend fun queryAudit(credential: String, action: String, sinceMs: Long, limit: Int): List<VaultAuditLogEntity> = emptyList()
        override suspend fun insert(entry: VaultAuditLogEntity) = Unit
        override suspend fun deleteOlderThan(cutoffMs: Long, protectedActions: List<String>) = Unit
        override suspend fun trimTo(keep: Int, protectedActions: List<String>) = Unit
        override suspend fun count(): Int = 0
        override suspend fun findRollupTarget(credentialName: String, caller: String, action: String, conversationId: String?, sinceMs: Long): VaultAuditLogEntity? = null
        override suspend fun bumpCount(id: Long, nowMs: Long): Int = 0
        override suspend fun clearAll() = Unit
    }
}
