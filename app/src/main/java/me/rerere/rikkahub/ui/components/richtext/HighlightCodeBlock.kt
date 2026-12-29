package me.rerere.rikkahub.ui.components.richtext

import android.content.ClipData
import android.net.Uri
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dokar.sonner.ToastType
import java.io.IOException
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.highlight.CodeHighlighter
import me.rerere.highlight.HighlightTextColorPalette
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.highlight.rememberHighlightedCode
import me.rerere.highlight.splitByLines
import me.rerere.highlight.takeLines
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import me.rerere.rikkahub.ui.modifier.onClick
import me.rerere.rikkahub.ui.theme.AtomOneDarkPalette
import me.rerere.rikkahub.ui.theme.AtomOneLightPalette
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.rememberCodeColorPalette
import me.rerere.rikkahub.utils.toDp

private const val TAG = "HighlightCodeBlock"
private const val COLLAPSE_LINES = 10
private val PREVIEWABLE_LANGUAGES = setOf("html", "svg")

@Composable
fun HighlightCodeBlock(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    completeCodeBlock: Boolean = true,
    style: TextStyle? =
        TextStyle(
            fontSize = 12.sp,
            lineHeight = 16.sp,
        ),
) {
    // 调色板跟随 App 主题（含动态取色）：此前用默认 M3 配色，自定义主题下代码高亮与界面脱节
    val colorPalette = rememberCodeColorPalette()
    val scrollState = rememberScrollState()
    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val settings = LocalSettings.current
    val normalizedLanguage = remember(language) { language.lowercase() }
    val canInlinePreview = completeCodeBlock && normalizedLanguage in PREVIEWABLE_LANGUAGES
    var previewMode by remember(canInlinePreview, code, normalizedLanguage) {
        mutableStateOf(canInlinePreview)
    }

    var isExpanded by remember(settings.displaySetting.codeBlockAutoCollapse) {
        mutableStateOf(!settings.displaySetting.codeBlockAutoCollapse)
    }
    val autoWrap = settings.displaySetting.codeBlockAutoWrap
    val showLineNumbers = settings.displaySetting.showLineNumbers

    // 悬浮窗等独立 Compose 树里没有 ActivityResultRegistryOwner；
    // rememberSafeLauncherForActivityResult 在缺失时用空 registry 兜底，不会在组合期抛异常（另存为降级）。
    val createDocumentLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("*/*"),
        ) { uri: Uri? ->
            uri?.let {
                scope.launch(Dispatchers.IO) {
                    try {
                        context.contentResolver.openOutputStream(it, "wt")?.use { outputStream ->
                            outputStream.write(code.toByteArray(Charsets.UTF_8))
                        }
                    } catch (e: IOException) {
                        // openOutputStream/write 仅声明 IOException；收窄后 CancellationException 不再被吞
                        AppLog.e(TAG, "HighlightCodeBlock: failed to save code to document", e)
                    }
                }
            }
        }

    Column(
        modifier =
            modifier
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            HighlightCodeActions(
                language = language,
                scope = scope,
                clipboardManager = clipboardManager,
                code = code,
                createDocumentLauncher = createDocumentLauncher,
                navController = navController,
                completeCodeBlock = completeCodeBlock,
                previewMode = previewMode,
                canInlinePreview = canInlinePreview,
                onTogglePreviewMode = {
                    previewMode = !previewMode
                },
            )
        }
        Column(
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        ) {
            when {
                canInlinePreview && previewMode -> {
                    CodeBlockPreview(
                        code = code,
                        language = normalizedLanguage,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .height(200.dp),
                    )
                }

                completeCodeBlock && normalizedLanguage == "mermaid" -> {
                    Mermaid(
                        code = code,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                else -> {
                    val textStyle = LocalTextStyle.current.merge(style)
                    val codeLines = remember(code) { code.lines() }
                    val collapsible = settings.displaySetting.codeBlockAutoCollapse && codeLines.size > COLLAPSE_LINES
                    // 折叠只决定“显示多少行”，不决定“高亮什么”：
                    // 定稿块的高亮输入固定为完整代码，折叠/展开切换因此不会被当成新的缓存键，
                    // 也不会额外缓存一条“前 N 行”的近似结果。
                    val collapsed = collapsible && !isExpanded
                    val displayLines =
                        remember(codeLines, collapsed) {
                            if (collapsed) codeLines.take(COLLAPSE_LINES) else codeLines
                        }
                    val visibleCode = remember(displayLines) { displayLines.joinToString("\n") }
                    val cacheWrite = HighlightStreamingPolicy.writesCache(blockClosed = completeCodeBlock)
                    val highlightCode = HighlightStreamingPolicy.cacheSource(
                        blockClosed = completeCodeBlock,
                        fullCode = code,
                        visibleCode = visibleCode,
                    )

                    // 如果显示行号且自动换行，需要逐行渲染以保持对齐
                    when {
                        showLineNumbers && autoWrap -> {
                            // 多行代码块是多个 Text：内容或行数一变，选择区间就指向旧偏移，
                            // 绘制阶段 getPathForRange 会越界（与聊天正文选择同因）。
                            key(highlightCode, displayLines.size) {
                                CodeBlockWithLineNumbersWrapped(
                                    highlightCode = highlightCode,
                                    visibleLineCount = displayLines.size,
                                    language = language,
                                    textStyle = textStyle,
                                    colorPalette = colorPalette,
                                    cacheWrite = cacheWrite,
                                )
                            }
                        }

                        else -> {
                            CodeBlockDefault(
                                highlightCode = highlightCode,
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                autoWrap = autoWrap,
                                showLineNumbers = showLineNumbers,
                                scrollState = scrollState,
                                cacheWrite = cacheWrite,
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    // 代码折叠按钮
                    if (settings.displaySetting.codeBlockAutoCollapse && codeLines.size > COLLAPSE_LINES) {
                        Box(
                            modifier =
                                Modifier
                                    .semantics { role = Role.Button }
                                    .onClick {
                                        isExpanded = !isExpanded
                                    }.fillMaxWidth(),
                        ) {
                            Row(
                                modifier =
                                    Modifier
                                        .align(Alignment.Center)
                                        .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = if (isExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(textStyle.fontSize.toDp()),
                                )
                                Text(
                                    text =
                                        if (isExpanded) {
                                            stringResource(id = R.string.code_block_collapse)
                                        } else {
                                            stringResource(id = R.string.code_block_expand)
                                        },
                                    fontSize = textStyle.fontSize,
                                    lineHeight = textStyle.lineHeight,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 行号 + 自动换行：逐行渲染以保持行号对齐。
 *
 * 整段高亮后按行拆分再裁到 [visibleLineCount]：逐行独立高亮会丢失跨行语法（块注释、
 * 模板字符串）的延续，第二行起就没有注释色；拆行函数与 code.lines() 同语义，行号列不会错位。
 */
@Composable
private fun CodeBlockWithLineNumbersWrapped(
    highlightCode: String,
    visibleLineCount: Int,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    cacheWrite: Boolean,
) {
    val highlighted =
        rememberHighlightedCode(
            code = highlightCode,
            language = language,
            colors = colorPalette,
            cacheWrite = cacheWrite,
        )
    val highlightedLines = remember(highlighted, visibleLineCount) {
        highlighted.splitByLines().take(visibleLineCount)
    }
    val lineNumberWidth =
        remember(highlightedLines.size) {
            highlightedLines.size.toString().length
        }
    SelectionContainer {
        Column {
            highlightedLines.forEachIndexed { index, line ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    DisableSelection {
                        Text(
                            text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                            fontSize = textStyle.fontSize,
                            lineHeight = textStyle.lineHeight,
                            fontFamily = JetbrainsMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            softWrap = false,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    }
                    Text(
                        text = line,
                        style =
                            LocalTextStyle.current.copy(
                                fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0",
                            ),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockDefault(
    highlightCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    autoWrap: Boolean,
    showLineNumbers: Boolean,
    scrollState: ScrollState,
    cacheWrite: Boolean,
) {
    val highlighted =
        rememberHighlightedCode(
            code = highlightCode,
            language = language,
            colors = colorPalette,
            cacheWrite = cacheWrite,
        )
    // 折叠态从完整高亮结果切出前 N 行（样式随行走），不额外按“前 N 行文本”再请求一次
    val shownText = remember(highlighted, displayLines.size) { highlighted.takeLines(displayLines.size) }
    Row(
        modifier =
            Modifier.then(
                if (autoWrap) {
                    Modifier
                } else {
                    Modifier.horizontalScroll(scrollState)
                },
            ),
    ) {
        // 行号列
        if (showLineNumbers) {
            val lineNumberWidth =
                remember(displayLines.size) {
                    displayLines.size.toString().length
                }
            Column(
                modifier = Modifier.padding(end = 8.dp),
            ) {
                displayLines.forEachIndexed { index, _ ->
                    Text(
                        text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        softWrap = false,
                    )
                }
            }
        }

        // 代码列
        SelectionContainer {
            Text(
                modifier = Modifier.animateContentSize(),
                text = shownText,
                style =
                    LocalTextStyle.current.copy(
                        fontFeatureSettings = "'calt' 0, 'liga' 0, 'clig' 0",
                    ),
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                fontFamily = JetbrainsMono,
                overflow = TextOverflow.Visible,
                softWrap = autoWrap,
            )
        }
    }
}

@Composable
private fun HighlightCodeActions(
    language: String,
    scope: CoroutineScope,
    clipboardManager: Clipboard,
    code: String,
    createDocumentLauncher: ManagedActivityResultLauncher<String, Uri?>?,
    navController: Navigator,
    completeCodeBlock: Boolean = true,
    previewMode: Boolean = false,
    canInlinePreview: Boolean = false,
    onTogglePreviewMode: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    // 预览页的高亮配色与正文块同源：同一个 palette（rememberCodeColorPalette）+ 同一个分词器实例
    val colorPalette = rememberCodeColorPalette()
    val highlighter = LocalCodeHighlighter.current
    val sourceLabel = stringResource(id = R.string.workspace_file_editor_source)
    val colorScheme = MaterialTheme.colorScheme
    val previewTheme =
        remember(colorScheme, colorPalette) {
            CodePreviewTheme(
                background = colorScheme.surfaceContainer,
                foreground = colorPalette.fallback,
                outline = colorScheme.outlineVariant,
            )
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = language,
            fontSize = 12.sp,
            lineHeight = 12.sp,
            fontFamily = JetbrainsMono,
            color =
                MaterialTheme.colorScheme.onSurfaceVariant
                    .copy(alpha = 0.5f),
        )
        Spacer(Modifier.weight(1f))
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val iconSize = 16.dp
            val iconTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)

            Icon(
                imageVector = HugeIcons.Download04,
                contentDescription = stringResource(id = R.string.chat_page_save),
                tint = iconTint,
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            val extension =
                                when (language.lowercase()) {
                                    "kotlin" -> "kt"
                                    "java" -> "java"
                                    "python" -> "py"
                                    "javascript" -> "js"
                                    "typescript" -> "ts"
                                    "cpp", "c++" -> "cpp"
                                    "c" -> "c"
                                    "html" -> "html"
                                    "css" -> "css"
                                    "xml" -> "xml"
                                    "json" -> "json"
                                    "yaml", "yml" -> "yml"
                                    "markdown", "md" -> "md"
                                    "sql" -> "sql"
                                    "sh", "bash" -> "sh"
                                    "svg" -> "svg"
                                    else -> "txt"
                                }
                            createDocumentLauncher?.launch(
                                "code_${
                                    Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
                                }.$extension",
                            )
                        }.padding(4.dp)
                        .size(iconSize),
            )

            Icon(
                imageVector = HugeIcons.Copy01,
                contentDescription = stringResource(id = R.string.code_block_copy),
                tint = iconTint,
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .onClick {
                            scope.launch {
                                clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("code", code)))
                            }
                        }.padding(4.dp)
                        .size(iconSize),
            )

            val normalizedLanguage = language.lowercase()
            if (canInlinePreview) {
                Icon(
                    imageVector = if (previewMode) HugeIcons.Code else HugeIcons.View,
                    contentDescription = if (previewMode) stringResource(R.string.accessibility_code_view) else stringResource(id = R.string.code_block_preview),
                    tint = iconTint,
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .onClick {
                                onTogglePreviewMode()
                            }.padding(4.dp)
                            .size(iconSize),
                )
            }

            if (completeCodeBlock && normalizedLanguage in PREVIEWABLE_LANGUAGES) {
                Icon(
                    imageVector = HugeIcons.Eye,
                    contentDescription = stringResource(id = R.string.code_block_preview),
                    tint = iconTint,
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .onClick {
                                val content =
                                    buildCodePreviewHtml(
                                        code = code,
                                        language = normalizedLanguage,
                                        highlighter = highlighter,
                                        palette = colorPalette,
                                        theme = previewTheme,
                                        sourceLabel = sourceLabel,
                                    )
                                scope.launch {
                                    val contentId = WebViewContentCache.storeAsync(context.cacheDir, content)
                                    if (contentId == null) {
                                        toaster.show(
                                            resources.getString(R.string.webview_preview_failed),
                                            type = ToastType.Error,
                                        )
                                    } else {
                                        navController.navigate(Screen.WebView(contentId = contentId))
                                    }
                                }
                            }.padding(4.dp)
                            .size(iconSize),
                )
            }
        }
    }
}

@Composable
private fun CodeBlockPreview(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
) {
    val state =
        rememberWebViewState(
            data = buildCodeRenderHtml(code = code, language = language),
            baseUrl = "https://rikkahub.local",
            mimeType = "text/html",
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            },
        )

    WebView(
        state = state,
        modifier = modifier.clip(RoundedCornerShape(4.dp)),
    )
}

// 输入框逐键在主线程全量高亮，超限降级纯文本避免大段脚本编辑卡顿。
// 阈值与 :highlight 的缓存上限（20,000 字）对齐：超过后高亮结果本就不进缓存，
// 逐键同步分词与 span 排版的开销随长度线性增长，纯文本不影响编辑与提交。
internal const val MAX_INPUT_HIGHLIGHT_LENGTH = 20_000

internal fun shouldHighlightInput(length: Int): Boolean = length in 1..MAX_INPUT_HIGHLIGHT_LENGTH

class HighlightCodeVisualTransformation(
    val language: String,
    val highlighter: CodeHighlighter,
    val darkMode: Boolean,
) : VisualTransformation {
    @Suppress("TooGenericExceptionCaught") // The highlighter is an extension boundary; malformed grammars must fall back to plain text rather than break rendering.
    override fun filter(text: AnnotatedString): TransformedText {
        val annotatedString =
            try {
                val colorPalette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
                if (!shouldHighlightInput(text.text.length)) {
                    AnnotatedString(text.text)
                } else {
                    // 缓存由 :highlight 的 CodeHighlighter 单点负责（容量 = highlightCacheCapacity，
                    // 跟随渲染档位，见 RememberRenderProfile.kt）；app 侧不再另建一套 LRU
                    highlighter.highlightAnnotated(text.text, language, colorPalette)
                }
            } catch (e: RuntimeException) {
                AppLog.e(TAG, "HighlightCodeVisualTransformation: failed to highlight code", e)
                AnnotatedString(text.text)
            }

        return TransformedText(
            text = annotatedString,
            offsetMapping = OffsetMapping.Identity,
        )
    }
}
