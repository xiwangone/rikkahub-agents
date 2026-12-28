package me.rerere.rikkahub.ui.context

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 当前 Compose 树是否有宿主 Activity 窗口。
 *
 * 常规界面默认 true；悬浮窗等独立树跑在 Service 上下文里，没有 Activity
 * token，`Dialog` / `ModalBottomSheet` 一 show 就抛 BadTokenException。
 * 这类树在根节点注入 false，共享组件据此把弹窗降级为页内展开，
 * 而不是点了就闪退。见 issue #40。
 */
val LocalHasActivityWindow = staticCompositionLocalOf { true }
