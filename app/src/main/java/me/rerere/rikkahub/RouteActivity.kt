package me.rerere.rikkahub

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import com.dokar.sonner.Toaster
import com.dokar.sonner.rememberToasterState
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.DEFAULT_GEMINI_OAUTH_PROVIDER_ID
import me.rerere.rikkahub.data.db.DatabaseMigrationTracker
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.ui.activity.SafeModeActivity
import me.rerere.rikkahub.ui.components.ExternalToolApprovalHost
import me.rerere.rikkahub.ui.components.ui.TTSController
import me.rerere.rikkahub.qa.QaReleaseAutomationReminderDialogHost
import me.rerere.rikkahub.qa.QaTestBuildWarningDialogHost
import me.rerere.rikkahub.qa.QaDeepLinks
import me.rerere.rikkahub.ui.context.LocalActivityResultRegistryOrNull
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalASRState
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.context.navigateToChatInStack
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState
import me.rerere.rikkahub.ui.hooks.rememberCustomAsrState
import me.rerere.rikkahub.ui.pages.assistant.AssistantPage
import me.rerere.rikkahub.ui.pages.mediacreation.MediaCreationPage
import me.rerere.rikkahub.ui.pages.mediacreation.MediaCreationSessionsPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantBasicPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantDetailPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantExtensionsPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantLocalToolPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantMcpPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantMemoryPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantPromptPage
import me.rerere.rikkahub.ui.pages.assistant.detail.AssistantRequestPage
import me.rerere.rikkahub.ui.pages.backup.BackupPage
import me.rerere.rikkahub.ui.pages.chat.ChatPage
import me.rerere.rikkahub.ui.pages.home.HomePage
import me.rerere.rikkahub.ui.pages.debug.DebugPage
import me.rerere.rikkahub.ui.pages.developer.DeveloperPage
import me.rerere.rikkahub.ui.pages.extensions.ExtensionsPage
import me.rerere.rikkahub.ui.pages.extensions.PromptPage
import me.rerere.rikkahub.ui.pages.extensions.QuickMessagesPage
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillDetailPage
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillsPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceDetailPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceFileEditorPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspacePage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceSshEditorPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.TerminalCustomKeysPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.TerminalQuickCommandsPage
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalPage
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.rikkahub.ui.pages.favorite.FavoritePage
import me.rerere.rikkahub.ui.pages.history.HistoryPage
import me.rerere.rikkahub.ui.pages.imggen.ImageGenPage
import me.rerere.rikkahub.ui.pages.log.LogPage
import me.rerere.rikkahub.ui.pages.search.SearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingAboutPage
import me.rerere.rikkahub.ui.pages.setting.SettingAccessibilityPage
import me.rerere.rikkahub.ui.pages.setting.SettingNotificationsPage
import me.rerere.rikkahub.ui.pages.setting.SettingPermissionsPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesThemePage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesNotificationPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesGeneralPage
import me.rerere.rikkahub.ui.pages.setting.SettingPreferencesUIPage
import me.rerere.rikkahub.ui.pages.setting.SettingPrivacyPolicyPage
import me.rerere.rikkahub.ui.pages.setting.SettingThemePage
import me.rerere.rikkahub.ui.pages.setting.SettingFilesPage
import me.rerere.rikkahub.ui.pages.setting.SettingUsagePricingPage
import me.rerere.rikkahub.ui.pages.setting.SettingUsageStatsPage
import me.rerere.rikkahub.ui.pages.setting.SettingMcpPage
import me.rerere.rikkahub.ui.pages.setting.SettingModelCapabilityEditorPage
import me.rerere.rikkahub.ui.pages.setting.SettingModelPage
import me.rerere.rikkahub.ui.pages.setting.SettingPage
import me.rerere.rikkahub.ui.pages.setting.SettingProviderDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingProviderPage
import me.rerere.rikkahub.ui.pages.setting.SettingSearchDetailPage
import me.rerere.rikkahub.ui.pages.setting.SettingSearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingsSearchPage
import me.rerere.rikkahub.ui.pages.setting.SettingTTSPage
import me.rerere.rikkahub.ui.pages.setting.SettingSpeechPage
import me.rerere.rikkahub.ui.pages.agy.AgyClientPage
import me.rerere.rikkahub.ui.pages.setting.SettingAcpSubagentPage
import me.rerere.rikkahub.ui.pages.setting.SettingSubAgentsPage
import me.rerere.rikkahub.ui.pages.setting.SettingTelegramPage
import me.rerere.rikkahub.ui.pages.setting.SettingWebServerPage
import me.rerere.rikkahub.ui.pages.setting.SettingWebBridgePage
import me.rerere.rikkahub.ui.pages.setting.SettingWebPage
import me.rerere.rikkahub.ui.pages.share.handler.ShareHandlerPage
import me.rerere.rikkahub.utils.InternalShareHandoff
import me.rerere.rikkahub.utils.capSharedText
import me.rerere.rikkahub.utils.isAcceptableSharedStream
import me.rerere.rikkahub.utils.resolveSharedStreamUri
import me.rerere.rikkahub.utils.resolveSharedStreamUris
import me.rerere.rikkahub.utils.sharedTextAsMarkdown
import me.rerere.rikkahub.ui.pages.stats.StatsPage
import me.rerere.rikkahub.ui.pages.translator.TranslatorPage
import me.rerere.rikkahub.ui.pages.webview.WebViewPage
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import me.rerere.rikkahub.widget.WidgetActionActivity
import me.rerere.rikkahub.widget.WidgetDictationRequestTracker
import me.rerere.rikkahub.widget.resolveInitialRouteChatIds
import me.rerere.rikkahub.utils.CrashHandler
import okhttp3.OkHttpClient
import org.koin.android.ext.android.inject
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private const val TAG = "RouteActivity"

