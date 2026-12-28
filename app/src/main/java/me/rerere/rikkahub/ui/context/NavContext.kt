package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.compositionLocalOf
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.log.AppLog

class Navigator(
    private val backStack: MutableList<NavKey>,
    private val onBeforePop: () -> Unit = {},
) {
    val currentKey: NavKey? get() = backStack.lastOrNull()

    fun navigate(
        screen: Screen,
        builder: NavigateOptionsBuilder.() -> Unit = {},
    ) {
        val options = NavigateOptionsBuilder().apply(builder)

        options.popUpToScreen?.let { target ->
            val targetIndex = backStack.indexOfLast { it == target }
            if (targetIndex != -1) {
                val removeFromIndex = if (options.popUpToInclusive) targetIndex else targetIndex + 1
                repeat(backStack.size - removeFromIndex) {
                    backStack.removeLastOrNull()
                }
            }
        }

        if (options.launchSingleTop && backStack.lastOrNull() == screen) {
            return
        }

        backStack.add(screen)
    }

    fun clearAndNavigate(screen: Screen) {
        backStack.clear()
        backStack.add(screen)
    }

    /** IM mode is expressed by the stack itself: Home sits at the bottom. */
    val isImMode: Boolean get() = isImModeStack(backStack)

    /**
     * Opens a chat as the only page above the stack bottom. In IM mode the
     * Home bottom is kept so Back returns to the conversation list; in the
     * classic layout the stack is cleared exactly as before.
     */
    fun navigateToChat(screen: Screen.Chat) {
        navigateToChatInStack(backStack, screen)
    }

    /**
     * Applies an IM mode toggle to the live stack without a restart.
     * [fallbackChat] becomes the bottom when leaving IM mode with no chat
     * anywhere in the stack (for example toggling from settings opened
     * straight from Home), so Back never lands on an empty stack.
     */
    fun applyImMode(enabled: Boolean, fallbackChat: Screen.Chat) {
        applyImModeToStack(backStack, enabled, fallbackChat)
    }

    /**
     * Opens a temporary chat on top of the current stack, keeping the chat
     * underneath so closing the temporary chat returns to it. Opening a new
     * temporary chat from a temporary one replaces the top entry instead of
     * stacking temporary chats.
     */
    fun pushTemporaryChat(screen: Screen.Chat) {
        pushTemporaryChatInStack(backStack, screen)
    }

    /**
     * Closes the temporary chat on top of the stack, revealing whatever was
     * underneath (the origin chat, or Home). Returns false when there is
     * nothing underneath to return to, so the caller can open a fresh chat.
     */
    fun closeTemporaryChat(): Boolean = closeTemporaryChatInStack(backStack)

    fun popBackStack() {
        if (backStack.size <= 1) return
        // 退场动画期间旧页面还在组合里，输入框不会自己失焦，出栈前先收键盘
        onBeforePop()
        backStack.removeLastOrNull()
    }
}

class NavigateOptionsBuilder {
    internal var popUpToScreen: Screen? = null
    internal var popUpToInclusive: Boolean = false
    var launchSingleTop: Boolean = false

    fun popUpTo(
        screen: Screen,
        builder: PopUpToBuilder.() -> Unit = {},
    ) {
        val options = PopUpToBuilder().apply(builder)
        popUpToScreen = screen
        popUpToInclusive = options.inclusive
    }
}

class PopUpToBuilder {
    var inclusive: Boolean = false
}

/**
 * 应用级导航器。
 *
 * 悬浮窗等**独立 Compose 树**没有 RouteActivity 的 Provider；此前的默认值是
 * `error("No Navigator provided")`，一读到就崩（表现为「在其他应用点开悬浮窗闪退」，
 * 栈顶是 HighlightCodeBlock 读 LocalNavController）。
 * 这里改成安全的空实现兜底：在这些树里导航动作静默无效（预期降级），不再崩溃；
 * 同时打一条日志保留可诊断性。需要真实导航的入口仍应由 Provider 传入。
 */
val LocalNavController =
    compositionLocalOf<Navigator> {
        AppLog.w("NavContext", "LocalNavController read without a provider; using no-op fallback")
        Navigator(mutableListOf())
    }

/**
 * 可空的 ActivityResultRegistryOwner。
 *
 * 悬浮窗这类**独立 Compose 树**里没有它（
 * `LocalActivityResultRegistryOwner.current` 会抛
 * "No ActivityResultRegistryOwner was provided"，该异常出现在 HighlightCodeBlock
 * 组合期读取 rememberLauncherForActivityResult 时）。需要它的组件用这个可空版本判断：
 * 有值才创建 launcher，没有就降级（例如代码块“另存为”按钮不显示效果）。
 */
val LocalActivityResultRegistryOrNull =
    compositionLocalOf<ActivityResultRegistryOwner?> { null }

internal fun isImModeStack(backStack: List<NavKey>): Boolean =
    backStack.firstOrNull() == Screen.Home

internal fun navigateToChatInStack(backStack: MutableList<NavKey>, screen: Screen.Chat) {
    if (isImModeStack(backStack)) {
        while (backStack.size > 1) {
            backStack.removeLastOrNull()
        }
        backStack.add(screen)
    } else {
        backStack.clear()
        backStack.add(screen)
    }
}

internal fun applyImModeToStack(
    backStack: MutableList<NavKey>,
    enabled: Boolean,
    fallbackChat: Screen.Chat,
) {
    if (enabled) {
        if (!isImModeStack(backStack)) {
            backStack.add(0, Screen.Home)
        }
    } else if (isImModeStack(backStack)) {
        backStack.removeAt(0)
        if (backStack.none { it is Screen.Chat }) {
            backStack.add(0, fallbackChat)
        }
    }
}

internal fun pushTemporaryChatInStack(backStack: MutableList<NavKey>, screen: Screen.Chat) {
    val top = backStack.lastOrNull()
    if (top is Screen.Chat && top.temporary) {
        backStack[backStack.lastIndex] = screen
    } else {
        backStack.add(screen)
    }
}

internal fun closeTemporaryChatInStack(backStack: MutableList<NavKey>): Boolean {
    val top = backStack.lastOrNull()
    if (backStack.size <= 1 || top !is Screen.Chat || !top.temporary) {
        return false
    }
    backStack.removeLastOrNull()
    return true
}
