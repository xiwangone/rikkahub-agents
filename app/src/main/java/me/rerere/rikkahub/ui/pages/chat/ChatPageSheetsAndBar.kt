package me.rerere.rikkahub.ui.pages.chat

import android.net.Uri
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import me.rerere.rikkahub.ui.pages.setting.TunnelDevicesDialog
import me.rerere.rikkahub.ui.pages.setting.TunnelStatus
import me.rerere.rikkahub.ui.pages.setting.parseTunnelStatus
import me.rerere.rikkahub.ui.pages.setting.previewPeers
import me.rerere.rikkahub.ui.pages.setting.selfPeer
import me.rerere.rikkahub.ui.pages.setting.tunnelPeerDotColor
import me.rerere.rikkahub.ui.pages.setting.tunnelPeerPathText
import me.rerere.rikkahub.ui.theme.CustomColors
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import me.rerere.rikkahub.data.tunnel.TsnetBridge
import me.rerere.rikkahub.data.tunnel.TunnelStartConfig
import me.rerere.rikkahub.data.tunnel.TunnelState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.vault.CredentialResolver
import me.rerere.rikkahub.data.tunnel.resolveTunnelAuthKey
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import androidx.compose.ui.Alignment
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.NetworkSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findChatModelFor
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.resolveAssistantFor
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.ai.providerDisplayName

import me.rerere.rikkahub.ui.components.ai.FilesPicker
import me.rerere.rikkahub.ui.components.ai.useCropLauncher
import me.rerere.rikkahub.ui.components.setting.AutoCompressDialog
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.rikkahub.utils.isAllowedFileType
import org.koin.compose.koinInject
import java.io.File
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog

