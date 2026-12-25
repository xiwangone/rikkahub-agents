package me.rerere.rikkahub.ui.pages.setting

import android.graphics.Paint
import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.TerminalFontEntry
import me.rerere.rikkahub.data.datastore.RenderPerformance
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupValue
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import java.io.File
import kotlin.math.roundToInt
import androidx.compose.material3.TopAppBar
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.theme.UiSpacing

private const val TAG = "SettingPreferencesUIPage"

@Composable
fun SettingPreferencesUIPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val chatFontFamily = rememberChatFontFamily(displaySetting)

    fun updateDisplaySetting(transform: (DisplaySetting) -> DisplaySetting) {
        displaySetting = transform(displaySetting)
        vm.updateSettings { current ->
            current.copy(displaySetting = transform(current.displaySetting))
        }
    }

    val importSuccessMsg = stringResource(R.string.setting_display_page_custom_font_import_success)
    val importFailedMsg = stringResource(R.string.setting_display_page_custom_font_import_failed)
    val fontPickerLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            uri ?: return@rememberSafeLauncherForActivityResult
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        importCustomChatFontInternal(context, uri)
                    }
                }.onSuccess { importedFont ->
                    updateDisplaySetting { s -> s.copy(
                            chatFontFamily = ChatFontFamily.CUSTOM,
                            chatCustomFontPath = importedFont.relativePath,
                            chatCustomFontName = importedFont.displayName,
                        )
                    }
                    toaster.show(importSuccessMsg, type = ToastType.Success)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    toaster.show(importFailedMsg.format(error.message.orEmpty()), type = ToastType.Error)
                }
            }
        }

    val terminalFontSuccessMsg = stringResource(R.string.setting_terminal_font_import_success)
    val terminalFontFailedMsg = stringResource(R.string.setting_terminal_font_import_failed)
    val terminalFontNotMonoMsg = stringResource(R.string.setting_terminal_font_not_mono)
    val terminalFontNoCjkMsg = stringResource(R.string.setting_terminal_font_no_cjk)
    val terminalFontLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            uri ?: return@rememberSafeLauncherForActivityResult
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { importTerminalFontInternal(context, uri) }
                }.onSuccess { imported ->
                    val id = imported.relativePath.substringAfterLast('/')
                    updateDisplaySetting { s ->
                        s.copy(
                            terminalFonts =
                                s.terminalFonts + TerminalFontEntry(id, imported.displayName, imported.relativePath),
                            activeTerminalFontId = id,
                        )
                    }
                    toaster.show(terminalFontSuccessMsg, type = ToastType.Success)
                    if (!imported.monospace) toaster.show(terminalFontNotMonoMsg, type = ToastType.Error)
                    if (!imported.hasCjk) toaster.show(terminalFontNoCjkMsg, type = ToastType.Error)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    toaster.show(terminalFontFailedMsg.format(error.message.orEmpty()), type = ToastType.Error)
                }
            }
        }

    fun deleteTerminalFont(entry: TerminalFontEntry) {
        val fontFile = File(context.filesDir, entry.relativePath)
        if (fontFile.exists() && !runCatching { fontFile.delete() }.getOrDefault(false)) {
            AppLog.w(TAG, "deleteTerminalFont: could not delete ${entry.relativePath}")
        }
        updateDisplaySetting { s ->
            s.copy(
                terminalFonts = s.terminalFonts.filterNot { it.id == entry.id },
                activeTerminalFontId = if (s.activeTerminalFontId == entry.id) "" else s.activeTerminalFontId,
            )
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_ui))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            item {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_page_message_display_settings)) },
                ) {
                    switchItem(
                        checked = displaySetting.showUserAvatar,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showUserAvatar = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_user_avatar_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_user_avatar_title)) },
                    )
                    switchItem(
                        checked = displaySetting.showAssistantBubble,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showAssistantBubble = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_assistant_bubble_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_assistant_bubble_title)) },
                    )
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_bubble_opacity_title)) },
                        trailingContent = { CardGroupValue("${(displaySetting.bubbleOpacity * 100).roundToInt()}%") },
                    ) {
                        Slider(
                            value = displaySetting.bubbleOpacity,
                            onValueChange = {
                                displaySetting = displaySetting.copy(bubbleOpacity = it)
                            },
                            onValueChangeFinished = {
                                val target = displaySetting.bubbleOpacity
                                vm.updateSettings { current ->
                                    current.copy(displaySetting = current.displaySetting.copy(bubbleOpacity = target))
                                }
                            },
                            valueRange = 0.1f..1.0f,
                            steps = 8,
                            // 拇指在端点时不贴卡片边缘
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        )
                    }
                }
            }

            item {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_title)) },
                ) {
                    switchItem(
                        checked = displaySetting.showModelIcon,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showModelIcon = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_title)) },
                    )
                    switchItem(
                        checked = displaySetting.showModelName,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showModelName = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_model_name_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_model_name_title)) },
                    )
                    switchItem(
                        checked = displaySetting.showDateTimeInMessage,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showDateTimeInMessage = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_datetime_in_message_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_datetime_in_message_title)) },
                    )
                    switchItem(
                        checked = displaySetting.showTokenUsage,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showTokenUsage = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_token_usage_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_token_usage_title)) },
                    )
                }
            }

            item {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_display_page_show_thinking_content_title)) },
                ) {
                    switchItem(
                        checked = displaySetting.showThinkingContent,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showThinkingContent = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_thinking_content_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_thinking_content_title)) },
                    )
                    switchItem(
                        checked = displaySetting.autoCloseThinking,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(autoCloseThinking = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_auto_collapse_thinking_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_auto_collapse_thinking_title)) },
                    )
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chain_of_thought_style_title)) },
                    ) {
                        ConnectedChoiceButtons(
                            options = ChainOfThoughtStyle.entries,
                            selected = displaySetting.chainOfThoughtStyle,
                            onSelect = { style -> updateDisplaySetting { s -> s.copy(chainOfThoughtStyle = style) } },
                        ) { style, selected ->
                            ConnectedChoiceLabel(
                                selected = selected,
                                text = stringResource(
                                    when (style) {
                                        ChainOfThoughtStyle.CARD -> R.string.setting_display_page_chain_of_thought_style_card
                                        ChainOfThoughtStyle.TEXT -> R.string.setting_display_page_chain_of_thought_style_text
                                    },
                                ),
                            )
                        }
                    }
                    switchItem(
                        checked = displaySetting.enableLatexRendering,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(enableLatexRendering = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_enable_latex_rendering_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_enable_latex_rendering_title)) },
                    )
                    switchItem(
                        checked = displaySetting.enableQuoteHighlight,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(enableQuoteHighlight = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_quote_highlight_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_quote_highlight_title)) },
                    )
                }
            }

            item {
                CardGroup {
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_font_family_title)) },
                    ) {
                        ConnectedChoiceButtons(
                            options = ChatFontFamily.entries,
                            selected = displaySetting.chatFontFamily,
                            onSelect = { family ->
                                if (family == ChatFontFamily.CUSTOM && displaySetting.chatCustomFontPath.isBlank()) {
                                    fontPickerLauncher.launch(CustomFontMimeTypesUI)
                                } else {
                                    updateDisplaySetting { s -> s.copy(chatFontFamily = family) }
                                }
                            },
                            minHeight = 60.dp,
                        ) { family, _ ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "Aa",
                                    fontFamily = family.toFontFamilyUI(chatFontFamily),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = family.labelUI(),
                                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 11.sp),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                    item(
                        onClick = { fontPickerLauncher.launch(CustomFontMimeTypesUI) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_custom_font_title)) },
                        supportingContent = {
                            Text(
                                if (displaySetting.chatCustomFontName.isNotBlank()) {
                                    displaySetting.chatCustomFontName
                                } else {
                                    stringResource(R.string.setting_display_page_custom_font_not_imported)
                                },
                            )
                        },
                        trailingContent = {
                            Row {
                                IconButton(
                                    onClick = { fontPickerLauncher.launch(CustomFontMimeTypesUI) },
                                ) {
                                    Icon(
                                        HugeIcons.FileImport,
                                        contentDescription =
                                            stringResource(
                                                R.string.setting_display_page_custom_font_import,
                                            ),
                                    )
                                }
                                if (displaySetting.chatCustomFontPath.isNotBlank()) {
                                    IconButton(
                                        onClick = {
                                            deleteCustomChatFontInternal(context, displaySetting.chatCustomFontPath)
                                            updateDisplaySetting { s -> s.copy(
                                                    chatFontFamily = ChatFontFamily.DEFAULT,
                                                    chatCustomFontPath = "",
                                                    chatCustomFontName = "",
                                                )
                                            }
                                        },
                                    ) {
                                        Icon(
                                            HugeIcons.Delete02,
                                            contentDescription =
                                                stringResource(
                                                    R.string.setting_display_page_custom_font_remove,
                                                ),
                                        )
                                    }
                                }
                            }
                        },
                    )
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_font_size_title)) },
                        trailingContent = { CardGroupValue("${(displaySetting.fontSizeRatio * 100).toInt()}%") },
                    ) {
                        Slider(
                            value = displaySetting.fontSizeRatio,
                            onValueChange = {
                                displaySetting = displaySetting.copy(fontSizeRatio = it)
                            },
                            onValueChangeFinished = {
                                val target = displaySetting.fontSizeRatio
                                vm.updateSettings { current ->
                                    current.copy(displaySetting = current.displaySetting.copy(fontSizeRatio = target))
                                }
                            },
                            valueRange = 0.5f..2f,
                            steps = 11,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            MarkdownBlock(
                                content = stringResource(R.string.setting_display_page_font_size_preview),
                                modifier = Modifier.padding(12.dp),
                                style =
                                    LocalTextStyle.current.copy(
                                        fontSize = LocalTextStyle.current.fontSize * displaySetting.fontSizeRatio,
                                        lineHeight = LocalTextStyle.current.lineHeight * displaySetting.fontSizeRatio,
                                        fontFamily = chatFontFamily,
                                    ),
                            )
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_terminal_font_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_terminal_font_desc)) },
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.micro)) {
                            TerminalFontChoice(
                                title = stringResource(R.string.setting_terminal_font_builtin),
                                selected = displaySetting.activeTerminalFontId.isBlank(),
                                onClick = { updateDisplaySetting { it.copy(activeTerminalFontId = "") } },
                            )
                            displaySetting.terminalFonts.forEach { font ->
                                TerminalFontChoice(
                                    title = font.displayName,
                                    selected = displaySetting.activeTerminalFontId == font.id,
                                    onClick = {
                                        updateDisplaySetting { it.copy(activeTerminalFontId = font.id) }
                                    },
                                    onDelete = { deleteTerminalFont(font) },
                                )
                            }
                            OutlinedButton(
                                onClick = { terminalFontLauncher.launch(CustomFontMimeTypesUI) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.setting_terminal_font_import))
                            }
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_terminal_text_size_title)) },
                        trailingContent = { CardGroupValue("${displaySetting.terminalTextSize} sp") },
                    ) {
                        Slider(
                            value = displaySetting.terminalTextSize.toFloat(),
                            onValueChange = {
                                displaySetting = displaySetting.copy(terminalTextSize = it.toInt())
                            },
                            onValueChangeFinished = {
                                val target = displaySetting.terminalTextSize
                                vm.updateSettings { current ->
                                    current.copy(displaySetting = current.displaySetting.copy(terminalTextSize = target))
                                }
                            },
                            valueRange = 10f..24f,
                            steps = 13,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_page_render_performance_settings)) },
                ) {
                    formItem(
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_render_performance_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_render_performance_desc))
                        },
                    ) {
                        ConnectedChoiceButtons(
                            options = RenderPerformance.entries,
                            selected = displaySetting.renderPerformance,
                            onSelect = { value ->
                                updateDisplaySetting { s -> s.copy(renderPerformance = value) }
                            },
                        ) { value, selected ->
                            ConnectedChoiceLabel(
                                text = value.labelUI(),
                                selected = selected,
                            )
                        }
                    }
                }
            }

            item {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_page_code_display_settings)) },
                ) {
                    switchItem(
                        checked = displaySetting.codeBlockAutoWrap,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(codeBlockAutoWrap = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_wrap_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_wrap_title)) },
                    )
                    switchItem(
                        checked = displaySetting.codeBlockAutoCollapse,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(codeBlockAutoCollapse = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_collapse_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_collapse_title)) },
                    )
                    switchItem(
                        checked = displaySetting.showLineNumbers,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showLineNumbers = it) } },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_line_numbers_desc)) },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_line_numbers_title)) },
                    )
                }
            }
        }
    }
}