/** SharedPreferences key for IM mode; read synchronously at startup. */
const val IM_MODE_PREFERENCE = "im_mode"
private const val ACTION_TRANSLATE = "me.rerere.rikkahub.action.TRANSLATE"
private const val ACTION_IMAGE_GEN = "me.rerere.rikkahub.action.IMAGE_GEN"
private const val ACTION_NEW_CHAT = "me.rerere.rikkahub.action.NEW_CHAT"
private const val ACTION_VOICE_INPUT = "me.rerere.rikkahub.action.VOICE_INPUT"

class RouteActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_CODEX_SETTINGS = "open_codex_settings"
        const val EXTRA_OPEN_CHATGPT_SETTINGS = "open_chatgpt_settings"
        const val EXTRA_CHATGPT_PROVIDER_ID = "chatgpt_provider_id"
        const val EXTRA_OPEN_GEMINI_SETTINGS = "open_gemini_settings"
        const val EXTRA_OPEN_WEB_SERVER_SETTINGS = "open_web_server_settings"
        const val EXTRA_OPEN_AGY_CLIENT = "open_agy_client"
        const val EXTRA_AGY_CLIENT_HOST = "agy_client_host"

        /** 保存/恢复导航栈中的会话 id，避免界面重建后落到新会话。 */
        private const val KEY_CHAT_STACK = "rikkahub_chat_stack"
        private const val KEY_IM_HOME = "rikkahub_im_home"
    }

    private val okHttpClient by inject<OkHttpClient>()
    private val settingsStore by inject<SettingsStore>()
    private val appLockManager by inject<me.rerere.rikkahub.data.security.AppLockManager>()
    private val chatService by inject<me.rerere.rikkahub.service.ChatService>()
    private var navStack: MutableList<NavKey>? = null
    private val pendingIntents = ArrayDeque<Intent>()
    private val widgetDictationTracker = WidgetDictationRequestTracker()
    internal val widgetDictationRequest get() = widgetDictationTracker.request

    // 界面被系统回收后重建时，用这里带回原来的会话栈；
    // null 表示真正的冷启动（按偏好决定是否新建会话）。
    private var restoredChatIds: List<String>? = null
    private var restoredImHome: Boolean = false

    // Volume key listener registry — last registered handler wins
    internal val volumeKeyListeners = mutableListOf<(isVolumeUp: Boolean) -> Boolean>()

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val isVolumeUp = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> true
                KeyEvent.KEYCODE_VOLUME_DOWN -> false
                else -> return super.dispatchKeyEvent(event)
            }
            if (volumeKeyListeners.lastOrNull()?.invoke(isVolumeUp) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        disableNavigationBarContrast()
        super.onCreate(savedInstanceState)
        if (CrashHandler.hasCrashed(this)) {
            startActivity(Intent(this, SafeModeActivity::class.java))
            finish()
            return
        }
        // Approval-card host: cleartext decisions only wait while a host
        // activity is started (see CleartextApprovalManager).
        me.rerere.rikkahub.data.network.CleartextApprovalManager.attachApprovalHost(this)
        if (savedInstanceState == null) {
            handleIntent(intent)
        } else {
            restoredChatIds = savedInstanceState.getStringArrayList(KEY_CHAT_STACK)?.toList()
            restoredImHome = savedInstanceState.getBoolean(KEY_IM_HOME, false)
        }
        widgetDictationTracker.capture(intent, ::validConversationIdOrNull)
        setContent {
            RikkahubTheme {
                @OptIn(coil3.annotation.ExperimentalCoilApi::class)
                setSingletonImageLoaderFactory { context ->
                    ImageLoader.Builder(context)
                        .crossfade(true)
                        .components {
                            add(OkHttpNetworkFetcherFactory(
                                callFactory = { okHttpClient },
                                cacheStrategy = { CacheControlCacheStrategy() },
                            ))
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                add(AnimatedImageDecoder.Factory())
                            } else {
                                add(GifDecoder.Factory())
                            }
                            add(SvgDecoder.Factory(scaleToDensity = true))
                        }
                        .build()
                }
                AppRoutes()
                ExternalToolApprovalHost()
                me.rerere.rikkahub.ui.components.message.CleartextApprovalDialog()
            }
        }
    }

    private fun disableNavigationBarContrast() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
    }

    // 外部分享的附件引用校验：拒绝指向本应用自身 provider 或私有目录的引用，
    // 附件随后以本应用身份读取，发送方不能借此提供自己无权读取的内容。
    private fun isAcceptableExternalStream(uri: String): Boolean {
        val privatePrefixes = listOfNotNull(
            filesDir.parentFile?.absolutePath,
            "/data/data/$packageName",
            "/data/user/0/$packageName",
        )
        return isAcceptableSharedStream(uri, packageName, privatePrefixes)
    }

    // Intent action → 目标页面；与 handleIntent 分开，避免单函数分支过多。
    private fun resolveIntentDestination(intent: Intent): Screen? = when (intent.action) {
        ACTION_TRANSLATE -> Screen.Translator
        ACTION_IMAGE_GEN -> Screen.ImageGen
        ACTION_NEW_CHAT -> Screen.Chat(Uuid.random().toString())
        ACTION_VOICE_INPUT -> Screen.Chat(Uuid.random().toString(), autoVoice = true)
        Intent.ACTION_VIEW -> QaDeepLinks.resolve(
            uri = intent.data,
            activeAssistantId = settingsStore.settingsFlow.value.assistantId.toString(),
        ) ?: validConversationIdOrNull(intent.getStringExtra("conversationId"))?.let { Screen.Chat(it) }
        Intent.ACTION_SEND -> {
            val stream = intent.resolveSharedStreamUri()
            val internal = InternalShareHandoff.consume(
                intent.getStringExtra(InternalShareHandoff.EXTRA_TOKEN),
                stream,
            )
            val accepted = stream?.takeIf { internal || isAcceptableExternalStream(it) }
            Screen.ShareHandler(
                text = intent.sharedTextAsMarkdown(),
                streamUris = listOfNotNull(accepted),
                droppedStreamCount = if (stream != null && accepted == null) 1 else 0,
            )
        }
        Intent.ACTION_SEND_MULTIPLE -> intent.resolveSharedStreamUris().let { shared ->
            val accepted = shared.uris.filter { isAcceptableExternalStream(it) }
            Screen.ShareHandler(
                text = intent.sharedTextAsMarkdown(),
                streamUris = accepted,
                droppedStreamCount = shared.droppedCount + (shared.uris.size - accepted.size),
            )
        }
        Intent.ACTION_PROCESS_TEXT -> Screen.ShareHandler(
            text = capSharedText(
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
            ),
        )
        else -> validConversationIdOrNull(intent.getStringExtra("conversationId"))?.let { Screen.Chat(it) }
    }

    /**
     * Replay a quick reply typed while locked, exactly once: the handoff
     * token is consumed (a re-delivered intent finds nothing) and removed
     * from the intent before navigation may queue it again. The originating
     * notification is cancelled only after the send is handed off.
     */
    private fun replayPendingNotificationReply(intent: Intent) {
        val token = intent.getStringExtra(
            me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_PENDING_REPLY_TOKEN,
        ) ?: return
        intent.removeExtra(
            me.rerere.rikkahub.service.ChatNotificationActionReceiver.EXTRA_PENDING_REPLY_TOKEN,
        )
        val reply = me.rerere.rikkahub.service.NotificationReplyHandoff.consume(token) ?: return
        val conversationId = Uuid.parseOrNull(reply.conversationId) ?: return
        chatService.sendMessage(
            conversationId,
            listOf(me.rerere.ai.ui.UIMessagePart.Text(reply.text)),
            origin = ConversationOrigin.APP,
        )
        if (reply.notificationId != 0) {
            androidx.core.app.NotificationManagerCompat.from(this).cancel(reply.notificationId)
        }
    }

    /**
     * Drain queued intents once unlocked. Works on a snapshot: handleIntent
     * re-queues while locked or before the nav stack exists, so draining the
     * live deque in a while loop would spin on the same intent forever.
     */
    private fun drainPendingIntents() {
        if (appLockManager.isLockedNow()) return
        val batch = pendingIntents.toList()
        pendingIntents.clear()
        batch.forEach { handleIntent(it) }
    }

    private fun handleIntent(intent: Intent) {
        if (appLockManager.isLockedNow()) { pendingIntents.addLast(intent); return }
        replayPendingNotificationReply(intent)
        val backStack = navStack ?: run {
            // Compose 尚未创建导航栈，待就绪后处理。
            pendingIntents.addLast(intent)
            return
        }
        val destination = resolveIntentDestination(intent)
        if (destination != null && backStack.lastOrNull() != destination) {
            if (destination is Screen.Chat && backStack.firstOrNull() == Screen.Home) {
                // IM mode: the opened chat sits directly above Home so Back
                // returns to the list, not to whatever page was on top.
                navigateToChatInStack(backStack, destination)
            } else {
                backStack.add(destination)
            }
        }
    }

    /**
     * External conversation ids (intent extras / deep links) are untrusted input:
     * only a well-formed id may open a chat. Anything else is ignored instead of
     * crashing `Uuid.parse` when the chat entry composes — and, because the same
     * intent is re-delivered on recreation, crashing there would repeat forever.
     */
    private fun validConversationIdOrNull(raw: String?): String? =
        raw?.takeIf { Uuid.parseOrNull(it) != null }

    internal fun consumeWidgetDictationRequest(sequence: Long) = widgetDictationTracker.consume(sequence)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        widgetDictationTracker.capture(intent, ::validConversationIdOrNull)
        intent.consumeSettingsRouteDestinations().forEach { destination ->
            navStack?.let { stack ->
                if (stack.lastOrNull() != destination) stack.add(destination)
            }
        }
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 记录当前栈里的会话，供界面重建时恢复；其它页面（设置/扩展等）无需持久化。
        val ids = navStack?.filterIsInstance<Screen.Chat>()?.filterNot { it.temporary }?.map { it.id }.orEmpty()
        if (ids.isNotEmpty()) {
            outState.putStringArrayList(KEY_CHAT_STACK, ArrayList(ids))
        }
        outState.putBoolean(KEY_IM_HOME, navStack?.firstOrNull() == Screen.Home)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun AppRoutes() {
        val toastState = rememberToasterState()
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        LaunchedEffect(settings.displaySetting.appIconPreset) {
            me.rerere.rikkahub.utils.AppIconManager.syncTaskDescription(this@RouteActivity, settings.displaySetting.appIconPreset)
        }
        val tts = rememberCustomTtsState()
        val asr = rememberCustomAsrState()
        val eventBus = koinInject<AppEventBus>()
        LaunchedEffect(tts) {
            eventBus.events.collect { event ->
                when (event) {
                    is AppEvent.Speak -> tts.speak(event.text)
                    else -> {}
                }
            }
        }
        val migrationState by DatabaseMigrationTracker.state.collectAsStateWithLifecycle()

        // Resolve once per composition (not on every recomposition) so a later removeExtra()
        // of "conversationId" can't flip which rememberNavBackStack() branch below gets called.
        val deepLinkConversationId = remember { intent?.getStringExtra("conversationId") }
        // 界面重建（非冷启动）时回到原来的会话，不因"启动时新建对话"偏好而跳到新会话；
        // 冷启动仍按偏好执行。Chat 的附加字段（分享文本/文件）在重建场景已提交，不再带回。
        val restored = restoredChatIds?.takeIf { it.isNotEmpty() }
        // IM mode decides the stack bottom synchronously from preferences,
        // before settings finish loading; classic mode is unchanged.
        val imModeOnStart = remember {
            restoredImHome || (restored == null && readBooleanPreference(IM_MODE_PREFERENCE, false))
        }
        val initialChatIds = remember {
            resolveInitialRouteChatIds(
                restoredChatIds = restored,
                imModeOnStart = imModeOnStart,
                deepLinkConversationId = deepLinkConversationId,
                createNewOnStart = { readBooleanPreference("create_new_conversation_on_start", true) },
                lastConversationId = { readStringPreference("lastConversationId", null) },
                widgetConversationId = {
                    if (intent.getBooleanExtra(WidgetActionActivity.EXTRA_WIDGET_CONVERSATION, false)) {
                        deepLinkConversationId
                    } else {
                        null
                    }
                },
                newId = { Uuid.random().toString() },
            )
        }

        val initialStack: List<NavKey> = remember {
            buildList {
                if (imModeOnStart) add(Screen.Home)
                initialChatIds.forEach { add(Screen.Chat(it)) }
                if (isEmpty()) add(Screen.Chat(Uuid.random().toString()))
            }
        }
        // At most Home plus two chats (deep link over the default chat).
        val backStack = when (initialStack.size) {
            1 -> rememberNavBackStack(initialStack[0])
            2 -> rememberNavBackStack(initialStack[0], initialStack[1])
            else -> rememberNavBackStack(initialStack[0], initialStack[1], initialStack[2])
        }
        SideEffect {
            navStack = backStack
            drainPendingIntents()
        }

        LaunchedEffect(backStack) {
            if (intent.getBooleanExtra(EXTRA_OPEN_CODEX_SETTINGS, false)) {
                val destination = Screen.SettingProviderDetail(DEFAULT_CODEX_PROVIDER_ID.toString())
                if (backStack.lastOrNull() != destination) backStack.add(destination)
                intent.removeExtra(EXTRA_OPEN_CODEX_SETTINGS)
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_CHATGPT_SETTINGS, false)) {
                val providerId = intent.getStringExtra(EXTRA_CHATGPT_PROVIDER_ID)
                if (providerId != null && Uuid.parseOrNull(providerId) != null) {
                    val destination = Screen.SettingProviderDetail(providerId)
                    if (backStack.lastOrNull() != destination) backStack.add(destination)
                }
                intent.removeExtra(EXTRA_OPEN_CHATGPT_SETTINGS)
                intent.removeExtra(EXTRA_CHATGPT_PROVIDER_ID)
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_GEMINI_SETTINGS, false)) {
                val destination =
                    Screen.SettingProviderDetail(DEFAULT_GEMINI_OAUTH_PROVIDER_ID.toString())
                if (backStack.lastOrNull() != destination) backStack.add(destination)
                intent.removeExtra(EXTRA_OPEN_GEMINI_SETTINGS)
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_WEB_SERVER_SETTINGS, false)) {
                val destination = Screen.SettingWebServer
                if (backStack.lastOrNull() != destination) backStack.add(destination)
                intent.removeExtra(EXTRA_OPEN_WEB_SERVER_SETTINGS)
            }
            if (intent.getBooleanExtra(EXTRA_OPEN_AGY_CLIENT, false)) {
                val destination = Screen.AgyClient(
                    intent.getStringExtra(EXTRA_AGY_CLIENT_HOST).orEmpty(),
                )
                if (backStack.lastOrNull() != destination) backStack.add(destination)
                intent.removeExtra(EXTRA_OPEN_AGY_CLIENT)
                intent.removeExtra(EXTRA_AGY_CLIENT_HOST)
            }
            // Deep link was already consumed into the initial back stack above; clear it so a
            // future recreation with the same Intent doesn't re-push it (mirrors how
            // EXTRA_OPEN_CODEX_SETTINGS is cleared above).
            if (deepLinkConversationId != null) {
                intent.removeExtra("conversationId")
            }
            intent.removeExtra(WidgetActionActivity.EXTRA_WIDGET_CONVERSATION)
        }


        val focusManager = LocalFocusManager.current
        val keyboardController = LocalSoftwareKeyboardController.current
        val navigator = remember(backStack, focusManager, keyboardController) {
            Navigator(
                backStack = backStack,
                onBeforePop = {
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                },
            )
        }

        SharedTransitionLayout {
            CompositionLocalProvider(
                LocalNavController provides navigator,
                LocalActivityResultRegistryOrNull provides this@RouteActivity,
                LocalSharedTransitionScope provides this,
                LocalSettings provides settings,
                LocalToaster provides toastState,
                LocalTTSState provides tts,
                LocalASRState provides asr,
            ) {
                Toaster(
                    state = toastState,
                    darkTheme = LocalDarkMode.current,
                    richColors = true,
                    alignment = Alignment.TopCenter,
                    showCloseButton = true,
                )
                QaTestBuildWarningDialogHost()
                QaReleaseAutomationReminderDialogHost()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true }
                        .background(MaterialTheme.colorScheme.background)
                ) {
                    me.rerere.rikkahub.ui.pages.security.AppLockGateHost(appLockManager, window, { drainPendingIntents() }) { NavDisplay(
                        backStack = backStack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        modifier = Modifier.fillMaxSize().padding(top = if (BuildConfig.DEBUG || settings.aiAutomationModeEnabled) 20.dp else 0.dp),
                        // 同一帧内连续两次返回时 NavDisplay 的返回状态还没更新，会多回调一次，不加判断会把栈弹空
                        onBack = { navigator.popBackStack() },
                        transitionSpec = {
                            if (backStack.size == 1) fadeIn() togetherWith fadeOut()
                            else {
                                slideInHorizontally { it } togetherWith
                                    slideOutHorizontally { -it / 2 } + scaleOut(targetScale = 0.7f) + fadeOut()
                            }
                        },
                        popTransitionSpec = {
                            slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                slideOutHorizontally { it }
                        },
                        predictivePopTransitionSpec = {
                            slideInHorizontally { -it / 2 } + scaleIn(initialScale = 0.7f) + fadeIn() togetherWith
                                slideOutHorizontally { it }
                        },
                        entryProvider = entryProvider {
                            entry<Screen.Chat>(
                                metadata = NavDisplay.transitionSpec { fadeIn() togetherWith fadeOut() }
                                        + NavDisplay.popTransitionSpec { fadeIn() togetherWith fadeOut() }
                            ) { key ->
                                ChatPage(
                                    // Last line of defence for ids that reach the back
                                    // stack unchecked (e.g. restored from a saved stack
                                    // written before validation): open a fresh chat
                                    // instead of crashing on Uuid.parse.
                                    id = Uuid.parseOrNull(key.id) ?: Uuid.random(),
                                    text = key.text,
                                    files = key.files.map { it.toUri() },
                                    nodeId = key.nodeId?.let { Uuid.parseOrNull(it) },
                                    assistantId = key.assistantId?.let { Uuid.parseOrNull(it) },
                                    autoVoice = key.autoVoice,
                                    temporary = key.temporary,
                                )
                            }

                            entry<Screen.Home> {
                                HomePage()
                            }

                            entry<Screen.ShareHandler> { key ->
                                ShareHandlerPage(
                                    text = key.text,
                                    images = key.streamUris,
                                    droppedStreamCount = key.droppedStreamCount,
                                )
                            }

                            registerHistoryAndSecurityEntries()

                            entry<Screen.Favorite> {
                                FavoritePage()
                            }

                            entry<Screen.Assistant> {
                                AssistantPage()
                            }

                            entry<Screen.AssistantDetail> { key ->
                                AssistantDetailPage(key.id)
                            }

                            entry<Screen.AssistantBasic> { key ->
                                AssistantBasicPage(key.id)
                            }

                            entry<Screen.AssistantPrompt> { key ->
                                AssistantPromptPage(key.id)
                            }

                            entry<Screen.AssistantMemory> { key ->
                                AssistantMemoryPage(key.id)
                            }

                            entry<Screen.AssistantRequest> { key ->
                                AssistantRequestPage(key.id)
                            }

                            entry<Screen.AssistantMcp> { key ->
                                AssistantMcpPage(key.id)
                            }

                            entry<Screen.AssistantLocalTool> { key ->
                                AssistantLocalToolPage(key.id)
                            }

                            entry<Screen.AssistantInjections> { key ->
                                AssistantExtensionsPage(key.id)
                            }

                            entry<Screen.Translator> {
                                TranslatorPage()
                            }

                            entry<Screen.Setting> {
                                SettingPage()
                            }

                            entry<Screen.SettingsSearch> {
                                SettingsSearchPage()
                            }

                            entry<Screen.Backup> {
                                BackupPage()
                            }

                            entry<Screen.ImageGen> {
                                ImageGenPage()
                            }
                            entry<Screen.MediaCreationSessions> { MediaCreationSessionsPage() }
                            entry<Screen.MediaCreation> { key -> MediaCreationPage(key.id) }
                            entry<Screen.SettingMedia> { me.rerere.rikkahub.ui.pages.setting.SettingMediaPage() }
                            entry<Screen.SettingMediaProviderDetail> { key ->
                                val id = Uuid.parseOrNull(key.providerId)
                                if (id == null) me.rerere.rikkahub.ui.pages.setting.SettingMediaPage()
                                else me.rerere.rikkahub.ui.pages.setting.SettingMediaProviderDetailPage(id)
                            }

                            entry<Screen.WebView> { key ->
                                WebViewPage(key.url, key.contentId)
                            }

                            entry<Screen.SettingTheme> {
                                SettingThemePage()
                            }

                            entry<Screen.SettingPreferences> {
                                SettingPreferencesPage()
                            }

                            entry<Screen.SettingPreferencesTheme> {
                                SettingPreferencesThemePage()
                            }

                            entry<Screen.SettingPreferencesNotification> {
                                SettingPreferencesNotificationPage()
                            }

                            entry<Screen.SettingPreferencesGeneral> {
                                SettingPreferencesGeneralPage()
                            }

                            entry<Screen.SettingPreferencesUI> {
                                SettingPreferencesUIPage()
                            }

                            entry<Screen.SettingProvider> {
                                SettingProviderPage()
                            }

                            entry<Screen.SettingProviderDetail> { key ->
                                // providerId 可能来自导出的 OAuth 回调深链（任意应用/网页可构造）：
                                // 非法值直接回落列表页，不能让 Uuid.parse 抛到主线程
                                //（与会话 id 的 validConversationIdOrNull 同一教训）。
                                val id = Uuid.parseOrNull(key.providerId)
                                if (id == null) SettingProviderPage() else SettingProviderDetailPage(id)
                            }

                            entry<Screen.SettingProviderDetailNew> { key ->
                                SettingProviderDetailPage(id = null, createType = key.providerKey)
                            }

                            entry<Screen.SettingModels> {
                                SettingModelPage()
                            }

                            entry<Screen.SettingModelCapabilityEditor> {
                                SettingModelCapabilityEditorPage()
                            }

                            entry<Screen.SettingAbout> {
                                SettingAboutPage()
                            }

                            entry<Screen.SettingPrivacyPolicy> {
                                SettingPrivacyPolicyPage()
                            }

                            entry<Screen.SettingSearch> {
                                SettingSearchPage()
                            }

                            entry<Screen.SettingTTS> {
                                SettingTTSPage()
                            }
                            entry<Screen.SettingSearchDetail> { key ->
                                val id = Uuid.parse(key.serviceId)
                                SettingSearchDetailPage(id)
                            }

                            entry<Screen.SettingSpeech> {
                                SettingSpeechPage()
                            }

                            entry<Screen.SettingMcp> {
                                SettingMcpPage()
                            }

                            entry<Screen.SettingSubAgents> {
                                SettingSubAgentsPage()
                            }

                            entry<Screen.SettingAcpSubagent> {
                                SettingAcpSubagentPage()
                            }

                            entry<Screen.AgyClient> { key ->
                                AgyClientPage(hostName = key.hostName)
                            }

                            entry<Screen.SettingFiles> {
                                SettingFilesPage()
                            }

                            entry<Screen.SettingUsageStats> {
                                SettingUsageStatsPage()
                            }

                            entry<Screen.SettingUsagePricing> {
                                SettingUsagePricingPage()
                            }

                            entry<Screen.SettingWeb> {
                                SettingWebPage()
                            }
                            entry<Screen.SettingWebServer> {
                                SettingWebServerPage()
                            }

                            entry<Screen.SettingWebBridge> {
                                SettingWebBridgePage()
                            }

                            entry<Screen.SettingTelegram> {
                                SettingTelegramPage()
                            }

                            entry<Screen.SettingWorkflows> {
                                me.rerere.rikkahub.workflow.ui.WorkflowsScreen()
                            }

                            entry<Screen.WorkflowDetail> { key ->
                                me.rerere.rikkahub.workflow.ui.WorkflowDetailScreen(workflowId = key.id)
                            }

                            entry<Screen.SettingScheduledJobs> {
                                me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduledJobsScreen()
                            }

                            entry<Screen.SettingBrowser> {
                                me.rerere.rikkahub.ui.pages.setting.browser.SettingBrowserPage()
                            }

                            entry<Screen.SettingTermux> {
                                me.rerere.rikkahub.ui.pages.setting.termux.SettingTermuxPage()
                            }

                            entry<Screen.SettingShizuku> {
                                me.rerere.rikkahub.ui.pages.setting.shizuku.SettingShizukuPage()
                            }
                            entry<Screen.SettingPreferencesNetwork> {
                                me.rerere.rikkahub.ui.pages.setting.SettingPreferencesNetworkPage()
                            }
                            entry<Screen.SettingNetworkProxy> {
                                me.rerere.rikkahub.ui.pages.setting.SettingNetworkProxyPage()
                            }
                            entry<Screen.SettingSecurityExceptions> {
                                me.rerere.rikkahub.ui.pages.setting.SettingSecurityExceptionsPage()
                            }
                            entry<Screen.SettingNetworkDns> {
                                me.rerere.rikkahub.ui.pages.setting.SettingNetworkDnsPage()
                            }
                            entry<Screen.SettingNetworkHostOverrides> {
                                me.rerere.rikkahub.ui.pages.setting.SettingNetworkHostOverridesPage()
                            }
                            entry<Screen.SettingNetworkTunnel> {
                                me.rerere.rikkahub.ui.pages.setting.SettingNetworkTunnelPage()
                            }
                            entry<Screen.SettingNetworkRouting> {
                                me.rerere.rikkahub.ui.pages.setting.SettingNetworkRoutingPage()
                            }
                            entry<Screen.TunnelDiagnostics> {
                                me.rerere.rikkahub.ui.pages.setting.TunnelDiagnosticsPage()
                            }

                            entry<Screen.SettingSshHosts> {
                                me.rerere.rikkahub.ui.pages.setting.SettingSshHostsPage()
                            }
                            entry<Screen.SettingTrustedKeys> {
                                me.rerere.rikkahub.ui.pages.setting.SettingTrustedKeysPage()
                            }
                            entry<Screen.SshTerminal> {
                                me.rerere.rikkahub.ui.pages.setting.SshTerminalPage(it.hostName, it.initialCwd, dialAddress = it.dialAddress)
                            }
                            entry<Screen.BackendService> {
                                me.rerere.rikkahub.ui.pages.setting.backend.BackendServicePage()
                            }
                            entry<Screen.Vault> {
                                me.rerere.rikkahub.ui.pages.setting.VaultPage()
                            }
                            entry<Screen.VaultCredentials> {
                                me.rerere.rikkahub.ui.pages.setting.VaultCredentialsPage()
                            }

                            entry<Screen.ScheduledJobDetail> { key ->
                                me.rerere.rikkahub.ui.pages.setting.scheduledjobs.ScheduledJobDetailScreen(jobId = key.id)
                            }

                            entry<Screen.SettingDoctor> {
                                me.rerere.rikkahub.ui.pages.setting.doctor.DoctorScreen()
                            }

                            entry<Screen.SettingToolApprovals> {
                                me.rerere.rikkahub.ui.pages.setting.SettingToolApprovalsPage()
                            }

                            entry<Screen.SettingTools> {
                                me.rerere.rikkahub.ui.pages.setting.SettingToolsPage()
                            }

                            entry<Screen.SettingAccessibility> {
                                SettingAccessibilityPage()
                            }

                            entry<Screen.SettingNotifications> {
                                SettingNotificationsPage()
                            }

                            entry<Screen.SettingPermissions> {
                                SettingPermissionsPage()
                            }

                            entry<Screen.Developer> {
                                DeveloperPage()
                            }

                            entry<Screen.Debug> {
                                DebugPage()
                            }

                            entry<Screen.Log> {
                                LogPage()
                            }

                            entry<Screen.Extensions> {
                                ExtensionsPage()
                            }

                            entry<Screen.QuickMessages> {
                                QuickMessagesPage()
                            }

                            entry<Screen.Prompts> {
                                PromptPage()
                            }

                            entry<Screen.Skills> {
                                SkillsPage()
                            }

                            entry<Screen.Workspaces> { key ->
                                WorkspacePage(openCreate = key.openCreate)
                            }

                            entry<Screen.WorkspaceDetail> { key ->
                                WorkspaceDetailPage(key.id)
                            }

                            entry<Screen.WorkspaceSshEditor> { key ->
                                WorkspaceSshEditorPage(key.id)
                            }

                            entry<Screen.WorkspaceTerminal> { key ->
                                WorkspaceTerminalPage(key.id)
                            }

                            entry<Screen.TerminalQuickCommands> { key ->
                                TerminalQuickCommandsPage(
                                    workspaceId = key.workspaceId,
                                    isWindows = key.isWindows,
                                )
                            }

                            entry<Screen.TerminalCustomKeys> {
                                TerminalCustomKeysPage()
                            }

                            entry<Screen.WorkspaceFileEditor> { key ->
                                WorkspaceFileEditorPage(
                                    id = key.id,
                                    area = WorkspaceStorageArea.valueOf(key.area),
                                    path = key.path,
                                )
                            }

                            entry<Screen.SkillDetail> { key ->
                                SkillDetailPage(skillName = key.skillName)
                            }

                            entry<Screen.MessageSearch> {
                                SearchPage()
                            }

                            entry<Screen.Stats> {
                                StatsPage()
                            }

                        }
                    ) }
                    TTSController(modifier = Modifier.matchParentSize())
                    RouteMigrationAndDebugOverlay(
                        migrationState = migrationState,
                        aiAutomationEnabled = settings.aiAutomationModeEnabled,
                    )
                }
            }
        }
    }
}

