package me.rerere.rikkahub.di

import android.content.Context
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.AILoggingManager
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.security.AppLockManager
import me.rerere.rikkahub.data.ai.tools.local.CameraResultBuffer
import me.rerere.rikkahub.data.ai.tools.local.InteractiveToolStreamer
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.notifications.NotificationListenerPreferences
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.keyboard.KeyboardModePreferences
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.skills.asSaver
import me.rerere.rikkahub.service.MediaCreationService
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.service.debug.DebugApiManager
import me.rerere.rikkahub.ui.hooks.currentColorMode
import me.rerere.rikkahub.ui.hooks.toKeyboardThemeMode
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkahub.utils.EmojiData
import me.rerere.rikkahub.utils.EmojiUtils
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.SoundEffectPlayer
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.web.WebServerManager
import me.rerere.tts.provider.TTSManager
import org.koin.dsl.module

val appModule =
    module {
        single<me.rerere.rikkahub.data.files.RemoteFileStore> {
            me.rerere.rikkahub.data.files.RemoteFileStore(
                get(),
                get(),
                get<AppScope>(),
            )
        }

        single<Json> { JsonInstant }


        single {
            AppEventBus()
        }

        single { CameraResultBuffer() }
        single { BiometricResultBuffer() }
        single { AppLockManager(context = get(), biometricResultBuffer = get()) }
        // Phase 25 — NFC reader-mode + SAF directory-picker Activity bridges, and the SAF
        // tree-grant store backing the ExternalStorage tools.
        single {
            me.rerere.rikkahub.data.ai.tools.local
                .NfcResultBuffer()
        }
        single {
            me.rerere.rikkahub.data.ai.tools.local
                .SafPickerResultBuffer()
        }
        single {
            me.rerere.rikkahub.data.storage
                .StorageVolumeGrantStore(get())
        }

        single { ScheduledJobRepository(get<me.rerere.rikkahub.data.db.AppDatabase>().scheduledJobDao()) }
        single {
            me.rerere.rikkahub.data.repository.ScheduledJobRunRepository(
                get<me.rerere.rikkahub.data.db.AppDatabase>().scheduledJobRunDao(),
            )
        }
        single {
            val prefs: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences = get()
            me.rerere.rikkahub.service
                .DirectModeActionRunner(
                    json = get(),
                    approvalSnapshot = {
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.HeadlessApprovalSnapshot(
                            yoloEnabled = prefs.currentYolo(),
                            alwaysAllowGrants = prefs.current(),
                        )
                    },
                )
        }
        single { CronJobScheduler(get(), get()) }
        single {
            val db = get<me.rerere.rikkahub.data.db.AppDatabase>()
            SshHostRepository(db.sshHostDao(), platformDao = db.sshHostPlatformDao())
        }
        single { TelegramChatRepository(get<me.rerere.rikkahub.data.db.AppDatabase>().telegramChatDao()) }
        single { TelegramBotPreferences(get()) }
        single {
            me.rerere.rikkahub.browser
                .BrowserPreferences(get())
        }
        single {
            me.rerere.rikkahub.data.preferences
                .TermuxPreferences(get())
        }
        single { KeyboardModePreferences(get()) }
        // Pass 3: Telegram-bound screenshot streamer for headless browser mode. Bound to the
        // [BrowserScreenshotStreamer] interface so [BrowserController.streamScreenshotIfHeadless]
        // can resolve it lazily via Koin without taking a constructor dep — avoids a cycle
        // through TelegramBotClient → TelegramBotPreferences → ... → LocalTools → controller.
        single<me.rerere.rikkahub.browser.BrowserScreenshotStreamer> {
            me.rerere.rikkahub.data.telegram
                .TelegramBrowserScreenshotStreamer(get(), get(), get())
        }
        // Interactive-tool post-action screenshot streamer for headless mode (Telegram bot /
        // cron / sub-agent). Resolves lazily inside each interactive tool's execute lambda so
        // there's no DI cycle through LocalTools → ChatService → ... → TelegramBotClient.
        single<InteractiveToolStreamer> {
            me.rerere.rikkahub.data.telegram
                .TelegramInteractiveToolStreamer(get(), get(), get(), get())
        }
        single {
            me.rerere.rikkahub.data.preferences
                .ToolApprovalPreferences(get())
        }
        single {
            me.rerere.rikkahub.data.network.CleartextApprovalStore(get())
        }
        single {
            TelegramBotClient(
                tokenProvider = {
                    runCatching {
                        // 字面量或 $$引用统一严格解析；未命中给空串，
                        // TelegramBotClient 据此报配置错误、不发请求。
                        when (
                            val r = me.rerere.rikkahub.data.vault.VaultProviderKeyRefs
                                .resolveStrict(get<TelegramBotPreferences>().currentCached().token)
                        ) {
                            is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Literal ->
                                r.value
                            is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Resolved ->
                                r.value
                            is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Unresolved -> {
                                me.rerere.rikkahub.data.log.AppLog.w(
                                    "TelegramBotClient",
                                    "bot token credential reference unresolved: $$${r.ref}",
                                )
                                ""
                            }
                            me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Empty -> ""
                        }
                    }.getOrDefault("")
                },
                configProvider = {
                    runCatching { get<TelegramBotPreferences>().currentCached() }
                        .getOrDefault(me.rerere.rikkahub.data.telegram.TelegramBotConfig())
                },
            )
        }
        // Phase 24 — Telegram long-poll stall tracker. Shared singleton: TelegramBotService's
        // poll loop calls markUpdate() on every getUpdates; the in-service stall checker and
        // DoctorChecks read it. No cross-dependencies, so no DI-cycle risk.
        single {
            me.rerere.rikkahub.data.telegram
                .TelegramPollStallTracker()
        }
        single { NotificationListenerPreferences(get()) }

        // Phase 13: External Automation Intent API
        single {
            me.rerere.rikkahub.automation
                .ExternalAutomationConfig(get())
        }
        single {
            me.rerere.rikkahub.automation.ExternalAutomationDispatcher(
                context = get(),
                config = get(),
                chatService = get(),
                conversationRepo = get(),
                settingsStore = get(),
                appScope = get(),
                // Phase 24 — unified AgentRun ledger writer.
                agentRunRepo = get(),
            )
        }

        // Phase 14: Reliability bundle
        single {
            me.rerere.rikkahub.reliability
                .GitHubReleaseChecker(get())
        }
        single {
            me.rerere.rikkahub.reliability
                .BugReportBuilder(get())
        }

        // Phase 11: Sub-agents
        single {
            me.rerere.rikkahub.subagent
                .SubAgentRegistry()
        }
        single {
            me.rerere.rikkahub.subagent.SubAgentEngine(
                registry = get(),
                // chatService is resolved lazily inside SubAgentEngine to break the
                // ChatService→LocalTools→SubAgentEngine→ChatService cycle. See SubAgentEngine kdoc.
                conversationRepo = get(),
                settingsStore = get(),
                appScope = get(),
                // Phase 24 — unified AgentRun ledger writer. No DI cycle: AgentRunRepository
                // depends only on its DAO.
                agentRunRepo = get(),
            )
        }

        // Phase 16: Skill URL-import
        single {
            val settingsStore = get<me.rerere.rikkahub.data.datastore.SettingsStore>()
            me.rerere.rikkahub.skills.SkillUrlImporter(
                skillManager = get<me.rerere.rikkahub.data.files.SkillManager>().asSaver(),
                allowProxyResolution = {
                    settingsStore.settingsFlow.value.networkSetting.allowProxyResolvedFetchHosts
                },
                allowBenchmarkingLiteral = {
                    settingsStore.settingsFlow.value.networkSetting.allowBenchmarkingLiteralTargets
                },
            )
        }

        // Phase 19B: Skill isolation tester. Eager construction is safe here — ChatService
        // doesn't reach back into SkillTestRunner anywhere, so no DI cycle.
        single {
            me.rerere.rikkahub.skills.SkillTestRunner(
                chatService = get(),
                skillManager = get(),
                conversationRepo = get(),
                settingsStore = get(),
            )
        }

        // Phase 18: JS skills (run_js + secrets store)
        single {
            me.rerere.rikkahub.skills.js
                .JsSkillRunner(get())
        }
        single {
            me.rerere.rikkahub.skills.js
                .SkillSecretsStore(get())
        }

        // Phase 12: Workflows
        single {
            me.rerere.rikkahub.workflow.repository.WorkflowRepository(
                workflowDao = get<me.rerere.rikkahub.data.db.AppDatabase>().workflowDao(),
                workflowRunDao = get<me.rerere.rikkahub.data.db.AppDatabase>().workflowRunDao(),
            )
        }
        single {
            me.rerere.rikkahub.workflow.condition
                .ContextProvider(get())
        }
        single {
            val prefs: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences = get()
            me.rerere.rikkahub.workflow.execution
                .WorkflowActionRunner(
                    approvalSnapshot = {
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.HeadlessApprovalSnapshot(
                            yoloEnabled = prefs.currentYolo(),
                            alwaysAllowGrants = prefs.current(),
                        )
                    },
                )
        }
        single {
            me.rerere.rikkahub.workflow.execution
                .WorkflowEngine(
                    repository = get(),
                    settingsStore = get(),
                    contextProvider = get(),
                    actionRunner = get(),
                ).also { engine ->
                    // Bridge for the repo to notify the engine on delete so the engine's per-workflow
                    // lock map doesn't leak. Lazy because both singletons have to exist first.
                    get<me.rerere.rikkahub.workflow.repository.WorkflowRepository>().bindEngine(engine)
                }
        }
        single {
            me.rerere.rikkahub.workflow.trigger.TriggerRegistry(
                context = get(),
                appScope = get(),
                workflowRepository = get(),
            )
        }

        single {
            me.rerere.rikkahub.data.keyboard.KeyboardApiClient(
                context = get(),
                // 连接握手成功后把当前主题模式同步一次给键盘跟随
                themeModeProvider = {
                    currentColorMode(get<Context>()).toKeyboardThemeMode()
                },
            )
        }

        single {
            LocalTools(
                context = get(),
                eventBus = get(),
                cameraResultBuffer = get(),
                biometricResultBuffer = get(),
                scheduledJobRepository = get(),
                scheduledJobRunRepository = get(),
                cronJobScheduler = get(),
                settingsStore = get(),
                sshHostRepository = get(),
                telegramBotPreferences = get(),
                telegramBotClient = get(),
                notificationListenerPreferences = get(),
                mcpManager = get(),
                externalAutomationConfig = get(),
                gitHubReleaseChecker = get(),
                bugReportBuilder = get(),
                subAgentEngine = get(),
                subAgentRegistry = get(),
                conversationRepo = get(),
                workflowRepository = get(),
                workflowEngine = get(),
                skillUrlImporter = get(),
                skillManager = get(),
                jsSkillRunner = get(),
                skillSecretsStore = get(),
                vaultRepository = get(),
                browserPreferences = get(),
                termuxPreferences = get(),
                interactiveToolStreamer = get(),
                nfcResultBuffer = get(),
                safPickerResultBuffer = get(),
                storageVolumeGrantStore = get(),
                okHttpClient = get(),
                keyboardApiClient = get(),
                doctorChecks = get(),
                providerManager = get(),
            )
        }

        single {
            me.rerere.rikkahub.data.ai.mcp.server.LocalMcpServerManager(
                context = get(),
                settingsStore = get(),
                localTools = get(),
                vaultRepository = get(),
                toolApprovalPreferences = get(),
            )
        }

        single {
            me.rerere.rikkahub.data.ai.backend.BackendInteractionNotifier(
                context = get(),
                client = get(),
            )
        }

        single {
            UpdateChecker(
                client = get(),
                appScope = get(),
            )
        }

        single {
            AppScope()
        }

        single<EmojiData> {
            EmojiUtils.loadEmoji(get())
        }

        single {
            TTSManager(get())
        }

        single {
            SoundEffectPlayer(get())
        }

        single {
            WorkspaceTerminalSessionManager(get(), get(), get(), get())
        }

        single {
            AILoggingManager(get(), get())
        }

        // Phase 22A: Local-LLM on-device providers
        single { me.rerere.locallm.LocalRuntimePreferences(get()) }
        single {
            me.rerere.locallm.litert
                .LiteRtRuntime(get())
        }
        // 本地 llama.cpp 推理线（llama-cpp 模块；JNI 面已由 keepRules 保留）
        single { me.rerere.llamacpp.LlamaCppRuntime() }

        single {
            me.rerere.rikkahub.data.ai.tools.ChatToolFactory(
                context = get(),
                json = get(),
                memoryRepository = get(),
                localTools = get(),
                mcpManager = get(),
                skillManager = get(),
                workspaceRepository = get(),
                conversationRepository = get(),
            )
        }

        single {
            me.rerere.mediagen.provider.MediaGenerationManager(client = get())
        }
        single {
            MediaCreationService(
                context = get(), appScope = get(), settingsStore = get(), repository = get(),
                manager = get(), remoteFileStore = get(), okHttpClient = get(),
            )
        }
        single {
            ChatService(
                context = get(),
                appScope = get(),
                appEventBus = get(),
                settingsStore = get(),
                conversationRepo = get(),
                memoryRepository = get(),
                generationLoop = get(),
                chatToolFactory = get(),
                templateTransformer = get(),
                providerManager = get(),
                localTools = get(),
                mcpManager = get(),
                filesManager = get(),
                skillManager = get(),
                toolApprovalPreferences = get(),
                workspaceRepository = get(),
                folderRepository = get(),
                compressedArchiveDao = get(),
                draftStore = get(),
            )
        }

        single {
            WebServerManager(
                context = get(),
                appScope = get(),
                chatService = get(),
                conversationRepo = get(),
                folderRepo = get(),
                settingsStore = get(),
                filesManager = get(),
                vaultRepository = get(),
                vaultSessionManager = get(),
            )
        }

        single {
            me.rerere.rikkahub.data.vault.VaultSessionManager(
                context = get(),
            )
        }

        single {
            me.rerere.rikkahub.data.ai.BackendWebBridge(
                context = get(),
                vaultRepository = get(),
            )
        }

        single {
            me.rerere.rikkahub.ui.pages.setting.doctor.DoctorChecks(
                context = get(),
                settingsStore = get(),
                telegramPrefs = get(),
                workflowRepository = get(),
                scheduledJobRepository = get(),
                scheduledJobRunRepository = get(),
                conversationRepository = get(),
                database = get(),
                // Pass 3: surface the browser write-tools-enabled INFO row + profile-dir AutoFix.
                browserPreferences = get(),
                // Phase 25: surface the SAF granted-directories live count.
                storageVolumeGrantStore = get(),
                // LiteRT accelerator status row in the Doctor: shows the persisted backend
                // decision so a silent GPU -> CPU fallback is visible.
                localRuntimePreferences = get(),
            )
        }

        single {
            val context: Context = get()
            DebugApiManager(context)
        }

    }
