package me.rerere.rikkahub

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.ui.activity.RestartTrampoline
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import me.rerere.common.android.LogEntry
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.data.log.AppLifecycleRecorder
import me.rerere.rikkahub.data.log.FileLogSink
import me.rerere.rikkahub.data.remote.ModelsDevUpdater
import me.rerere.rikkahub.di.appModule
import me.rerere.rikkahub.di.dataSourceModule
import me.rerere.rikkahub.di.repositoryModule
import me.rerere.rikkahub.di.viewModelModule
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.service.WebServerService
import me.rerere.rikkahub.service.LocalMcpServerService
import me.rerere.rikkahub.utils.CrashHandler
import me.rerere.rikkahub.utils.DatabaseUtil
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.deleteRecursivelyNoFollow
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.workmanager.koin.workManagerFactory
import me.rerere.rikkahub.service.debug.DebugApiManager
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.log.KoinAppLogLogger
import me.rerere.rikkahub.data.sync.PendingDatabaseRestore
import me.rerere.search.SearchService
import okhttp3.OkHttpClient
import me.rerere.rikkahub.ui.hooks.readStringPreference

private const val TAG = "RikkaHubApp"

const val CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID = "chat_completed"
const val CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID = "chat_live_update"
const val WEB_SERVER_NOTIFICATION_CHANNEL_ID = "web_server"
const val RISK_STATUS_NOTIFICATION_CHANNEL_ID = "risk_status"
const val MEDIA_CREATION_NOTIFICATION_CHANNEL_ID = "media_creation"
const val GENERATION_NOTIFICATION_CHANNEL_ID = "generation"

