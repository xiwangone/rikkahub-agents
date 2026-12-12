package me.rerere.rikkahub.data.sync

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import java.io.File
import java.security.Security
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsKeyStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsSecurityProvider
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * C4 regression: when one logical section fails permanently, the whole staged
 * payload used to be kept, so every startup re-applied the sections that had
 * already succeeded — providers were reset to the backup snapshot and deleted
 * SSH hosts / scheduled jobs came back. Only the failed sections are kept now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class PendingLogicalApplyTest {

    private lateinit var securityProvider: SyntheticSettingsSecurityProvider
    private lateinit var workers: CoroutineScope
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var settingsStore: SettingsStore
    private lateinit var db: AppDatabase
    private lateinit var settingsFile: File

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        securityProvider = SyntheticSettingsSecurityProvider()
        Security.insertProviderAt(securityProvider, 1)
        SyntheticSettingsKeyStore.key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SyntheticSettingsKeyStore.unavailable = false
        ProviderCredentialCipher.clearDegradedStateForTest()
        settingsFile = File(context.filesDir, "datastore/pending_logical_test_${System.nanoTime()}.preferences_pb")
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = dataStoreScope, produceFile = { settingsFile })
        settingsStore = SettingsStore(context, AppScope(), dataStore)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        runBlocking { dataStoreScope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin() }
        workers.cancel()
        db.close()
        ProviderCredentialCipher.clearDegradedStateForTest()
        SyntheticSettingsKeyStore.key = null
        SyntheticSettingsKeyStore.unavailable = false
        Security.removeProvider(securityProvider.name)
        if (settingsFile.exists()) settingsFile.delete()
        File(context.noBackupFilesDir, "pending-logical-apply").deleteRecursively()
    }

    private fun <T> perform(block: suspend () -> T): T {
        val task = workers.async { block() }
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(task.isCompleted) { "PendingLogicalApply test operation timed out" }
        return runBlocking { task.await() }
    }

    private fun vaultRepository(): CredentialVaultRepository =
        CredentialVaultRepository(
            db.vaultCredentialDao(),
            db.vaultAuditLogDao(),
            VaultPreferences(context),
        )

    private fun stagedPayloadText(): String {
        val file = File(context.noBackupFilesDir, "pending-logical-apply/payload.enc")
        assertTrue("staged payload must still exist", file.isFile)
        return ProviderCredentialCipher.decrypt(file.readText())
            ?: error("staged payload must decrypt")
    }

    @Test
    fun `damaged provider entry in staged payload applies the intact ones`() {
        val openAiId = kotlin.uuid.Uuid.parse("55555555-5555-4555-8555-555555555555")
        val validJson =
            me.rerere.rikkahub.data.datastore.encodeProvidersFieldEncrypted(
                listOf(
                    me.rerere.ai.provider.ProviderSetting.OpenAI(
                        id = openAiId,
                        name = "StagedOpenAI",
                        baseUrl = "https://staged.example.invalid/v1",
                        apiKey = "synthetic-staged-secret",
                    ),
                ),
            )
        val array = me.rerere.rikkahub.utils.JsonInstant.parseToJsonElement(validJson) as kotlinx.serialization.json.JsonArray
        val damagedJson =
            me.rerere.rikkahub.utils.JsonInstant.encodeToString(
                kotlinx.serialization.json.JsonArray(array + kotlinx.serialization.json.JsonPrimitive("not-a-provider")),
            )
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to damagedJson))

        val outcome = perform {
            PendingLogicalApply.applyPending(
                context,
                settingsStore,
                vaultRepository(),
                SshHostRepository(db.sshHostDao()),
                ScheduledJobRepository(db.scheduledJobDao()),
            )
        }
        assertEquals(PendingLogicalApply.Outcome.APPLIED, outcome)
        assertTrue(perform { settingsStore.settingsFlow.value.providers }.any { it.id == openAiId })
        assertFalse("applied staging must be cleared", File(context.noBackupFilesDir, "pending-logical-apply/payload.enc").exists())
    }

    @Test
    fun `partial failure keeps only the failed section`() {
        // Providers apply cleanly; ssh_hosts is undecodable and fails every time.
        val entries = mapOf(
            "migration/providers.json" to "[]",
            "migration/ssh_hosts.json" to "this is not json",
        )
        PendingLogicalApply.stage(context, entries)

        val outcome = perform {
            PendingLogicalApply.applyPending(
                context,
                settingsStore,
                vaultRepository(),
                SshHostRepository(db.sshHostDao()),
                ScheduledJobRepository(db.scheduledJobDao()),
            )
        }
        assertEquals(PendingLogicalApply.Outcome.FAILED, outcome)

        // The successful providers section was applied (backup state took effect)...
        assertTrue(perform { settingsStore.settingsFlow.value.providers }.isEmpty())
        // ...and is no longer staged: only the failed ssh_hosts section is kept.
        val remaining = stagedPayloadText()
        assertTrue(remaining.contains("ssh_hosts"))
        assertFalse(remaining.contains("providers"))

        // The next launch retries just the failed section instead of replaying
        // the whole payload.
        val retry = perform {
            PendingLogicalApply.applyPending(
                context,
                settingsStore,
                vaultRepository(),
                SshHostRepository(db.sshHostDao()),
                ScheduledJobRepository(db.scheduledJobDao()),
            )
        }
        assertEquals(PendingLogicalApply.Outcome.FAILED, retry)
        assertTrue(stagedPayloadText().contains("ssh_hosts"))
    }

    @Test
    fun `all sections applied clears the staging`() {
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to "[]"))
        val outcome = perform {
            PendingLogicalApply.applyPending(
                context,
                settingsStore,
                vaultRepository(),
                SshHostRepository(db.sshHostDao()),
                ScheduledJobRepository(db.scheduledJobDao()),
            )
        }
        assertEquals(PendingLogicalApply.Outcome.APPLIED, outcome)
        assertFalse(File(context.noBackupFilesDir, "pending-logical-apply/payload.enc").exists())
    }

    @Test
    fun `discardStaged removes the payload and a half-written temp file`() {
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to "[]"))
        val dir = File(context.noBackupFilesDir, "pending-logical-apply")
        assertTrue(File(dir, "payload.enc").isFile)
        File(dir, "payload.tmp").writeText("half-written")

        PendingLogicalApply.discardStaged(context)

        assertFalse(File(dir, "payload.enc").exists())
        assertFalse(File(dir, "payload.tmp").exists())
    }

    @Test
    fun `a failed stage keeps the previously staged payload`() {
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to "[]"))
        assertTrue(stagedPayloadText().contains("providers"))

        SyntheticSettingsKeyStore.unavailable = true
        try {
            PendingLogicalApply.stage(context, mapOf("migration/ssh_hosts.json" to "[]"))
            fail("expected stage to fail while the keystore is unavailable")
        } catch (expected: Throwable) {
            // fail() 抛出的 AssertionError 不能吞：stage 没抛错本身就是失败
            if (expected is AssertionError) throw expected
            // Keystore 加密失败：新逻辑段没暂存进去。旧暂存是否原样保留在 finally 后断言——
            // 此时密钥不可用，解密本身也会失败。
        } finally {
            SyntheticSettingsKeyStore.unavailable = false
        }
        val remaining = stagedPayloadText()
        assertTrue(remaining.contains("providers"))
        assertFalse(remaining.contains("ssh_hosts"))
    }

    private fun applyPendingNow(): PendingLogicalApply.Outcome = perform {
        PendingLogicalApply.applyPending(
            context,
            settingsStore,
            vaultRepository(),
            SshHostRepository(db.sshHostDao()),
            ScheduledJobRepository(db.scheduledJobDao()),
        )
    }

    private fun seedLocalProvider(): kotlin.uuid.Uuid {
        val localId = kotlin.uuid.Uuid.parse("88888888-8888-4888-8888-888888888888")
        perform {
            settingsStore.update { current ->
                current.copy(
                    providers = listOf(
                        me.rerere.ai.provider.ProviderSetting.OpenAI(
                            id = localId,
                            name = "LocalOpenAI",
                            baseUrl = "https://local.example.invalid/v1",
                            apiKey = "synthetic-local-secret",
                        ),
                    ),
                )
            }
        }
        return localId
    }

    // B3 回归：整段解析失败 / 全部条目解不出时不能把本机提供商清空并报成功。
    @Test
    fun `unparseable providers section fails and keeps local providers and staging`() {
        val localId = seedLocalProvider()
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to "[{\"truncated"))

        assertEquals(PendingLogicalApply.Outcome.FAILED, applyPendingNow())
        assertTrue(perform { settingsStore.settingsFlow.value.providers }.any { it.id == localId })
        assertTrue(stagedPayloadText().contains("providers"))
    }

    @Test
    fun `providers section whose every entry is undecodable fails and keeps local providers`() {
        val localId = seedLocalProvider()
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to "[\"not-a-provider\", 42]"))

        assertEquals(PendingLogicalApply.Outcome.FAILED, applyPendingNow())
        assertTrue(perform { settingsStore.settingsFlow.value.providers }.any { it.id == localId })
        assertTrue(stagedPayloadText().contains("providers"))
    }

    @Test
    fun `blank providers section fails instead of clearing providers`() {
        val localId = seedLocalProvider()
        PendingLogicalApply.stage(context, mapOf("migration/providers.json" to "   "))

        assertEquals(PendingLogicalApply.Outcome.FAILED, applyPendingNow())
        assertTrue(perform { settingsStore.settingsFlow.value.providers }.any { it.id == localId })
    }
}
