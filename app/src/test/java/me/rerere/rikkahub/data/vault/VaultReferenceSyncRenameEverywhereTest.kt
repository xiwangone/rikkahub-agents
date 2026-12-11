package me.rerere.rikkahub.data.vault

import android.app.Application
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.newTestWorkspaceRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsKeyStore
import me.rerere.rikkahub.data.datastore.SyntheticSettingsSecurityProvider
import me.rerere.rikkahub.data.db.dao.SshHostDao
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.security.Security
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * `renameEverywhere` 的端到端契约（Robolectric + 真 SettingsStore）。
 *
 * Backend 的 baseUrl / webBridgePassword 与提供方/模型两级自定义头必须同步改名，
 * 否则调用时带着 `$$旧名` 字面量去鉴权/连端点。
 * 改名期间另一路写设置（新增提供方）不得被快照写回丢掉——锁内
 * 交错是确定性复现：先占住 transformLock 再跑改名，改名的 update 只能排队等锁，
 * 等锁期间提交的改动必须保留。
 * 工作区同步失败必须抛出去（调用方按“部分同步”上报并保留旧条目），
 * 不能被吞成 0 处改动后照常删旧条目。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VaultReferenceSyncRenameEverywhereTest {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeScope: AppScope? = null
    private var activeDataStoreScope: CoroutineScope? = null
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: SettingsStore
    private lateinit var sshHostRepository: SshHostRepository
    private lateinit var telegramBotPreferences: TelegramBotPreferences
    private var securityProvider: SyntheticSettingsSecurityProvider? = null

    private fun <T> perform(block: suspend () -> T): Result<T> {
        val task = workers.async { block() }
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(task.isCompleted) { "Synthetic settings operation timed out" }
        return runCatching { runBlocking { task.await() } }
    }

    private fun stopCollector() {
        activeScope?.let { scope -> perform { scope.coroutineContext[Job]?.cancelAndJoin() }.getOrThrow() }
        activeScope = null
    }

    private fun stopDataStoreScope() {
        activeDataStoreScope?.let { scope -> perform { scope.coroutineContext[Job]?.cancelAndJoin() }.getOrThrow() }
        activeDataStoreScope = null
    }

    private fun emptySshHostDao(): SshHostDao = object : SshHostDao {
        override suspend fun getAll(): List<SshHostEntity> = emptyList()
        override suspend fun getByName(name: String): SshHostEntity? = null
        override suspend fun getById(id: String): SshHostEntity? = null
        override suspend fun getByHost(host: String): SshHostEntity? = null
        override suspend fun getByHostAndPort(host: String, port: Int): SshHostEntity? = null
        override suspend fun upsert(host: SshHostEntity) = Unit
        override suspend fun deleteByName(name: String): Int = 0
        override suspend fun recordConnectionResult(name: String, atMs: Long, address: String, ok: Boolean): Int = 0
    }

    private fun throwingWorkspaceDao(): WorkspaceDAO = object : WorkspaceDAO {
        override fun listFlow() = MutableStateFlow(emptyList<WorkspaceEntity>())
        override suspend fun getById(id: String): WorkspaceEntity? = null
        override suspend fun upsert(workspace: WorkspaceEntity) = Unit
        override suspend fun getAll(): List<WorkspaceEntity> =
            throw IllegalStateException("synthetic workspace store failure")
        override fun getAllSync(): List<WorkspaceEntity> =
            throw IllegalStateException("synthetic workspace store failure")
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setTags(id: String, tags: String, updatedAt: Long) = 0
        override suspend fun deleteById(id: String): Int = 0
    }

    @Before
    fun setup() {
        val provider = SyntheticSettingsSecurityProvider()
        securityProvider = provider
        Security.insertProviderAt(provider, 1)
        SyntheticSettingsKeyStore.key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        SyntheticSettingsKeyStore.unavailable = false
        stopKoin()
        val context: Application = RuntimeEnvironment.getApplication()
        val settingsFile = File(context.filesDir, "datastore/p1-rename-test.preferences_pb")
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        activeDataStoreScope = seedScope
        dataStore = PreferenceDataStoreFactory.create(scope = seedScope, produceFile = { settingsFile })
        perform { dataStore.edit { values -> values.clear() } }.getOrThrow()
        val scope = AppScope()
        activeScope = scope
        store = SettingsStore(context, scope, dataStore)
        assertTrue("seeded store initializes", perform { store.awaitInitialized() }.isSuccess)
        sshHostRepository = SshHostRepository(emptySshHostDao())
        telegramBotPreferences = TelegramBotPreferences(context)
    }

    @After
    fun teardown() {
        runCatching { stopCollector() }
        runCatching { stopDataStoreScope() }
        runCatching { stopKoin() }
        runCatching { workers.cancel() }
        SyntheticSettingsKeyStore.key = null
        SyntheticSettingsKeyStore.unavailable = false
        securityProvider?.let { Security.removeProvider(it.name) }
        securityProvider = null
    }

    private fun seedProviderA() = ProviderSetting.OpenAI(
        name = "seed-a",
        apiKey = "\$\$OLD_NAME",
        customHeaders = listOf(CustomHeader("Authorization", "Bearer \$\$OLD_NAME")),
        models = listOf(
            Model(modelId = "m1", customHeaders = listOf(CustomHeader("X-Model-Token", "Bearer \$\$OLD_NAME"))),
        ),
    )

    private fun seedBackend() = ProviderSetting.Backend(
        name = "seed-backend",
        token = "\$\$OLD_NAME",
        password = "\$\$OLD_NAME",
        baseUrl = "\$\$OLD_NAME.endpoint",
        webBridgePassword = "\$\$OLD_NAME",
        customHeaders = listOf(CustomHeader("X-Backend-Token", "Bearer \$\$OLD_NAME")),
    )

    @Test
    fun `rename rewrites backend endpoint and custom headers end to end`() {
        perform {
            store.update { it.copy(providers = listOf(seedProviderA(), seedBackend())) }
        }.getOrThrow()
        perform {
            store.settingsFlow.first { settings -> settings.providers.any { it.name == "seed-backend" } }
        }.getOrThrow()

        val synced = perform {
            VaultReferenceSync.renameEverywhere(store, sshHostRepository, telegramBotPreferences, "OLD_NAME", "NEW_NAME")
        }.getOrThrow()
        assertTrue("expected at least the seeded references to be renamed, got $synced", synced > 0)

        val final = perform {
            store.settingsFlow.first { settings -> settings.providers.any { it.name == "seed-a" } }
        }.getOrThrow()
        val openAi = final.providers.first { it.name == "seed-a" } as ProviderSetting.OpenAI
        assertEquals("\$\$NEW_NAME", openAi.apiKey)
        assertEquals("Bearer \$\$NEW_NAME", openAi.customHeaders.single().value)
        assertEquals("Bearer \$\$NEW_NAME", openAi.models.single().customHeaders.single().value)
        val backend = final.providers.first { it.name == "seed-backend" } as ProviderSetting.Backend
        assertEquals("\$\$NEW_NAME", backend.token)
        assertEquals("\$\$NEW_NAME", backend.password)
        assertEquals("\$\$NEW_NAME.endpoint", backend.baseUrl)
        assertEquals("\$\$NEW_NAME", backend.webBridgePassword)
        assertEquals("Bearer \$\$NEW_NAME", backend.customHeaders.single().value)
        // locator 口径也不应再找到旧名
        assertFalse(
            final.providers.any { VaultReferenceLocator.mentions(VaultReferenceLocator.providerSecrets(it), "OLD_NAME") },
        )
    }

    @Test
    fun `concurrent provider change during rename is not lost`() {
        perform {
            store.update { it.copy(providers = listOf(seedProviderA())) }
        }.getOrThrow()
        perform {
            store.settingsFlow.first { settings -> settings.providers.any { it.name == "seed-a" } }
        }.getOrThrow()

        // 先占住 transformLock：W1 的 update 在锁内停 800ms，期间提交新增提供方；
        // 改名在锁外排队，等锁期间的提交必须保留，不能被改名前的快照写回丢掉。
        val entered = CountDownLatch(1)
        val providerB = ProviderSetting.OpenAI(name = "concurrent-b", apiKey = "plain-key")
        val holder = workers.launch {
            store.update { current ->
                entered.countDown()
                Thread.sleep(800)
                current.copy(providers = current.providers + providerB)
            }
        }
        assertTrue("writer never entered the update lock", entered.await(10, TimeUnit.SECONDS))
        val synced = perform {
            VaultReferenceSync.renameEverywhere(store, sshHostRepository, telegramBotPreferences, "OLD_NAME", "NEW_NAME")
        }.getOrThrow()
        assertTrue(synced > 0)
        runBlocking { holder.join() }

        val final = perform {
            store.settingsFlow.first { settings -> settings.providers.any { it.name == "concurrent-b" } }
        }.getOrThrow()
        assertTrue("concurrent provider was lost by the rename", final.providers.any { it.name == "concurrent-b" })
        val providerA = final.providers.first { it.name == "seed-a" } as ProviderSetting.OpenAI
        assertEquals("\$\$NEW_NAME", providerA.apiKey)
    }

    @Test
    fun `workspace sync failure is thrown instead of silently counted as zero`() {
        perform {
            store.update { it.copy(providers = listOf(seedProviderA())) }
        }.getOrThrow()
        perform {
            store.settingsFlow.first { settings -> settings.providers.any { it.name == "seed-a" } }
        }.getOrThrow()

        val context: Application = RuntimeEnvironment.getApplication()
        val workspace = newTestWorkspaceRepository(
            baseDir = File(context.cacheDir, "ws-p1-rename"),
            dao = throwingWorkspaceDao(),
            context = context,
        )
        startKoin { modules(module { single<WorkspaceRepository> { workspace.repository } }) }
        try {
            val result = perform {
                runCatching {
                    VaultReferenceSync.renameEverywhere(
                        store,
                        sshHostRepository,
                        telegramBotPreferences,
                        "OLD_NAME",
                        "NEW_NAME",
                    )
                }
            }.getOrThrow()
            val error = result.exceptionOrNull()
                ?: fail("expected renameEverywhere to throw when the workspace sync fails")
            assertTrue(error is IllegalStateException)
            // 失败前 settings 侧已同步（调用方按“部分同步”上报的前提）：提供方引用已改名
            val final = perform {
                store.settingsFlow.first { settings -> settings.providers.any { it.name == "seed-a" } }
            }.getOrThrow()
            val providerA = final.providers.first { it.name == "seed-a" } as ProviderSetting.OpenAI
            assertEquals("\$\$NEW_NAME", providerA.apiKey)
        } finally {
            runCatching { workspace.close() }
            stopKoin()
        }
    }

    @Test
    fun `workspace step is skipped when no repository is available`() {
        // Koin 未启动：取不到工作区仓库，改名照常完成（与调试口令步骤同口径）
        assertTrue(GlobalContext.getOrNull() == null)
        perform {
            store.update { it.copy(providers = listOf(seedProviderA())) }
        }.getOrThrow()
        val synced = perform {
            VaultReferenceSync.renameEverywhere(store, sshHostRepository, telegramBotPreferences, "OLD_NAME", "NEW_NAME")
        }.getOrThrow()
        assertTrue(synced > 0)
    }

    /**
     * 内存 DAO：记录 upsertAll 调用次数；upsertAll 用快照模拟 Room 事务语义
     * （中途失败回滚到调用前状态），验证仓储层只发一次批量调用——真实事务由
     * Room 的 @Transaction 保证，单测只钉“一次全量提交”的调用形状。
     */
    private class RecordingSshHostDao(initial: List<SshHostEntity>) : SshHostDao {
        private val store = initial.associateBy { it.name }.toMutableMap()
        var upsertAllCalls = 0
        var failOnUpsertName: String? = null
        override suspend fun getAll(): List<SshHostEntity> = store.values.sortedBy { it.name }
        override suspend fun getByName(name: String): SshHostEntity? = store[name]
        override suspend fun getById(id: String): SshHostEntity? = store.values.firstOrNull { it.id == id }
        override suspend fun getByHost(host: String): SshHostEntity? = store.values.firstOrNull { it.host == host }
        override suspend fun getByHostAndPort(host: String, port: Int): SshHostEntity? =
            store.values.firstOrNull { it.host == host && it.port == port }
        override suspend fun upsert(host: SshHostEntity) {
            if (host.name == failOnUpsertName) error("synthetic upsert failure for ${host.name}")
            store[host.name] = host
        }
        override suspend fun upsertAll(hosts: List<SshHostEntity>) {
            upsertAllCalls++
            val snapshot = store.toMap()
            try {
                super<SshHostDao>.upsertAll(hosts)
            } catch (e: Throwable) {
                store.clear()
                store.putAll(snapshot)
                throw e
            }
        }
        override suspend fun deleteByName(name: String): Int =
            if (store.remove(name) != null) 1 else 0
        override suspend fun recordConnectionResult(name: String, atMs: Long, address: String, ok: Boolean): Int = 0
    }

    private fun sshHost(name: String, password: String? = null, vaultCredentialRef: String? = null) =
        SshHostEntity(
            name = name,
            host = "10.0.0.${name.filter { it.isDigit() }}",
            user = "tester",
            createdAtMs = 0L,
            password = password,
            vaultCredentialRef = vaultCredentialRef,
        )

    @Test
    fun `ssh host rename is committed in a single upsertAll batch`() {
        val dao = RecordingSshHostDao(emptyList())
        val repo = SshHostRepository(dao)
        runBlocking {
            repo.upsert(sshHost("h1", password = "\$\$OLD_NAME"))
            repo.upsert(sshHost("h2", vaultCredentialRef = "OLD_NAME"))
            repo.upsert(sshHost("h3", password = "plain"))
        }
        val synced = perform {
            VaultReferenceSync.renameEverywhere(store, repo, telegramBotPreferences, "OLD_NAME", "NEW_NAME")
        }.getOrThrow()
        assertEquals(2, synced)
        assertEquals(1, dao.upsertAllCalls)
        assertEquals("\$\$NEW_NAME", runBlocking { repo.getByName("h1") }?.password)
        assertEquals("NEW_NAME", runBlocking { repo.getByName("h2") }?.vaultCredentialRef)
        assertEquals("plain", runBlocking { repo.getByName("h3") }?.password)
    }

    @Test
    fun `ssh host rename failure leaves every host unchanged`() {
        val dao = RecordingSshHostDao(emptyList())
        val repo = SshHostRepository(dao)
        runBlocking {
            repo.upsert(sshHost("h1", password = "\$\$OLD_NAME"))
            repo.upsert(sshHost("h2", password = "\$\$OLD_NAME"))
        }
        dao.failOnUpsertName = "h2"
        val result = perform {
            runCatching {
                VaultReferenceSync.renameEverywhere(store, repo, telegramBotPreferences, "OLD_NAME", "NEW_NAME")
            }
        }.getOrThrow()
        val error = result.exceptionOrNull() ?: fail("expected renameEverywhere to throw when the ssh batch fails")
        assertTrue(error is IllegalStateException)
        assertEquals(1, dao.upsertAllCalls)
        // 批量提交失败：两台主机都还是旧引用（逐台 upsert 的旧实现会在此处留 h1 已改、h2 未改）。
        assertEquals("\$\$OLD_NAME", runBlocking { repo.getByName("h1") }?.password)
        assertEquals("\$\$OLD_NAME", runBlocking { repo.getByName("h2") }?.password)
    }
}