class RikkaHubApp : Application() {
    private val appStartElapsedMs = android.os.SystemClock.elapsedRealtime()
    private var pendingRestoreInstalled = false

    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        // :restart 跳板进程不装待还原：跳板起来时主进程还活着、待还原又已挂起，
        // PendingDatabaseRestore 会以“已有其他 App 进程在跑”为由拒绝、直接让 Application 建不起来；
        // 跳板本就不碰数据库，待还原留给随后重启的主进程在启动时应用。
        // Application attachment precedes app ContentProvider.onCreate and Application.onCreate.
        // Install before either providers or Koin/Room/SettingsStore can touch the database.
        // Do not catch failures: a failed rollback must prevent this process from starting.
        pendingRestoreInstalled =
            if (RestartTrampoline.isRestartProcess(this)) {
                false
            } else {
                PendingDatabaseRestore.applyAtStartup(this)
            }
    }

    companion object {
        /** 进程启动时刻（elapsedRealtime），供诊断 perf kind 读取运行时长 */
        @JvmField
        val processStartElapsedMs: Long = android.os.SystemClock.elapsedRealtime()
    }

    override fun onCreate() {
        super.onCreate()
        if (RestartTrampoline.isRestartProcess(this)) return // :restart 进程跳过重初始化
        // 日志先行：先装好日志开关与跨模块桥，再做其他启动步骤——
        // 数据库自检、JSch 配置、隧道自启等早期日志才能进内存 buffer。
        // 只是各读一次 SharedPreferences 并设一个字段，无阻塞 I/O 与重初始化；
        // 启动期日志先进有上限的内存 buffer（重要 800 / 详细 2000），
        // FileLogSink.init 之前的不落盘（不引入无界队列，取舍见日志说明）。
        installAppLoggerBridge(this)
        me.rerere.rikkahub.ui.pages.extensions.workspace.seedGlobalAgentsTemplateIfNeeded(this)
        me.rerere.rikkahub.utils.AppIconManager.registerLifecycleFlush(this)
        // 应用内语言：API 33+ 由系统按应用语言持久化，无需处理；
        // API 26–32 需在进程启动时把已选语言重新写回资源，否则重启后回退到系统语言。
        me.rerere.rikkahub.utils.AppLocale.restoreOnStartup(this)
        // 兼容老 SSH 服务端（如小米路由 dropbear 2017.75 只提供 ssh-rsa host key）：
        // 全局放宽 JSch 的 server_host_key 候选，ssh-rsa 追加在末尾（新算法优先）。
        // 覆盖所有裸 new JSch() 实例（SSH 工具/终端/后端隧道/Vault SSH）。
        try {
            com.jcraft.jsch.JSch.setConfig(
                "server_host_key",
                "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521," +
                    "rsa-sha2-512,rsa-sha2-256,ssh-rsa"
            )
        } catch (ignored: Throwable) {
            // 启动极早期、AppLog.startIfEnabled 之前：这条 w 只进 logcat、不进
            // AppLog 缓冲（门控尚未打开），仍比完全静默好；配置失败时 SSH 仍用
            // JSch 默认候选，老设备可能连不上，时间线里至少留一条。
            me.rerere.rikkahub.data.log.AppLog.w(TAG, "JSch server_host_key config failed", ignored)
        }
        // 内嵌隧道：把 tailnet 目标的拨号接到 App 内代理（未开启隧道时不接管）
        me.rerere.rikkahub.data.tunnel.TsnetBridge.installSshRouter()
        // :ai (and other sub-:app modules) have no BuildConfig of their own, so this is
        // how their provider code learns whether it's running a debug build — needed to
        // gate full request/response body logging the same way HttpLoggingInterceptor
        // is already gated behind BuildConfig.DEBUG in DataSourceModule.
        Logging.setDebugLoggingEnabled(BuildConfig.DEBUG)
        startKoin {
            logger(KoinAppLogLogger())
            androidContext(this@RikkaHubApp)
            workManagerFactory()
            modules(appModule, viewModelModule, dataSourceModule, repositoryModule)
        }
        this.createNotificationChannel()

        // :search 的服务实现是 object 单例，取不到 Koin，只能把带代理的 client 递进去。
        // 装到 onCreate（而不是藏在某个 single 的工厂副作用里）：Application.onCreate 先于
        // 任何 Activity/Service/Worker，搜索因此不可能跑在 init 之前。
        // 隧道守护：连接由开关触发（开 = 建连并落盘、关 = 断开并停用）；进程被划掉隧道随之消失，
        // **下次启动若开关仍为开就自动接回**（跟随 App 生命周期，不做进程保活）；
        // 本类只负责「已开过之后」的掉线自愈与启动恢复。
        runCatching {
            me.rerere.rikkahub.data.tunnel.TunnelAutoStart.start(
                context = this,
                settingsStore = get<me.rerere.rikkahub.data.datastore.SettingsStore>(),
                vaultRepository = get<me.rerere.rikkahub.data.vault.CredentialVaultRepository>(),
            )
        }.onFailure { AppLog.w("RikkaHubApp", "tunnel auto start failed", it) }

        initCleartextApproval()

        // AI 调试接口（实验性，默认关）：构造即拉起 DataStore collector，enabled 时自动恢复服务
        get<DebugApiManager>()

        startRiskStatusNotifier()

        // 清理回不去的新会话留下的输入草稿
        pruneChatDrafts()

        verifyDatabaseOnStartup(this, pendingRestoreInstalled)

        // 逻辑段（凭证/提供商/SSH/定时任务）此前只暂存，等新库安装且 Room 打开后才写回。
        // 必须放在 confirmStartup 之后：现在库才是恢复后的库，写回不会被下次启动覆盖。
        applyPendingLogicalRestore()

        // Resume durable media tasks after Room and its migrations are available.
        get<me.rerere.rikkahub.service.MediaCreationService>().resumePending()
        // Restore any headless conversation IDs that survived a process kill; must run
        // before any cron worker fires so mark/unmark are consistent.
        HeadlessConversations.init(this)
        me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates.init(this)

        // Restore, per conversation, which cold tools already had their full schema unlocked.
        // Must run before the first tool injection: a restart that forgot this would regress those
        // tools to an empty schema and invalidate the provider prefix cache for long conversations.
        me.rerere.rikkahub.data.ai.tools.ToolSurfaceSession.init(this)

        // Sweep orphan headless conversations created by workers that were killed mid-execute.
        sweepOrphanHeadlessConversations()

        // set cursor window size to 32MB
        DatabaseUtil.setCursorWindowSize(32 * 1024 * 1024)

        // install crash handler
        CrashHandler.install(this)

        // ---- 日志持久化 + 进程状态记录 ----
        // 统一文件日志器：app/req/text/lifecycle 四类写 filesDir/logs/*.log，杀进程不丢。
        FileLogSink.init(
            this,
            "Yao ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) debug=${BuildConfig.DEBUG}",
        )
        Logging.persistSink = { entry ->
            when (entry) {
                is LogEntry.RequestLog ->
                    FileLogSink.append(
                        FileLogSink.KIND_REQ,
                        "[HTTP] ${entry.method} ${entry.url} code=${entry.responseCode} dur=${entry.durationMs}ms err=${entry.error ?: "-"}",
                    )
                is LogEntry.TextLog ->
                    FileLogSink.append(FileLogSink.KIND_TEXT, "[${entry.tag}] ${entry.message}")
            }
        }
        AppLifecycleRecorder.install(this, appStartElapsedMs)

        // delete temp files
        deleteTempFiles()

        // cleanup stale tool output files
        cleanupToolOutputs()

        // cleanup workspace temp dirs (proot + rootfs /tmp)
        cleanupWorkspaceTempDirs()

        // check workspace integrity (mark workspaces with missing files as broken after backup restore)
        checkWorkspaceIntegrity()

        // sync upload files to DB
        syncManagedFiles()

        // Start WebServer if enabled in settings
        startWebServerIfEnabled()

        // Start local MCP Server if enabled in settings (Backend tool source)
        startMcpServerIfEnabled()

        // Eagerly construct ChatService on the main thread. Its constructor calls
        // LifecycleRegistry.addObserver which throws if it runs off-main, and the Telegram
        // bot service runs on Dispatchers.IO — without this priming, the first inbound bot
        // message after a fresh app start crashes the bot's handleIncoming with
        // "addObserver must be called on the main thread" because Koin's lazy factory
        // builds ChatService on the IO thread.
        eagerlyInitChatService()

        // Start Telegram bot if previously enabled — service is START_NOT_STICKY so OS won't
        // auto-revive it after a process kill; we need to bring it back ourselves.
        startTelegramBotIfEnabled()

        // Initialise the agent's `~` workspace at /data/data/<pkg>/files/workspace/.
        // Tools resolve `~` and `~/foo` paths to this dir, giving the LLM a stable
        // sandbox for `.learnings/`, scratch files, and skill state without scoped-
        // storage friction. Termux-style: private, persistent, OS-blessed.
        me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace.init(this)

        // TermuxPreferences is already constructed transitively via eagerlyInitChatService()
        // above (ChatService -> LocalTools -> TermuxPreferences), which runs its init{}
        // restore + persister wiring for TermuxIntegration.lastVerifiedOkAtMs (GitHub #14).
        // This explicit touch is a decoupled safety net so that persistence still initializes
        // if that construction chain is later refactored or throws before reaching
        // termuxPreferences.
        eagerlyInitTermuxPreferences()

        // Copy any default skills bundled in assets/default-skills/* into the user's skills
        // dir on first launch. SkillManager guards via a per-skill .seeded sentinel so this
        // is a one-time install — user edits / deletes are respected on subsequent launches.
        seedDefaultSkillsIfNeeded()

        // 密钥库类型回填（一次性、幂等）：数据库迁移只新增列且默认空，存量条目类型为空，
        // 这里统一按名称与结构补全，使 AI 清单与界面都能直接读到类型。
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val filled = get<me.rerere.rikkahub.data.vault.CredentialVaultRepository>()
                    .backfillMissingTypes()
                if (filled > 0) AppLog.i("RikkaHubApp", "vault credential types backfilled: $filled")
            }.onFailure { if (it is CancellationException) throw it }.onFailure { AppLog.w("RikkaHubApp", "vault type backfill failed", it) }
        }

        // provider 密钥引用（`$$凭证名`）：启动时把库内容接入解析钩子，
        // 之后由仓库在凭证变更时刷新。未配置引用时无额外开销。
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val cached = me.rerere.rikkahub.data.vault.VaultProviderKeyRefs
                    .refresh(get<me.rerere.rikkahub.data.vault.CredentialVaultRepository>())
                AppLog.i("RikkaHubApp", "vault provider key refs cached: $cached")
            }.onFailure { if (it is CancellationException) throw it }.onFailure { AppLog.w("RikkaHubApp", "vault provider key refs refresh failed", it) }
        }

        // Increment launch count
        incrementLaunchCount()

        // Phase 12: kick off the workflow trigger registry. It subscribes to the workflows
        // table and reconciles broadcast receivers / geofences / time_cron schedules with
        // every change. With zero enabled workflows, no receivers are registered.
        startWorkflowRegistry()

        // 模型能力目录：注册表未登记的新模型走它兜底，因此新模型无需发版即可识别能力。
        // 缓存超过 7 天时在后台静默刷新一次（只拉公开目录，不发送任何本地数据）。
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                // 后台预热静态工具索引，避免首次进入对话页时在 UI 主线程初始化 247 条 Entry
                me.rerere.rikkahub.data.ai.tools.registry.ToolIndex.entries.size
                val catalog =
                    org.koin.java.KoinJavaComponent
                        .getKoin()
                        .get<me.rerere.rikkahub.data.ai.catalog.ModelCatalogRepository>()
                // 外置能力表（本机表覆盖基线表）先载入，再随目录一起注入注册表
                val overrides =
                    org.koin.java.KoinJavaComponent
                        .getKoin()
                        .get<me.rerere.rikkahub.data.ai.catalog.ModelCapabilityOverrides>()
                overrides.load()
                catalog.installBridge(overrides)
                val stale = System.currentTimeMillis() - catalog.lastUpdatedMs > 7L * 24 * 3600 * 1000
                if (stale) {
                    catalog.refresh()
                }
            }.onFailure {
                if (it is CancellationException) throw it
                me.rerere.rikkahub.data.log.AppLog.w(TAG, "model catalog init failed: ${it.message}")
            }
        }

        // models.dev adds capability coverage; ModelCatalogBridge manual overrides remain authoritative.
        get<AppScope>().launch {
            get<ModelsDevUpdater>().start()
        }

        // Phase-17 stability — register a network-change monitor that evicts OkHttp's
        // connection pool on every default-network transition. Fixes the post-Termux-
        // interactive-session "Unable to resolve host …" bug: when the user opens
        // Termux's terminal for `htop` the app backgrounds, Android may flip the
        // network into a restricted state, and the JVM's negative DNS cache plus
        // OkHttp's idle sockets keep the failure sticky after return. Eviction on the
        // next onAvailable forces a fresh DNS lookup + new socket on the next request.
        startNetworkChangeMonitor()

        // Phase 24 — unified AgentRun ledger boot recovery. Walk the ledger once per
        // process start: any autonomous run (cron / workflow / sub-agent / Telegram /
        // external automation) left in flight by a killed process is flipped to
        // `process_lost` and a single aggregate notification is fired. This is the
        // cross-pillar generalisation of the Phase 9.5 cron stranded-row sweep and is what
        // makes background sub-agents survivable across process death.
        runAgentRunBootRecovery()

        // Auto-recover from a prior native crash inside a local-runtime JNI lib
        // (LiteRT-LM 0.11.0 has known SIGSEGVs on the GPU/NNAPI backend during
        // inference on Pixel Tensor-G). If we detect one, force the runtime to
        // CPU on the next load and stamp a recovery banner the LiteRT settings
        // page picks up — so users see "Recovered: switched to CPU" instead of
        // a silent re-crash.
        sweepLocalLlmNativeCrashes()

        // Clear stale per-device decisions (cached accelerator, vision-unavailable set,
        // crash-recovery banner) when the bundled LiteRT-LM SDK has been bumped since
        // the last app start. An older SDK's "GPU is broken on Adreno 7xx" / "vision
        // encoder unavailable" decisions can mask a fix shipped in the new SDK; without
        // this sweep, a 0.11→0.12 bump would silently stay on CPU even though 0.12 may
        // have fixed the GPU path. Decisions are re-inferred from a fresh probe on the
        // next inference / re-detect tap. User-set knobs (force-CPU toggle, max-context
        // override) are NOT touched.
        invalidateLocalLlmDecisionsOnSdkUpgrade()

        // Composer.setDiagnosticStackTraceMode(ComposeStackTraceMode.Auto)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        AppLifecycleRecorder.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return
            val scope = koin.getOrNull<AppScope>() ?: return
            scope.launch(Dispatchers.IO) {
                runCatching {
                    koin.getOrNull<me.rerere.locallm.litert.LiteRtRuntime>()?.tryCloseIfIdle()
                }
                runCatching {
                    koin.getOrNull<me.rerere.llamacpp.LlamaCppRuntime>()?.tryUnloadIfIdle()
                }
            }
        }
    }

    /**
     * Inspect the package's recent ApplicationExitInfo records for a native crash whose
     * stack/description points at a local-runtime JNI library. When one is found, set the
     * matching runtime's force-CPU flag so the next inference runs on CPU, and record the
     * crashed accelerator label so the settings UI can surface a "switched to CPU" notice.
     *
     * Best-effort: errors are logged, never thrown — a stuck app start is worse than a
     * skipped recovery sweep.
     */
    private fun sweepLocalLlmNativeCrashes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return  // ApplicationExitInfo is API 30+
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val am = getSystemService(android.app.ActivityManager::class.java) ?: return@runCatching
                // Look at the last ~5 exits: more than enough to spot a recent crash even if
                // the user opened the app a few times since (each open = one exit record).
                val recentExits = am.getHistoricalProcessExitReasons(packageName, 0, 5)
                val nativeCrash = recentExits.firstOrNull { exit ->
                    exit.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE &&
                        // ApplicationExitInfo.description includes the offending shared library
                        // for native crashes. Match the JNI sidekick of each runtime.
                        (exit.description?.contains("liblitertlm", ignoreCase = true) == true)
                } ?: return@runCatching
                val prefs = get<me.rerere.locallm.LocalRuntimePreferences>()
                val runtime = me.rerere.locallm.LocalRuntime.LiteRT
                // Don't double-stamp if the user has already seen and dismissed an earlier
                // crash banner — the prior dismiss cleared the recovery key, but if a NEW
                // crash happened after, we want a fresh notice.
                val crashedAccel = prefs.acceleratorFlow(runtime).first() ?: "GPU/NPU"
                if (!prefs.forceCpu(runtime)) {
                    prefs.setForceCpu(runtime, true)
                    prefs.clearAccelerator(runtime)
                }
                prefs.setCrashRecovery(runtime, crashedAccel)
                AppLog.w(
                    TAG,
                    "sweepLocalLlmNativeCrashes: detected native crash in liblitertlm at " +
                        "${nativeCrash.timestamp} (accel=$crashedAccel) — forcing CPU + stamping recovery banner"
                )
            }.onFailure {
                AppLog.w(TAG, "sweepLocalLlmNativeCrashes failed", it)
            }
        }
    }

    /**
     * Fire-and-forget: clear stale SDK-coupled decisions (accelerator, vision-unavailable
     * set, crash-recovery banner) whenever the compiled-in LiteRT-LM version differs from
     * the last-persisted one. Best-effort — failure is logged and ignored so a slow or
     * broken DataStore read can never block app start. Idempotent across multiple calls
     * within the same process (the version write makes the second call a no-op).
     */
    private fun invalidateLocalLlmDecisionsOnSdkUpgrade() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val prefs = get<me.rerere.locallm.LocalRuntimePreferences>()
                val invalidated = prefs.maybeInvalidateOnSdkUpgrade(me.rerere.locallm.LocalRuntime.LiteRT)
                if (invalidated) {
                    AppLog.i(
                        TAG,
                        "invalidateLocalLlmDecisionsOnSdkUpgrade: SDK version changed — cleared " +
                            "accelerator + vision-unavailable + crash-recovery for LiteRT (new=${prefs.currentSdkVersion})",
                    )
                }
                // Unconditionally wipe the visionUnavailable set on every app start. Stale
                // flags can be left behind by transient failures the SDK has since
                // recovered from (most notably the 0.12.0 -> 0.11.0 downgrade where the
                // SDK-version key may already match because the device ran 0.11.0 first).
                // If GPU vision really is broken on this device, [LiteRtRuntime.ensureLoaded]
                // re-stamps the flag the moment it observes a fresh failure — so the wipe
                // never strands the app in a crash loop, it just ensures we re-test on
                // every launch.
                val wipedVision = prefs.clearAllVisionUnavailable(me.rerere.locallm.LocalRuntime.LiteRT)
                if (wipedVision > 0) {
                    AppLog.i(
                        TAG,
                        "invalidateLocalLlmDecisionsOnSdkUpgrade: wiped $wipedVision stale " +
                            "visionUnavailable entries (forcing fresh attempt next inference)",
                    )
                }
            }.onFailure {
                AppLog.w(TAG, "invalidateLocalLlmDecisionsOnSdkUpgrade failed", it)
            }
        }
    }

    /**
     * Phase 24 — run the unified AgentRun ledger boot-recovery sweep once per process
     * start. Best-effort: a slow or failed sweep must never block app start, so it runs on
     * the IO dispatcher off [AppScope] and swallows its own failures.
     */
    private fun runAgentRunBootRecovery() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery>().runRecovery()
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "runAgentRunBootRecovery failed", it)
            }
        }
    }

    /**
     * 把备份/迁移包里的逻辑段写回本机（凭证/提供商/SSH/定时任务）。
     *
     * 恢复动作发生在**恢复当次进程**里，但数据库要等下次启动才安装；因此逻辑段先以 Keystore
     * 密文暂存，这里在新库与 Room 就绪后重新加密写回。没有暂存时是一次空操作。
     */
    private fun applyPendingLogicalRestore() {
        reportPendingRestoreFailure(this)
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val outcome =
                    me.rerere.rikkahub.data.sync.PendingLogicalApply.applyPending(
                        context = this@RikkaHubApp,
                        settingsStore = get(),
                        vaultRepository = get(),
                        sshHostRepository = get(),
                        scheduledJobRepository = get(),
                        approvalBackupStores = get(),
                        appConfigBackupStores = get(),
                        keyboardApiClient = get(),
                    )
                // 恢复的定时任务此前只在 DB 里，没有对应的 WorkManager 工作项；重排一次。
                if (outcome == me.rerere.rikkahub.data.sync.PendingLogicalApply.Outcome.APPLIED ||
                    outcome == me.rerere.rikkahub.data.sync.PendingLogicalApply.Outcome.APPLIED_CLEANUP_PENDING
                ) {
                    get<me.rerere.rikkahub.service.CronJobScheduler>().scheduleAllEnabled()
                }
                // 写回失败时暂存仍在（下次启动重试），但要明确告知用户，不能静默
                // 解不开的暂存已归档保留：必须单独告知，不能说"下次重试"
                if (outcome == me.rerere.rikkahub.data.sync.PendingLogicalApply.Outcome.UNDECRYPTABLE) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            this@RikkaHubApp,
                            getString(me.rerere.rikkahub.R.string.backup_page_logical_apply_undecryptable),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                if (outcome == me.rerere.rikkahub.data.sync.PendingLogicalApply.Outcome.APPLIED_CLEANUP_PENDING) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            this@RikkaHubApp,
                            getString(me.rerere.rikkahub.R.string.backup_page_logical_apply_cleanup_pending),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
                if (outcome == me.rerere.rikkahub.data.sync.PendingLogicalApply.Outcome.FAILED) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            this@RikkaHubApp,
                            getString(me.rerere.rikkahub.R.string.backup_page_logical_apply_failed),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "applyPendingLogicalRestore failed", it)
            }
        }
    }

    private fun startWorkflowRegistry() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val registry = get<me.rerere.rikkahub.workflow.trigger.TriggerRegistry>()
                val engine = get<me.rerere.rikkahub.workflow.execution.WorkflowEngine>()
                registry.setEngineCallback(engine.triggerCallback)
                registry.start()
            }.onFailure {
                AppLog.e(TAG, "startWorkflowRegistry failed", it)
            }
        }
    }

    private fun startNetworkChangeMonitor() {
        runCatching {
            val client = get<okhttp3.OkHttpClient>()
            me.rerere.rikkahub.utils.NetworkChangeMonitor.addNetworkChangeListener {
                me.rerere.rikkahub.data.network.AppDnsResolver.invalidateCache()
            }
            me.rerere.rikkahub.utils.NetworkChangeMonitor.start(this, client)
        }.onFailure {
            AppLog.w(TAG, "startNetworkChangeMonitor failed", it)
        }
    }

    /**
     * Cleans up orphan conversations left by cron workers that were killed mid-execute.
     *
     * When a worker is killed between HeadlessConversations.mark() and unmark(), the
     * conversation ID remains in SharedPreferences. On the next app start we detect these
     * IDs and delete the corresponding "[Scheduled]" conversations from the DB so they
     * don't pollute the chat list.
     *
     * We clear the persisted set at the end regardless — if a conversation doesn't exist in
     * DB there's nothing to clean up, and stale IDs only confuse future sweeps.
     */
    private fun sweepOrphanHeadlessConversations() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val orphanIds = HeadlessConversations.activeIds()
                if (orphanIds.isEmpty()) return@runCatching
                AppLog.i(TAG, "sweepOrphanHeadlessConversations: found ${orphanIds.size} candidate(s)")
                val convRepo = get<me.rerere.rikkahub.data.repository.ConversationRepository>()
                for (id in orphanIds) {
                    runCatching {
                        val conv = convRepo.getConversationById(id)
                        if (conv != null && conv.title.startsWith("[Scheduled]")) {
                            AppLog.i(TAG, "sweepOrphanHeadlessConversations: deleting orphan conv $id")
                            convRepo.deleteConversation(conv)
                        }
                    }.onFailure {
                        if (it is CancellationException) throw it
                        AppLog.w(TAG, "sweepOrphanHeadlessConversations: error for $id", it)
                    }
                }
                HeadlessConversations.clearAll()
                AppLog.i(TAG, "sweepOrphanHeadlessConversations: sweep complete")
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "sweepOrphanHeadlessConversations failed", it)
            }
        }
    }

    private fun incrementLaunchCount() {
        get<AppScope>().launch {
            runCatching {
                val store = get<SettingsStore>()
                store.update { current ->
                    val display = current.displaySetting
                    val clearedDisplay = if (display.showUpdatesUntilEpochMillis in 1..System.currentTimeMillis()) {
                        display.copy(showUpdatesUntilEpochMillis = 0L)
                    } else display
                    current.copy(launchCount = current.launchCount + 1, displaySetting = clearedDisplay)
                }
                AppLog.i(TAG, "incrementLaunchCount: ${store.settingsFlowRaw.first().launchCount}")
            }.onFailure {
                AppLog.e(TAG, "incrementLaunchCount failed", it)
            }
        }
    }

    private fun eagerlyInitChatService() {
        try {
            // Just resolving the singleton triggers Koin's factory; the side effect we care
            // about is the LifecycleRegistry.addObserver call inside ChatService.<init>,
            // which Android requires to happen on the main thread.
            get<me.rerere.rikkahub.service.ChatService>()
        } catch (t: Throwable) {
            AppLog.e(TAG, "eagerlyInitChatService failed", t)
        }
    }

    // Decoupled safety net: normally a no-op since eagerlyInitChatService() already
    // constructed TermuxPreferences transitively; kept independent in case that chain changes.
    private fun eagerlyInitTermuxPreferences() {
        try {
            get<me.rerere.rikkahub.data.preferences.TermuxPreferences>()
        } catch (t: Throwable) {
            AppLog.e(TAG, "eagerlyInitTermuxPreferences failed", t)
        }
    }

    private fun startTelegramBotIfEnabled() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val cfg = get<me.rerere.rikkahub.data.telegram.TelegramBotPreferences>().current()
                if (cfg.isUsable) {
                    AppLog.i(TAG, "startTelegramBotIfEnabled: re-starting bot service")
                    me.rerere.rikkahub.service.TelegramBotService.start(this@RikkaHubApp)
                    // Defense-in-depth against OEM aggressive task-killing: a 30-min
                    // periodic health probe re-starts the service if anything killed it
                    // outside our control. Idempotent — uses ExistingPeriodicWorkPolicy.KEEP.
                    me.rerere.rikkahub.service.TelegramBotHealthWorker.schedule(this@RikkaHubApp)
                } else {
                    me.rerere.rikkahub.service.TelegramBotHealthWorker.cancel(this@RikkaHubApp)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "startTelegramBotIfEnabled failed", it)
            }
        }
    }

    private fun cleanupWorkspaceTempDirs() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceManager>().cleanupAllTempDirs()
            }.onFailure {
                AppLog.e(TAG, "cleanupWorkspaceTempDirs failed", it)
            }
        }
    }

    private fun seedDefaultSkillsIfNeeded() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<me.rerere.rikkahub.data.files.SkillManager>().seedDefaultSkillsIfNeeded()
            }.onFailure {
                AppLog.e(TAG, "seedDefaultSkillsIfNeeded failed", it)
            }
        }
    }

    private fun checkWorkspaceIntegrity() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<WorkspaceRepository>().checkIntegrity()
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "checkWorkspaceIntegrity failed", it)
            }
        }
    }

    private fun deleteTempFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            val dir = appTempFolder
            // Startup cleanup: a failed delete leaves stale temp files behind;
            // log it instead of assuming the next launch will succeed either.
            // 临时目录本身是软链时跳过清理、保留链接，不碰它指向的内容。
            if (Files.isSymbolicLink(dir.toPath())) {
                AppLog.w(TAG, "deleteTempFiles: temp dir is a symbolic link, skipping cleanup")
            } else if (dir.exists() && !deleteRecursivelyNoFollow(dir)) {
                AppLog.w(TAG, "deleteTempFiles: could not delete temp dir ${dir.absolutePath}")
            }
            // 超龄的导出/分享/预览缓存与备份临时残片一并清理，避免 cacheDir 只增不减；
            // 回滚点文件由 cleanupStaleBackupTemps 内部豁免，不在此删除。
            runCatching {
                me.rerere.rikkahub.data.sync.cleanupStaleBackupTemps(cacheDir)
                cleanupStaleCacheArtifacts(cacheDir)
                me.rerere.rikkahub.data.repository.TemporaryChatAttachmentStore.cleanupAll(cacheDir)
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                AppLog.w(TAG, "deleteTempFiles: stale cache cleanup failed", failure)
            }
        }
    }

    private fun cleanupToolOutputs() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                val dir = File(filesDir, FileFolders.TOOL_OUTPUTS)
                if (Files.isSymbolicLink(dir.toPath())) {
                    AppLog.w(TAG, "cleanupToolOutputs: tool outputs dir is a symbolic link, skipping cleanup")
                } else if (dir.exists() && !deleteRecursivelyNoFollow(dir)) {
                    AppLog.w(TAG, "cleanupToolOutputs: could not delete tool outputs dir ${dir.absolutePath}")
                }
            }
        }
    }

    private fun syncManagedFiles() {
        get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                get<FilesManager>().syncFolder()
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "syncManagedFiles failed", it)
            }
        }
    }

    private fun startWebServerIfEnabled() {
        get<AppScope>().launch {
            runCatching {
                delay(500)
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (settings.webServerEnabled) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(
                            this@RikkaHubApp,
                            android.Manifest.permission.POST_NOTIFICATIONS
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        AppLog.i(TAG, "startWebServerIfEnabled: notification permission not granted, skipping")
                        return@launch
                    }
                    // Android 17 (API 37) requires ACCESS_LOCAL_NETWORK to bind to LAN
                    // interfaces. localhost-only mode does not need it because traffic stays
                    // within the app's UID.
                    if (Build.VERSION.SDK_INT >= 37 &&
                        !settings.webServerLocalhostOnly &&
                        ContextCompat.checkSelfPermission(
                            this@RikkaHubApp,
                            android.Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        AppLog.i(TAG, "startWebServerIfEnabled: local network permission not granted, skipping")
                        return@launch
                    }
                    val intent = Intent(this@RikkaHubApp, WebServerService::class.java).apply {
                        action = WebServerService.ACTION_START
                        putExtra(WebServerService.EXTRA_PORT, settings.webServerPort)
                        putExtra(
                            WebServerService.EXTRA_LOCALHOST_ONLY,
                            !settings.webServerListenScope.equals("lan", ignoreCase = true) &&
                                !settings.webServerListenScope.equals("any", ignoreCase = true),
                        )
                    }
                    startForegroundService(intent)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "startWebServerIfEnabled failed", it)
            }
        }
    }

    private fun startMcpServerIfEnabled() {
        get<AppScope>().launch {
            runCatching {
                delay(500)
                val settings = get<SettingsStore>().settingsFlowRaw.first()
                if (settings.localMcpServerEnabled) {
                    val intent = Intent(this@RikkaHubApp, LocalMcpServerService::class.java).apply {
                        action = LocalMcpServerService.ACTION_START
                    }
                    startForegroundService(intent)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.e(TAG, "startMcpServerIfEnabled failed", it)
            }
        }
    }

    private fun createNotificationChannel() {
        val notificationManager = NotificationManagerCompat.from(this)
        val chatCompletedChannel = NotificationChannelCompat
            .Builder(
                CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_HIGH
            )
            .setName(getString(R.string.notification_channel_chat_completed))
            .setVibrationEnabled(true)
            .build()
        notificationManager.createNotificationChannel(chatCompletedChannel)

        val chatLiveUpdateChannel = NotificationChannelCompat
            .Builder(
                CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
            .setName(getString(R.string.notification_channel_chat_live_update))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(chatLiveUpdateChannel)

        val webServerChannel = NotificationChannelCompat
            .Builder(WEB_SERVER_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_web_server))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        notificationManager.createNotificationChannel(webServerChannel)

        val mediaCreationChannel = NotificationChannelCompat
            .Builder(MEDIA_CREATION_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_media_creation))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(mediaCreationChannel)

        val generationChannel = NotificationChannelCompat
            .Builder(GENERATION_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_generation))
            .setVibrationEnabled(false)
            .build()
        notificationManager.createNotificationChannel(generationChannel)
    }

    override fun onTerminate() {
        super.onTerminate()
        get<AppScope>().cancel()
        stopService(Intent(this, WebServerService::class.java))
    }
}

