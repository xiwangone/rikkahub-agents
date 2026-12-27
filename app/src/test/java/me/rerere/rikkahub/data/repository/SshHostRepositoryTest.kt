package me.rerere.rikkahub.data.repository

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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P2-8 解密失败语义（Robolectric + 合成 Keystore）：
 * - 单主机读取解不开时抛 [UndecryptableCredentialException]，文案明确写「凭证无法解密」，
 *   密文原文绝不作为密码返回（旧 `?: this` 回退会把 `enc:...` 当密码发出）；
 * - 密钥轮换（模拟卸载重装/跨设备恢复导致 Keystore 密钥丢失）后同样抛错；
 * - 列表读取宽容：解不开的主机仍在列表里、密文原文保留（供展示/备份/引用扫描），
 *   但同一主机走单主机读取时抛错——宽容只适用于列表路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class SshHostRepositoryTest {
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
    fun `plaintext password passes through unchanged`() = runBlocking {
        dao.upsert(SshHostEntity(name = "plain-host", host = "203.0.113.1", user = "tester", createdAtMs = 0L, password = "plain-pw-1001"))
        assertEquals("plain-pw-1001", repo.getByName("plain-host")?.password)
    }

    @Test
    fun `invalid ciphertext throws explicit error on single-host read`() = runBlocking {
        val badCipher = "enc:v1:!!!not-base64!!!"
        dao.upsert(SshHostEntity(name = "bad-host", host = "203.0.113.2", user = "tester", createdAtMs = 0L, password = badCipher))
        try {
            repo.getByName("bad-host")
            fail("expected UndecryptableCredentialException")
        } catch (e: UndecryptableCredentialException) {
            assertTrue(e.message!!.contains("cannot be decrypted"))
            assertFalse(e.message!!.contains(badCipher))
            assertEquals("bad-host", e.hostName)
            assertEquals("password", e.field)
        }
        // 同一主机走 getByHost 同样抛错
        try {
            repo.getByHost("203.0.113.2")
            fail("expected UndecryptableCredentialException")
        } catch (e: UndecryptableCredentialException) {
            assertTrue(e.message!!.contains("cannot be decrypted"))
        }
        // 同一主机走 getByHostAndPort 同样抛错
        try {
            repo.getByHostAndPort("203.0.113.2", 22)
            fail("expected UndecryptableCredentialException")
        } catch (e: UndecryptableCredentialException) {
            assertTrue(e.message?.contains("cannot be decrypted") == true)
        }
    }

    @Test
    fun `getByHostAndPort matches host and port exactly`() = runBlocking {
        repo.upsert(SshHostEntity(name = "linux-host", host = "203.0.113.9", port = 22, user = "tester", platform = "LINUX", createdAtMs = 0L))
        repo.upsert(SshHostEntity(name = "windows-host", host = "203.0.113.9", port = 2222, user = "tester", platform = "WINDOWS", createdAtMs = 0L))
        assertEquals("linux-host", repo.getByHostAndPort("203.0.113.9", 22)?.name)
        assertEquals("windows-host", repo.getByHostAndPort("203.0.113.9", 2222)?.name)
        assertNull(repo.getByHostAndPort("203.0.113.9", 2200))
        assertNull(repo.getByHostAndPort("203.0.113.10", 22))
    }

    @Test
    fun `round-trip encrypts on disk and decrypts on read`() = runBlocking {
        val password = "roundtrip-pw-1002-unique"
        repo.upsert(SshHostEntity(name = "rt-host", host = "203.0.113.3", user = "tester", createdAtMs = 0L, password = password))
        val stored = dao.getByName("rt-host")?.password.orEmpty()
        assertTrue(stored.startsWith("enc:v1:"))
        assertNotEquals(password, stored)
        assertEquals(password, repo.getByName("rt-host")?.password)
    }

    @Test
    fun `key loss throws instead of returning ciphertext as password`() = runBlocking {
        val password = "keyloss-pw-1003-unique"
        repo.upsert(SshHostEntity(name = "kl-host", host = "203.0.113.4", user = "tester", createdAtMs = 0L, password = password))
        assertEquals(password, repo.getByName("kl-host")?.password)
        // 模拟 Keystore 密钥丢失（卸载重装/跨设备恢复）：轮换合成密钥
        SyntheticSettingsKeyStore.key = newKey()
        try {
            repo.getByName("kl-host")
            fail("expected UndecryptableCredentialException after key loss")
        } catch (e: UndecryptableCredentialException) {
            assertTrue(e.message!!.contains("cannot be decrypted"))
            assertFalse(e.message!!.contains("enc:v1:"))
        }
    }

    @Test
    fun `getAll stays lenient while single-host read throws`() = runBlocking {
        val password = "lenient-pw-1004-unique"
        repo.upsert(SshHostEntity(name = "good-host", host = "203.0.113.5", user = "tester", createdAtMs = 0L, password = "good-pw-1004"))
        repo.upsert(SshHostEntity(name = "broken-host", host = "203.0.113.6", user = "tester", createdAtMs = 0L, password = password))
        SyntheticSettingsKeyStore.key = newKey()
        val all = repo.getAll()
        assertEquals(2, all.size)
        val broken = all.first { it.name == "broken-host" }
        // 列表里保留密文原文（供展示 has_password / 备份 / 引用扫描），不静默丢主机
        assertTrue(broken.password!!.startsWith("enc:v1:"))
        assertTrue(repo.getAll().first { it.name == "good-host" }.password!!.startsWith("enc:v1:"))
        // 但同一主机走连接路径时必须抛错，不能把密文当密码发出
        try {
            repo.getByName("broken-host")
            fail("expected UndecryptableCredentialException")
        } catch (e: UndecryptableCredentialException) {
            assertTrue(e.message!!.contains("cannot be decrypted"))
        }
    }

    @Test
    fun `recordConnectionResult updates last connection fields`() = runBlocking {
        repo.upsert(SshHostEntity(name = "h1", host = "10.0.0.1", user = "tester", createdAtMs = 1000L))
        assertTrue(repo.recordConnectionResult("h1", ok = true, address = "10.0.0.1:22"))
        val after = requireNotNull(repo.getByName("h1"))
        assertEquals("10.0.0.1:22", after.lastConnectedAddress)
        assertEquals(true, after.lastConnectionOk)
        assertTrue((after.lastConnectedAtMs ?: 0L) > 0L)
        // 连接类失败也记（会覆盖上一次的成功），列表状态点据此变红。
        assertTrue(repo.recordConnectionResult("h1", ok = false, address = "10.0.0.2:22"))
        val failed = requireNotNull(repo.getByName("h1"))
        assertEquals("10.0.0.2:22", failed.lastConnectedAddress)
        assertEquals(false, failed.lastConnectionOk)
    }

    @Test
    fun `recordConnectionResult returns false for unknown host`() = runBlocking {
        assertFalse(repo.recordConnectionResult("no-such-host", ok = true, address = "10.0.0.9:22"))
        assertEquals(null, repo.getByName("no-such-host"))
    }

    @Test
    fun `upsert with previousName removes the old row on rename`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1000L))
        repo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1000L),
            previousName = "old",
        )
        assertEquals(null, repo.getByName("old"))
        assertEquals("10.0.0.1", repo.getByName("new")?.host)
    }

    @Test
    fun `upsert with previousName rewrites jumpHost and fallback references to the new name`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        repo.upsert(SshHostEntity(name = "jumper", host = "10.0.0.2", user = "tester", createdAtMs = 2L, jumpHost = "old"))
        repo.upsert(SshHostEntity(name = "fb", host = "10.0.0.3", user = "tester", createdAtMs = 3L, fallbackHostsJson = """["old","other"]"""))
        repo.upsert(SshHostEntity(name = "other", host = "10.0.0.4", user = "tester", createdAtMs = 4L))
        repo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        assertNull(repo.getByName("old"))
        assertEquals("10.0.0.1", repo.getByName("new")?.host)
        // 改名改写引用，不是清掉（与删除语义不同）。
        assertEquals("new", repo.getByName("jumper")?.jumpHost)
        assertEquals("""["new","other"]""", repo.getByName("fb")?.fallbackHostsJson)
        // 未引用旧名的行原样不动。
        assertNull(repo.getByName("other")?.jumpHost)
        assertNull(repo.getByName("other")?.fallbackHostsJson)
    }

    @Test
    fun `upsert with previousName drops the old name when the new name is already a fallback entry`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        // "new" 只是名单里的名字（尚未建主机），不是已存在的主机行，不触发撞名拒绝。
        repo.upsert(SshHostEntity(name = "fb", host = "10.0.0.3", user = "tester", createdAtMs = 3L, fallbackHostsJson = """["old","new"]"""))
        repo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        // 旧名换成新名后与已有的新名重复，只留一个。
        assertEquals("""["new"]""", repo.getByName("fb")?.fallbackHostsJson)
    }

    @Test
    fun `upsert with previousName rewrites the renamed host's own references`() = runBlocking {
        repo.upsert(
            SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L, jumpHost = "old", fallbackHostsJson = """["old"]"""),
        )
        repo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L, jumpHost = "old", fallbackHostsJson = """["old"]"""),
            previousName = "old",
        )
        // 自指的引用同样跟随新名；fallback 只剩自己时改写后仍保留（不是删除场景）。
        assertEquals("new", repo.getByName("new")?.jumpHost)
        assertEquals("""["new"]""", repo.getByName("new")?.fallbackHostsJson)
    }

    @Test
    fun `upsert with previousName leaves malformed fallback JSON untouched`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        dao.upsert(SshHostEntity(name = "messy", host = "10.0.0.2", user = "tester", createdAtMs = 2L, fallbackHostsJson = "[\"old\""))
        repo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        assertEquals("[\"old\"", repo.getByName("messy")?.fallbackHostsJson)
    }

    @Test
    fun `upsert with previousName issues a single renameHost batch call`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        repo.upsert(SshHostEntity(name = "jumper", host = "10.0.0.2", user = "tester", createdAtMs = 2L, jumpHost = "old"))
        dao.renameHostCalls = 0
        repo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        assertEquals(1, dao.renameHostCalls)
        assertEquals("new", repo.getByName("jumper")?.jumpHost)
    }

    @Test
    fun `upsertAll writes every host in one batch call`() = runBlocking {
        val hosts = listOf(
            SshHostEntity(name = "h1", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            SshHostEntity(name = "h2", host = "10.0.0.2", user = "tester", createdAtMs = 2L),
        )
        dao.upsertAllCalls = 0
        repo.upsertAll(hosts)
        assertEquals(1, dao.upsertAllCalls)
        assertEquals("10.0.0.1", repo.getByName("h1")?.host)
        assertEquals("10.0.0.2", repo.getByName("h2")?.host)
        // 空批量不发调用。
        repo.upsertAll(emptyList())
        assertEquals(1, dao.upsertAllCalls)
    }

    @Test
    fun `upsert with previousName refuses to clobber another host`() = runBlocking {
        repo.upsert(SshHostEntity(name = "a", host = "10.0.0.1", user = "tester", createdAtMs = 1000L))
        repo.upsert(SshHostEntity(name = "b", host = "10.0.0.2", user = "tester", createdAtMs = 1000L))
        try {
            repo.upsert(
                SshHostEntity(name = "b", host = "10.0.0.3", user = "tester", createdAtMs = 1000L),
                previousName = "a",
            )
            fail("expected IllegalStateException for name collision")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("already exists") == true)
        }
        // 两行都在，原样未动。
        assertEquals("10.0.0.1", repo.getByName("a")?.host)
        assertEquals("10.0.0.2", repo.getByName("b")?.host)
    }

    @Test
    fun `deleteByName clears jumpHost and fallback references to the deleted host`() = runBlocking {
        repo.upsert(SshHostEntity(name = "b", host = "10.0.1.1", user = "tester", createdAtMs = 1L))
        repo.upsert(SshHostEntity(name = "a", host = "10.0.1.2", user = "tester", createdAtMs = 2L, jumpHost = "b"))
        repo.upsert(SshHostEntity(name = "c", host = "10.0.1.3", user = "tester", createdAtMs = 3L, fallbackHostsJson = """["b","d"]"""))
        repo.upsert(SshHostEntity(name = "d", host = "10.0.1.4", user = "tester", createdAtMs = 4L))
        val result = repo.deleteByName("b")
        assertTrue(result.deleted)
        assertEquals(listOf("a", "c"), result.cleanedReferences)
        assertNull(repo.getByName("b"))
        assertNull(repo.getByName("a")?.jumpHost)
        assertEquals("""["d"]""", repo.getByName("c")?.fallbackHostsJson)
        // 未引用被删主机的行原样不动。
        assertNull(repo.getByName("d")?.jumpHost)
        assertNull(repo.getByName("d")?.fallbackHostsJson)
    }

    @Test
    fun `deleteByName nulls the fallback list when its last entry is removed`() = runBlocking {
        repo.upsert(SshHostEntity(name = "last", host = "10.0.5.1", user = "tester", createdAtMs = 1L))
        repo.upsert(SshHostEntity(name = "only", host = "10.0.5.2", user = "tester", createdAtMs = 2L, fallbackHostsJson = """["last"]"""))
        val result = repo.deleteByName("last")
        assertTrue(result.deleted)
        assertEquals(listOf("only"), result.cleanedReferences)
        assertNull(repo.getByName("only")?.fallbackHostsJson)
    }

    @Test
    fun `deleteByName on an existing host with no references reports deleted true and no cleaned hosts`() = runBlocking {
        repo.upsert(SshHostEntity(name = "solo", host = "10.0.2.1", user = "tester", createdAtMs = 1L))
        val result = repo.deleteByName("solo")
        assertTrue(result.deleted)
        assertEquals(emptyList<String>(), result.cleanedReferences)
        assertNull(repo.getByName("solo"))
    }

    @Test
    fun `deleteByName on a missing name reports deleted false and changes nothing`() = runBlocking {
        repo.upsert(SshHostEntity(name = "kept", host = "10.0.6.1", user = "tester", createdAtMs = 1L, jumpHost = "ghost"))
        val result = repo.deleteByName("ghost")
        assertFalse(result.deleted)
        assertEquals(emptyList<String>(), result.cleanedReferences)
        // 指向不存在名字的旧引用不是本次删除造成的，不顺手改写。
        assertEquals("ghost", repo.getByName("kept")?.jumpHost)
    }

    @Test
    fun `dao deleteByName returns affected row count`() = runBlocking {
        dao.upsert(SshHostEntity(name = "counted", host = "10.0.8.1", user = "tester", createdAtMs = 1L))
        assertEquals(1, dao.deleteByName("counted"))
        assertEquals(0, dao.deleteByName("counted"))
    }

    @Test
    fun `deleteByName leaves malformed fallback JSON untouched`() = runBlocking {
        repo.upsert(SshHostEntity(name = "gone", host = "10.0.3.1", user = "tester", createdAtMs = 1L))
        dao.upsert(SshHostEntity(name = "messy", host = "10.0.3.2", user = "tester", createdAtMs = 2L, fallbackHostsJson = "[\"gone\""))
        val result = repo.deleteByName("gone")
        assertTrue(result.deleted)
        assertEquals(emptyList<String>(), result.cleanedReferences)
        assertEquals("[\"gone\"", repo.getByName("messy")?.fallbackHostsJson)
    }

    @Test
    fun `deleteByName keeps undecryptable secrets of cleaned hosts intact`() = runBlocking {
        repo.upsert(SshHostEntity(name = "target", host = "10.0.4.1", user = "tester", createdAtMs = 1L))
        repo.upsert(SshHostEntity(name = "refs", host = "10.0.4.2", user = "tester", createdAtMs = 2L, password = "refs-pw-1005", jumpHost = "target"))
        val storedBefore = dao.getByName("refs")?.password.orEmpty()
        assertTrue(storedBefore.startsWith("enc:v1:"))
        // 模拟 Keystore 密钥丢失：被清理主机的口令已解不开。
        SyntheticSettingsKeyStore.key = newKey()
        val result = repo.deleteByName("target")
        assertTrue(result.deleted)
        assertEquals(listOf("refs"), result.cleanedReferences)
        // 盘上密文原样未动（没有把密文当明文再加密一遍，也没有丢掉）。
        assertEquals(storedBefore, dao.getByName("refs")?.password)
        assertNull(dao.getByName("refs")?.jumpHost)
    }

    @Test
    fun `deleteByName failure propagates to the caller`() = runBlocking {
        repo.upsert(SshHostEntity(name = "doomed", host = "10.0.7.1", user = "tester", createdAtMs = 1L))
        // 只让删除抛错、其余调用原样透传的替身（基类替身不动，避免与其它改动撞上）。
        class ThrowingDeleteDao(delegate: SshHostDao) : SshHostDao by delegate {
            override suspend fun deleteByName(name: String): Int = error("delete failed for test")
        }
        val failingRepo = SshHostRepository(ThrowingDeleteDao(dao))
        try {
            failingRepo.deleteByName("doomed")
            fail("expected deleteByName to throw")
        } catch (_: IllegalStateException) {
            // 仓储层不吞删除失败：列表页的 runCatching 才能报“删除失败”，而不是误报已删。
        }
        // 删除本身没提交，行还在。
        assertNotNull(repo.getByName("doomed"))
    }

    @Test
    fun `rename keeps the stable id and leaves a single row`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "203.0.113.1", user = "tester", createdAtMs = 1L))
        val idBefore = requireNotNull(repo.getByName("old")).id
        // 编辑对话框构造的是新实体（id 为新生成值），身份按 previousName 对齐。
        repo.upsert(
            SshHostEntity(name = "new", host = "203.0.113.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        assertEquals(1, repo.getAll().size)
        assertEquals(idBefore, repo.getByName("new")?.id)
    }

    @Test
    fun `save under the same name updates the same row and keeps its id`() = runBlocking {
        repo.upsert(SshHostEntity(name = "h1", host = "203.0.113.1", user = "tester", createdAtMs = 1L))
        val idBefore = requireNotNull(repo.getByName("h1")).id
        // 保存工具每次构造新实体（新 id）：同名保存必须更新同一行，不能拆行或换 id。
        repo.upsert(SshHostEntity(name = "h1", host = "203.0.113.2", user = "tester", createdAtMs = 2L))
        assertEquals(1, repo.getAll().size)
        assertEquals(idBefore, repo.getByName("h1")?.id)
        assertEquals("203.0.113.2", repo.getByName("h1")?.host)
    }

    @Test
    fun `upsert with a known id and a new name renames and rewrites references`() = runBlocking {
        repo.upsert(SshHostEntity(name = "old", host = "203.0.113.1", user = "tester", createdAtMs = 1L))
        repo.upsert(SshHostEntity(name = "jumper", host = "203.0.113.2", user = "tester", createdAtMs = 2L, jumpHost = "old"))
        val stored = requireNotNull(repo.getByName("old"))
        repo.upsert(stored.copy(name = "new"))
        assertEquals(2, repo.getAll().size)
        assertNull(repo.getByName("old"))
        assertEquals(stored.id, repo.getByName("new")?.id)
        assertEquals("new", repo.getByName("jumper")?.jumpHost)
    }

    @Test
    fun `imported host with a foreign id merges by name and keeps the local id`() = runBlocking {
        repo.upsert(SshHostEntity(name = "h1", host = "203.0.113.1", user = "tester", createdAtMs = 1L))
        val localId = requireNotNull(repo.getByName("h1")).id
        // 逻辑备份导入：异地 id + 同名 → 合并到本地行，本地 id 不变。
        repo.upsert(
            SshHostEntity(id = "foreign-id-0001", name = "h1", host = "203.0.113.9", user = "tester", createdAtMs = 1L),
        )
        assertEquals(1, repo.getAll().size)
        assertEquals(localId, repo.getByName("h1")?.id)
        assertEquals("203.0.113.9", repo.getByName("h1")?.host)
        // 异地 id + 新名 → 新行保留传入 id，跨设备身份延续。
        repo.upsert(
            SshHostEntity(id = "foreign-id-0002", name = "h2", host = "203.0.113.3", user = "tester", createdAtMs = 2L),
        )
        assertEquals("foreign-id-0002", repo.getByName("h2")?.id)
    }

    @Test
    fun `dao upsert refuses a duplicate name instead of overwriting`() = runBlocking {
        dao.upsert(SshHostEntity(name = "h1", host = "203.0.113.1", user = "tester", createdAtMs = 1L))
        try {
            dao.upsert(SshHostEntity(name = "h1", host = "203.0.113.2", user = "tester", createdAtMs = 2L))
            fail("expected upsert conflict for duplicate name")
        } catch (_: IllegalStateException) {
            // 假 DAO 用 check 模拟唯一索引冲突；生产 Room 抛 SQLiteConstraintException。
        }
        assertEquals("203.0.113.1", dao.getByName("h1")?.host)
    }

    @Test
    fun `rename syncs workspace jump host references and delete does not`() = runBlocking {
        val renames = mutableListOf<Pair<String, String>>()
        val syncingRepo = SshHostRepository(dao) { old, new -> renames += old to new }
        syncingRepo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        assertTrue(renames.isEmpty())
        syncingRepo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        assertEquals(listOf("old" to "new"), renames)
        // 删除不清空工作区的跳板引用：清掉等于把流量改成直连，宁可连接时报错。
        syncingRepo.deleteByName("new")
        assertEquals(listOf("old" to "new"), renames)
    }

    @Test
    fun `workspace jump host sync failure is reported and does not roll back rename`() = runBlocking {
        val failingRepo = SshHostRepository(dao) { _, _ -> error("synthetic workspace sync failure") }
        failingRepo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        val failure = runCatching {
            failingRepo.upsert(
                SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
                previousName = "old",
            )
        }.exceptionOrNull()
        // 同步失败必须明示，不能只记日志报保存成功；主机行本身已改名不回滚。
        assertTrue(failure is IllegalStateException)
        assertTrue(failure!!.message.orEmpty().contains("could not be synced"))
        assertNull(failingRepo.getByName("old"))
        assertEquals("10.0.0.1", failingRepo.getByName("new")?.host)
    }

    @Test
    fun `retrying a rename after sync failure reruns sync when row already has new name`() = runBlocking {
        val workspaceRenames = mutableListOf<Pair<String, String>>()
        val acpRenames = mutableListOf<Pair<String, String>>()
        var workspaceAttempts = 0
        val flakyRepo = SshHostRepository(
            dao,
            workspaceJumpHostRenamer = { old, new ->
                workspaceAttempts++
                if (workspaceAttempts == 1) error("synthetic workspace sync failure")
                workspaceRenames += old to new
            },
            acpHostRenamer = { old, new -> acpRenames += old to new },
        )
        val original = SshHostEntity(
            id = "host-1",
            name = "old",
            host = "10.0.0.1",
            user = "tester",
            createdAtMs = 1L,
        )
        flakyRepo.upsert(original)
        val renamed = original.copy(name = "new")
        val failure = runCatching {
            flakyRepo.upsert(renamed, previousName = "old")
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertNull(flakyRepo.getByName("old"))
        assertEquals("10.0.0.1", flakyRepo.getByName("new")?.host)
        // Retry with the same previousName and stable id: the row already
        // carries the new name, but both reference syncs must run again.
        flakyRepo.upsert(renamed, previousName = "old")
        assertEquals(2, workspaceAttempts)
        assertEquals(listOf("old" to "new"), workspaceRenames)
        assertEquals(listOf("old" to "new", "old" to "new"), acpRenames)
        assertEquals("host-1", flakyRepo.getByName("new")?.id)
    }

    @Test
    fun `rename syncs ACP host reference through the repository`() = runBlocking {
        val acpRenames = mutableListOf<Pair<String, String>>()
        val syncingRepo = SshHostRepository(
            dao,
            workspaceJumpHostRenamer = { _, _ -> },
            acpHostRenamer = { old, new -> acpRenames += old to new },
        )
        syncingRepo.upsert(SshHostEntity(name = "old", host = "10.0.0.1", user = "tester", createdAtMs = 1L))
        assertTrue(acpRenames.isEmpty())
        syncingRepo.upsert(
            SshHostEntity(name = "new", host = "10.0.0.1", user = "tester", createdAtMs = 1L),
            previousName = "old",
        )
        assertEquals(listOf("old" to "new"), acpRenames)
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
            val existing = store[name] ?: return 0
            store[name] = existing.copy(lastConnectedAtMs = atMs, lastConnectedAddress = address, lastConnectionOk = ok)
            return 1
        }

        // 批量调用计数（改名原子性测试用）：仓储层改名/批量写回必须只发一次批量调用。
        var renameHostCalls = 0
        var upsertAllCalls = 0
        override suspend fun upsertAll(hosts: List<SshHostEntity>) {
            upsertAllCalls++
            super<SshHostDao>.upsertAll(hosts)
        }
        override suspend fun renameHost(newHost: SshHostEntity, rewrittenHosts: List<SshHostEntity>) {
            renameHostCalls++
            super<SshHostDao>.renameHost(newHost, rewrittenHosts)
        }
    }
}