sealed interface Screen : NavKey {
    @Serializable
    data class Chat(
        val id: String,
        val text: String? = null,
        val files: List<String> = emptyList(),
        val nodeId: String? = null,
        // Explicit assistant for a brand-new conversation (IM home picker);
        // null keeps the current-assistant behavior.
        val assistantId: String? = null,
        val autoVoice: Boolean = false,
        val temporary: Boolean = false,
    ) : Screen

    /** IM mode home: conversation list plus assistant grid, stack bottom. */
    @Serializable
    data object Home : Screen

    @Serializable
    data class ShareHandler(
        val text: String,
        val streamUris: List<String> = emptyList(),
        val droppedStreamCount: Int = 0,
    ) : Screen

    @Serializable
    data object History : Screen

    @Serializable
    data object ArchivedConversations : Screen

    @Serializable
    data object SettingAppLock : Screen

    @Serializable
    data object Favorite : Screen

    @Serializable
    data object Assistant : Screen

    @Serializable
    data class AssistantDetail(val id: String) : Screen

    @Serializable
    data class AssistantBasic(val id: String) : Screen

    @Serializable
    data class AssistantPrompt(val id: String) : Screen

    @Serializable
    data class AssistantMemory(val id: String) : Screen

    @Serializable
    data class AssistantRequest(val id: String) : Screen