@Composable
internal fun ChatFilesPickerSheet(
    inputState: ChatInputState,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    vm: ChatVM,
    onStartVoiceMode: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：Composable 作用域内用 context.getString 会被 lint 判为配置变化后取到过期值。
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    var showInjectionSheet by remember { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }
    var showAutoCompressDialog by remember { mutableStateOf(false) }

    // 附件落盘失败逐个报文件名，不能让选中的附件悄悄少了
    fun showCopyFailedToasts(failed: List<Uri>) {
        failed.forEach { uri ->
            val name = filesManager.getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
            toaster.show(
                resources.getString(R.string.chat_input_file_read_failed, name),
                type = ToastType.Error,
            )
        }
    }

    fun dismissAll() {
        showInjectionSheet = false
        showCompressDialog = false
        showAutoCompressDialog = false
        onDismiss()
    }

    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    val ioScope = rememberCoroutineScope()
    var cameraOutputUri by remember { mutableStateOf<Uri?>(null) }
    var cameraOutputFile by remember { mutableStateOf<File?>(null) }
    val (_, launchCameraCrop) =
        useCropLauncher(
            onCroppedImageReady = { croppedUri ->
                ioScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        filesManager.createChatFilesByContentsWithResult(listOf(croppedUri))
                    }
                    showCopyFailedToasts(result.failed)
                    inputState.addImages(result.saved)
                    dismissAll()
                }
            },
            onCleanup = {
                cameraOutputFile?.delete()
                cameraOutputFile = null
                cameraOutputUri = null
            },
        )
    val cameraLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
            if (captureSuccessful && cameraOutputUri != null) {
                val uri = requireNotNull(cameraOutputUri) { "camera capture succeeded but output Uri is null" }
                if (setting.displaySetting.skipCropImage) {
                    val outputFile = cameraOutputFile
                    cameraOutputFile = null
                    cameraOutputUri = null
                    ioScope.launch {
                        val result = withContext(Dispatchers.IO) {
                            filesManager.createChatFilesByContentsWithResult(listOf(uri)).also {
                                outputFile?.delete()
                            }
                        }
                        showCopyFailedToasts(result.failed)
                        inputState.addImages(result.saved)
                        dismissAll()
                    }
                } else {
                    launchCameraCrop(uri)
                }
            } else {
                cameraOutputFile?.delete()
                cameraOutputFile = null
                cameraOutputUri = null
            }
        }
    val onLaunchCamera: () -> Unit = {
        if (cameraPermission.allRequiredPermissionsGranted) {
            cameraOutputFile = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
            cameraOutputUri =
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    cameraOutputFile!!,
                )
            cameraLauncher.launch(cameraOutputUri!!)
        } else {
            cameraPermission.requestPermissions()
        }
    }

    var preCropTempFile by remember { mutableStateOf<File?>(null) }
    val (_, launchImageCrop) =
        useCropLauncher(
            onCroppedImageReady = { croppedUri ->
                ioScope.launch {
                    val result = withContext(Dispatchers.IO) { filesManager.createChatFilesByContentsWithResult(listOf(croppedUri)) }
                    showCopyFailedToasts(result.failed)
                    inputState.addImages(result.saved)
                    dismissAll()
                }
            },
            onCleanup = {
                preCropTempFile?.delete()
                preCropTempFile = null
            },
        )
    val imagePickerLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                AppLog.d("ImagePickButton", "Selected URIs: $selectedUris")
                if (setting.displaySetting.skipCropImage) {
                    ioScope.launch {
                        val result = withContext(Dispatchers.IO) { filesManager.createChatFilesByContentsWithResult(selectedUris) }
                        showCopyFailedToasts(result.failed)
                        inputState.addImages(result.saved)
                        dismissAll()
                    }
                } else if (selectedUris.size == 1) {
                    ioScope.launch {
                        val tempFile = File(context.appTempFolder, "pick_temp_${System.currentTimeMillis()}.jpg")
                        runCatching {
                            val source = selectedUris.first()
                            // HEIF/HEIC（尤其 HDR HEIF）交给 UCrop 前先解码转为 JPEG，规避裁剪解码失败
                            withContext(Dispatchers.IO) {
                                val converted =
                                    ImageUtils.isHeifImage(context, source) &&
                                        ImageUtils.convertHeifToJpeg(context, source, tempFile)
                                if (!converted) {
                                    context.contentResolver.openInputStream(source)?.use { input ->
                                        tempFile.outputStream().use { output -> input.copyTo(output) }
                                    }
                                }
                            }
                            preCropTempFile = tempFile
                            launchImageCrop(tempFile.toUri())
                        }.onFailure {
                            if (it is CancellationException) throw it
                            AppLog.e("ImagePickButton", "Failed to copy image to temp, falling back", it)
                            launchImageCrop(selectedUris.first())
                        }
                    }
                } else {
                    ioScope.launch {
                        val result = withContext(Dispatchers.IO) { filesManager.createChatFilesByContentsWithResult(selectedUris) }
                        showCopyFailedToasts(result.failed)
                        inputState.addImages(result.saved)
                        dismissAll()
                    }
                }
            } else {
                AppLog.d("ImagePickButton", "No images selected")
            }
        }

    val videoPickerLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                ioScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        filesManager.createChatFilesByContentsWithResult(selectedUris)
                    }
                    showCopyFailedToasts(result.failed)
                    inputState.addVideos(result.saved)
                    dismissAll()
                }
            }
        }

    val audioPickerLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                ioScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        filesManager.createChatFilesByContentsWithResult(selectedUris)
                    }
                    showCopyFailedToasts(result.failed)
                    inputState.addAudios(result.saved)
                    dismissAll()
                }
            }
        }

    val filePickerLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) {
                ioScope.launch {
                    val failedReads = mutableListOf<String>()
                    val unsupportedFiles = mutableListOf<String>()
                    val documents = withContext(Dispatchers.IO) {
                        uris.mapNotNull { uri ->
                            val fileName = filesManager.getFileNameFromUri(uri) ?: "file"
                            val mime = filesManager.getFileMimeType(uri) ?: "text/plain"
                            if (isAllowedFileType(mime) { me.rerere.rikkahub.data.files.isTextContent(context, uri) }) {
                                val localUri = filesManager.createChatFilesByContents(listOf(uri)).firstOrNull()
                                if (localUri == null) {
                                    failedReads.add(fileName)
                                    null
                                } else {
                                    UIMessagePart.Document(url = localUri.toString(), fileName = fileName, mime = mime)
                                }
                            } else {
                                unsupportedFiles.add(fileName)
                                null
                            }
                        }
                    }
                    failedReads.forEach { fileName ->
                        toaster.show(
                            context.resources.getString(R.string.chat_input_file_read_failed, fileName),
                            type = ToastType.Error,
                        )
                    }
                    unsupportedFiles.forEach { fileName ->
                        toaster.show(
                            context.resources.getString(R.string.chat_input_unsupported_file_type, fileName),
                            type = ToastType.Error,
                        )
                    }
                    if (documents.isNotEmpty()) {
                        inputState.addFiles(documents)
                        dismissAll()
                    }
                }
            }
        }

    val filesSheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = { dismissAll() },
    ) {
        FilesPicker(
            conversation = conversation,
            state = inputState,
            assistant = assistant,
            mcpManager = vm.mcpManager,
            onCompressContext = { additionalPrompt, targetTokens, keepRecentMessages ->
                vm.handleCompressContext(additionalPrompt, targetTokens, keepRecentMessages)
            },
            onUpdateAssistant = {
                vm.updateSettings { current ->
            current.copy(
                        assistants =
                            current.assistants.map { assistant ->
                                if (assistant.id == it.id) {
                                    it
                                } else {
                                    assistant
                                }
                            },
                    )
        }
            },
            onUpdateConversation = {
                vm.updateConversation(it)
                vm.saveConversationAsync()
            },
            showInjectionSheet = showInjectionSheet,
            onShowInjectionSheetChange = { showInjectionSheet = it },
            showCompressDialog = showCompressDialog,
            onShowCompressDialogChange = { showCompressDialog = it },
            showAutoCompressDialog = showAutoCompressDialog,
            onShowAutoCompressDialogChange = { showAutoCompressDialog = it },
            onDismiss = { dismissAll() },
            executionBackend = setting.executionBackend,
            onBackendChange = { backend ->
                vm.updateSettings { current ->
            current.copy(executionBackend = backend)
        }
            },
            onTakePic = onLaunchCamera,
            onPickImage = { imagePickerLauncher.launch("image/*") },
            onPickVideo = { videoPickerLauncher.launch("video/*") },
            onPickAudio = { audioPickerLauncher.launch("audio/*") },
            onPickFile = { filePickerLauncher.launch(arrayOf("*/*")) },
            onStartVoiceMode = onStartVoiceMode?.let { start ->
                {
                    onDismiss()
                    start()
                }
            },
        )
    }

    if (showAutoCompressDialog) {
        AutoCompressDialog(
            enabled = setting.autoCompressEnabled,
            mode = setting.autoCompressMode,
            base = setting.autoCompressTokenBase,
            threshold = setting.autoCompressThreshold,
            tokenLimit = setting.autoCompressTokenLimit,
            onDismiss = { showAutoCompressDialog = false },
            onConfirm = { enabled, mode, base, threshold, tokenLimit ->
                vm.updateSettings { current ->
                    val updated = current.copy(
                        autoCompressEnabled = enabled,
                        autoCompressMode = mode,
                        autoCompressTokenBase = base,
                        autoCompressThreshold = threshold,
                        autoCompressTokenLimit = tokenLimit,
                    )
                    vm.resetAutoCompressTriggerPoint(updated)
                    updated
                }
            },
        )
    }
}