/**
 * 风险状态入口：YOLO/Web 服务/调试接口/隧道任一开启时常驻通知列明当前开启项
 * 并可一键关闭，只在状态变化时更新。启动失败只记日志，不阻断应用启动。
 */
// 明文审批决策点：必须在任何带 gate 的 client 发请求前装好，
// 否则公网 http 会因 handler 未安装被明确拒绝。
private fun RikkaHubApp.initSearchAndDnsBridge() {
    SearchService.init(get<OkHttpClient>(), this)
    installSshDnsBridge()
}

private fun RikkaHubApp.initCleartextApproval() {
    me.rerere.rikkahub.data.network.CleartextApprovalManager.init(
        context = this,
        approvalStore = get(),
        appScope = get<AppScope>(),
    )
    // https 降级放行开关（默认关）同步到明文门：设置变更即时生效，
    // 不需要重启。开关文案写明降级流量可能明文发送的风险。
    get<AppScope>().launch {
        get<SettingsStore>().settingsFlow.collect { settings ->
            me.rerere.common.http.CleartextGate.allowHttpsDowngrade =
                settings.networkSetting.allowHttpsDowngradeRedirects
        }
    }
    startWebPasswordMigrationNotifier()
    initSearchAndDnsBridge()
}

private fun RikkaHubApp.startRiskStatusNotifier() {
    runCatching {
        me.rerere.rikkahub.service.RiskStatusNotifier(
            context = this,
            scope = get<AppScope>(),
            toolApprovalPreferences = get(),
            webServerManager = get(),
            debugApiManager = get(),
            cleartextApprovalStore = get(),
        ).start()
    }.onFailure { AppLog.w("RikkaHubApp", "risk status notifier start failed", it) }
}

