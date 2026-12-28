package me.rerere.rikkahub.ui.components.ui

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import android.net.Uri
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.ui.components.ai.useCropLauncher
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.rememberAvatarShape
import org.koin.compose.koinInject
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "UIAvatar"

private object AvatarTokens {
    val size = 32.dp
    val autoSizeStep = 1.sp
    val glyphLineHeight = 0.8.em
    val emojiMinimumFontSize = 15.sp
    val emojiMaximumFontSize = 30.sp
    val emojiContentInset = 5.dp
    val editBadgeSize = 14.dp
    val editIconSize = 10.dp
    val editIconInset = 1.dp
    val editElevation = 4.dp
    val optionSpacing = 8.dp
    val sheetContentInset = 16.dp
}

@Composable
fun TextAvatar(
    text: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    color: Color = MaterialTheme.colorScheme.secondaryContainer,
) {
    Box(
        modifier =
            modifier
                .then(Modifier.size(AvatarTokens.size))
                .clip(shape = rememberAvatarShape(loading))
                .background(color),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text.take(1).uppercase(),
            color = LocalContentColor.current,
            // 宽度给满：不留约束时 autoSize 按“内容自身宽度”量，字号会被压到偏小
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            autoSize =
                TextAutoSize.StepBased(
                    minFontSize = MaterialTheme.typography.labelSmall.fontSize,
                    maxFontSize = MaterialTheme.typography.headlineLarge.fontSize,
                    stepSize = AvatarTokens.autoSizeStep,
                ),
            lineHeight = AvatarTokens.glyphLineHeight,
        )
    }
}

@Composable
fun UIAvatar(
    name: String,
    value: Avatar,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    shape: Shape = CircleShape,
    defaultIcon: ImageVector? = null,
    onUpdate: ((Avatar) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val filesManager: FilesManager = koinInject()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    // 在 Composable 作用域解析（saveAvatarImage 的 coroutine 内不能调 stringResource）
    val avatarSaveFailedText = stringResource(R.string.avatar_save_failed)
    var showPickOption by remember { mutableStateOf(false) }
    var showEmojiPicker by remember { mutableStateOf(false) }
    var showUrlInput by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var preCropTempFile by remember { mutableStateOf<File?>(null) }

    val scope = rememberCoroutineScope()

    fun saveAvatarImage(uri: Uri) {
        scope.launch {
            val localUri =
                try {
                    filesManager.saveAvatarImage(uri)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    // 失败不再静默（17168ab 曾用 getOrNull() 吞异常 → 头像静默换不了且无提示）。
                    // 报错 + 完整堆栈日志，便于定位真正断点；同时 UI 提示用户。
                    AppLog.e(TAG, "saveAvatarImage failed for $uri", t)
                    Logging.log(TAG, "saveAvatarImage failed: ${t.message} | ${t.stackTraceToString()}")
                    toaster.show(avatarSaveFailedText)
                    null
                }
            localUri?.let { onUpdate?.invoke(Avatar.Image(it.toString())) }
        }
    }

    val (_, launchImageCrop) =
        useCropLauncher(
            onCroppedImageReady = { croppedUri ->
                saveAvatarImage(croppedUri)
            },
            onCleanup = {
                preCropTempFile?.delete()
                preCropTempFile = null
            },
            aspectRatio = 1f to 1f,
            freeStyleCropEnabled = false,
        )

    val imagePickerLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.GetContent(),
        ) { uri: Uri? ->
            uri?.let { selectedUri ->
                scope.launch {
                    val tempFile = File(context.appTempFolder, "avatar_pick_${System.currentTimeMillis()}.jpg")
                    runCatching {
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(selectedUri)?.use { input ->
                                tempFile.outputStream().use { output -> input.copyTo(output) }
                            } ?: error("Failed to open input stream for $selectedUri")
                        }
                        preCropTempFile?.delete()
                        preCropTempFile = tempFile
                        launchImageCrop(tempFile.toUri())
                    }.onFailure {
                        withContext(Dispatchers.IO) { tempFile.delete() }
                        launchImageCrop(selectedUri)
                    }
                }
            }
        }

    Box(modifier = modifier.then(Modifier.size(AvatarTokens.size))) {
        Surface(
            shape = rememberAvatarShape(loading = loading, restingShape = shape),
            modifier = Modifier.fillMaxSize(),
            onClick = {
                onClick?.invoke()
                if (onUpdate != null) showPickOption = true
            },
            tonalElevation = AvatarTokens.editElevation,
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
            ) {
                when (value) {
                    is Avatar.Image -> {
                        AsyncImage(
                            model = value.url,
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    }

                    is Avatar.Emoji -> {
                        Text(
                            text = value.content,
                            autoSize =
                                TextAutoSize.StepBased(
                                    minFontSize = AvatarTokens.emojiMinimumFontSize,
                                    maxFontSize = AvatarTokens.emojiMaximumFontSize,
                                ),
                            lineHeight = AvatarTokens.glyphLineHeight,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(AvatarTokens.emojiContentInset),
                        )
                    }

                    is Avatar.Dummy -> {
                        ProceduralAvatar(
                            name = name,
                            defaultIcon = defaultIcon,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        // Show edit icon when editable
        if (onUpdate != null) {
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(AvatarTokens.editBadgeSize)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = HugeIcons.Edit03,
                    contentDescription = stringResource(R.string.accessibility_edit_avatar),
                    modifier =
                        Modifier
                            .size(AvatarTokens.editIconSize)
                            .padding(AvatarTokens.editIconInset),
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }
    }

    if (showPickOption) {
        AlertDialog(
            onDismissRequest = {
                showPickOption = false
            },
            title = {
                Text(text = stringResource(id = R.string.avatar_change_avatar))
            },
            text = {
                ScrollableDialogContent(
                    verticalArrangement = Arrangement.spacedBy(AvatarTokens.optionSpacing),
                ) {
                    Button(
                        onClick = {
                            showPickOption = false
                            imagePickerLauncher.launch("image/*")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(id = R.string.avatar_pick_image))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            showEmojiPicker = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(id = R.string.avatar_pick_emoji))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            urlInput = ""
                            showUrlInput = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(id = R.string.avatar_input_url))
                    }
                    Button(
                        onClick = {
                            showPickOption = false
                            onUpdate?.invoke(Avatar.Dummy)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(id = R.string.avatar_reset))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPickOption = false
                    },
                ) {
                    Text(stringResource(id = R.string.avatar_cancel))
                }
            },
        )
    }

    if (showEmojiPicker) {
        ModalBottomSheet(
            onDismissRequest = {
                showEmojiPicker = false
            },
            sheetState =
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                ),
        ) {
            EmojiPicker(
                onEmojiSelected = { emoji ->
                    onUpdate?.invoke(Avatar.Emoji(content = emoji.emoji))
                    showEmojiPicker = false
                },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .wrapContentHeight()
                        .padding(AvatarTokens.sheetContentInset),
            )
        }
    }

    if (showUrlInput) {
        AlertDialog(
            onDismissRequest = {
                showUrlInput = false
            },
            title = {
                Text(text = stringResource(id = R.string.avatar_url_dialog_title))
            },
            text = {
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text(stringResource(id = R.string.avatar_url_hint)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (urlInput.isNotBlank()) {
                            onUpdate?.invoke(Avatar.Image(urlInput.trim()))
                            showUrlInput = false
                        }
                    },
                ) {
                    Text(stringResource(id = R.string.avatar_url_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showUrlInput = false
                    },
                ) {
                    Text(stringResource(id = R.string.avatar_cancel))
                }
            },
        )
    }
}

@Composable
private fun ProceduralAvatar(
    name: String,
    defaultIcon: ImageVector? = null,
    modifier: Modifier = Modifier,
) {
    val trimmed = name.trim()
    if (trimmed.isNotEmpty()) {
        val (fromColor, toColor) = remember(trimmed) { vercelAvatarColors(trimmed) }
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush =
                        Brush.linearGradient(
                            colors = listOf(fromColor, toColor),
                            start = Offset(0f, 0f),
                            end = Offset(size.width, size.height),
                        ),
                )
            }
            Text(
                text = trimmed.take(1).uppercase(),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        val fromColor = MaterialTheme.colorScheme.primaryContainer
        val toColor = MaterialTheme.colorScheme.tertiaryContainer
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush =
                        Brush.linearGradient(
                            colors = listOf(fromColor, toColor),
                            start = Offset(0f, 0f),
                            end = Offset(size.width, size.height),
                        ),
                )
            }
            Icon(
                imageVector = defaultIcon ?: HugeIcons.Sparkles,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.fillMaxSize(0.56f),
            )
        }
    }
}