@Composable
internal fun TopBar(
    showBack: Boolean = false,
    onBackClick: () -> Unit = {},
    settings: Settings,
    conversation: Conversation,
    drawerState: DrawerState,
    bigScreen: Boolean,
    previewMode: Boolean,
    onClickMenu: () -> Unit,
    onNewChat: () -> Unit,
    onNewTemporaryChat: () -> Unit = {},
    onUpdateTitle: (String) -> Unit,
    conversationModelOverride: Boolean,
    onResetConversationModel: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val titleState =
        useEditState<String> {
            onUpdateTitle(it)
        }

    // 隧道状态共享轮询：连接对象标签与状态徽标原来各跑一个 10 秒轮询，重复拉同一份状态；
    // 合并成一处，只在 App 前台（RESUMED）时跑，后台停。
    // ⚠ 必须轮询：`active` 表示“最近 2 分钟有流量”，隧道状态不变时只拉一次会让
    // 这一行永远停在建连那一刻的状态。解析失败保留上一份快照，不置 null。
    var showFullNames by remember { mutableStateOf(false) }
    val tunnelState by TsnetBridge.state.collectAsStateWithLifecycle()
    var tunnelStatus by remember { mutableStateOf<TunnelStatus?>(null) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(tunnelState) {
        if (tunnelState !is TunnelState.Connected) {
            tunnelStatus = null
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                // 轮询不能因一次桥接失败就死掉：失败只记日志，下轮继续。
                // parseTunnelStatus 内部已包 runCatching、永不抛；这里守的是 statusJson()。
                runCatching { parseTunnelStatus(TsnetBridge.statusJson()) }
                    .onSuccess { it?.let { tunnelStatus = it } }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.w("TopBar", "Failed to refresh tunnel status", e)
                    }
                delay(10_000)
            }
        }
    }

    Surface(
        color = CustomColors.topBarColors.containerColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier =
                Modifier
                    .statusBarsPadding()
                    .padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBack) {
                IconButton(onClick = onBackClick) {
                    Icon(
                        imageVector = HugeIcons.ArrowLeft01,
                        contentDescription = stringResource(R.string.back),
                    )
                }
            }
            if (!bigScreen) {
                val drawerDesc = stringResource(R.string.accessibility_messages)
                IconButton(
                    onClick = { scope.launch { drawerState.open() } },
                    modifier = Modifier.testTag("drawer_open_button").semantics { contentDescription = drawerDesc },
                ) {
                    Icon(
                        imageVector = HugeIcons.Menu03,
                        contentDescription = drawerDesc,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
                val assistant = settings.resolveAssistantFor(conversation.assistantId)
                val model = settings.findChatModelFor(conversation.chatModelId, conversation.assistantId)
                val provider = model?.findProvider(providers = settings.providers, checkOverwrite = false)

                // 行 1：标题 + 右上三图标同高对齐（与行 2 同高）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.height(32.dp),
                ) {
                    Text(
                        text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        // clickable 代替 Surface：Surface 自带 48dp 最小触控高度，
                        // 会把标题行撑高、标题下方留出空白（看起来像“空了一行”）
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(4.dp))
                            .clickable {
                                if (conversation.messageNodes.isNotEmpty()) {
                                    titleState.open(conversation.title)
                                } else {
                                    toaster.show(editTitleWarning, type = ToastType.Warning)
                                }
                            }
                            .padding(vertical = 1.dp),
                    )
                    if (conversationModelOverride) {
                        IconButton(onClick = onResetConversationModel, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = HugeIcons.ArrowTurnBackward,
                                contentDescription = stringResource(R.string.chat_page_conversation_model_reset),
                            )
                        }
                    }
                    IconButton(onClick = { onClickMenu() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = if (previewMode) HugeIcons.Cancel01 else HugeIcons.LeftToRightListBullet,
                            contentDescription = stringResource(R.string.chat_page_history),
                        )
                    }
                    IconButton(onClick = { onNewTemporaryChat() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = HugeIcons.ViewOff,
                            contentDescription = stringResource(R.string.temporary_chat_action),
                            tint = if (conversation.isTemporary) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                androidx.compose.material3.LocalContentColor.current
                            },
                        )
                    }
                    IconButton(onClick = { onNewChat() }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            imageVector = HugeIcons.MessageAdd01,
                            contentDescription = stringResource(R.string.chat_page_new_message),
                        )
                    }
                }

                // 行 2：助手 · 模型名单行省略（点开看全名）+ 连接对象 + 已放行徽章 + 隧道地球；
                // 与行 1 同高，右边缘对齐，地球与新对话图标同列。
                // 助手·模型名限宽到行宽 58% 开始省略（约屏幕中间偏右），右侧徽章/地球留白，
                // 不再占满整行；短名完整显示，长名在限宽处省略号截断。
                BoxWithConstraints {
                val rowMaxWidth = maxWidth
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.height(32.dp).padding(end = 12.dp),
                ) {
                    val assistantName = assistant.name.ifBlank {
                        stringResource(R.string.assistant_page_default_assistant)
                    }
                    val modelName = if (model != null && provider != null) {
                        "${model.displayName} (${providerDisplayName(provider)})"
                    } else {
                        ""
                    }
                    Text(
                        text = if (modelName.isBlank()) assistantName else "$assistantName · $modelName",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.widthIn(max = rowMaxWidth * 0.58f).clickable { showFullNames = true },
                    )
                    Spacer(Modifier.weight(1f))
                    TopBarTunnelPeerLabel(status = tunnelStatus)
                    if (conversation.isTemporary) {
                        androidx.compose.material3.Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.ViewOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = stringResource(R.string.temporary_chat_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    TopBarApprovalBadge(conversationId = conversation.id)
                    TopBarTunnelStatusBadge(settings = settings, nodeStatus = tunnelStatus)
                }
                }
            }
        }
    }
    titleState.EditStateContent { title, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                titleState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_title))
            },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        titleState.confirm()
                    },
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        titleState.dismiss()
                    },
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            },
        )
    }
    if (showFullNames) {
        val assistant = settings.resolveAssistantFor(conversation.assistantId)
        val model = settings.findChatModelFor(conversation.chatModelId, conversation.assistantId)
        val provider = model?.findProvider(providers = settings.providers, checkOverwrite = false)
        // 顶栏外面不带箭头；点开弹窗后助手名、模型名两行各带右箭头，
        // 分别跳助手设置、该模型所属提供商页（提供商页暂无定位高亮单个模型的参数）。
        // 自定义 Dialog：AlertDialog 按钮区会撑出底部大留白，两行跳转弹窗不需要
        Dialog(onDismissRequest = { showFullNames = false }) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                showFullNames = false
                                navController.navigate(Screen.AssistantDetail(id = assistant.id.toString()))
                            }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = assistant.name.ifBlank {
                                stringResource(R.string.assistant_page_default_assistant)
                            },
                            style = MaterialTheme.typography.titleMedium.copy(lineHeight = 22.sp),
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (model != null && provider != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    showFullNames = false
                                    navController.navigate(
                                        Screen.SettingProviderDetail(providerId = provider.id.toString()),
                                    )
                                }
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = "${model.displayName} (${providerDisplayName(provider)})",
                                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp),
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    TextButton(
                        onClick = { showFullNames = false },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(stringResource(R.string.chat_page_cancel))
                    }
                }
            }
        }
    }
}

