package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.resolveAssistantFor
import kotlin.uuid.Uuid

/**
 * 会话背景：用会话所属助手的背景，和生成链路、联网开关同一口径。未传助手时
 * 回退全局当前助手（resolveAssistantFor 的默认行为）。
 */
@Composable
fun AssistantBackground(
    setting: Settings,
    modifier: Modifier,
    assistantId: Uuid? = null,
) {
    val assistant = setting.resolveAssistantFor(assistantId)
    if (assistant.useGradientBackground) {
        MeshGradientBackground(modifier = modifier)
        return
    }
    if (assistant.background != null) {
        val backgroundColor = MaterialTheme.colorScheme.background
        val backgroundOpacity = assistant.backgroundOpacity.coerceIn(0f, 1f)
        Box(modifier = modifier) {
            AsyncImage(
                model = assistant.background,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .alpha(backgroundOpacity),
            )

            // 全屏渐变遮罩
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors =
                                    listOf(
                                        backgroundColor.copy(alpha = 0.2f),
                                        backgroundColor.copy(alpha = 0.5f),
                                    ),
                            ),
                        ),
            )
        }
    }
}