    @Serializable
    data class AssistantMcp(val id: String) : Screen

    @Serializable
    data class AssistantLocalTool(val id: String) : Screen

    @Serializable
    data class AssistantInjections(val id: String) : Screen

    @Serializable
    data object Translator : Screen

    @Serializable
    data object Setting : Screen

    @Serializable
    data object SettingsSearch : Screen

    @Serializable
    data object Backup : Screen

    @Serializable
    data object ImageGen : Screen
    @Serializable
    data object MediaCreationSessions : Screen
    @Serializable
    data class MediaCreation(val id: String) : Screen
    @Serializable
    data object SettingMedia : Screen

    @Serializable
    data class SettingMediaProviderDetail(val providerId: String) : Screen

    @Serializable
    data class WebView(val url: String = "", val contentId: String = "") : Screen

    @Serializable
    data object SettingTheme : Screen

    @Serializable
    data object SettingPreferences : Screen

    @Serializable
    data object SettingPreferencesTheme : Screen

    @Serializable
    data object SettingPreferencesNotification : Screen

    @Serializable
    data object SettingPreferencesGeneral : Screen

    @Serializable
    data object SettingPreferencesUI : Screen

    @Serializable
    data object SettingProvider : Screen

    @Serializable
    data class SettingProviderDetail(val providerId: String) : Screen