private val CustomFontMimeTypesUI =
    arrayOf(
        "font/*",
        "application/x-font-ttf",
        "application/x-font-otf",
        "application/vnd.ms-opentype",
        "application/octet-stream",
        "*/*",
    )

private val CustomFontExtensionsUI = setOf("ttf", "otf", "ttc")

private data class ImportedChatFontUI(
    val relativePath: String,
    val displayName: String,
)

@Composable
private fun ChatFontFamily.labelUI(): String =
    when (this) {
        ChatFontFamily.DEFAULT -> stringResource(R.string.setting_display_page_chat_font_family_default)
        ChatFontFamily.SERIF -> stringResource(R.string.setting_display_page_chat_font_family_serif)
        ChatFontFamily.MONOSPACE -> stringResource(R.string.setting_display_page_chat_font_family_monospace)
        ChatFontFamily.CUSTOM -> stringResource(R.string.setting_display_page_chat_font_family_custom)
    }

private fun ChatFontFamily.toFontFamilyUI(customFontFamily: FontFamily): FontFamily =
    when (this) {
        ChatFontFamily.DEFAULT -> FontFamily.Default
        ChatFontFamily.SERIF -> FontFamily.Serif
        ChatFontFamily.MONOSPACE -> FontFamily.Monospace
        ChatFontFamily.CUSTOM -> customFontFamily
    }

