package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.components.setting.isBalanceBodyValid
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import me.rerere.ai.provider.BalanceField
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.isJsonExprValid
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.ui.pages.assistant.detail.CustomHeaders
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.UiSpacing

// 相对路径、http(s) 绝对地址，或 {{baseUrl}} 模板开头的地址（中转平台的余额接口常不在 baseUrl 下）
private val ApiPathRegex = Regex("""^(https?://|/|\{\{baseUrl\}\})[^ \t\n\r]*$""")

/** 更新多字段列表中的某一项。 */
private fun BalanceOption.updateField(index: Int, field: BalanceField): BalanceOption =
    copy(fields = fields.toMutableList().also { it[index] = field })

@Composable
fun SettingProviderBalanceOption(
    provider: ProviderSetting,
    balanceOption: BalanceOption,
    modifier: Modifier = Modifier,
    onEdit: (BalanceOption) -> Unit,
) {
    var expand by remember { mutableStateOf(false) }
    Column(
        verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier,
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.setting_provider_page_balance_info),
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = {
                    expand = !expand
                },
            ) {
                if (expand) {
                    Icon(
                        imageVector = HugeIcons.ArrowUp01,
                        contentDescription = null,
                    )
                } else {
                    Icon(
                        imageVector = HugeIcons.ArrowDown01,
                        contentDescription = null,
                    )
                }
            }
            Switch(
                checked = balanceOption.enabled,
                onCheckedChange = { onEdit(balanceOption.copy(enabled = it)) },
            )
        }
        AnimatedVisibility(visible = expand) {
            Column(
                verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
            ) {
                SettingTextField(
                    value = balanceOption.apiPath,
                    onValueChange = { onEdit(balanceOption.copy(apiPath = it)) },
                    label = { Text(stringResource(R.string.setting_provider_page_balance_api_path)) },
                    isError = balanceOption.apiPath.isNotBlank() && !balanceOption.apiPath.matches(ApiPathRegex),
                    modifier = Modifier.fillMaxWidth(),
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    listOf("GET", "POST").forEachIndexed { index, method ->
                        SegmentedButton(
                            selected = balanceOption.method.equals(method, ignoreCase = true),
                            onClick = { onEdit(balanceOption.copy(method = method)) },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                        ) { Text(method) }
                    }
                }
                CustomHeaders(
                    headers = balanceOption.headers,
                    onUpdate = { onEdit(balanceOption.copy(headers = it)) },
                )
                if (balanceOption.method.equals("POST", ignoreCase = true)) {
                    OutlinedTextField(
                        value = balanceOption.body,
                        onValueChange = { onEdit(balanceOption.copy(body = it)) },
                        label = { Text(stringResource(R.string.setting_provider_page_balance_body)) },
                        isError = !isBalanceBodyValid(balanceOption.body),
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono),
                    )
                }
                Text(
                    text = stringResource(R.string.setting_provider_page_balance_variables_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.setting_provider_page_balance_fields),
                    style = MaterialTheme.typography.labelMedium,
                )
                balanceOption.fields.forEachIndexed { index, field ->
                    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SettingTextField(
                                value = field.label,
                                onValueChange = { v -> onEdit(balanceOption.updateField(index, field.copy(label = v))) },
                                label = { Text(stringResource(R.string.setting_provider_page_balance_field_label)) },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                            )
                            IconButton(
                                onClick = {
                                    val next = balanceOption.fields.toMutableList().apply { removeAt(index) }
                                    onEdit(balanceOption.copy(fields = next))
                                },
                            ) { Text("✕") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap)) {
                            OutlinedTextField(
                                value = field.path,
                                onValueChange = { v -> onEdit(balanceOption.updateField(index, field.copy(path = v))) },
                                label = { Text(stringResource(R.string.setting_provider_page_balance_field_path)) },
                                isError = field.path.isNotBlank() && !isJsonExprValid(field.path),
                                modifier = Modifier.weight(2f),
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono),
                            )
                            SettingTextField(
                                value = field.unit,
                                onValueChange = { v -> onEdit(balanceOption.updateField(index, field.copy(unit = v))) },
                                label = { Text(stringResource(R.string.setting_provider_page_balance_field_unit)) },
                                modifier = Modifier.weight(0.7f),
                                singleLine = true,
                            )
                            OutlinedTextField(
                                value = field.suffix,
                                onValueChange = { v -> onEdit(balanceOption.updateField(index, field.copy(suffix = v))) },
                                label = { Text(stringResource(R.string.setting_provider_page_balance_field_suffix)) },
                                modifier = Modifier.weight(0.8f),
                                singleLine = true,
                            )
                        }
                    }
                }
                Button(
                    onClick = { onEdit(balanceOption.copy(fields = balanceOption.fields + BalanceField())) },
                ) { Text(stringResource(R.string.setting_provider_page_balance_add_field)) }
                // 未使用多字段时保留旧的单字段配置（兼容既有平台预置）
                if (balanceOption.fields.isEmpty()) {
                    OutlinedTextField(
                        value = balanceOption.resultPath,
                        onValueChange = { onEdit(balanceOption.copy(resultPath = it)) },
                        label = { Text(stringResource(R.string.setting_provider_page_balance_json_key)) },
                        isError = balanceOption.resultPath.isNotBlank() && !isJsonExprValid(balanceOption.resultPath),
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = JetbrainsMono),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = {
                            val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
                            if (defaultProvider != null) {
                                onEdit(defaultProvider.balanceOption.copy())
                            } else {
                                onEdit(BalanceOption())
                            }
                        },
                    ) {
                        Icon(HugeIcons.Refresh03, stringResource(R.string.accessibility_reset_balance_settings))
                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                    }
                }
            }
        }
    }
}