    // 新建提供商：只带类型名，空表单模板由详情页按类型现算，保存前不落盘。
    @Serializable
    data class SettingProviderDetailNew(val providerKey: String) : Screen

    @Serializable
    data object SettingModels : Screen

    @Serializable
    data object SettingModelCapabilityEditor : Screen

    @Serializable
    data object SettingAbout : Screen

    @Serializable
    data object SettingPrivacyPolicy : Screen

    @Serializable
    data object SettingSearch : Screen

    @Serializable
    data object SettingTTS : Screen

    @Serializable
    data class SettingSearchDetail(val serviceId: String) : Screen

    @Serializable
    data object SettingSpeech : Screen

    @Serializable
    data object SettingMcp : Screen

    @Serializable
    data object SettingSubAgents : Screen

    @Serializable
    data object SettingAcpSubagent : Screen

    @Serializable
    data class AgyClient(val hostName: String) : Screen


    @Serializable
    data object SettingFiles : Screen

    @Serializable
    data object SettingUsageStats : Screen

    @Serializable
    data object SettingUsagePricing : Screen

    @Serializable
    data object SettingWeb : Screen
    @Serializable
    data object SettingWebServer : Screen

    @Serializable
    data object SettingWebBridge : Screen

    @Serializable
    data object SettingTelegram : Screen

