package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import java.security.Security
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.datastore.SyntheticSettingsKeyStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsSecurityProvider
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F1：终端建连读取主机时，凭据解不开不抛错到协程外。
 * - 正常主机 → [TerminalHostLoad.Ready]；不存在 → [TerminalHostLoad.NotFound]；
 * - 口令解不开（密文损坏 / 密钥丢失）→ [TerminalHostLoad.Undecryptable]，不抛错。
 * 终端页 `connect()` 按此结果分支：Undecryptable 时明示用户重填凭据，不进拨号、不记红。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SshTerminalHostLoadTest {
    private lateinit var securityProvider: SyntheticSettingsSecurityProvider
    private lateinit var dao: FakeSshHostDao
    private lateinit var repo: SshHostRepository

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
    }

    @After
    fun tearDown() {
        SyntheticSettingsKeyStore.key = null
        SyntheticSettingsKeyStore.unavailable = false
        Security.removeProvider(securityProvider.name)
    }

    @Test
    fun `normal host loads Ready`() = runBlocking {
        repo.upsert(SshHostEntity(name = "good-host", host = "203.0.113.1", user = "tester", createdAtMs = 0L, password = "good-pw-2001"))
        val result = loadTerminalHost(repo, "good-host")
        assertTrue(result is TerminalHostLoad.Ready)
        assertEquals("good-host", (result as TerminalHostLoad.Ready).host.name)
    }

    @Test
    fun `missing host loads NotFound`() = runBlocking {
        assertEquals(TerminalHostLoad.NotFound, loadTerminalHost(repo, "no-such-host"))
    }

    @Test
    fun `invalid ciphertext loads Undecryptable without throwing`() = runBlocking {
        dao.upsert(SshHostEntity(name = "bad-host", host = "203.0.113.2", user = "tester", createdAtMs = 0L, password = "enc:v1:!!!not-base64!!!"))
        val result = loadTerminalHost(repo, "bad-host")
        assertTrue(result is TerminalHostLoad.Undecryptable)
        val undecryptable = result as TerminalHostLoad.Undecryptable
        assertEquals("bad-host", undecryptable.hostName)
        assertEquals("password", undecryptable.field)
    }

    @Test
    fun `key loss loads Undecryptable without throwing`() = runBlocking {
        repo.upsert(SshHostEntity(name = "kl-host", host = "203.0.113.4", user = "tester", createdAtMs = 0L, password = "keyloss-pw-2002-unique"))
        assertTrue(loadTerminalHost(repo, "kl-host") is TerminalHostLoad.Ready)
        // 模拟 Keystore 密钥丢失（卸载重装/跨设备恢复）：轮换合成密钥
        SyntheticSettingsKeyStore.key = newKey()
        val result = loadTerminalHost(repo, "kl-host")
        assertTrue(result is TerminalHostLoad.Undecryptable)
        assertEquals("kl-host", (result as TerminalHostLoad.Undecryptable).hostName)
    }

    private class FakeSshHostDao : SshHostDao {
        private val store = LinkedHashMap<String, SshHostEntity>()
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
            val existed = store.containsKey(name)
            store[name]?.let {
                store[name] = it.copy(lastConnectedAtMs = atMs, lastConnectedAddress = address, lastConnectionOk = ok)
            }
            return if (existed) 1 else 0
        }
    }
}
