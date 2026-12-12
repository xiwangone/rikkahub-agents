package me.rerere.rikkahub.ui.components.message

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.TokenUsage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.utils.formatK
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.rikkahub.utils.toFixed
import java.text.NumberFormat
import java.util.Locale

/** Details for one assistant message plus session-wide cumulative usage and tool surface estimate. */
@Composable
internal fun MessageUsageDetails(
    totalUsage: TokenUsage,
    latestRequestUsage: TokenUsage?,
    multipleModelRequestCount: Int?,
    contextWindowTokens: Long?,
    durationMillis: Long?,
    sessionTotals: TokenBudgetTracker.Totals? = null,
    toolSurfaceEstimate: Pair<Int, Int>? = null,
) {
    @Suppress("DEPRECATION")
    val clipboardManager = LocalClipboardManager.current
    val latest = latestRequestUsage
    val latestCached = latest?.let { it.cachedTokens.coerceIn(0, it.promptTokens.coerceAtLeast(0)) } ?: 0
    val latestCacheRate = latest?.let { cacheHitRate(it.promptTokens, latestCached) }
    val totalCached = totalUsage.cachedTokens.coerceIn(0, totalUsage.promptTokens.coerceAtLeast(0))
    val totalCacheRate = cacheHitRate(totalUsage.promptTokens, totalCached)
    val tokensPerSecond =
        durationMillis
            ?.takeIf { it > 0L }
            ?.let { totalUsage.completionTokens * 1000f / it }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ContextUsageBar(
            latestRequestUsage = latest,
            contextWindowTokens = contextWindowTokens,
        )

        if (multipleModelRequestCount != null) {
            if (latest != null) {
                HorizontalDivider()
                Text(
                    text = stringResource(R.string.chat_message_usage_last_request),
                    style = MaterialTheme.typography.labelLarge,
                )
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_input_tokens),
                    value = latest.promptTokens.formatNumber(),
                )
                if (latestCached > 0) {
                    UsageDetailRow(
                        label = stringResource(R.string.stats_page_cached_tokens),
                        value = latestCached.formatNumber(),
                    )
                    UsageDetailRow(
                        label = stringResource(R.string.stats_page_cache_hit_rate),
                        value =
                            stringResource(
                                R.string.chat_nerd_cached_hit,
                                latestCached.formatNumber(),
                                latestCacheRate.orEmpty(),
                            ),
                    )
                }
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_output_tokens),
                    value = latest.completionTokens.formatNumber(),
                )
            }

            HorizontalDivider()
            Text(
                text = stringResource(R.string.chat_nerd_message_total),
                style = MaterialTheme.typography.labelLarge,
            )
            UsageDetailRow(
                label = stringResource(R.string.stats_page_input_tokens),
                value = totalUsage.promptTokens.formatNumber(),
            )
            if (totalCached > 0) {
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_cached_tokens),
                    value = totalCached.formatNumber(),
                )
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_cache_hit_rate),
                    value =
                        stringResource(
                            R.string.chat_nerd_cached_hit,
                            totalCached.formatNumber(),
                            totalCacheRate.orEmpty(),
                        ),
                )
            }
            UsageDetailRow(
                label = stringResource(R.string.stats_page_output_tokens),
                value = totalUsage.completionTokens.formatNumber(),
            )
            Text(
                text =
                    pluralStringResource(
                        R.plurals.chat_nerd_model_request_count,
                        multipleModelRequestCount,
                        multipleModelRequestCount,
                    ),
                style = MaterialTheme.typography.labelSmall,
                color = LocalContentColor.current.copy(alpha = 0.7f),
            )
        } else {
            val singleRequestUsage = latest ?: totalUsage
            val cachedTokens =
                singleRequestUsage.cachedTokens
                    .coerceIn(0, singleRequestUsage.promptTokens.coerceAtLeast(0))
            UsageDetailRow(
                label = stringResource(R.string.stats_page_input_tokens),
                value = singleRequestUsage.promptTokens.formatNumber(),
            )
            if (cachedTokens > 0) {
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_cached_tokens),
                    value = cachedTokens.formatNumber(),
                )
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_cache_hit_rate),
                    value =
                        stringResource(
                            R.string.chat_nerd_cached_hit,
                            cachedTokens.formatNumber(),
                            cacheHitRate(singleRequestUsage.promptTokens, cachedTokens).orEmpty(),
                        ),
                )
            }
            UsageDetailRow(
                label = stringResource(R.string.stats_page_output_tokens),
                value = singleRequestUsage.completionTokens.formatNumber(),
            )
        }

        tokensPerSecond?.let { speed ->
            UsageDetailRow(
                label = stringResource(R.string.accessibility_speed),
                value = "${speed.toFixed(1)} tok/s",
            )
        }
        durationMillis?.takeIf { it > 0L }?.let { duration ->
            UsageDetailRow(
                label = stringResource(R.string.accessibility_duration),
                value = "${(duration / 1000f).toFixed(1)}s",
            )
        }

        if (sessionTotals != null && (sessionTotals.inputTokens > 0L || sessionTotals.outputTokens > 0L)) {
            var pendingSessionTotalsCopy by remember { mutableStateOf("") }
            val sessionCached = sessionTotals.cachedTokens.coerceIn(0L, sessionTotals.inputTokens.coerceAtLeast(0L))
            val avgPct =
                if (sessionCached > 0L && sessionTotals.inputTokens > 0L) {
                    String.format(
                        Locale.US,
                        "%.1f%%",
                        sessionCached.toDouble() / sessionTotals.inputTokens.toDouble() * 100.0,
                    )
                } else {
                    "0.0%"
                }
            val totalInputFormatted = sessionTotals.inputTokens.formatK()
            val totalCachedFormatted = sessionCached.formatK()
            val totalOutputFormatted = sessionTotals.outputTokens.formatK()

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.stats_total_input),
                    style = MaterialTheme.typography.labelLarge,
                )
                Box(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(
                                role = Role.Button,
                                onClick = {
                                    val base =
                                        if (sessionCached > 0L && sessionTotals.inputTokens > 0L) {
                                            "↑${totalInputFormatted} tokens (${totalCachedFormatted} cached · ${avgPct}) ↓${totalOutputFormatted} tokens"
                                        } else {
                                            "↑${totalInputFormatted} tokens ↓${totalOutputFormatted} tokens"
                                        }
                                    pendingSessionTotalsCopy =
                                        if (sessionTotals.costUsd > 0.0) {
                                            "$base · ${formatCost(sessionTotals.costUsd)}"
                                        } else {
                                            base
                                        }
                                },
                            )
                            .padding(4.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = stringResource(R.string.stats_copy_total),
                        modifier = Modifier.size(14.dp),
                        tint = LocalContentColor.current.copy(alpha = 0.7f),
                    )
                }
            }
            LaunchedEffect(pendingSessionTotalsCopy) {
                if (pendingSessionTotalsCopy.isNotEmpty()) {
                    clipboardManager.setText(AnnotatedString(pendingSessionTotalsCopy))
                }
            }

            UsageDetailRow(
                label = stringResource(R.string.stats_page_input_tokens),
                value = totalInputFormatted,
            )
            if (sessionCached > 0L) {
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_cached_tokens),
                    value = totalCachedFormatted,
                )
                UsageDetailRow(
                    label = stringResource(R.string.stats_page_cache_hit_rate),
                    value =
                        stringResource(
                            R.string.chat_nerd_cached_hit,
                            totalCachedFormatted,
                            avgPct,
                        ),
                )
            }
            UsageDetailRow(
                label = stringResource(R.string.stats_page_output_tokens),
                value = totalOutputFormatted,
            )
            if (sessionTotals.costUsd > 0.0) {
                UsageDetailRow(
                    label = stringResource(R.string.accessibility_cost),
                    value = formatCost(sessionTotals.costUsd),
                )
            }
            if (sessionTotals.messageCount > 0) {
                Text(
                    text =
                        pluralStringResource(
                            R.plurals.chat_nerd_model_request_count,
                            sessionTotals.messageCount,
                            sessionTotals.messageCount,
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalContentColor.current.copy(alpha = 0.7f),
                )
            }
        }

        if (toolSurfaceEstimate != null && toolSurfaceEstimate.first > 0) {
            val toolTokensK = toolSurfaceEstimate.second.toLong().formatK()
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Tools,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text =
                        stringResource(
                            R.string.chat_input_tool_surface_summary,
                            toolSurfaceEstimate.first,
                            toolTokensK,
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    color = LocalContentColor.current.copy(alpha = 0.8f),
                )
            }
        }
    }
}