/**
 * 挂起恢复在启动安装阶段失败（坏暂存被隔离/逻辑段提交失败）时明示：
 * 此前用户收到的是「已暂存、重启生效」，不提示就是假成功。
 * 放在文件级：Application.onCreate 已到 detekt 长度阈值。
 */
private fun reportPendingRestoreFailure(context: android.content.Context) {
    if (PendingDatabaseRestore.consumeRestoreFailure(context)) {
        android.widget.Toast.makeText(
            context,
            context.getString(me.rerere.rikkahub.R.string.backup_page_restore_install_failed),
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }
}

/**
 * 数据库启动自检 + 挂起恢复的确认。
 *
 * 迁移失败（例如导入的库已带新列 → duplicate column）会让 Room 首次打开就抛异常，
 * 表现就是「闪退进不去」。这里主动探一次：失败且留有恢复前的备份时，把坏库换回备份并
 * 重启进程，用户再点一次就能进（比永远进不去强）；没有备份可回退时保持原行为。
 *
 * [pendingRestoreInstalled] 为 true（本次启动刚安装了恢复的库）时失败要**上抛**：
 * 不能让新库被误认成「可用」，否则下次启动会带着坏库继续。
 *
 * 放在文件级（而非 RikkaHubApp 成员）：Application 类的方法数已到 detekt 阈值，
 * 再添一个会触发 TooManyFunctions；这里的逻辑又不依赖实例状态。
 */
private fun verifyDatabaseOnStartup(context: Context, pendingRestoreInstalled: Boolean) {
    if (!pendingRestoreInstalled) {
        GlobalContext.get().get<AppScope>().launch(Dispatchers.IO) {
            runCatching {
                GlobalContext.get().get<AppDatabase>().openHelper.writableDatabase
            }.onFailure { t ->
                AppLog.w("RikkaHubApp", "startup: database failed to open", t)
                ImportedDatabaseReconciler.recoverFromUnopenableDatabase(context)
            }
        }
        return
    }
    runCatching {
        GlobalContext.get().get<AppDatabase>().openHelper.writableDatabase
    }.onFailure { t ->
        AppLog.w("RikkaHubApp", "startup: database failed to open", t)
        ImportedDatabaseReconciler.recoverFromUnopenableDatabase(context)
        throw t
    }
    PendingDatabaseRestore.confirmStartup(context)
}

/**
 * 清理回不去的新会话留下的输入草稿。
 * 放在文件级（同 [verifyDatabaseOnStartup]）：类内函数数已达 detekt 阈值。
 */
private fun pruneChatDrafts() {
    GlobalContext.get().get<AppScope>().launch(Dispatchers.IO) {
        runCatching {
            val conversationRepo = GlobalContext.get().get<ConversationRepository>()
            // 启动时 restoreDraft 与 prune 并发：正在恢复的那个会话不能被当“未落库”清掉，
            // 否则输入框里的附件会指向已删文件。
            val keepId = runCatching {
                GlobalContext.get().get<android.content.Context>().readStringPreference("lastConversationId")
            }.getOrNull()
            val lastConversationId = keepId?.let { runCatching { kotlin.uuid.Uuid.parse(it) }.getOrNull() }
            GlobalContext.get().get<ChatDraftStore>().pruneUnsaved { id ->
                isDraftPruneExempt(id, lastConversationId) || conversationRepo.existsConversationById(id)
            }
        }.onFailure {
            AppLog.e("RikkaHubApp", "pruneChatDrafts failed", it)
        }
    }
}

/**
 * 启动清理跳过上次打开的会话：它的草稿正由 ChatVM 恢复进输入框，清掉会连附件一起删。
 * 其它会话仍按“未落库且超 7 天”清理。
 */
internal fun isDraftPruneExempt(
    conversationId: kotlin.uuid.Uuid,
    lastConversationId: kotlin.uuid.Uuid?,
): Boolean = lastConversationId != null && conversationId == lastConversationId

/**
 * SSH 拨号的域名解析复用 App 独立 DNS（HostOverrideDns：tailnet 域名合成 + 独立 DoH/DoT），
 * 否则用域名连 tailnet 主机时会被判定成「非 tailnet」→ 走系统网络直连 → 移动数据下必然超时。
 *
 * 放在类外而不是 [RikkaHubApp] 里：类内已有 24 个函数，detekt `TooManyFunctions` 阈值 25，
 * 再 +1 就红（同一次改动里 onCreate 的 `LongMethod` 也需要这 6 行搬出去，两个约束一起满足）。
 */
private fun installSshDnsBridge() {
    runCatching {
        val koin = org.koin.core.context.GlobalContext.get()
        val sshDns = me.rerere.rikkahub.data.network.HostOverrideDns(
            koin.get<me.rerere.rikkahub.data.datastore.SettingsStore>()
        )
        me.rerere.rikkahub.data.tunnel.TsnetBridge.dnsLookup = { host -> sshDns.lookup(host) }
    }.onFailure { AppLog.w("RikkaHubApp", "ssh dns bridge install failed", it) }
}

/**
 * 让 ai / speech / search 等下游模块的日志也进入应用内日志（设置页可查看/导出、并落盘）。
 *
 * 放在文件级（而非 RikkaHubApp 成员）：类内已有 24 个函数，detekt `TooManyFunctions`
 * 阈值 25，再添一个就红；这里的逻辑又不依赖实例状态。
 */
private fun installAppLoggerBridge(context: Context) {
    // 日志开关先恢复：后面的启动步骤（数据库自检、JSch 配置、隧道自启）产生的
    // 早期日志才能进内存 buffer；开关恢复与桥安装收在这里，顺序不可调换。
    me.rerere.rikkahub.data.log.AppLog.startIfEnabled(context)
    me.rerere.common.android.Logging.startIfEnabled(context)
    me.rerere.common.log.AppLogger.install(
        object : me.rerere.common.log.AppLogger.Sink {
            override fun d(tag: String, message: String) = me.rerere.rikkahub.data.log.AppLog.d(tag, message)

            override fun i(tag: String, message: String) = me.rerere.rikkahub.data.log.AppLog.i(tag, message)

            override fun w(tag: String, message: String) = me.rerere.rikkahub.data.log.AppLog.w(tag, message)

            override fun w(tag: String, message: String, tr: Throwable?) =
                if (tr != null) {
                    me.rerere.rikkahub.data.log.AppLog.w(tag, message, tr)
                } else {
                    me.rerere.rikkahub.data.log.AppLog.w(tag, message)
                }

            override fun e(tag: String, message: String) = me.rerere.rikkahub.data.log.AppLog.e(tag, message)

            override fun e(tag: String, message: String, tr: Throwable?) =
                if (tr != null) {
                    me.rerere.rikkahub.data.log.AppLog.e(tag, message, tr)
                } else {
                    me.rerere.rikkahub.data.log.AppLog.e(tag, message)
                }
        },
    )
}

class AppScope : CoroutineScope by CoroutineScope(
    SupervisorJob()
        // 默认调度器是 Default：全仓几十处 appScope.launch 都是后台任务（网络/磁盘/数据库），
        // 不应隐性跑在主线程。确需主线程的调用点必须显式写明 Dispatchers.Main。
        + Dispatchers.Default
        + CoroutineName("AppScope")
        + CoroutineExceptionHandler { _, e ->
        AppLog.e(TAG, "AppScope exception", e)
    }
)

// 存量迁移引导：Web 服务已开启但未设访问密码时发通知引导设密码，
// 不让 fail-closed 的 403 变成无解释的故障。状态变化才提醒。
private fun RikkaHubApp.startWebPasswordMigrationNotifier() {
    runCatching {
        me.rerere.rikkahub.service.WebPasswordMigrationNotifier(
            context = this,
            scope = get<AppScope>(),
            settingsStore = get(),
        ).start()
    }.onFailure { AppLog.w(TAG, "web password migration notifier start failed", it) }
}

private const val STALE_CACHE_ARTIFACT_MAX_AGE_MS = 2L * 60L * 60L * 1000L

private val STALE_CACHE_SUBDIRS =
    listOf(
        "bug_reports",
        "skill_results",
        "workspace_preview",
        "workspace_share",
        "skill-zip-import",
    )

private val STALE_CACHE_FILE_PREFIXES =
    listOf(
        "shortcut_camera_image_",
        "rootfs-import-",
    )

/**
 * 清理超龄的临时导出、分享、技能预览与导入残片。只删已知临时目录内的超龄条目
 * 与已知前缀的超龄文件，不触碰缓存目录中的其他内容。
 */
internal fun cleanupStaleCacheArtifacts(
    cacheDir: File,
    maxAgeMs: Long = STALE_CACHE_ARTIFACT_MAX_AGE_MS,
    nowMs: Long = System.currentTimeMillis(),
) {
    if (!Files.isDirectory(cacheDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    val cutoff = nowMs - maxAgeMs
    STALE_CACHE_SUBDIRS.forEach { subdirName ->
        val subdir = File(cacheDir, subdirName)
        // 子目录本身是软链时跳过：列它等于列链接目标，超龄条目会删到目标内容。
        if (!Files.isDirectory(subdir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
        subdir.listFiles().orEmpty().forEach { entry ->
            if (entry.lastModified() < cutoff) {
                runCatching { deleteRecursivelyNoFollow(entry) }
            }
        }
    }
    cacheDir.listFiles().orEmpty().forEach { entry ->
        if (!entry.isFile || entry.lastModified() >= cutoff) return@forEach
        if (STALE_CACHE_FILE_PREFIXES.any { entry.name.startsWith(it) }) {
            runCatching { entry.delete() }
        }
    }
}
