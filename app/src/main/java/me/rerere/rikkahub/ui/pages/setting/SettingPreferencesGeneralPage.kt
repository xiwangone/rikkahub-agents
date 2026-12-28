package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import android.os.Build
import me.rerere.rikkahub.ui.components.ui.CappedLazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Surface
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.widget.ImageView
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.Dp
import me.rerere.rikkahub.R
import kotlinx.coroutines.launch
import me.rerere.rikkahub.utils.AppIconManager
import me.rerere.rikkahub.utils.AppIconPreset
import me.rerere.rikkahub.data.datastore.ChatScrollMode
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.service.AgentOverlay
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupValue
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.IM_MODE_PREFERENCE
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.AppLocale
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.androidx.compose.koinViewModel
import androidx.compose.material3.TopAppBar

@Composable
fun SettingPreferencesGeneralPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showAppIconDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun updateDisplaySetting(transform: (DisplaySetting) -> DisplaySetting) {
        displaySetting = transform(displaySetting)
        vm.updateSettings { current ->
            current.copy(displaySetting = transform(current.displaySetting))
        }
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    if (showLanguageDialog) {
        LanguagePickerDialog(
            onDismiss = { showLanguageDialog = false },
            onPick = { tag ->
                AppLocale.apply(context, tag)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    (context as? android.app.Activity)?.recreate()
                }
                showLanguageDialog = false
            },
        )
    }

    if (showAppIconDialog) {
        AppIconPickerDialog(
            current = displaySetting.appIconPreset,
            onDismiss = { showAppIconDialog = false },
            onPick = { preset ->
                displaySetting = displaySetting.copy(appIconPreset = preset)
                showAppIconDialog = false
                scope.launch {
                    vm.updateSettingsAndWait { current ->
                        current.copy(displaySetting = current.displaySetting.copy(appIconPreset = preset))
                    }
                    AppIconManager.scheduleLauncherIcon(context, preset)
                    (context as? android.app.Activity)?.let { act ->
                        AppIconManager.syncTaskDescription(act, preset)
                    }
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_general))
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
                var createNewConversationOnStart by rememberSharedPreferenceBoolean(
                    "create_new_conversation_on_start",
                    true,
                )
                var agentOverlayEnabled by rememberSharedPreferenceBoolean(
                    AgentOverlay.PREF_ENABLED,
                    true,
                )
                var imModeEnabled by rememberSharedPreferenceBoolean(
                    IM_MODE_PREFERENCE,
                    false,
                )
                val navController = LocalNavController.current
                CardGroup {
                    item(
                        onClick = { showLanguageDialog = true },
                        headlineContent = { Text(stringResource(R.string.setting_language_title)) },
                        supportingContent = { Text(currentAppLanguageLabel()) },
                    )
                    item(
                        onClick = { showAppIconDialog = true },
                        headlineContent = { Text(stringResource(R.string.setting_app_icon_title)) },
                        supportingContent = { Text(stringResource(displaySetting.appIconPreset.labelRes)) },
                        trailingContent = {
                            AppIconPreviewBadge(preset = displaySetting.appIconPreset, size = 32.dp)
                        },
                    )
                    switchItem(
                        checked = createNewConversationOnStart,
                        onCheckedChange = { createNewConversationOnStart = it },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_create_new_conversation_on_start_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_create_new_conversation_on_start_desc))
                        },
                    )
                    switchItem(
                        checked = imModeEnabled,
                        onCheckedChange = { enabled ->
                            imModeEnabled = enabled
                            navController.applyImMode(
                                enabled = enabled,
                                fallbackChat = Screen.Chat(Uuid.random().toString()),
                            )
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_im_mode_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_im_mode_desc))
                        },
                    )
                    switchItem(
                        checked = agentOverlayEnabled,
                        onCheckedChange = { agentOverlayEnabled = it },
                        headlineContent = {
                            Text(stringResource(R.string.setting_page_agent_overlay_enabled_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_page_agent_overlay_enabled_desc))
                        },
                    )
                    switchItem(
                        checked = displaySetting.sendOnEnter,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(sendOnEnter = it) } },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_send_on_enter_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_send_on_enter_desc)) },
                    )
                }
            }

            item {
                CardGroup {
                    switchItem(
                        checked = displaySetting.showMessageJumper,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(showMessageJumper = it) } },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_show_message_jumper_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_show_message_jumper_desc))
                        },
                    )
                    if (displaySetting.showMessageJumper) {
                        switchItem(
                            checked = displaySetting.messageJumperOnLeft,
                            onCheckedChange = { updateDisplaySetting { s -> s.copy(messageJumperOnLeft = it) } },
                            headlineContent = {
                                Text(stringResource(R.string.setting_display_page_message_jumper_position_title))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.setting_display_page_message_jumper_position_desc))
                            },
                        )
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_scroll_mode_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_chat_scroll_mode_desc)) },
                    ) {
                        ConnectedChoiceButtons(
                            options = ChatScrollMode.entries,
                            selected = displaySetting.chatScrollMode,
                            onSelect = { updateDisplaySetting { s -> s.copy(chatScrollMode = it) } },
                        ) { mode, selected ->
                            ConnectedChoiceLabel(
                                text = when (mode) {
                                    ChatScrollMode.PIN_MESSAGE -> stringResource(R.string.setting_display_page_chat_scroll_mode_pin)
                                    ChatScrollMode.FOLLOW_REPLY -> stringResource(R.string.setting_display_page_chat_scroll_mode_follow)
                                },
                                selected = selected,
                            )
                        }
                    }
                }
            }

            item {
                CardGroup {
                    switchItem(
                        checked = displaySetting.useAppIconStyleLoadingIndicator,
                        onCheckedChange = {
                            updateDisplaySetting { s -> s.copy(useAppIconStyleLoadingIndicator = it) }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_use_app_icon_style_loading_indicator_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_use_app_icon_style_loading_indicator_desc))
                        },
                    )
                    switchItem(
                        checked = displaySetting.enableBlurEffect,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(enableBlurEffect = it) } },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_enable_blur_effect_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_enable_blur_effect_desc))
                        },
                    )
                    switchItem(
                        checked = displaySetting.enableMessageGenerationHapticEffect,
                        onCheckedChange = {
                            updateDisplaySetting { s -> s.copy(enableMessageGenerationHapticEffect = it) }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_enable_message_generation_haptic_effect_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_enable_message_generation_haptic_effect_desc))
                        },
                    )
                }
            }

            item {
                CardGroup {
                    switchItem(
                        checked = displaySetting.skipCropImage,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(skipCropImage = it) } },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_skip_crop_image_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_skip_crop_image_desc)) },
                    )
                    switchItem(
                        checked = displaySetting.clipboardHintEnabled,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(clipboardHintEnabled = it) } },
                        headlineContent = {
                            Text(stringResource(R.string.setting_clipboard_hint_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_clipboard_hint_desc))
                        },
                    )
                    switchItem(
                        checked = displaySetting.pasteLongTextAsFile,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(pasteLongTextAsFile = it) } },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_paste_long_text_as_file_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_paste_long_text_as_file_desc))
                        },
                    )
                    if (displaySetting.pasteLongTextAsFile) {
                        formItem(
                            headlineContent = {
                                Text(stringResource(R.string.setting_display_page_paste_long_text_threshold_title))
                            },
                            trailingContent = { CardGroupValue("${displaySetting.pasteLongTextThreshold}") },
                        ) {
                            Slider(
                                value = displaySetting.pasteLongTextThreshold.toFloat(),
                                onValueChange = {
                                    displaySetting = displaySetting.copy(pasteLongTextThreshold = it.toInt())
                                },
                                onValueChangeFinished = {
                                    val target = displaySetting.pasteLongTextThreshold
                                    vm.updateSettings { current ->
                                        current.copy(displaySetting = current.displaySetting.copy(pasteLongTextThreshold = target))
                                    }
                                },
                                valueRange = 100f..10000f,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    formItem(
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_attachment_inline_threshold_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_attachment_inline_threshold_desc))
                        },
                        trailingContent = { CardGroupValue("${displaySetting.attachmentInlineThreshold}") },
                    ) {
                        Slider(
                            value =
                                displaySetting.attachmentInlineThreshold
                                    .coerceIn(1_000, 50_000)
                                    .toFloat(),
                            onValueChange = {
                                displaySetting = displaySetting.copy(attachmentInlineThreshold = it.toInt())
                            },
                            onValueChangeFinished = {
                                val target = displaySetting.attachmentInlineThreshold
                                vm.updateSettings { current ->
                                    current.copy(displaySetting = current.displaySetting.copy(attachmentInlineThreshold = target))
                                }
                            },
                            valueRange = 1000f..50000f,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                CardGroup {
                    switchItem(
                        checked = displaySetting.enableVolumeKeyScroll,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(enableVolumeKeyScroll = it) } },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_volume_key_scroll_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_volume_key_scroll_desc))
                        },
                    )
                    if (displaySetting.enableVolumeKeyScroll) {
                        formItem(
                            headlineContent = {
                                Text(stringResource(R.string.setting_display_page_volume_key_scroll_ratio))
                            },
                            trailingContent = {
                                CardGroupValue("${(displaySetting.volumeKeyScrollRatio * 100).toInt()}%")
                            },
                        ) {
                            Slider(
                                value = displaySetting.volumeKeyScrollRatio,
                                onValueChange = {
                                    displaySetting = displaySetting.copy(volumeKeyScrollRatio = it)
                                },
                                onValueChangeFinished = {
                                    val target = displaySetting.volumeKeyScrollRatio
                                    vm.updateSettings { current ->
                                        current.copy(displaySetting = current.displaySetting.copy(volumeKeyScrollRatio = target))
                                    }
                                },
                                valueRange = 0.25f..1.0f,
                                steps = 2,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            item {
                CardGroup(
                    title = { Text(stringResource(R.string.setting_page_tts_settings)) },
                ) {
                    switchItem(
                        checked = displaySetting.ttsOnlyReadQuoted,
                        onCheckedChange = { updateDisplaySetting { s -> s.copy(ttsOnlyReadQuoted = it) } },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_tts_only_read_quoted_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_tts_only_read_quoted_desc))
                        },
                    )
                    switchItem(
                        checked = displaySetting.ttsOnlyReadOutsideBrackets,
                        onCheckedChange = {
                            updateDisplaySetting { s -> s.copy(ttsOnlyReadOutsideBrackets = it) }
                        },
                        headlineContent = {
                            Text(stringResource(R.string.setting_display_page_tts_read_outside_brackets_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_display_page_tts_read_outside_brackets_desc))
                        },
                    )
                    switchItem(
                        checked = displaySetting.autoPlayTTSAfterGeneration,
                        onCheckedChange = {
                            updateDisplaySetting { s -> s.copy(autoPlayTTSAfterGeneration = it) }
                        },
                        headlineContent = { Text(stringResource(R.string.setting_display_page_auto_play_tts_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_auto_play_tts_desc)) },
                    )
                }
            }
        }
    }
}