@Composable
private fun ContextUsageBar(
    latestRequestUsage: TokenUsage?,
    contextWindowTokens: Long?,
) {
    val latest = latestRequestUsage ?: return
    val locale = LocalConfiguration.current.locales[0]
    val promptTokens = latest.promptTokens.coerceAtLeast(0)
    val cachedTokens = latest.cachedTokens.coerceIn(0, promptTokens)
    val uncachedInputTokens = promptTokens - cachedTokens
    val outputTokens = latest.completionTokens.coerceAtLeast(0)
    val contextTokens = promptTokens.toLong()
    val window = contextWindowTokens?.takeIf { it > 0L }
    val ratio = window?.let { contextTokens.toDouble() / it.toDouble() }
    val percent =
        ratio?.let {
            NumberFormat
                .getPercentInstance(locale)
                .apply {
                    minimumFractionDigits = 0
                    maximumFractionDigits = 0
                }.format(it)
        }
    val contextLabel =
        if (window != null && percent != null) {
            stringResource(
                R.string.chat_nerd_context_window,
                contextTokens.formatK(),
                window.formatK(),
                percent,
            )
        } else {
            stringResource(R.string.chat_nerd_context_only, contextTokens.formatK())
        }
    // 容量必须覆盖三段之和（缓存 + 未命中输入 + 输出），否则三段与剩余段的
    // 权重之和大于 1，Row 按权重归一化后各段比例全部失真，剩余量也被高估。
    val (capacity, remaining) =
        contextUsageCapacity(
            windowTokens = window,
            promptTokens = contextTokens,
            outputTokens = outputTokens.toLong(),
        )
    val colors = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = contextLabel,
            style = MaterialTheme.typography.labelMedium,
        )
        if (window != null && ratio != null) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(colors.surfaceContainerHighest)
                        .semantics {
                            contentDescription = contextLabel
                            progressBarRangeInfo = ProgressBarRangeInfo(ratio.toFloat().coerceIn(0f, 1f), 0f..1f)
                        },
            ) {
                if (cachedTokens > 0) {
                    Box(
                        Modifier
                            .weight(cachedTokens / capacity.toFloat())
                            .fillMaxHeight()
                            .background(colors.primary),
                    )
                }
                if (uncachedInputTokens > 0) {
                    Box(
                        Modifier
                            .weight(uncachedInputTokens / capacity.toFloat())
                            .fillMaxHeight()
                            .background(colors.primary.copy(alpha = 0.45f)),
                    )
                }
                if (outputTokens > 0) {
                    Box(
                        Modifier
                            .weight(outputTokens / capacity.toFloat())
                            .fillMaxHeight()
                            .background(colors.tertiary),
                    )
                }
                if (remaining > 0L) {
                    Spacer(Modifier.weight(remaining / capacity.toFloat()).fillMaxHeight())
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            UsageLegend(
                label = stringResource(R.string.stats_page_cached_tokens),
                value = cachedTokens.formatNumber(),
                color = colors.primary,
            )
            UsageLegend(
                label = stringResource(R.string.chat_message_usage_uncached_input),
                value = uncachedInputTokens.formatNumber(),
                color = colors.primary.copy(alpha = 0.45f),
            )
            UsageLegend(
                label = stringResource(R.string.stats_page_output_tokens),
                value = outputTokens.formatNumber(),
                color = colors.tertiary,
            )
        }
    }
}

