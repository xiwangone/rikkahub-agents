package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeVisualTransformation
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.search.KimiSearchService
import me.rerere.search.SearchServiceOptions


@Composable
internal fun PerplexityOptions(
    options: SearchServiceOptions.PerplexityOptions,
    onUpdateOptions: (SearchServiceOptions.PerplexityOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_max_tokens))
        },
    ) {
        DeferredTextField(
            value = options.maxTokens?.takeIf { it > 0 }?.toString() ?: "",
            onCommit = { value ->
                onUpdateOptions(options.copy(maxTokens = value.toIntOrNull()))
                true
            },
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_max_tokens_per_page))
        },
    ) {
        DeferredTextField(
            value = options.maxTokensPerPage?.takeIf { it > 0 }?.toString() ?: "",
            onCommit = { value ->
                onUpdateOptions(options.copy(maxTokensPerPage = value.toIntOrNull()))
                true
            },
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
    }
}

@Composable
internal fun FirecrawlOptions(
    options: SearchServiceOptions.FirecrawlOptions,
    onUpdateOptions: (SearchServiceOptions.FirecrawlOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }
}

@Composable
internal fun JinaOptions(
    options: SearchServiceOptions.JinaOptions,
    onUpdateOptions: (SearchServiceOptions.JinaOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_search_url))
        },
    ) {
        DeferredTextField(
            value = options.searchUrl,
            singleLine = true,
            onCommit = {
                onUpdateOptions(options.copy(searchUrl = it))
                true
            },
            transform = { it.trim() },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text("https://s.jina.ai/")
            },
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_scrape_url))
        },
    ) {
        DeferredTextField(
            value = options.scrapeUrl,
            singleLine = true,
            onCommit = {
                onUpdateOptions(options.copy(scrapeUrl = it))
                true
            },
            transform = { it.trim() },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text("https://r.jina.ai/")
            },
        )
    }
}

@Composable
internal fun BochaOptions(
    options: SearchServiceOptions.BochaOptions,
    onUpdateOptions: (SearchServiceOptions.BochaOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_summary))
        },
        description = {
            Text(stringResource(R.string.search_detail_summary_desc))
        },
        tail = {
            Switch(
                checked = options.summary,
                onCheckedChange = { checked ->
                    onUpdateOptions(options.copy(summary = checked))
                },
            )
        },
    )
}

@Composable
internal fun RikkaHubOptions(
    options: SearchServiceOptions.RikkaHubOptions,
    onUpdateOptions: (SearchServiceOptions.RikkaHubOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_depth))
        },
    ) {
        val depthOptions = listOf("standard", "deep")
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth(),
        ) {
            depthOptions.forEachIndexed { index, depth ->
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = depthOptions.size),
                    onClick = {
                        onUpdateOptions(options.copy(depth = depth))
                    },
                    selected = options.depth == depth,
                ) {
                    Text(depth.replaceFirstChar { it.uppercase() })
                }
            }
        }
    }
}

@Composable
internal fun TinyfishOptions(
    options: SearchServiceOptions.TinyfishOptions,
    onUpdateOptions: (SearchServiceOptions.TinyfishOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }
}

@Composable
internal fun GrokOptions(
    options: SearchServiceOptions.GrokOptions,
    onUpdateOptions: (SearchServiceOptions.GrokOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_api_key))
        },
    ) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_model))
        },
    ) {
        DeferredTextField(
            value = options.model,
            singleLine = true,
            onCommit = {
                onUpdateOptions(options.copy(model = it))
                true
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_custom_url))
        },
    ) {
        DeferredTextField(
            value = options.customUrl,
            onCommit = {
                onUpdateOptions(options.copy(customUrl = it))
                true
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_system_prompt))
        },
    ) {
        DeferredTextField(
            value = options.systemPrompt,
            onCommit = {
                onUpdateOptions(options.copy(systemPrompt = it))
                true
            },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun DeepSeekOptions(
    options: SearchServiceOptions.DeepSeekOptions,
    onUpdateOptions: (SearchServiceOptions.DeepSeekOptions) -> Unit,
) {
    FormItem(label = { Text(stringResource(R.string.search_detail_api_key)) }) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }
}

@Composable
internal fun KimiOptions(
    options: SearchServiceOptions.KimiOptions,
    onUpdateOptions: (SearchServiceOptions.KimiOptions) -> Unit,
) {
    FormItem(label = { Text(stringResource(R.string.search_detail_api_key)) }) {
        SecretRefField(
            value = options.apiKey,
            onValueChange = { onUpdateOptions(options.copy(apiKey = it)) },
            modifier = Modifier.fillMaxWidth(),
            nameHint = "${options.typeKey.uppercase()}_APIKEY",
            singleLine = true,
        )
    }

    FormItem(label = { Text(stringResource(R.string.search_detail_api_url)) }) {
        DeferredTextField(
            value = options.baseUrl,
            singleLine = true,
            onCommit = {
                onUpdateOptions(options.copy(baseUrl = it))
                true
            },
            transform = { it.trim() },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(KimiSearchService.DEFAULT_BASE_URL)
            },
            supportingText = {
                Text("${KimiSearchService.DEFAULT_BASE_URL} / ${KimiSearchService.GLOBAL_BASE_URL}")
            },
        )
    }
}

@Composable
internal fun CustomJsOptions(
    options: SearchServiceOptions.CustomJsOptions,
    onUpdateOptions: (SearchServiceOptions.CustomJsOptions) -> Unit,
) {
    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_name))
        },
    ) {
        DeferredTextField(
            value = options.name,
            singleLine = true,
            onCommit = {
                onUpdateOptions(options.copy(name = it))
                true
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.search_detail_custom_search_placeholder)) },
        )
    }

    val highlighter = LocalCodeHighlighter.current
    val darkMode = LocalDarkMode.current

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_search_script))
        },
    ) {
        DeferredTextField(
            value = options.searchScript,
            onCommit = {
                onUpdateOptions(options.copy(searchScript = it))
                true
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 8,
            maxLines = 20,
            visualTransformation =
                HighlightCodeVisualTransformation(
                    language = "javascript",
                    highlighter = highlighter,
                    darkMode = darkMode,
                ),
            textStyle = MaterialTheme.typography.bodySmall.merge(fontFamily = JetbrainsMono),
        )
    }

    FormItem(
        label = {
            Text(stringResource(R.string.search_detail_scrape_script))
        },
        description = {
            Text(stringResource(R.string.search_detail_scrape_script_desc))
        },
    ) {
        DeferredTextField(
            value = options.scrapeScript,
            onCommit = {
                onUpdateOptions(options.copy(scrapeScript = it))
                true
            },
            modifier = Modifier.fillMaxWidth(),
            minLines = 4,
            maxLines = 20,
            placeholder = {
                Text(
                    text = SearchServiceOptions.CustomJsOptions.DEFAULT_SCRAPE_SCRIPT.trimIndent(),
                    style = MaterialTheme.typography.bodySmall.merge(fontFamily = JetbrainsMono),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
            },
            visualTransformation =
                HighlightCodeVisualTransformation(
                    language = "javascript",
                    highlighter = highlighter,
                    darkMode = darkMode,
                ),
            textStyle = MaterialTheme.typography.bodySmall.merge(fontFamily = JetbrainsMono),
        )
    }
}