    @Serializable
    data object SettingWorkflows : Screen

    @Serializable
    data class WorkflowDetail(val id: String) : Screen

    @Serializable
    data object SettingScheduledJobs : Screen

    @Serializable
    data object SettingBrowser : Screen

    @Serializable
    data object SettingTermux : Screen

    @Serializable
    data object SettingShizuku : Screen
    @Serializable
    data object SettingPreferencesNetwork : Screen
    @Serializable
    data object SettingNetworkProxy : Screen
    @Serializable
    data object SettingSecurityExceptions : Screen
    @Serializable
    data object SettingNetworkDns : Screen
    @Serializable
    data object SettingNetworkHostOverrides : Screen
    @Serializable
    data object SettingNetworkTunnel : Screen
    @Serializable
    data object SettingNetworkRouting : Screen
    @Serializable
    data object TunnelDiagnostics : Screen
    @Serializable
    data object SettingSshHosts : Screen
    @Serializable
    data object SettingTrustedKeys : Screen
    @Serializable
    data class SshTerminal(val hostName: String, val initialCwd: String? = null, val dialAddress: String? = null) : Screen
    @Serializable
    data object BackendService : Screen
    @Serializable
    data object Vault : Screen
    @Serializable
    data object VaultCredentials : Screen

    @Serializable
    data class ScheduledJobDetail(val id: String) : Screen