@Composable
private fun RenderPerformance.labelUI(): String =
    stringResource(
        when (this) {
            RenderPerformance.AUTO -> R.string.setting_display_page_render_performance_auto
            RenderPerformance.SMOOTH -> R.string.setting_display_page_render_performance_smooth
            RenderPerformance.FULL -> R.string.setting_display_page_render_performance_full
        },
    )

private fun importCustomChatFontInternal(
    context: Context,
    uri: Uri,
): ImportedChatFontUI {
    val displayName = FileUtils.getFileNameFromUri(context, uri)?.takeIf { it.isNotBlank() } ?: "custom_font"
    val extension =
        displayName
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it in CustomFontExtensionsUI }
            ?: "ttf"
    val fontDir = File(context.filesDir, FileFolders.FONTS).apply { mkdirs() }
    val targetFile = File(fontDir, "chat_font.${System.currentTimeMillis()}.$extension")
    val tempFile = File(fontDir, "chat_font_import.tmp-${java.util.UUID.randomUUID()}")

    try {
        tempFile.delete()
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Unable to open selected font")

        runCatching {
            Typeface.createFromFile(tempFile)
        }.onFailure { error ->
            throw IllegalArgumentException(error.message ?: "Invalid font file", error)
        }

        replaceCustomChatFontInternal(fontDir, tempFile, targetFile)
    } catch (error: Throwable) {
        tempFile.delete()
        throw error
    }

    val relativePath =
        FileUtils.getRelativePathInFilesDir(context.filesDir, targetFile)
            ?: "${FileFolders.FONTS}/${targetFile.name}"
    return ImportedChatFontUI(relativePath = relativePath, displayName = displayName)
}

