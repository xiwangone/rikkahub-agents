package me.rerere.rikkahub.service

import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.generationPhase
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.floating.FloatingChatWindow
import me.rerere.rikkahub.ui.floating.FloatingToolAction
import me.rerere.rikkahub.ui.floating.FloatingWindowLifecycleOwner
import me.rerere.rikkahub.ui.floating.FloatingWindowState
import me.rerere.rikkahub.ui.floating.resolveFloatingColorScheme
import kotlin.uuid.Uuid


/** Background-only overlay. Permission/window failures detach UI only; generation is independent. */
internal class ChatFloatingOverlayController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsStore: SettingsStore,
    private val chat: ChatService,
) {
    private val overlayContext = context.applicationContext
    private val foreground = MutableStateFlow(true)
    private var policy = FloatingOverlayPolicyState()
    private var priorEnabled = false
    private var priorForeground = true
    private var previousJobs: Set<String> = emptySet()
    private var windowManager: WindowManager? = null
    private var root: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var targetId: Uuid? = null
    private var expanded = false
    private var referenceHeld: Uuid? = null
    private var snapshotJob: Job? = null
    private val observerJobs = mutableListOf<Job>()
    private var latestSnapshot: FloatingChatSnapshot? = null
    /** 诊断去重键：只有影响「审批条是否出现」的量变化才打日志（避开每次重组刷屏）。 */
    private var lastRenderDiag: String? = null
    private var bubble: ImageView? = null
    private var panel: ComposeView? = null
    private val edgeHide =
        FloatingBubbleEdgeHideState(
            params = { params },
            updateLayout = { p -> runCatching { windowManager?.updateViewLayout(root, p) } },
            dp = ::dp,
            screenWidthPx = { overlayContext.resources.displayMetrics.widthPixels },
            onHiddenChanged = { _, _ -> bubble?.let(::applyBubbleTheme) },
        )
    private val dragHandler =
        FloatingBubbleDragHandler(
            params = { params },
            edgeHide = edgeHide,
            updateLayout = { p -> runCatching { windowManager?.updateViewLayout(root, p) } },
            dp = ::dp,
            screenSizePx = {
                overlayContext.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            },
            onPillSideChanged = { bubble?.let(::applyBubbleTheme) },
        )
    private var windowLifecycleOwner: FloatingWindowLifecycleOwner? = null
    private val phoneUseGate = PhoneUseOverlayGate(
        scope, chat,
        collapsePanel = { policy = policy.collapse(); applyExpanded(false) },
        windowState = { Triple(root, params, windowManager) },
    )
    private val replyDrafts = androidx.compose.runtime.mutableStateMapOf<String, String>()
    private val uiState =
        androidx.compose.runtime.mutableStateOf(
            FloatingWindowState("", "", null, null, emptyList(), "", false, false, null, emptyList()),
        )
    private val uiSettings = androidx.compose.runtime.mutableStateOf(settingsStore.settingsFlow.value)
    private val onLifecycle =
        androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> foreground.value = true
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> foreground.value = false
                else -> Unit
            }
        }
    private val configurationCallbacks =
        object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                root?.post {
                    if (root != null) {
                        bubble?.let(::applyBubbleTheme)
                        applyExpanded(policy.expanded)
                    }
                }
            }

            override fun onLowMemory() = Unit
        }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }

    fun start() {
        runOnMainThread {
            val lifecycle = ProcessLifecycleOwner.get().lifecycle
            foreground.value = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            lifecycle.addObserver(onLifecycle)
        }
        overlayContext.registerComponentCallbacks(configurationCallbacks)
        observerJobs +=
            scope.launch(Dispatchers.Main.immediate) {
                settingsStore.settingsFlow.collect { latest ->
                    uiSettings.value = latest
                    root?.post { bubble?.let(::applyBubbleTheme) }
                }
            }
        observerJobs +=
            scope.launch(Dispatchers.Main.immediate) {
                combine(
                    settingsStore.settingsFlow
                        .map { it.displaySetting.enableFloatingChatWindow }
                        .distinctUntilChanged(),
                    foreground,
                    chat.getConversationJobs(),
                ) { enabled, isForeground, jobs ->
                    Triple(enabled, isForeground, jobs.keys.map { it.toString() }.toSet())
                }.collectLatest { (enabled, isForeground, running) ->
                    while (true) {
                        val permission = if (enabled) {
                            runCatching { Settings.canDrawOverlays(overlayContext) }.getOrDefault(false)
                        } else {
                            false
                        }
                        refresh(enabled, isForeground, running, permission)
                        val keepPolling = enabled && !isForeground && (running.isNotEmpty() || root != null)
                        if (!keepPolling) break
                        delay(2_000)
                    }
                }
            }
        observerJobs += phoneUseGate.start()
    }

    fun close() {
        overlayContext.unregisterComponentCallbacks(configurationCallbacks)
        observerJobs.forEach(Job::cancel)
        observerJobs.clear()
        snapshotJob?.cancel()
        snapshotJob = null
        runOnMainThread {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(onLifecycle)
            changeTarget(null)
            detachWindow()
        }
        releaseReference()
        replyDrafts.clear()
    }

    private fun refresh(
        enabled: Boolean,
        isForeground: Boolean,
        running: Set<String>,
        permission: Boolean,
    ) {
        if (enabled != priorEnabled) policy = policy.updateEnabled(enabled)
        if (isForeground != priorForeground) policy = policy.updateForeground(isForeground)
        policy = policy.updatePermission(permission).updateRunning(running)
        // 目标会话这一轮刚结束（之前在跑，现在不在了），留待窗口确认显示后再看要不要展开。
        val finishedTarget = targetId?.takeIf { it.toString() !in running && it.toString() in previousJobs }
        priorEnabled = enabled
        priorForeground = isForeground
        previousJobs = running
        val nextId = policy.targetConversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (nextId != targetId) changeTarget(nextId)
        if (!policy.shouldShowWindow) {
            detachWindow()
            snapshotJob?.cancel()
            snapshotJob = null
            releaseReference()
            return
        }
        if (root == null && !attachWindow()) {
            snapshotJob?.cancel()
            snapshotJob = null
            releaseReference()
            return
        }
        // 用了 Phone Use 的一轮结束时自动展开面板：用户正看着别的应用，结果直接展开给他看。
        // 普通聊天不展开，切出去做别的事时不被打断。
        if (finishedTarget != null && phoneUseGate.usedPhoneUse(finishedTarget)) {
            policy = policy.expand()
            applyExpanded(true)
        }
        targetId?.let(::trackTarget)
        latestSnapshot?.let(::render)
    }

    private fun changeTarget(id: Uuid?) {
        if (targetId == id) return
        snapshotJob?.cancel()
        snapshotJob = null
        latestSnapshot = null
        releaseReference()
        targetId = id
        if (id == null) {
            detachWindow()
            return
        }
        if (root != null) trackTarget(id)
    }

    private fun releaseReference() {
        referenceHeld?.let(chat::removeConversationReference)
        referenceHeld = null
    }

    private fun trackTarget(id: Uuid) {
        if (root == null || (referenceHeld == id && snapshotJob?.isActive == true)) return
        releaseReference()
        snapshotJob?.cancel()
        referenceHeld = id
        chat.addConversationReference(id)
        snapshotJob =
            scope.launch(Dispatchers.Main.immediate) {
                chat.hydrateFloatingConversation(id)
                val retainedSnapshot = latestSnapshot?.takeIf { it.conversation.id == id }
                combine(
                    combine(
                        chat.getConversationFlow(id),
                        chat.getGenerationJobStateFlow(id),
                        chat.getProcessingStatusFlow(id),
                    ) { conversation, job, processing -> Triple(conversation, job, processing) },
                    combine(
                        chat.messageQueueState(id),
                        chat.getFloatingReplyMessageIdFlow(id),
                        chat.getFloatingGenerationStartedAtFlow(id),
                        chat.errors,
                    ) { queue, replyId, startedAt, errors -> listOf(queue, replyId, startedAt, errors) },
                ) { a, b ->
                    val (conversation, job, processing) = a

                    @Suppress("UNCHECKED_CAST")
                    val queue = b[0] as MessageQueueState
                    val replyId = b[1] as? Uuid
                    val startedAt = b[2] as? Long

                    @Suppress("UNCHECKED_CAST")
                    val errors = b[3] as List<ChatError>
                    val reply =
                        replyId?.let { wanted ->
                            conversation.messageNodes.asSequence().flatMap { it.messages.asSequence() }.firstOrNull {
                                it.id ==
                                    wanted
                            }
                        }
                    val restoredReply = reply ?: if (startedAt == null) retainedSnapshot?.replyMessage else null
                    val restoredStartedAt = startedAt ?: if (replyId == null) retainedSnapshot?.startedAt else null
                    FloatingChatSnapshot(
                        conversation,
                        job?.isActive == true,
                        processing,
                        queue,
                        restoredReply,
                        restoredStartedAt,
                        errors,
                    )
                }.collect { snapshot ->
                    if (root != null && targetId == id) {
                        latestSnapshot = snapshot
                        render(snapshot)
                    }
                }
            }
    }

    private fun attachWindow(): Boolean {
        if (!Settings.canDrawOverlays(overlayContext)) return false
        val wm = overlayContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val content = buildContent()
        val initial =
            WindowManager
                .LayoutParams(
                    dp(BUBBLE_SIZE_DP),
                    dp(BUBBLE_SIZE_DP),
                    if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.O
                    ) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    },
                    COLLAPSED_BUBBLE_WINDOW_FLAGS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.RIGHT
                    // 默认贴右边缘，点按展开
                    x = dp(16)
                    y = dp(180)
                }
        return try {
            wm.addView(content, initial)
            windowManager = wm
            root = content
            params = initial
            targetId?.let(::trackTarget)
            applyExpanded(policy.expanded)
            true
        } catch (e: SecurityException) {
            AppLog.w("FloatingOverlay", "attachWindow security error", e)
            detachWindow()
            false
        } catch (e: WindowManager.BadTokenException) {
            AppLog.w("FloatingOverlay", "attachWindow bad token", e)
            detachWindow()
            false
        } catch (e: IllegalStateException) {
            AppLog.w("FloatingOverlay", "attachWindow illegal state", e)
            detachWindow()
            false
        }
    }

    private fun detachWindow() {
        edgeHide.reset()
        val attached = root
        if (attached != null) runCatching { windowManager?.removeViewImmediate(attached) }
        root = null
        params = null
        windowManager = null
        bubble = null
        panel = null
        windowLifecycleOwner?.destroy()
        windowLifecycleOwner = null
    }

    private fun applyBubbleTheme(icon: ImageView) {
        val colorScheme = resolveFloatingColorScheme(overlayContext, uiSettings.value)
        if (edgeHide.bubbleHidden) {
            // 贴边隐藏态：改为贴边纤细圆角竖线把手（不再露出半圆图标），同时保留整块透明触控区方便点按/拖出。
            icon.tag = "edge_hidden_bar"
            icon.setImageDrawable(null)
            icon.setPadding(0, 0, 0, 0)
            val bar =
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(3).toFloat()
                    setColor(colorScheme.primary.copy(alpha = 0.85f).toArgb())
                    setStroke(dp(1).coerceAtLeast(1), colorScheme.surface.copy(alpha = 0.7f).toArgb())
                }
            val barWidth = dp(5).coerceAtLeast(4)
            val visiblePx = dp(EDGE_HIDE_VISIBLE_DP)
            val bubblePx = params?.width ?: dp(BUBBLE_SIZE_DP)
            val verticalInset = dp(6)
            val (leftInset, rightInset) =
                if (edgeHide.hiddenEdge == FloatingBubbleEdge.LEFT) {
                    // 气泡在左边缘外滑出，右侧 visiblePx 在屏内：竖线靠最左可见边（屏幕左缘 + 3dp）
                    val startX = (bubblePx - visiblePx + dp(3)).coerceAtLeast(0)
                    startX to (bubblePx - startX - barWidth).coerceAtLeast(0)
                } else {
                    // 气泡在右边缘外滑出，左侧 visiblePx 在屏内：竖线靠最右可见边（屏幕右缘 - 3dp）
                    val endX = (visiblePx - dp(3) - barWidth).coerceAtLeast(0)
                    endX to (bubblePx - endX - barWidth).coerceAtLeast(0)
                }
            icon.background =
                LayerDrawable(arrayOf(bar)).apply {
                    setLayerInset(0, leftInset, verticalInset, rightInset, verticalInset)
                }
            icon.clipToOutline = false
            icon.elevation = 0f
            return
        }
        // 收起态圆图标（46dp）：图标铺满，透明圆底 + 描边。
        val preset = uiSettings.value.displaySetting.appIconPreset
        if (icon.tag != preset.id) {
            icon.tag = preset.id
            val bubbleRes = preset.artwork.floatingBubbleRes
            if (bubbleRes != null) {
                icon.scaleType = ImageView.ScaleType.FIT_CENTER
                icon.setImageResource(bubbleRes)
            } else {
                icon.scaleType = ImageView.ScaleType.CENTER_CROP
                icon.setImageResource(preset.artwork.mipmapRes)
            }
        }
        icon.setPadding(0, 0, 0, 0)
        icon.background =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(1).coerceAtLeast(1), colorScheme.outlineVariant.toArgb())
            }
        icon.clipToOutline = true
        icon.elevation = dp(8).toFloat()
    }

    private fun buildContent(): FrameLayout {
        val frame = FrameLayout(overlayContext)
        val icon =
            ImageView(overlayContext).apply {
                contentDescription = overlayContext.getString(R.string.floating_chat_open)
                scaleType = ImageView.ScaleType.FIT_CENTER
                applyBubbleTheme(this)
                setOnClickListener {
                    policy = policy.expand()
                    applyExpanded(true)
                }
            }
        bubble = icon
        val owner = FloatingWindowLifecycleOwner().also { windowLifecycleOwner = it }
        frame.setViewTreeLifecycleOwner(owner)
        frame.setViewTreeSavedStateRegistryOwner(owner)
        val compose =
            ComposeView(overlayContext).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setViewTreeLifecycleOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setContent {
                    val state = uiState.value
                    val draftKey = state.conversationKey
                    val conversationId = runCatching { Uuid.parse(draftKey) }.getOrNull()
                    FloatingChatWindow(
                        state = state,
                        settings = uiSettings.value,
                        draft = replyDrafts[draftKey].orEmpty(),
                        onDraftChange = { value -> replyDrafts[draftKey] = value },
                        onMinimize = {
                            policy = policy.collapse()
                            applyExpanded(false)
                        },
                        onClose = {
                            policy = policy.dismiss()
                            detachWindow()
                            changeTarget(null)
                        },
                        onOpen = { openSession(conversationId) },
                        onSwitch = { switchSession() },
                        onResumeQueue = { conversationId?.let(chat::resumeMessageQueue) },
                        onSend = { text ->
                            conversationId?.let {
                                chat.sendMessage(
                                    it,
                                    listOf(UIMessagePart.Text(text)),
                                    answer = true,
                                    origin = ConversationOrigin.APP,
                                )
                            }
                        },
                        onCancel = {
                            conversationId?.let { id ->
                                scope.launch { runCatching { chat.stopGeneration(id) } }
                            }
                        },
                        onApprove = { tool ->
                            conversationId?.let {
                                chat.handleToolApproval(
                                    it,
                                    tool.callId,
                                    approved = true,
                                    scope = ChatService.ApprovalScope.Once,
                                    toolName = tool.name,
                                )
                            }
                        },
                        onDeny = { tool ->
                            conversationId?.let {
                                chat.handleToolApproval(
                                    it,
                                    tool.callId,
                                    approved = false,
                                    reason = overlayContext.getString(R.string.floating_chat_denied_reason),
                                    toolName = tool.name,
                                )
                            }
                        },
                    )
                }
            }
        panel = compose
        frame.addView(icon, FrameLayout.LayoutParams(dp(BUBBLE_SIZE_DP), dp(BUBBLE_SIZE_DP), Gravity.RIGHT or Gravity.BOTTOM))
        frame.addView(
            compose,
            FrameLayout.LayoutParams(
                dp(panelWidth()),
                dp(panelHeight()),
                Gravity.RIGHT or Gravity.BOTTOM,
            ),
        )
        dragHandler.install(icon)
        compose.visibility = View.GONE
        return frame
    }

    // 悬浮面板的阶段映射：每个阶段各自决定文案、颜色与显示分支，共享同一份快照局部状态。
    // 拆分会把同一份渲染口径割裂成多段，故整体保留。
    @Suppress("CyclomaticComplexMethod")
    private fun render(snapshot: FloatingChatSnapshot) {
        latestSnapshot = snapshot
        val failure =
            snapshot.startedAt?.let { started ->
                snapshot.errors
                    .filter {
                        it.conversationId == targetId && it.timestamp >= started
                    }.maxByOrNull { it.timestamp }
            }
        val reply = snapshot.replyMessage
        val phase = reply?.generationPhase()
        val status =
            when {
                failure != null -> overlayContext.getString(R.string.floating_chat_failed)
                snapshot.processingStatus?.isNotBlank() == true -> snapshot.processingStatus
                phase is me.rerere.rikkahub.data.model.GenerationPhase.AwaitingApproval ->
                    overlayContext.getString(
                        R.string.floating_chat_tool_needs_approval,
                    )
                phase is me.rerere.rikkahub.data.model.GenerationPhase.AwaitingAnswer ->
                    overlayContext.getString(
                        R.string.floating_chat_needs_answer,
                    )
                !snapshot.generating -> overlayContext.getString(R.string.floating_chat_ready)
                phase is me.rerere.rikkahub.data.model.GenerationPhase.RunningTool ->
                    overlayContext.getString(
                        R.string.floating_chat_tool_running,
                        phase.toolName,
                    )
                phase is me.rerere.rikkahub.data.model.GenerationPhase.Thinking ->
                    overlayContext.getString(
                        R.string.floating_chat_thinking,
                    )
                phase is me.rerere.rikkahub.data.model.GenerationPhase.Writing ->
                    overlayContext.getString(
                        R.string.floating_chat_writing,
                    )
                phase == null -> overlayContext.getString(R.string.floating_chat_starting)
                else -> overlayContext.getString(R.string.floating_chat_waiting)
            }
        val elapsed = snapshot.startedAt?.let { ((System.currentTimeMillis() - it).coerceAtLeast(0) / 1000).toInt() }
        val steps = reply?.parts?.groupMessageParts().orEmpty()
        val tools =
            reply
                ?.parts
                ?.filterIsInstance<UIMessagePart.Tool>()
                ?.filter { it.isPending }
                ?.map {
                    FloatingToolAction(it.toolCallId, it.toolName, it.input, it.toolName == "ask_user")
                }.orEmpty()
        // 诊断（「悬浮窗只有工具调用、没有审批按钮」排查）：同时看 reply 与 conversation 里
        // 的 pending 工具数 → 可区分「快照 reply 还旧」「pending 未入 conversation」与「到了但切片空」。
        val pendingInReply =
            reply?.parts?.filterIsInstance<UIMessagePart.Tool>()?.count { it.isPending } ?: 0
        val pendingInConversation =
            snapshot.conversation.messageNodes.lastOrNull()?.currentMessage?.parts
                ?.filterIsInstance<UIMessagePart.Tool>()?.count { it.isPending } ?: 0
        val diagKey =
            "gen=${snapshot.generating} replyId=${reply?.id} replyPending=$pendingInReply " +
                "convPending=$pendingInConversation tools=${tools.size} " +
                "phase=${phase?.javaClass?.simpleName} status=${snapshot.processingStatus}"
        if (diagKey != lastRenderDiag) {
            lastRenderDiag = diagKey
            AppLog.i("FloatingOverlay", "render $diagKey")
        }
        uiState.value =
            FloatingWindowState(
                title = snapshot.conversation.title.ifBlank { overlayContext.getString(R.string.app_name) },
                status = status,
                reply = reply,
                elapsedLabel = elapsed?.let { overlayContext.getString(R.string.floating_chat_elapsed, it) },
                steps = steps,
                queuedLabel =
                    overlayContext.getString(
                        if (snapshot.queue.paused) R.string.floating_chat_queue_paused else R.string.floating_chat_queue_count,
                        snapshot.queue.messages.size,
                    ),
                queuePaused = snapshot.queue.paused && snapshot.queue.messages.isNotEmpty(),
                multiSession = previousJobs.size > 1,
                failure =
                    failure?.let {
                        it.title?.takeIf(String::isNotBlank) ?: it.error.message
                            ?: overlayContext.getString(R.string.floating_chat_failed)
                    },
                tools = tools,
                conversationKey = snapshot.conversation.id.toString(),
                generating = snapshot.generating,
            )
    }

    private fun openSession(conversationId: Uuid?) {
        conversationId?.let { id ->
            runCatching {
                overlayContext.startActivity(
                    Intent(overlayContext, me.rerere.rikkahub.RouteActivity::class.java)
                        .putExtra("conversationId", id.toString())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                )
            }
        }
    }

    private fun switchSession() {
        val ids = previousJobs.sorted()
        if (ids.size < 2) return
        val current = targetId?.toString()
        val next = ids[(ids.indexOf(current).let { if (it < 0) -1 else it } + 1) % ids.size]
        policy = policy.selectConversation(next)
        changeTarget(runCatching { Uuid.parse(next) }.getOrNull())
    }

    private fun applyExpanded(value: Boolean) {
        if (value && redirectIfAppLocked(overlayContext)) return
        expanded = value
        val frame = root ?: return
        bubble?.visibility = if (value) View.GONE else View.VISIBLE
        panel?.visibility = if (value) View.VISIBLE else View.GONE
        val lp = params ?: return
        if (value) {
            lp.width = dp(panelWidth())
            lp.height = dp(panelHeight())
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        } else {
            lp.width = dp(BUBBLE_SIZE_DP)
            lp.height = dp(BUBBLE_SIZE_DP)
            lp.flags = COLLAPSED_BUBBLE_WINDOW_FLAGS
        }
        val metrics = overlayContext.resources.displayMetrics
        lp.x = lp.x.coerceIn(0, (metrics.widthPixels - lp.width).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(dp(24), (metrics.heightPixels - lp.height - dp(24)).coerceAtLeast(dp(24)))
        if (!value && !edgeHide.bubbleHidden) {
            // 收起默认吸附最近一侧边缘成小药丸
            lp.x = computePillDockTargetX(metrics.widthPixels, lp.width, lp.x)
            bubble?.let(::applyBubbleTheme)
        }
        if (!value && edgeHide.bubbleHidden) {
            // 旋转等配置变化不取消贴边隐藏：按新屏幕尺寸重算隐藏位置。
            edgeHide.hiddenEdge?.let { edge ->
                val visiblePx = dp(EDGE_HIDE_VISIBLE_DP)
                lp.x =
                    if (edge == FloatingBubbleEdge.RIGHT) -(lp.width - visiblePx)
                    else metrics.widthPixels - visiblePx
            }
        }
        panel?.layoutParams =
            FrameLayout.LayoutParams(dp(panelWidth()), dp(panelHeight()), Gravity.RIGHT or Gravity.BOTTOM)
        runCatching { windowManager?.updateViewLayout(frame, lp) }.onFailure {
            detachWindow()
            releaseReference()
        }
    }

    private fun panelWidth(): Int =
        minOf(380, (overlayContext.resources.displayMetrics.widthPixels / density()).toInt() - 24)
            .coerceAtLeast(160)

    private fun panelHeight(): Int {
        val screenHeight = overlayContext.resources.displayMetrics.heightPixels / density()
        return minOf(620, (screenHeight - 80).coerceAtLeast(180f).toInt(), (screenHeight * 0.8f).toInt())
            .coerceAtLeast(180)
    }

    private fun density(): Float = overlayContext.resources.displayMetrics.density

    private fun dp(value: Int): Int = (value * density()).toInt()

}

private fun redirectIfAppLocked(context: Context): Boolean {
    val lockManager = runCatching {
        org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.data.security.AppLockManager>()
    }.getOrNull() ?: return false
    if (!lockManager.isLockedNow()) return false
    runCatching {
        context.startActivity(
            Intent(context, me.rerere.rikkahub.RouteActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }
    return true
}