internal fun parsePasteLongTextThreshold(text: String): Int? {
    val value = text.toIntOrNull() ?: return null
    return value.takeIf { it in 100..10000 }
}

@Composable
private fun appLanguageOptions(): List<Pair<String, String>> =
    listOf(
        "en-US" to "English",
        "zh" to stringResource(R.string.setting_language_zh_cn),
        "zh-Hant" to stringResource(R.string.setting_language_zh_hant),
        "ja" to stringResource(R.string.setting_language_ja),
        "ko-KR" to "한국어",
        "ru" to "Русский",
        "ar" to "العربية",
    )

@Composable
private fun currentAppLanguageLabel(): String {
    val tag = AppLocale.currentTag(LocalContext.current)
    if (tag.isBlank()) return stringResource(R.string.setting_language_system)
    return appLanguageOptions().firstOrNull { it.first.equals(tag, ignoreCase = true) }?.second ?: tag
}

@Composable
private fun LanguagePickerDialog(
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val current = AppLocale.currentTag(LocalContext.current)
    val options = listOf("" to "") + appLanguageOptions()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_language_title)) },
        text = {
            CappedLazyColumn {
                items(options.size) { index ->
                    val (tag, label) = options[index]
                    val shown = if (tag.isEmpty()) stringResource(R.string.setting_language_system) else label
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable { onPick(tag) }
                                .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = if (tag.isEmpty()) current.isBlank() else current.equals(tag, true),
                            onClick = { onPick(tag) },
                        )
                        Text(shown, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun AppIconPreviewBadge(
    preset: AppIconPreset,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier.size(size).clip(CircleShape),
        factory = { ctx ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
        },
        update = { view ->
            view.setImageResource(preset.artwork.mipmapRes)
        },
    )
}

@Composable
private fun AppIconPickerDialog(
    current: AppIconPreset,
    onDismiss: () -> Unit,
    onPick: (AppIconPreset) -> Unit,
) {
    val rows = remember { AppIconPreset.entries.chunked(3) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        title = { Text(stringResource(R.string.setting_app_icon_title)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(UiSpacing.inline)) {
                // 切换延到切后台才执行，桌面/侧边栏又是按组件自己缓存的；
                // 在网格上方说明一句，省得用户以为是“没生效”
                Text(
                    text = stringResource(R.string.setting_app_icon_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                    rows.forEach { rowPresets ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                        ) {
                            rowPresets.forEach { preset ->
                                val selected = preset == current
                                Surface(
                                    onClick = { onPick(preset) },
                                    shape = RoundedCornerShape(14.dp),
                                    color =
                                        if (selected) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerLow
                                        },
                                    border =
                                        BorderStroke(
                                            width = if (selected) 2.dp else 1.dp,
                                            color =
                                                if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                                                },
                                        ),
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .testTag("app_icon_option_${preset.id}"),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                                    ) {
                                        AppIconPreviewBadge(
                                            preset = preset,
                                            size = 52.dp,
                                        )
                                        val rawLabel = stringResource(preset.labelRes)
                                        val tileLabel =
                                            rawLabel
                                                // 标签可能带「Default」后缀，磁贴空间小，去掉它
                                                .substringBeforeLast('（')
                                                .removeSuffix(" (Default)")
                                                .trim()
                                        Text(
                                            text = tileLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color =
                                                if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                            repeat(3 - rowPresets.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