private fun replaceCustomChatFontInternal(
    fontDir: File,
    tempFile: File,
    targetFile: File,
) {
    val existingFiles =
        fontDir
            .listFiles { file ->
                file.isFile && file.name.startsWith("chat_font.") && file != tempFile
            }?.toList()
            .orEmpty()
    val backups =
        existingFiles.map { file ->
            file to File(fontDir, "previous_${file.name}").also { it.delete() }
        }

    try {
        backups.forEach { (file, backup) ->
            check(file.renameTo(backup)) { "Unable to prepare existing font for replacement" }
        }
        check(tempFile.renameTo(targetFile)) { "Unable to save selected font" }
        backups.forEach { (_, backup) ->
            if (backup.exists() && !backup.delete()) {
                AppLog.w(TAG, "replaceCustomChatFont: could not remove backup ${backup.name}")
            }
        }
    } catch (error: Throwable) {
        tempFile.delete()
        backups.forEach { (file, backup) ->
            if (!file.exists() && backup.exists() && !backup.renameTo(file)) {
                AppLog.e(TAG, "replaceCustomChatFont: could not restore ${file.name} from backup")
            }
        }
        throw error
    }
}

private fun deleteCustomChatFontInternal(
    context: Context,
    relativePath: String,
) {
    val filesDir = runCatching { context.filesDir.canonicalFile }.getOrNull() ?: return
    val fontFile = runCatching { File(filesDir, relativePath).canonicalFile }.getOrNull() ?: return
    if (fontFile.path.startsWith("${filesDir.path}${File.separator}")) {
        if (fontFile.exists() && !fontFile.delete()) {
            AppLog.w(TAG, "deleteCustomChatFont: could not delete $relativePath")
        }
    }
}