private fun vercelAvatarColors(name: String): Pair<Color, Color> {
    val bytes = MessageDigest.getInstance("SHA-1").digest(name.toByteArray(Charsets.UTF_8))
    val sum = bytes.fold(0) { acc, b -> acc + (b.toInt() and 0xFF) }
    val hue = (sum % 360).toFloat()
    return Pair(
        hslToColor(hue, 0.65f, 0.55f),
        hslToColor((hue + 120f) % 360f, 0.65f, 0.55f),
    )
}

private fun hslToColor(
    h: Float,
    s: Float,
    l: Float,
): Color {
    val c = (1f - abs(2f * l - 1f)) * s
    val hPrime = h / 60f
    val x = c * (1f - abs(hPrime % 2f - 1f))
    val (r1, g1, b1) =
        when {
            hPrime < 1f -> Triple(c, x, 0f)
            hPrime < 2f -> Triple(x, c, 0f)
            hPrime < 3f -> Triple(0f, c, x)
            hPrime < 4f -> Triple(0f, x, c)
            hPrime < 5f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
    val m = l - c / 2f
    return Color(r1 + m, g1 + m, b1 + m)
}

@Preview(showBackground = true)
@Composable
private fun PreviewUIAvatar() {
    var loading by remember { mutableStateOf(true) }
    Column(
        modifier = Modifier.padding(AvatarTokens.sheetContentInset),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        UIAvatar(
            name = "John Doe",
            value = Avatar.Dummy,
            loading = false,
        )

        UIAvatar(
            name = "John Doe",
            value = Avatar.Dummy,
            loading = loading,
        )

        Button(
            onClick = {
                loading = !loading
            },
        ) {
            Text("Toggle Loading")
        }
    }
}