/**
 * 顶栏已放行徽章：本会话有会话级授权、外部网页标记或可撤销配置变更时显示，
 * 点开清单可单项撤回授权 / 清除网页标记 / 撤销配置。无任何一项时不占位、不打扰。
 */
@Composable
private fun TopBarApprovalBadge(conversationId: Uuid) {
    val grantsFlow by me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.grantsFlow
        .collectAsStateWithLifecycle()
    val taintedFlow by me.rerere.rikkahub.data.ai.tools.ExternalWebTaint.flow
        .collectAsStateWithLifecycle()
    val undoFlow by me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.flow
        .collectAsStateWithLifecycle()
    val grants = remember(grantsFlow, conversationId) {
        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.listGrantsForChat(conversationId)
    }
    val undoEntries = remember(undoFlow, conversationId) {
        undoFlow.filter { it.conversationId == conversationId }
    }
    val tainted = conversationId.toString() in taintedFlow
    if (grants.isEmpty() && !tainted && undoEntries.isEmpty()) return
    var showDialog by remember { mutableStateOf(false) }
    val badgeText = if (grants.isNotEmpty()) {
        stringResource(R.string.approval_grants_badge, grants.size)
    } else {
        stringResource(R.string.approval_protection_badge)
    }
    // 盾牌 + 数字，按已放行里最高一档变色：红 = 含 NO_ALWAYS_ALLOW 工具的会话级授权，
    // 黄 = 普通会话级授权，绿 = 只有防护标记（网页标记 / 可撤销变更，无授权）。
    val hasHighRiskGrant = remember(grants) {
        grants.any {
            it.toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_ALWAYS_ALLOW
        }
    }
    val badgeColor = when {
        hasHighRiskGrant -> MaterialTheme.colorScheme.errorContainer
        grants.isNotEmpty() -> Color(0xFFFFF3CD)
        else -> Color(0xFFE6F4EA)
    }
    val badgeContentColor = when {
        hasHighRiskGrant -> MaterialTheme.colorScheme.onErrorContainer
        grants.isNotEmpty() -> Color(0xFF7A5A00)
        else -> Color(0xFF1E7A34)
    }
    androidx.compose.material3.Surface(
        color = badgeColor,
        contentColor = badgeContentColor,
        shape = RoundedCornerShape(999.dp),
        modifier = Modifier
            .clickable { showDialog = true }
            .semantics { contentDescription = badgeText },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Shield01,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
            )
            if (grants.isNotEmpty()) {
                Text(
                    text = grants.size.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
        }
    }
    if (showDialog) {
        TopBarApprovalDialog(
            conversationId = conversationId,
            grants = grants,
            tainted = tainted,
            undoEntries = undoEntries,
            onDismiss = { showDialog = false },
        )
    }
}

