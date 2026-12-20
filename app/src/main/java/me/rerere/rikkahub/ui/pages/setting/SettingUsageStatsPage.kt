package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cpu
import me.rerere.hugeicons.stroke.Money01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.GenerationRunTracker
import me.rerere.rikkahub.data.ai.ProviderModelStats
import me.rerere.rikkahub.data.ai.RangeUsageStats
import me.rerere.rikkahub.data.ai.UsageRange
import me.rerere.rikkahub.data.datastore.UsagePricingSettings
import me.rerere.rikkahub.ui.components.charts.ChartAxis
import me.rerere.rikkahub.ui.components.charts.ChartCard
import me.rerere.rikkahub.ui.components.charts.ChartSeries
import me.rerere.rikkahub.ui.components.charts.ChartSpec
import me.rerere.rikkahub.ui.components.charts.ChartStyle
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.usageRangeLabelRes
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.CardGroupValue
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.androidx.compose.koinViewModel
import java.util.Locale
import androidx.compose.material3.TopAppBar

private fun formatTokens(value: Long): String = "%,d".format(Locale.US, value)

private fun formatCostCompact(cost: Double, symbol: String): String {
    val trimmed = "%.4f".format(Locale.US, cost).trimEnd('0').trimEnd('.')
    return "$symbol$trimmed"
}

private fun formatPoints(value: Double): String {
    val trimmed = "%,.2f".format(Locale.US, value).trimEnd('0').trimEnd('.')
    return trimmed
}

/** 上报 + 估算的费用合计（展示用；两栏在数据层分开记）。 */
private fun RangeUsageStats.displayCost(): Double = cost + estimatedCost

private fun RangeUsageStats.hasCost(): Boolean = costReportedRuns + estimatedCostRuns > 0

private fun RangeUsageStats.hasEstimatedCost(): Boolean = estimatedCostRuns > 0

private fun ProviderModelStats.displayCost(): Double = cost + estimatedCost

private fun ProviderModelStats.hasCost(): Boolean = costReportedRuns + estimatedCostRuns > 0

private fun ProviderModelStats.hasEstimatedCost(): Boolean = estimatedCostRuns > 0

/** 含估算部分的费用显示时加 "≈"（估算值不是账单值）。 */
private fun formatDisplayCost(cost: Double, hasEstimated: Boolean, symbol: String): String =
    "${if (hasEstimated) "≈" else ""}${formatCostCompact(cost, symbol)}"

