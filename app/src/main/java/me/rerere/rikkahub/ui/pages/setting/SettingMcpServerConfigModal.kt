package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpServerConfigValidationError
import me.rerere.rikkahub.data.ai.mcp.validationError
import me.rerere.rikkahub.ui.components.ui.PagerTab
import me.rerere.rikkahub.ui.components.ui.PagerTabs
import me.rerere.rikkahub.ui.hooks.EditState
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.theme.UiSpacing

@Composable
internal fun McpServerConfigModal(state: EditState<McpServerConfig>) {
    state.EditStateContent { config, updateValue ->
        val pagerState = rememberPagerState { 2 }
        // 保存校验失败原因（点保存后才显示；改对后与当前校验不一致即自动消失）
        var saveError by remember { mutableStateOf<McpServerConfigValidationError?>(null) }
        ModalBottomSheet(
            onDismissRequest = {
                state.dismiss()
            },
            sheetState =
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                ),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.75f)
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
            ) {
                val mcpTabs = listOf(
                    object : PagerTab {
                        override val icon: ImageVector = HugeIcons.Settings03
                        override val label: String
                            @Composable get() = stringResource(R.string.setting_mcp_page_basic_settings)
                    },
                    object : PagerTab {
                        override val icon: ImageVector = HugeIcons.Tools
                        override val label: String
                            @Composable get() = stringResource(R.string.setting_mcp_page_tools)
                    },
                )
                PagerTabs(
                    pagerState = pagerState,
                    tabs = mcpTabs,
                    modifier = Modifier.fillMaxWidth(),
                )
                HorizontalPager(
                    state = pagerState,
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                ) { page ->
                    when (page) {
                        0 -> {
                            McpCommonOptionsConfigure(
                                config = config,
                                update = updateValue,
                            )
                        }

                        1 -> {
                            McpToolsConfigure(
                                config = config,
                                update = updateValue,
                            )
                        }
                    }
                }
                // 校验不通过必须给可见提示，不能点了保存静默无反应
                // （用户可能停在工具页签，看不到基本设置页的字段错误）。
                saveError?.takeIf { it == config.validationError() }?.let { error ->
                    Text(
                        text = stringResource(
                            when (error) {
                                McpServerConfigValidationError.NAME_BLANK ->
                                    R.string.setting_mcp_page_name_required
                                McpServerConfigValidationError.NAME_INVALID ->
                                    R.string.setting_mcp_page_name_invalid
                                McpServerConfigValidationError.URL_INVALID ->
                                    R.string.setting_mcp_page_url_invalid
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    TextButton(
                        onClick = {
                            val error = config.validationError()
                            if (error == null) {
                                state.confirm()
                            } else {
                                saveError = error
                            }
                        },
                    ) {
                        Text(stringResource(R.string.setting_mcp_page_save))
                    }
                }
            }
        }
    }
}
