package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeVisualTransformation
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.SelectTextField
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode

private val jsonLenient =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

private val COMMON_HEADER_NAMES =
    listOf(
        "User-Agent",
        "HTTP-Referer",
        "X-Title",
        "Referer",
        "Origin",
        "Accept-Language",
        "Cookie",
        "anthropic-beta",
        "OpenAI-Organization",
        "OpenAI-Project",
    )

private fun commonHeaderNames(input: String): List<String> {
    val keyword = input.trim()
    val matched =
        COMMON_HEADER_NAMES.filter {
            it.contains(keyword, ignoreCase = true) && !it.equals(keyword, ignoreCase = true)
        }
    return matched.ifEmpty { COMMON_HEADER_NAMES }
}

@Composable
fun CustomHeaders(
    headers: List<CustomHeader>,
    onUpdate: (List<CustomHeader>) -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionHeader(
            title = stringResource(R.string.assistant_page_custom_headers),
            action = {
                SectionAddButton(
                    onClick = {
                        val updatedHeaders = headers.toMutableList()
                        updatedHeaders.add(CustomHeader("", ""))
                        onUpdate(updatedHeaders)
                    },
                    contentDescription = stringResource(R.string.assistant_page_add_header),
                )
            },
        )

        CardGroup {
            headers.forEachIndexed { index, header ->
                formItem {
                    // 名走本地草稿、失焦再写回：逐键写整列表会让回流的旧值把刚输入的字符顶回来。
                    // 下拉选名是离散动作，直接写回。
                    var headerNameDraft by remember { mutableStateOf(header.name) }
                    var headerNameLastSynced by remember { mutableStateOf(header.name) }
                    var headerNameFocused by remember { mutableStateOf(false) }
                    if (!headerNameFocused && headerNameDraft == headerNameLastSynced && header.name != headerNameLastSynced) {
                        headerNameDraft = header.name
                        headerNameLastSynced = header.name
                    }
                    fun commitHeaderName() {
                        val name = headerNameDraft.trim()
                        if (name == header.name) return
                        val updatedHeaders = headers.toMutableList()
                        updatedHeaders[index] = updatedHeaders[index].copy(name = name)
                        onUpdate(updatedHeaders)
                        headerNameDraft = name
                        headerNameLastSynced = name
                    }
                    DisposableEffect(Unit) {
                        onDispose { commitHeaderName() }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SelectTextField(
                                value = headerNameDraft,
                                options = commonHeaderNames(headerNameDraft),
                                onValueChange = { headerNameDraft = it },
                                onOptionSelected = { selectedName ->
                                    val updatedHeaders = headers.toMutableList()
                                    updatedHeaders[index] = updatedHeaders[index].copy(name = selectedName.trim())
                                    onUpdate(updatedHeaders)
                                    headerNameDraft = selectedName
                                    headerNameLastSynced = selectedName
                                },
                                label = { Text(stringResource(R.string.assistant_page_header_name)) },
                                modifier = Modifier.fillMaxWidth().onFocusChanged { focusState ->
                                    if (headerNameFocused && !focusState.hasFocus) commitHeaderName()
                                    headerNameFocused = focusState.hasFocus
                                },
                            )
                            DeferredTextField(
                                value = header.value,
                                onCommit = { text ->
                                    val updatedHeaders = headers.toMutableList()
                                    updatedHeaders[index] = updatedHeaders[index].copy(value = text)
                                    onUpdate(updatedHeaders)
                                    true
                                },
                                transform = { it.trim() },
                                label = { Text(stringResource(R.string.assistant_page_header_value)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        IconButton(onClick = {
                            val updatedHeaders = headers.toMutableList()
                            updatedHeaders.removeAt(index)
                            onUpdate(updatedHeaders)
                        }) {
                            Icon(
                                HugeIcons.Delete01,
                                contentDescription = stringResource(R.string.assistant_page_delete_header),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CustomBodies(
    customBodies: List<CustomBody>,
    onUpdate: (List<CustomBody>) -> Unit,
) {
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：避免 lint 的 LocalContextGetResourceValueCall
    val resources = LocalResources.current
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionHeader(
            title = stringResource(R.string.assistant_page_custom_bodies),
            action = {
                SectionAddButton(
                    onClick = {
                        val updatedBodies = customBodies.toMutableList()
                        updatedBodies.add(CustomBody("", JsonPrimitive("")))
                        onUpdate(updatedBodies)
                    },
                    contentDescription = stringResource(R.string.assistant_page_add_body),
                )
            },
        )

        CardGroup {
            customBodies.forEachIndexed { index, body ->
                formItem {
                    var jsonParseError by remember { mutableStateOf<String?>(null) }
                    // 值走本地草稿、失焦再写回：逐键写整列表会让回流的旧值把刚输入的字符顶回来。
                    // JSON 非法时只报错不写回，草稿保留、不回退，避免丢掉正在编辑的内容。
                    var bodyValueDraft by remember {
                        mutableStateOf(jsonLenient.encodeToString(JsonElement.serializer(), body.value))
                    }
                    var bodyValueLastSynced by remember {
                        mutableStateOf(jsonLenient.encodeToString(JsonElement.serializer(), body.value))
                    }
                    var bodyValueFocused by remember { mutableStateOf(false) }
                    val bodyValueEncoded = jsonLenient.encodeToString(JsonElement.serializer(), body.value)
                    if (!bodyValueFocused && bodyValueDraft == bodyValueLastSynced && bodyValueEncoded != bodyValueLastSynced) {
                        bodyValueDraft = bodyValueEncoded
                        bodyValueLastSynced = bodyValueEncoded
                    }
                    fun commitBodyValue() {
                        val newString = bodyValueDraft
                        if (newString == bodyValueEncoded) return
                        try {
                            val newJsonValue = jsonLenient.parseToJsonElement(newString)
                            val updatedBodies = customBodies.toMutableList()
                            updatedBodies[index] = updatedBodies[index].copy(value = newJsonValue)
                            onUpdate(updatedBodies)
                            jsonParseError = null
                            bodyValueDraft = newString
                            bodyValueLastSynced = newString
                        } catch (e: SerializationException) {
                            jsonParseError =
                                context.getString(
                                    R.string.assistant_page_invalid_json,
                                    e.message?.take(100) ?: "",
                                )
                        }
                    }
                    DisposableEffect(Unit) {
                        onDispose { commitBodyValue() }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DeferredTextField(
                                value = body.key,
                                onCommit = { text ->
                                    val updatedBodies = customBodies.toMutableList()
                                    updatedBodies[index] = updatedBodies[index].copy(key = text)
                                    onUpdate(updatedBodies)
                                    true
                                },
                                transform = { it.trim() },
                                label = { Text(stringResource(R.string.assistant_page_body_key)) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = bodyValueDraft,
                                onValueChange = { newString ->
                                    bodyValueDraft = newString
                                    try {
                                        jsonLenient.parseToJsonElement(newString)
                                        jsonParseError = null
                                    } catch (e: SerializationException) {
                                        jsonParseError =
                                            resources.getString(
                                                R.string.assistant_page_invalid_json,
                                                e.message?.take(100) ?: "",
                                            )
                                    }
                                },
                                label = { Text(stringResource(R.string.assistant_page_body_value)) },
                                modifier = Modifier.fillMaxWidth().onFocusChanged { focusState ->
                                    if (bodyValueFocused && !focusState.hasFocus) commitBodyValue()
                                    bodyValueFocused = focusState.hasFocus
                                },
                                isError = jsonParseError != null,
                                supportingText = {
                                    if (jsonParseError != null) {
                                        Text(jsonParseError!!)
                                    }
                                },
                                minLines = 3,
                                maxLines = 5,
                                visualTransformation =
                                    HighlightCodeVisualTransformation(
                                        language = "json",
                                        highlighter = LocalCodeHighlighter.current,
                                        darkMode = LocalDarkMode.current,
                                    ),
                                textStyle = LocalTextStyle.current.merge(fontFamily = JetbrainsMono),
                            )
                        }
                        IconButton(onClick = {
                            val updatedBodies = customBodies.toMutableList()
                            updatedBodies.removeAt(index)
                            onUpdate(updatedBodies)
                        }) {
                            Icon(
                                HugeIcons.Delete01,
                                contentDescription = stringResource(R.string.assistant_page_delete_body),
                            )
                        }
                    }
                }
            }
        }
    }
}