private fun ProviderModelStats.displayTitle(key: String): String {
    val providerKey = key.substringBefore("/")
    val modelId = key.substringAfter("/", "")
    val provider = providerName?.takeIf { it.isNotBlank() } ?: providerKey
    val model = modelDisplayName?.takeIf { it.isNotBlank() } ?: modelId.takeIf { it.isNotBlank() }.orEmpty()
    return if (model.isEmpty()) provider else "$provider · $model"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingUsageStatsPage(vm: SettingVM = koinViewModel()) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val pricing = settings.usagePricing
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var range by rememberSaveable { mutableStateOf(UsageRange.ALL_TIME) }
    val revision by GenerationRunTracker.revision.collectAsStateWithLifecycle()
    val stats = remember(range, revision) { GenerationRunTracker.snapshot(context).rangeStats(range) }
    // 剩余额度按累计口径算，与当前范围无关。
    val allTime = remember(revision) { GenerationRunTracker.snapshot(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_page_usage_stats)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        val rows = remember(stats) { stats.byProviderModel.entries.sortedByDescending { it.value.runs } }
        val rangeLabelRes = usageRangeLabelRes(range)
        // 空态只替换内容区：范围 Chip 始终渲染，否则某范围没数据时连切范围的入口都没了。
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
        ) {
            item {
                UsageRangeChips(
                    range = range,
                    onRangeChange = { range = it },
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
            if (stats.runs == 0L) {
                item {
                    Text(
                        text = stringResource(R.string.usage_stats_empty_range, stringResource(rangeLabelRes)),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 48.dp),
                    )
                }
            } else {
                item {
                    Column(
                        modifier = Modifier.padding(bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
                    ) {
                        UsageOverviewCard(stats = stats, pricing = pricing)
                        UsagePricingEntryCard(
                            onClick = { navController.navigate(Screen.SettingUsagePricing) },
                        )
                        UsageProviderPieCard(stats = stats, pricing = pricing)
                        Text(
                            text = stringResource(R.string.usage_stats_detail),
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                        )
                    }
                }
                itemsIndexed(rows, key = { _, item -> item.key }) { index, (key, rowStats) ->
                    UsageDetailRow(
                        key = key,
                        stats = rowStats,
                        allTimeStats = allTime.byProviderModel[key],
                        pricing = pricing,
                        shape = cardGroupItemShape(index, rows.size),
                        modifier = Modifier.padding(bottom = if (index == rows.lastIndex) 0.dp else 2.dp),
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.usage_stats_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp, start = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun UsageRangeChips(
    range: UsageRange,
    onRangeChange: (UsageRange) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = UsageRange.entries.map { it to usageRangeLabelRes(it) }
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
    ) {
        options.forEach { (option, labelRes) ->
            FilterChip(
                selected = range == option,
                onClick = { onRangeChange(option) },
                label = { Text(stringResource(labelRes), maxLines = 1, softWrap = false) },
            )
        }
    }
}

@Composable
private fun UsageOverviewCard(stats: RangeUsageStats, pricing: UsagePricingSettings) {
    val notReported = stringResource(R.string.usage_stats_cost_not_reported)
    val totalCost = stats.displayCost()
    val costText =
        if (stats.hasCost()) {
            formatDisplayCost(totalCost, stats.hasEstimatedCost(), pricing.effectiveCurrencySymbol)
        } else {
            notReported
        }
    val pointsText =
        if (stats.hasCost()) {
            pricing.toPoints(totalCost)?.let { points ->
                "≈ ${formatPoints(points)} ${pricing.pointsName}"
            }
        } else {
            null
        }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            UsageOverviewItem(
                label = stringResource(R.string.usage_stats_runs),
                value = formatTokens(stats.runs),
            )
            UsageOverviewItem(
                label = stringResource(R.string.usage_stats_tokens),
                value = formatTokens(stats.promptTokens + stats.completionTokens),
            )
            UsageOverviewItem(
                label = stringResource(R.string.usage_stats_cost),
                value = costText,
                sub = pointsText,
            )
        }
    }
}

@Composable
private fun UsageOverviewItem(
    label: String,
    value: String,
    sub: String? = null,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
    ) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (sub != null) {
            Text(
                text = sub,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UsagePricingEntryCard(onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
        onClick = onClick,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.field),
        ) {
            CardGroupIcon(icon = HugeIcons.Money01)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.usage_pricing_title),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(R.string.usage_pricing_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UsageProviderPieCard(stats: RangeUsageStats, pricing: UsagePricingSettings) {
    val hasCost = stats.hasCost()
    val byProvider =
        stats.byProviderModel.entries.groupBy(
            keySelector = { it.key.substringBefore("/") },
            valueTransform = { it.value },
        )
    val names =
        byProvider.keys.map { key ->
            byProvider.getValue(key).firstNotNullOfOrNull { it.providerName?.takeIf { name -> name.isNotBlank() } } ?: key
        }
    val values =
        byProvider.keys.map { key ->
            val rows = byProvider.getValue(key)
            if (hasCost) rows.sumOf { it.displayCost() } else rows.sumOf { (it.promptTokens + it.completionTokens).toDouble() }
        }
    if (values.all { it <= 0.0 }) return
    val spec =
        ChartSpec(
            style = ChartStyle.Pie,
            title =
                stringResource(
                    if (hasCost) R.string.usage_stats_by_provider_cost else R.string.usage_stats_by_provider_tokens,
                ),
            xAxis = ChartAxis(data = names),
            series = listOf(ChartSeries(values = values)),
        )
    ChartCard(spec = spec)
}

@Composable
private fun UsageDetailRow(
    key: String,
    stats: ProviderModelStats,
    allTimeStats: ProviderModelStats?,
    pricing: UsagePricingSettings,
    shape: Shape,
    modifier: Modifier = Modifier,
) {
    val notReported = stringResource(R.string.usage_stats_cost_not_reported)
    val symbol = pricing.effectiveCurrencySymbol
    val rowCost = stats.displayCost()
    val valueText =
        if (stats.hasCost()) {
            formatDisplayCost(rowCost, stats.hasEstimatedCost(), symbol)
        } else {
            notReported
        }
    val providerPricing = pricing.providerPricing[key.substringBefore("/")]
    // 剩余额度按累计口径算（与当前范围无关）；手填用量只展示，不参与费用合计。
    val quotaLine = providerPricing?.quota?.let { quota ->
        val allTimeCost = (allTimeStats?.cost ?: 0.0) + (allTimeStats?.estimatedCost ?: 0.0)
        stringResource(R.string.usage_pricing_remaining, formatCostCompact(quota - allTimeCost, symbol))
    }
    val manualUsageLine = providerPricing?.manualUsage?.let { usage ->
        stringResource(R.string.usage_pricing_manual_usage_display, formatCostCompact(usage, symbol))
    }
    val extraLine = listOfNotNull(quotaLine, manualUsageLine).joinToString(" · ").takeIf { it.isNotEmpty() }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.field),
        ) {
            CardGroupIcon(icon = HugeIcons.Cpu)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stats.displayTitle(key),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "${formatTokens(stats.runs)} · ${formatTokens(stats.promptTokens + stats.completionTokens)} tokens",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (extraLine != null) {
                    Text(
                        text = extraLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            CardGroupValue(text = valueText)
        }
    }
}