@Composable
private fun TopBarApprovalDialog(
    conversationId: Uuid,
    grants: List<me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList.Grant>,
    tainted: Boolean,
    undoEntries: List<me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.Entry>,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var undoResult by remember(conversationId) {
        mutableStateOf<me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.UndoResult?>(null)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.approval_grants_title)) },
        text = {
            me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent {
                if (tainted) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.approval_grants_tainted),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                me.rerere.rikkahub.data.ai.tools.ExternalWebTaint
                                    .clearChat(conversationId)
                            },
                        ) {
                            Text(stringResource(R.string.approval_taint_clear))
                        }
                    }
                }
                if (grants.isEmpty()) {
                    Text(
                        text = stringResource(R.string.approval_grants_empty),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                grants.forEach { grant ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (grant.target == null) {
                                    grant.toolName
                                } else {
                                    "${grant.toolName} @ ${grant.target}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val isHighRisk = grant.toolName in
                                me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_ALWAYS_ALLOW
                            Text(
                                text = stringResource(
                                    if (isHighRisk) {
                                        R.string.approval_tier_high
                                    } else {
                                        R.string.approval_tier_session
                                    },
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isHighRisk) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    Color(0xFF7A5A00)
                                },
                            )
                        }
                        TextButton(
                            onClick = {
                                me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
                                    .revokeForChat(conversationId, grant.toolName, grant.target)
                            },
                        ) {
                            Text(stringResource(R.string.approval_grants_revoke))
                        }
                    }
                }
                if (undoEntries.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        text = stringResource(R.string.approval_undo_title),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    undoEntries.forEach { entry ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = entry.label,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    undoResult = null
                                    scope.launch {
                                        val result = me.rerere.rikkahub.data.ai.tools.ConfigUndoStore
                                            .undo(entry.id, conversationId)
                                        undoResult = result.takeUnless {
                                            it == me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.UndoResult.SUCCESS
                                        }
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.approval_undo_action))
                            }
                        }
                    }
                    val undoMessage = when (undoResult) {
                        me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.UndoResult.STALE -> R.string.approval_undo_stale
                        me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.UndoResult.FAILED -> R.string.approval_undo_failed
                        me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.UndoResult.IN_PROGRESS,
                        me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.UndoResult.NOT_FOUND -> R.string.approval_undo_unavailable
                        else -> null
                    }
                    undoMessage?.let { message ->
                        Text(
                            text = stringResource(message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        dismissButton = if (grants.isNotEmpty()) {
            {
                TextButton(
                    onClick = {
                        me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
                            .clearChat(conversationId)
                    },
                ) {
                    Text(stringResource(R.string.approval_grants_revoke_all))
                }
            }
        } else {
            null
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_page_cancel))
            }
        },
    )
}