@Composable
private fun UsageLegend(
    label: String,
    value: String,
    color: androidx.compose.ui.graphics.Color,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier
                .width(8.dp)
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(color),
        )
        Text(
            text = "$label $value",
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun UsageDetailRow(
    label: String,
    value: String,
) {
    if (LocalDensity.current.fontScale >= 1.3f) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                color = LocalContentColor.current.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = value,
                style =
                    MaterialTheme.typography.bodyMedium.copy(
                        fontFeatureSettings = "tnum",
                    ),
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.End,
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                color = LocalContentColor.current.copy(alpha = 0.7f),
                modifier = Modifier.weight(0.55f),
            )
            Text(
                text = value,
                style =
                    MaterialTheme.typography.bodyMedium.copy(
                        fontFeatureSettings = "tnum",
                    ),
                modifier = Modifier.weight(0.45f),
                textAlign = TextAlign.End,
            )
        }
    }
}

/**
 * 用量条容量与剩余量：容量取窗口、prompt + 输出、1 三者最大值；
 * 剩余量 = 容量 − prompt − 输出，使三段 + 剩余段的权重之和恒等于容量。
 */
@VisibleForTesting
internal fun contextUsageCapacity(
    windowTokens: Long?,
    promptTokens: Long,
    outputTokens: Long,
): Pair<Long, Long> {
    val capacity = maxOf(windowTokens ?: 0L, promptTokens + outputTokens, 1L)
    val remaining = (capacity - promptTokens - outputTokens).coerceAtLeast(0L)
    return capacity to remaining
}

private fun cacheHitRate(
    promptTokens: Int,
    cachedTokens: Int,
): String? {
    if (promptTokens <= 0 || cachedTokens <= 0) return null
    val rate = cachedTokens.coerceAtMost(promptTokens).toDouble() / promptTokens.toDouble()
    return NumberFormat
        .getPercentInstance(Locale.getDefault())
        .apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }.format(rate)
}
