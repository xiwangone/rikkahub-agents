package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import java.security.Security
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SyntheticSettingsKeyStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsSecurityProvider
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tool-level tests for the save/delete SSH host validation (F4/F5).
 *
 * - save_ssh_host with a blank required field or an out-of-range port returns
 *   an invalid_argument envelope instead of storing a bad row.
 * - delete_ssh_host on a missing name returns a not_found envelope instead of
 *   success:true; deleting an existing host still succeeds, including a host
 *   whose credentials can no longer be decrypted (deletion needs no
 *   credentials, so the existence pre-check must not fail the delete).
 *
 * The existence check is a getByName pre-check so a host whose credentials
 * no longer decrypt can still be deleted (the pre-check reads the row
 * without decrypting secrets).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SshHostSaveDeleteToolTest {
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

    private fun exec(tool: Tool, args: String): String = runBlocking {
        (tool.execute(Json.parseToJsonElement(args)).first() as UIMessagePart.Text).text
    }

    private fun errorOf(output: String): String =
        Json.parseToJsonElement(output).jsonObject["data"]!!.jsonObject["error"]!!.jsonPrimitive.content

    @Test
    fun `save with blank host returns invalid_argument and stores nothing`() {
        val out = exec(saveSshHostTool(repo), """{"name":"relay","host":"","user":"u"}""")
        assertEquals("invalid_argument", errorOf(out))
        assertNull(runBlocking { repo.getByName("relay") })
    }

    @Test
    fun `save with out-of-range port returns invalid_argument and stores nothing`() {
        val out = exec(saveSshHostTool(repo), """{"name":"relay","host":"relay.example","port":70000,"user":"u"}""")
        assertEquals("invalid_argument", errorOf(out))
        assertNull(runBlocking { repo.getByName("relay") })
    }

    @Test
    fun `save valid host returns success and stores the row`() {
        val out = exec(saveSshHostTool(repo), """{"name":"relay","host":"relay.example","user":"u"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertTrue(obj["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("relay.example", runBlocking { repo.getByName("relay") }?.host)
    }

    @Test
    fun `delete missing host returns not_found instead of success`() {
        val out = exec(deleteSshHostTool(repo), """{"name":"ghost"}""")
        assertEquals("not_found", errorOf(out))
    }

    @Test
    fun `delete blank name returns invalid_argument`() {
        val out = exec(deleteSshHostTool(repo), """{"name":""}""")
        assertEquals("invalid_argument", errorOf(out))
    }

    @Test
    fun `delete existing host returns success and removes the row`() {
        runBlocking { repo.upsert(SshHostEntity(name = "relay", host = "relay.example", user = "u", createdAtMs = 1L)) }
        val out = exec(deleteSshHostTool(repo), """{"name":"relay"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertTrue(obj["success"]!!.jsonPrimitive.content.toBoolean())
        assertNull(runBlocking { repo.getByName("relay") })
    }

    @Test
    fun `delete host with undecryptable credentials still succeeds`() {
        runBlocking {
            repo.upsert(SshHostEntity(name = "broken", host = "10.0.0.9", user = "u", createdAtMs = 1L, password = "pw-1001"))
        }
        // Simulate key loss (uninstall/reinstall, cross-device restore): the
        // strict single-host read now throws instead of returning the row.
        SyntheticSettingsKeyStore.key = newKey()
        val out = exec(deleteSshHostTool(repo), """{"name":"broken"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertTrue(obj["success"]!!.jsonPrimitive.content.toBoolean())
        assertNull(runBlocking { repo.getByName("broken") })
    }

    @Test
    fun `delete host clears references and reports cleaned hosts`() {
        runBlocking {
            repo.upsert(SshHostEntity(name = "relay", host = "relay.example", user = "u", createdAtMs = 1L))
            repo.upsert(SshHostEntity(name = "via", host = "via.example", user = "u", createdAtMs = 2L, jumpHost = "relay"))
        }
        val out = exec(deleteSshHostTool(repo), """{"name":"relay"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertTrue(obj["success"]!!.jsonPrimitive.content.toBoolean())
        val cleaned = obj["references_cleaned_from"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("via"), cleaned)
        assertNull(runBlocking { repo.getByName("via") }?.jumpHost)
    }

    @Test
    fun `delete host without references omits cleaned field`() {
        runBlocking { repo.upsert(SshHostEntity(name = "relay", host = "relay.example", user = "u", createdAtMs = 1L)) }
        val out = exec(deleteSshHostTool(repo), """{"name":"relay"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertTrue(obj["success"]!!.jsonPrimitive.content.toBoolean())
        assertNull(obj["references_cleaned_from"])
    }

    @Test
    fun `deleting selected ACP host clears readiness and same-name recreation does not restore it`() {
        runBlocking {
            repo.upsert(SshHostEntity(name = "relay", host = "relay.example", user = "u", createdAtMs = 1L))
        }
        var settings = Settings().copy(
            acpSubagentEnabled = true,
            acpSubagentHostName = "relay",
            acpSubagentCommand = "agy acp",
        )
        val out = exec(
            deleteSshHostTool(repo) { deletedName ->
                settings = settings.withAcpSubagentHostDeleted(deletedName)
            },
            """{"name":"relay"}""",
        )
        assertTrue(Json.parseToJsonElement(out).jsonObject.getValue("success").jsonPrimitive.content.toBoolean())
        assertFalse(settings.acpSubagentEnabled)
        assertEquals("", settings.acpSubagentHostName)
        runBlocking {
            repo.upsert(
                SshHostEntity(name = "relay", host = "relay-new.example", user = "u", createdAtMs = 2L),
            )
            assertFalse(
                acpConfigReady(
                    settings.acpSubagentHostName,
                    settings.acpSubagentCommand,
                    repo.getAll().map { it.name },
                ),
            )
        }
    }

    @Test
    fun `post-delete settings sync failure is reported without failing the delete`() {
        runBlocking {
            repo.upsert(SshHostEntity(name = "relay", host = "relay.example", user = "u", createdAtMs = 1L))
        }
        val out = exec(
            deleteSshHostTool(repo) { throw IllegalStateException("settings write failed") },
            """{"name":"relay"}""",
        )
        val obj = Json.parseToJsonElement(out).jsonObject
        assertTrue(obj.getValue("success").jsonPrimitive.content.toBoolean())
        assertTrue(obj.getValue("settings_sync_failed").jsonPrimitive.content.toBoolean())
        assertNull(runBlocking { repo.getByName("relay") })
    }


    @Test
    fun `partial edit adds fallback addresses and keeps credentials`() {
        runBlocking {
            repo.upsert(SshHostEntity(
                name = "eos", host = "159.195.170.7", user = "deploy",
                vaultCredentialRef = "eos-key", createdAtMs = 1L,
            ))
        }
        val out = exec(
            saveSshHostTool(repo),
            """{"name":"eos","fallback_addresses":["159.195.177.191","[2a05:8907:10::1bf]:22"]}""",
        )
        assertTrue(Json.parseToJsonElement(out).jsonObject.getValue("success").jsonPrimitive.content.toBoolean())
        val saved = requireNotNull(runBlocking { repo.getByName("eos") })
        assertEquals("159.195.170.7", saved.host)
        assertEquals("deploy", saved.user)
        assertEquals("eos-key", saved.vaultCredentialRef)
        assertEquals(
            listOf("159.195.170.7" to 22, "159.195.177.191" to 22, "2a05:8907:10::1bf" to 22),
            saved.dialTargets(),
        )
    }

    @Test
    fun `partial edit can point at vault credential and clear fallbacks`() {
        runBlocking {
            repo.upsert(SshHostEntity(
                name = "eos", host = "h.example", user = "u", password = "pw",
                fallbackAddressesJson = "[{\"host\":\"10.0.0.2\"}]", createdAtMs = 1L,
            ))
        }
        exec(saveSshHostTool(repo), """{"name":"eos","vault_credential":"my-key","fallback_addresses":[]}""")
        val saved = requireNotNull(runBlocking { repo.getByName("eos") })
        assertEquals("my-key", saved.vaultCredentialRef)
        assertNull(saved.password)
        assertNull(saved.fallbackAddressesJson)
    }

@Test
    fun `partial edit preserves encrypted secrets when keystore key is unavailable`() {
        runBlocking {
            repo.upsert(
                SshHostEntity(
                    name = "sealed",
                    host = "192.0.2.10",
                    user = "deploy",
                    password = "synthetic-password",
                    privateKey = "synthetic-private-key",
                    passphrase = "synthetic-passphrase",
                    title = "Synthetic host",
                    createdAtMs = 1L,
                ),
            )
        }
        val before = requireNotNull(dao.rawByName("sealed"))
        assertTrue(before.password!!.startsWith("enc:v1:"))
        assertTrue(before.privateKey!!.startsWith("enc:v1:"))
        assertTrue(before.passphrase!!.startsWith("enc:v1:"))

        // 密钥不可用时不碰凭证的部分编辑照常保存，密文字段原样保留不清空。
        SyntheticSettingsKeyStore.unavailable = true
        val out = exec(
            saveSshHostTool(repo),
            """{"name":"sealed","fallback_addresses":["192.0.2.11"]}""",
        )

        assertTrue(
            Json.parseToJsonElement(out).jsonObject.getValue("success")
                .jsonPrimitive.content.toBoolean(),
        )
        val after = requireNotNull(dao.rawByName("sealed"))
        assertEquals(before.password, after.password)
        assertEquals(before.privateKey, after.privateKey)
        assertEquals(before.passphrase, after.passphrase)
        assertEquals("Synthetic host", after.title)
        assertEquals("192.0.2.11", after.fallbackAddresses().single().host)

        SyntheticSettingsKeyStore.unavailable = false
        val restored = requireNotNull(runBlocking { repo.getByName("sealed") })
        assertEquals("synthetic-password", restored.password)
        assertEquals("synthetic-private-key", restored.privateKey)
        assertEquals("synthetic-passphrase", restored.passphrase)
    }

    @Test
    fun `invalid fallback address is rejected and stores nothing new`() {
        runBlocking {
            repo.upsert(SshHostEntity(name = "eos", host = "h.example", user = "u", createdAtMs = 1L))
        }
        val out = exec(saveSshHostTool(repo), """{"name":"eos","fallback_addresses":["bad host!"]}""")
        assertEquals("invalid_argument", errorOf(out))
        assertNull(runBlocking { repo.getByName("eos") }?.fallbackAddressesJson)
    }

    @Test
    fun `new host without host or user is still rejected`() {
        val out = exec(saveSshHostTool(repo), """{"name":"newbie"}""")
        assertEquals("invalid_argument", errorOf(out))
        assertNull(runBlocking { repo.getByName("newbie") })
    }

    @Test
    fun `list shows fallback addresses and vault credential name`() {
        runBlocking {
            repo.upsert(SshHostEntity(
                name = "eos", host = "159.195.170.7", user = "deploy",
                vaultCredentialRef = "eos-key",
                fallbackAddressesJson = "[{\"host\":\"159.195.177.191\"}]",
                createdAtMs = 1L,
            ))
        }
        val out = exec(listSshHostsTool(repo), "{}")
        val host = Json.parseToJsonElement(out).jsonObject.getValue("hosts").jsonArray[0].jsonObject
        assertEquals("eos-key", host.getValue("vault_credential").jsonPrimitive.content)
        assertEquals(
            listOf("159.195.177.191:22"),
            host.getValue("fallback_addresses").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    private class FakeSshHostDao : SshHostDao {
        private val store = LinkedHashMap<String, SshHostEntity>()
        override suspend fun getAll(): List<SshHostEntity> = store.values.sortedBy { it.name }
        override suspend fun getByName(name: String): SshHostEntity? = store[name]
        fun rawByName(name: String): SshHostEntity? = store[name]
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
            val existing = store[name] ?: return 0
            store[name] = existing.copy(lastConnectedAtMs = atMs, lastConnectedAddress = address, lastConnectionOk = ok)
            return 1
        }
    }
}