/**
 * 顶栏「当前连接对象」：只在存在实时路径（online && active）时显示，
 * 圆点按路径着色（绿=直连、黄=中继）+ 设备名 + 括号后缀，直连「(p2p)」、中继「(relay)」；
 * 区域名不显示（中继归属的主机名过长，显示会挤掉设备名）。
 */
@Composable
private fun TopBarTunnelPeerLabel(status: TunnelStatus?) {
    // 状态由 TopBar 共享轮询提供（与状态徽标同一份快照）。
    // Go 侧 peers 是 map 遍历顺序：直接 firstOrNull 每次轮询都可能换一台，顶栏 10 秒一跳。
    // 与聊天页卡片预览同口径——在线、active 优先、再按 IP 排，取第一台（previewPeers 已排好序）。
    val peer = status?.peers?.previewPeers()?.firstOrNull { it.active } ?: return
    val isDirect = peer.curAddr.isNotBlank()
    // 有流量但无路径信息的 peer 也显示（只显示设备名、灰点表示空闲），与卡片口径一致：
    // 卡片的 tunnelPeerPathText 同情况返回空串、仍列出该 peer；顶栏此前直接 return，
    // 导致同一台设备在卡片出现、顶栏消失。
    // 顶栏空间小：优先控制面给的终端名（MagicDNS 名第一段），主机名兜底。
    val name = peer.dnsName.trimEnd('.').substringBefore('.').ifBlank { peer.hostName }
    if (name.isBlank()) return
    // 与卡片/弹窗共用同一套路径资源；中继不带区域名（区域主机名过长会挤掉设备名）。
    val pathSuffix = when {
        isDirect -> " (${stringResource(R.string.tunnel_path_direct)})"
        peer.relay.isNotBlank() -> " (${stringResource(R.string.tunnel_path_relay_short)})"
        else -> ""
    }
    // 圆点色与设备列表共用 tunnelPeerDotColor：绿=直连 / 黄=中继 / 灰=空闲（有流量但无实时路径）。
    val dotColor = tunnelPeerDotColor(peer)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(dotColor),
        )
        Text(
            text = name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (pathSuffix.isNotEmpty()) {
            Text(
                text = pathSuffix,
                maxLines = 1,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TopBarTunnelStatusBadge(
    settings: Settings,
    nodeStatus: TunnelStatus?,
) {
    val tunnelState by TsnetBridge.state.collectAsStateWithLifecycle()
    val network = settings.networkSetting
    val isConfigured = network.tailscaleAuthKey.isNotBlank() || network.tailscaleControlUrl.isNotBlank()
    if (tunnelState is TunnelState.Off && !isConfigured) return

    var showDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val dotColor =
        when (tunnelState) {
            // 固定语义色：绿=已连接 / 黄=连接中或离线 / 红=失败 / 灰=未启用
            is TunnelState.Connected -> Color(0xFF34A853)
            is TunnelState.Connecting, is TunnelState.Offline -> Color(0xFFF5A623)
            is TunnelState.Failed -> MaterialTheme.colorScheme.error
            is TunnelState.Off -> MaterialTheme.colorScheme.outline
        }
    // 设备状态由 TopBar 共享轮询提供（与连接对象标签同一份快照）。
    var showDevices by remember { mutableStateOf(false) }
    val connectedLabel = (tunnelState as? TunnelState.Connected)?.let { s ->
        nodeStatus?.dnsName?.takeIf { it.isNotBlank() }?.let { "${s.ip} · $it" } ?: s.ip
    }

    val statusText =
        when (val s = tunnelState) {
            is TunnelState.Connected -> connectedLabel ?: s.ip
            is TunnelState.Connecting -> stringResource(R.string.tunnel_status_connecting)
            is TunnelState.Offline -> stringResource(R.string.tunnel_status_offline)
            is TunnelState.Failed -> stringResource(R.string.tunnel_status_failed, s.reason)
            is TunnelState.Off -> stringResource(R.string.tunnel_status_disconnected)
        }

    // 地球图标 + 右下角状态点（绿 = 已连接 / 橙 = 连接中或离线 / 红 = 失败 / 灰 = 未启用），
    // IP 与域名不在顶栏显示，点开快捷卡片看详情。
    Box(
        modifier =
            Modifier
                .clip(CircleShape)
                .clickable { showDialog = true }
                .semantics { contentDescription = statusText }
                .padding(2.dp),
    ) {
        Icon(
            imageVector = HugeIcons.Earth,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 1.dp, y = 1.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
        )
    }

    if (showDialog) {
        // 设备列表单独一屏：卡片里只放前 5 条摘要，点「设备」标题行看全部（可滚动）
        if (showDevices) {
            TunnelDevicesDialog(
                peers = nodeStatus?.peers.orEmpty(),
                connected = nodeStatus != null,
                onDismiss = { showDevices = false },
                selfPeer = selfPeer(nodeStatus),
            )
        }
        // 快捷卡片：点开左上角 IP 即可直接改配置并启/停，不用跳到设置页
        val settingsStore: SettingsStore = koinInject()
        val vaultRepository: CredentialVaultRepository = koinInject()
        val context = LocalContext.current
        // 隧道认证密钥解析也要过会话授权门（LOCAL_USE 自 df5ad9c71 起必须授权）：
        // 按名过滤，未授权的凭证名解析失败并在状态行显示原因。
        val credentialResolver = remember(vaultRepository, context) {
            CredentialResolver(vaultRepository, isAuthorized = { name ->
                me.rerere.rikkahub.data.vault.VaultSessionManager(context.applicationContext)
                    .hasActiveAuthorization(name)
            })
        }
        val sheetScope = rememberCoroutineScope()

        var controlUrlDraft by remember(settings) { mutableStateOf(network.tailscaleControlUrl) }
        var authKeyDraft by remember(settings) { mutableStateOf(network.tailscaleAuthKey) }
        var hostnameDraft by remember(settings) { mutableStateOf(network.effectiveTunnelHostname) }
        var busy by remember { mutableStateOf(false) }

        val running = tunnelState is TunnelState.Connected ||
            tunnelState is TunnelState.Connecting ||
            tunnelState is TunnelState.Offline

        suspend fun persistConfig() {
            settingsStore.update { current ->
                current.copy(
                    networkSetting = current.networkSetting.copy(
                        tailscaleControlUrl = controlUrlDraft.trim(),
                        tailscaleAuthKey = authKeyDraft.trim(),
                        tailscaleHostname = hostnameDraft.trim().ifBlank { NetworkSetting.DEFAULT_TUNNEL_HOSTNAME },
                    ),
                )
            }
        }

        suspend fun startTunnel() {
            busy = true
            val resolved = resolveTunnelAuthKey(credentialResolver, authKeyDraft).getOrElse {
                TsnetBridge.publish(TunnelState.Failed(it.message ?: "auth key resolve failed"))
                busy = false
                return
            }
            TsnetBridge.start(
                context = context,
                config = TunnelStartConfig(
                    controlURL = controlUrlDraft.trim(),
                    authKey = resolved,
                    hostname = hostnameDraft.trim().ifBlank { NetworkSetting.DEFAULT_TUNNEL_HOSTNAME },
                    acceptRoutes = network.tailscaleAcceptRoutes,
                    exitNode = network.tailscaleExitNode,
                    advertiseRoutes = network.tailscaleAdvertiseRoutes,
                    ephemeral = network.tailscaleEphemeral,
                    serve = network.tailscaleServe,
                    logUploadEnabled = network.tailscaleLogUploadEnabled,
                ),
            )
            busy = false
        }

        ModalBottomSheet(onDismissRequest = { showDialog = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.chat_topbar_tunnel_dialog_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor),
                    )
                    Text(statusText, style = MaterialTheme.typography.bodyMedium)
                }
                nodeStatus?.let { st ->
                    if (st.dnsName.isNotBlank() || st.peers.isNotEmpty()) {
                        HorizontalDivider()
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { showDevices = true }
                                .padding(vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.tunnel_devices),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                text = "${st.peers.count { it.online }}/${st.peers.size}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "\u203A",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (st.dnsName.isNotBlank()) {
                            Text(
                                text = if (st.hostName.isNotBlank()) "${st.hostName} · ${st.dnsName}" else st.dnsName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (st.peers.isEmpty()) {
                            Text(
                                text = stringResource(R.string.tunnel_devices_empty),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                // 最近活跃排前：最近 2 分钟有流量的排前，其次在线，再按 IP；
                                // Go 侧 peers 是 map 遍历顺序，不排每次刷新都会乱跳。
                                st.peers.previewPeers().forEach { peer ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(tunnelPeerDotColor(peer)),
                                        )
                                        Text(
                                            text = peer.dnsName.trimEnd('.').substringBefore('.').ifBlank { peer.hostName },
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = tunnelPeerPathText(peer),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = controlUrlDraft,
                    onValueChange = { controlUrlDraft = it },
                    label = { Text(stringResource(R.string.tunnel_control_url_label)) },
                    placeholder = { Text(stringResource(R.string.chat_topbar_tunnel_default_control)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = authKeyDraft,
                    onValueChange = { authKeyDraft = it },
                    label = { Text(stringResource(R.string.tunnel_auth_key_label)) },
                    placeholder = { Text(stringResource(R.string.tunnel_auth_key_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    value = hostnameDraft,
                    onValueChange = { hostnameDraft = it },
                    label = { Text(stringResource(R.string.tunnel_hostname_label)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            sheetScope.launch {
                                if (running) {
                                    TsnetBridge.stop()
                                } else {
                                    persistConfig()
                                    startTunnel()
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !busy,
                    ) {
                        Text(stringResource(if (running) R.string.stop else R.string.tunnel_enable_title))
                    }
                    Button(
                        onClick = {
                            sheetScope.launch {
                                persistConfig()
                                showDialog = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            }
        }
    }
}
