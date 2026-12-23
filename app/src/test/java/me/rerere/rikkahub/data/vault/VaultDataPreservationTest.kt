package me.rerere.rikkahub.data.vault

import android.app.Application
import android.content.Context
import android.os.Looper
import java.security.Security
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 凭证库数据保全契约：导出往返不丢 meta、改名不丢字段、生成/占位不静默覆盖、
 * 清空后缓存不可解析且留审计。
 *
 * 样例值一律使用 `example-*` 假值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VaultDataPreservationTest {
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

    @After
    fun tearDown() {
        ProviderKeyRefs.resolve = null
        ProviderKeyRefs.onExpanded = null
        VaultProviderKeyRefs.replaceCacheForTest(emptyMap())
        SecretMasker.clearCache()
        ProviderCredentialCipher.clearDegradedStateForTest()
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
        check(task.isCompleted) { "operation timed out" }
        return runBlocking { task.await() }
    }

    private class FakeVaultDao : VaultCredentialDao {
        val store = LinkedHashMap<String, VaultCredentialEntity>()
        private var nextId = 1L

        override suspend fun getAll(): List<VaultCredentialEntity> =
            store.values.sortedWith(compareBy({ it.grp }, { it.name }))

        override suspend fun getCredentialNameProjections(): List<me.rerere.rikkahub.data.db.dao.CredentialNameProjection> =
            store.values.map { me.rerere.rikkahub.data.db.dao.CredentialNameProjection(it.name, it.metaJson) }

        override suspend fun getByName(name: String): VaultCredentialEntity? = store[name]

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
        val rows = mutableListOf<VaultAuditLogEntity>()
        var failInsert = false

        override suspend fun getRecent(limit: Int): List<VaultAuditLogEntity> = rows.take(limit)
        override suspend fun queryAudit(
            credential: String,
            action: String,
            sinceMs: Long,
            limit: Int,
        ): List<VaultAuditLogEntity> = rows

        override suspend fun insert(entry: VaultAuditLogEntity) {
            check(!failInsert) { "audit insert failed" }
            rows += entry
        }

        override suspend fun deleteOlderThan(cutoffMs: Long, protectedActions: List<String>) = Unit
        override suspend fun trimTo(keep: Int, protectedActions: List<String>) = Unit
        override suspend fun count(): Int = rows.size
        override suspend fun findRollupTarget(
            credentialName: String,
            caller: String,
            action: String,
            conversationId: String?,
            sinceMs: Long,
        ): VaultAuditLogEntity? = null

        override suspend fun bumpCount(id: Long, nowMs: Long): Int = 0
        override suspend fun clearAll() = rows.clear()
    }

    private fun repository(dao: FakeVaultDao, audit: FakeAuditDao = FakeAuditDao()) =
        CredentialVaultRepository(
            dao = dao,
            auditDao = audit,
            vaultPreferences = VaultPreferences(context),
            fingerprintKeyProvider = { SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256") },
        )

    private val fullMeta = mapOf(
        "endpoint" to "https://api.example.com/v1",
        "header" to "Authorization",
        "username" to "example-user",
        "account" to "example@example.com",
        "region" to "example-region",
        "custom.note" to "example-note",
    )

    private fun seedEntry(
        dao: FakeVaultDao,
        repo: CredentialVaultRepository,
        name: String = "EXAMPLE_KEY",
        value: String = "example-value-0001",
    ) {
        perform {
            repo.save(
                name = name,
                value = value,
                description = "example description",
                group = "AI",
                publicKey = "",
                type = CredentialType.API_KEY,
                metaJson = CredentialMeta.encode(fullMeta),
            )
        }
        assertTrue(dao.store.containsKey(name))
    }

    // ── 导出往返 ──────────────────────────────────────────────

    @Test
    fun `entity toQuad carries meta and strips device fingerprint and unknown keys`() {
        val entity = VaultCredentialEntity(
            name = "EXAMPLE_KEY",
            description = "example description",
            grp = "AI",
            type = CredentialType.API_KEY,
            metaJson = CredentialMeta.encode(fullMeta + ("value_fp" to "0123456789abcdef")),
            valueEncrypted = "example-cipher",
            valueLength = 18,
        )
        val quad = entity.toQuad("example-value-0001")
        assertEquals(fullMeta, CredentialMeta.decode(quad.metaJson))

        val dirty = entity.copy(metaJson = """{"endpoint":"https://api.example.com","secret":"example-nope"}""")
        assertEquals(
            mapOf("endpoint" to "https://api.example.com"),
            CredentialMeta.decode(dirty.toQuad("example-value-0001").metaJson),
        )
        assertEquals("", entity.copy(metaJson = "not-json").toQuad("example-value-0001").metaJson)
        assertEquals("", entity.copy(metaJson = "").toQuad("example-value-0001").metaJson)
    }

    @Test
    fun `all four export formats round trip meta from entity`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        val entry = dao.store.getValue("EXAMPLE_KEY")
        val quad = entry.toQuad(repo.decryptValue(entry)!!)

        val vaultBack = VaultExporter.importEntries(
            VaultExporter.exportWithGroups("example-passphrase-0001", listOf(quad)),
            "example-passphrase-0001",
        ).single()
        assertEquals(fullMeta, CredentialMeta.decode(vaultBack.metaJson))

        val loadCredsBack = CredentialImporter.parse(VaultExporter.toLoadCreds(listOf(quad))).single()
        assertEquals(fullMeta, CredentialMeta.decode(loadCredsBack.metaJson))

        val csvBack = VaultFormats.fromCsv(VaultFormats.toCsv(listOf(quad))).single().toParsedEntry()
        assertEquals(fullMeta, CredentialMeta.decode(csvBack.metaJson))

        val bitwardenBack = VaultFormats.fromBitwarden(VaultFormats.toBitwarden(listOf(quad)))
            .single().toParsedEntry()
        assertEquals(fullMeta, CredentialMeta.decode(bitwardenBack.metaJson))
    }

    @Test
    fun `import with illegal or foreign meta keeps existing meta and fingerprint`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        val before = dao.store.getValue("EXAMPLE_KEY")
        val beforeFp = CredentialMeta.decode(before.metaJson)["value_fp"]
        assertTrue(!beforeFp.isNullOrBlank())

        // 值留空 + 非法 meta：已有 meta 与指纹原样保留
        perform {
            repo.importEntries(
                listOf(
                    CredentialImporter.ParsedEntry(
                        name = "EXAMPLE_KEY",
                        value = "",
                        description = "",
                        group = "",
                        metaJson = "not-json{{{",
                    ),
                ),
            )
        }
        var after = dao.store.getValue("EXAMPLE_KEY")
        assertEquals(before.metaJson, after.metaJson)
        assertEquals("example-value-0001", repo.decryptValue(after))

        // 值留空 + 带别台设备指纹的 meta：用导入 meta，但指纹换回本机的
        perform {
            repo.importEntries(
                listOf(
                    CredentialImporter.ParsedEntry(
                        name = "EXAMPLE_KEY",
                        value = "",
                        description = "",
                        group = "",
                        metaJson = CredentialMeta.encode(
                            mapOf("endpoint" to "https://other.example.com", "value_fp" to "ffffffffffffffff"),
                        ),
                    ),
                ),
            )
        }
        after = dao.store.getValue("EXAMPLE_KEY")
        val meta = CredentialMeta.decode(after.metaJson)
        assertEquals("https://other.example.com", meta["endpoint"])
        assertEquals(beforeFp, meta["value_fp"])

        // 白名单外键不落库
        perform {
            repo.importEntries(
                listOf(
                    CredentialImporter.ParsedEntry(
                        name = "EXAMPLE_OTHER",
                        value = "example-value-0002",
                        description = "",
                        group = "AI",
                        metaJson = """{"endpoint":"https://api.example.com","secret":"example-nope"}""",
                    ),
                ),
            )
        }
        val otherMeta = CredentialMeta.decode(dao.store.getValue("EXAMPLE_OTHER").metaJson)
        assertEquals("https://api.example.com", otherMeta["endpoint"])
        assertFalse(otherMeta.containsKey("secret"))
    }

    // ── 改名 ──────────────────────────────────────────────────

    @Test
    fun `rename with blank value override keeps value and every field`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        val createdAt = dao.store.getValue("EXAMPLE_KEY").createdAt

        val outcome = perform {
            repo.renameEntry("EXAMPLE_KEY", "EXAMPLE_RENAMED", valueOverride = "") { 3 }
        }
        assertEquals(VaultRenameOutcome.Renamed(3), outcome)
        assertNull(dao.store["EXAMPLE_KEY"])
        val renamed = dao.store.getValue("EXAMPLE_RENAMED")
        assertEquals("example-value-0001", repo.decryptValue(renamed))
        assertEquals("example description", renamed.description)
        assertEquals("AI", renamed.grp)
        assertEquals(CredentialType.API_KEY, renamed.type)
        assertEquals(createdAt, renamed.createdAt)
        assertEquals(fullMeta, CredentialMeta.decode(renamed.metaJson) - "value_fp")
    }

    @Test
    fun `rename to same name and to existing name changes nothing`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        seedEntry(dao, repo, name = "EXAMPLE_OTHER", value = "example-value-0002")

        assertEquals(
            VaultRenameOutcome.SameName,
            perform { repo.renameEntry("EXAMPLE_KEY", "EXAMPLE_KEY") },
        )
        val conflict = perform { repo.renameEntry("EXAMPLE_KEY", "EXAMPLE_OTHER") }
        assertTrue(conflict is VaultRenameOutcome.TargetExists)
        assertEquals("example-value-0001", repo.decryptValue(dao.store.getValue("EXAMPLE_KEY")))
        assertEquals("example-value-0002", repo.decryptValue(dao.store.getValue("EXAMPLE_OTHER")))
        assertEquals(fullMeta, CredentialMeta.decode(dao.store.getValue("EXAMPLE_KEY").metaJson) - "value_fp")
    }

    @Test
    fun `rename with undecryptable source aborts and keeps source`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        dao.store["EXAMPLE_KEY"] = dao.store.getValue("EXAMPLE_KEY")
            .copy(valueEncrypted = "example-not-a-cipher")

        val outcome = perform { repo.renameEntry("EXAMPLE_KEY", "EXAMPLE_RENAMED") }
        assertEquals(VaultRenameOutcome.DecryptFailed, outcome)
        assertTrue(dao.store.containsKey("EXAMPLE_KEY"))
        assertNull(dao.store["EXAMPLE_RENAMED"])
    }

    @Test
    fun `rename placeholder and sync failure keeps both entries`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        perform {
            repo.insertNew(
                name = "EXAMPLE_PLACEHOLDER",
                value = "",
                description = "example placeholder",
                group = "Other",
                metaJson = CredentialMeta.encode(mapOf("account" to "example@example.com")),
            )
        }
        val outcome = perform { repo.renameEntry("EXAMPLE_PLACEHOLDER", "EXAMPLE_FILLED_LATER") }
        assertTrue(outcome is VaultRenameOutcome.Renamed)
        val renamed = dao.store.getValue("EXAMPLE_FILLED_LATER")
        assertEquals("example placeholder", renamed.description)
        assertEquals(
            "example@example.com",
            CredentialMeta.decode(renamed.metaJson)["account"],
        )

        seedEntry(dao, repo)
        val partial = perform {
            repo.renameEntry("EXAMPLE_KEY", "EXAMPLE_RENAMED") { error("example sync failure") }
        }
        assertTrue(partial is VaultRenameOutcome.PartialSync)
        assertTrue(dao.store.containsKey("EXAMPLE_KEY"))
        assertTrue(dao.store.containsKey("EXAMPLE_RENAMED"))
        // 部分同步后同名重试可续做
        val retry = perform { repo.renameEntry("EXAMPLE_KEY", "EXAMPLE_RENAMED") { 1 } }
        assertEquals(VaultRenameOutcome.Renamed(1), retry)
        assertNull(dao.store["EXAMPLE_KEY"])
    }

    // ── 生成 / 占位不静默覆盖 ─────────────────────────────────

    @Test
    fun `insertNew refuses existing name instead of overwriting`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        try {
            perform {
                repo.insertNew(
                    name = "EXAMPLE_KEY",
                    value = "example-value-9999",
                    description = "example overwrite attempt",
                    group = "Other",
                )
            }
            fail("insertNew should refuse an existing name")
        } catch (expected: IllegalStateException) {
            // 预期：明确拒绝
        }
        val kept = dao.store.getValue("EXAMPLE_KEY")
        assertEquals("example-value-0001", repo.decryptValue(kept))
        assertEquals("example description", kept.description)
    }

    @Test
    fun `prepare tool refuses existing entry and keeps its fields`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        seedEntry(dao, repo)
        val tool = vaultCredentialPrepareTool(repo)
        val params = kotlinx.serialization.json.buildJsonObject {
            put("name", kotlinx.serialization.json.JsonPrimitive("EXAMPLE_KEY"))
            put("description", kotlinx.serialization.json.JsonPrimitive("example replacement"))
            put("group", kotlinx.serialization.json.JsonPrimitive("Other"))
        }
        val result = perform { tool.execute(params) }
        val text = (result.single() as UIMessagePart.Text).text
        assertTrue(text.contains("already exists"))
        val kept = dao.store.getValue("EXAMPLE_KEY")
        assertEquals("example description", kept.description)
        assertEquals("AI", kept.grp)
        assertEquals("example-value-0001", repo.decryptValue(kept))
    }

    // ── 清空全库 ──────────────────────────────────────────────

    @Test
    fun `clearAll drops caches and writes audit receipt`() {
        val dao = FakeVaultDao()
        val audit = FakeAuditDao()
        val repo = repository(dao, audit)
        seedEntry(dao, repo)
        perform { VaultProviderKeyRefs.refresh(repo) }
        assertTrue(VaultProviderKeyRefs.canResolve("EXAMPLE_KEY"))
        assertEquals("example-value-0001", VaultProviderKeyRefs.resolveOrNull("\$\$EXAMPLE_KEY"))
        perform { SecretMasker.refresh(repo) }

        val removed = perform { repo.clearAll() }
        assertEquals(1, removed)
        assertTrue(dao.store.isEmpty())
        assertFalse(VaultProviderKeyRefs.canResolve("EXAMPLE_KEY"))
        assertNull(VaultProviderKeyRefs.resolveOrNull("\$\$EXAMPLE_KEY"))
        assertTrue(SecretMasker.cachedRules.isEmpty())
        assertTrue(audit.rows.any { it.action == "vault_cleared" })
    }

    @Test
    fun `clearAll keeps vault intact when receipt cannot be written`() {
        val dao = FakeVaultDao()
        val audit = FakeAuditDao()
        val repo = repository(dao, audit)
        seedEntry(dao, repo)
        audit.failInsert = true
        try {
            perform { repo.clearAll() }
            fail("clearAll must fail when the audit receipt cannot be written")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("audit insert failed"))
        }
        assertTrue(dao.store.isNotEmpty())
    }

    @Test
    fun `clearAudit leaves exactly the receipt`() {
        val dao = FakeVaultDao()
        val audit = FakeAuditDao()
        val repo = repository(dao, audit)
        audit.rows += VaultAuditLogEntity(
            credentialName = "EXAMPLE_KEY",
            caller = "manual",
            action = "view",
        )
        perform { repo.clearAudit() }
        assertEquals(1, audit.rows.size)
        assertEquals("audit_cleared", audit.rows.single().action)
    }

    @Test
    fun `normalizePublicKey keeps blank and unparsable values unchanged`() {
        assertEquals("", normalizePublicKey(""))
        assertEquals("   ", normalizePublicKey("   "))
        // 解析不了的原样保留（不静默丢用户数据，由使用侧报具体原因）
        assertEquals("example-not-a-key", normalizePublicKey("example-not-a-key"))
    }

    // ── .vault 恢复 ───────────────────────────────────────────

    @Test
    fun `vault restore keeps names that differ only by a trailing underscore`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        val result = perform {
            repo.restoreVaultBackup(
                listOf(
                    VaultExporter.Quad("TOKEN", "example-value-a", "", "Other"),
                    VaultExporter.Quad("TOKEN_", "example-value-b", "", "Other"),
                ),
            )
        }
        assertEquals(2, result.succeeded)
        assertTrue(result.failedNames.isEmpty())
        assertEquals("example-value-a", repo.decryptValue(dao.store.getValue("TOKEN")))
        assertEquals("example-value-b", repo.decryptValue(dao.store.getValue("TOKEN_")))
    }

    @Test
    fun `vault restore reports normalized name collisions without overwriting`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        val result = perform {
            repo.restoreVaultBackup(
                listOf(
                    VaultExporter.Quad("api-key", "example-value-a", "", "Other"),
                    VaultExporter.Quad("API_KEY", "example-value-b", "", "Other"),
                    VaultExporter.Quad("GOOD_TOKEN", "example-value-c", "", "Other"),
                ),
            )
        }
        // 多对一映射的两条都不写，冲突如实回报；无关条目照常恢复。
        assertEquals(1, result.succeeded)
        assertEquals(listOf("api-key", "API_KEY"), result.failedNames)
        assertFalse(dao.store.containsKey("API_KEY"))
        assertEquals("example-value-c", repo.decryptValue(dao.store.getValue("GOOD_TOKEN")))
    }

    @Test
    fun `vault restore normalizes a single non-conforming name`() {
        val dao = FakeVaultDao()
        val repo = repository(dao)
        val result = perform {
            repo.restoreVaultBackup(
                listOf(VaultExporter.Quad("my token", "example-value-a", "", "Other")),
            )
        }
        assertEquals(1, result.succeeded)
        assertTrue(result.failedNames.isEmpty())
        assertEquals("example-value-a", repo.decryptValue(dao.store.getValue("MY_TOKEN")))
    }

    @Test
    fun `reference counting counts text and exact name fields once per name`() {
        val fields = listOf(
            VaultReferenceField("provider", "\$\$EXAMPLE_KEY and \$\$EXAMPLE_KEY.endpoint"),
            VaultReferenceField("mcp", "EXAMPLE_KEY", exactName = true),
            VaultReferenceField("other", "\$\$EXAMPLE_OTHER"),
            VaultReferenceField("blank", "", exactName = true),
        )
        assertEquals(2, countVaultReferences(fields, setOf("EXAMPLE_KEY")))
        assertEquals(3, countVaultReferences(fields, setOf("EXAMPLE_KEY", "EXAMPLE_OTHER")))
        assertEquals(0, countVaultReferences(fields, emptySet()))
    }
}