/** 终端字体导入结果：除路径外带上两个检测结论，供 UI 提示。 */
private data class TerminalFontImportUI(
    val relativePath: String,
    val displayName: String,
    val hasCjk: Boolean,
    val monospace: Boolean,
)

/**
 * 终端字体导入：复制到 filesDir/fonts，能加载才算成功；
 * 额外检测「是否含中文字形」与「是否等宽」——终端列宽依赖等宽，比例字体只是提示、不拒绝。
 */
private fun importTerminalFontInternal(
    context: Context,
    uri: Uri,
): TerminalFontImportUI {
    val displayName = FileUtils.getFileNameFromUri(context, uri)?.takeIf { it.isNotBlank() } ?: "terminal_font"
    val extension =
        displayName
            .substringAfterLast('.', "")
            .lowercase()
            .takeIf { it in CustomFontExtensionsUI }
            ?: "ttf"
    val fontDir = File(context.filesDir, FileFolders.FONTS).apply { mkdirs() }
    val targetFile = File(fontDir, "terminal_font.${System.currentTimeMillis()}.$extension")
    val tempFile = File(fontDir, "terminal_font_import.tmp-${java.util.UUID.randomUUID()}")
    val typeface =
        try {
            tempFile.delete()
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Unable to open selected font")
            runCatching { Typeface.createFromFile(tempFile) }
                .getOrElse { throw IllegalArgumentException(it.message ?: "Invalid font file", it) }
        } catch (error: Throwable) {
            tempFile.delete()
            throw error
        }
    // The chat-font import next door checks this rename; the terminal-font import
    // used to ignore it, so a failed install was recorded as a valid font path.
    check(tempFile.renameTo(targetFile)) { "Unable to save selected font" }
    val paint = Paint().apply { this.typeface = typeface; textSize = 24f }
    // 用码点探测中文字形（U+4E2D = 中），避免在源码里留中文字面量
    val hasCjk = runCatching { paint.hasGlyph("\u4E2D") }.getOrDefault(false)
    val monospace = runCatching { abs(paint.measureText("i") - paint.measureText("W")) < 0.5f }.getOrDefault(false)
    val relativePath =
        FileUtils.getRelativePathInFilesDir(context.filesDir, targetFile)
            ?: "${FileFolders.FONTS}/${targetFile.name}"
    return TerminalFontImportUI(
        relativePath = relativePath,
        displayName = displayName,
        hasCjk = hasCjk,
        monospace = monospace,
    )
}

@Composable
private fun TerminalFontChoice(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f).clickable(onClick = onClick),
        )
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = HugeIcons.Delete01,
                    contentDescription = stringResource(R.string.setting_terminal_font_delete),
                )
            }
        }
    }
}