    @Serializable
    data object SettingDoctor : Screen

    @Serializable
    data object SettingTools : Screen

    @Serializable
    data object SettingToolApprovals : Screen

    @Serializable
    data object SettingAccessibility : Screen

    @Serializable
    data object SettingNotifications : Screen

    @Serializable
    data object SettingPermissions : Screen

    @Serializable
    data object Developer : Screen

    @Serializable
    data object Debug : Screen

    @Serializable
    data object Log : Screen

    @Serializable
    data object Extensions : Screen

    @Serializable
    data object QuickMessages : Screen

    @Serializable
    data object Prompts : Screen

    @Serializable
    data object Skills : Screen

    @Serializable
    data class Workspaces(val openCreate: Boolean = false) : Screen

    @Serializable
    data class WorkspaceDetail(val id: String) : Screen

    @Serializable
    data class WorkspaceSshEditor(val id: String? = null) : Screen

    @Serializable
    data class WorkspaceTerminal(val id: String) : Screen

    /** 终端快捷命令管理页：workspaceId 决定改哪一套，isWindows 决定未自定义时的预设。 */
    @Serializable
    data class TerminalQuickCommands(
        val workspaceId: String,
        val isWindows: Boolean?,
    ) : Screen

    /** 终端自定义键管理页：全局一套，无参数。 */
    @Serializable
    data object TerminalCustomKeys : Screen

    @Serializable
    data class WorkspaceFileEditor(val id: String, val area: String, val path: String) : Screen

    @Serializable
    data class SkillDetail(val skillName: String) : Screen

    @Serializable
    data object MessageSearch : Screen

    @Serializable
    data object Stats : Screen

}


private fun androidx.navigation3.runtime.EntryProviderScope<NavKey>.registerHistoryAndSecurityEntries() {
    entry<Screen.History> { HistoryPage() }
    entry<Screen.ArchivedConversations> { me.rerere.rikkahub.ui.pages.history.ArchivedConversationsPage() }
    entry<Screen.SettingAppLock> { me.rerere.rikkahub.ui.pages.setting.SettingAppLockPage() }
}
