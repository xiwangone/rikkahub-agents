package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.setting.SettingTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.parseMcpServersFromJson
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.UiSpacing

@Composable
internal fun McpImportModal(
    onDismiss: () -> Unit,
    onImport: (List<McpServerConfig>) -> Unit,
) {
    var jsonText by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val noValidConfigMsg = stringResource(R.string.setting_mcp_page_import_no_valid_config)
    val parseErrorMsg = stringResource(R.string.setting_mcp_page_import_parse_error)
    val resources = LocalResources.current
    val toaster = LocalToaster.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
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
                    .fillMaxHeight(0.7f)
                    .padding(16.dp)
                    .imePadding(),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
        ) {
            Text(stringResource(R.string.setting_mcp_page_import_title), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.setting_mcp_page_import_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SettingTextField(
                value = jsonText,
                onValueChange = {
                    jsonText = it
                    errorMessage = null
                },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .weight(1f),
                placeholder = { Text("{ \"mcpServers\": { ... } }") },
                isError = errorMessage != null,
                supportingText = errorMessage?.let { msg -> { Text(msg, color = MaterialTheme.colorScheme.error) } },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = {
                        try {
                            val result = parseMcpServersFromJson(jsonText.trim())
                            when {
                                result.configs.isEmpty() && result.rejectedCount > 0 ->
                                    // 全部被过滤：把跳过计数显示在弹窗内，不静默吞。
                                    errorMessage = resources.getString(
                                        R.string.setting_mcp_page_import_rejected,
                                        result.rejectedCount,
                                    )
                                result.configs.isEmpty() -> errorMessage = noValidConfigMsg
                                else -> {
                                    // 部分被过滤：导入有效的，同时计数提示跳过了几条。
                                    if (result.rejectedCount > 0) {
                                        toaster.show(
                                            resources.getString(
                                                R.string.setting_mcp_page_import_rejected,
                                                result.rejectedCount,
                                            ),
                                            type = ToastType.Warning,
                                        )
                                    }
                                    onImport(result.configs)
                                }
                            }
                        } catch (e: IllegalArgumentException) {
                            // parseMcpServersFromJson 仅经 kotlinx JSON 访问器失败：
                            // parseToJsonElement 抛 SerializationException、jsonObject/jsonPrimitive 抛
                            // IllegalArgumentException，前者是后者子类，单一 catch 即全覆盖
                            errorMessage = parseErrorMsg.format(e.message ?: "")
                        }
                    },
                ) {
                    Text(stringResource(R.string.setting_mcp_page_import_confirm))
                }
            }
        }
    }
}
