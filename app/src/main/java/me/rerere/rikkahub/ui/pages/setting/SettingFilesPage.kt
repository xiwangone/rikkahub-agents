package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Archive02
import me.rerere.hugeicons.stroke.File01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Text
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Delete01
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.lazy.staggeredgrid.rememberLazyStaggeredGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.ConfirmDialogState
import me.rerere.rikkahub.ui.components.setting.request
import me.rerere.rikkahub.ui.components.setting.cleanDeleteButtonEnabled
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.toLocalDateTime
import me.rerere.rikkahub.ui.theme.UiSpacing
import java.time.Instant
import org.koin.compose.koinInject
import java.io.File
import java.util.concurrent.TimeUnit
import androidx.compose.material3.TopAppBar

/** 文件按 MIME 大类分：非图片文件以前全显示同一个图片图标，扫一眼分不清类型。 */
internal enum class FileTypeCategory {
    IMAGE,
    VIDEO,
    AUDIO,
    DOCUMENT,
    ARCHIVE,
    TEXT,
    OTHER,
}

internal fun fileTypeCategory(mimeType: String): FileTypeCategory {
    val lower = mimeType.trim().lowercase()
    val major = lower.substringBefore("/")
    val subtype = lower.substringAfter("/", "")
    return when {
        major == "image" -> FileTypeCategory.IMAGE
        major == "video" -> FileTypeCategory.VIDEO
        major == "audio" -> FileTypeCategory.AUDIO
        major == "text" -> FileTypeCategory.TEXT
        subtype == "pdf" ||
            subtype == "msword" ||
            subtype == "rtf" ||
            subtype == "epub+zip" ||
            subtype.startsWith("vnd.openxmlformats-officedocument") ||
            subtype.startsWith("vnd.oasis.opendocument") -> FileTypeCategory.DOCUMENT
        subtype in
            setOf(
                "zip",
                "x-tar",
                "gzip",
                "x-gzip",
                "x-7z-compressed",
                "x-rar-compressed",
                "x-xz",
            ) -> FileTypeCategory.ARCHIVE
        else -> FileTypeCategory.OTHER
    }
}

@Composable
private fun fileTypeCategoryLabel(mimeType: String): Int =
    when (fileTypeCategory(mimeType)) {
        FileTypeCategory.IMAGE -> R.string.setting_files_page_type_image
        FileTypeCategory.VIDEO -> R.string.setting_files_page_type_video
        FileTypeCategory.AUDIO -> R.string.setting_files_page_type_audio
        FileTypeCategory.DOCUMENT -> R.string.setting_files_page_type_document
        FileTypeCategory.ARCHIVE -> R.string.setting_files_page_type_archive
        FileTypeCategory.TEXT -> R.string.setting_files_page_type_text
        FileTypeCategory.OTHER -> R.string.setting_files_page_type_other
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingFilesPage(filesManager: FilesManager = koinInject()) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val gridState = rememberLazyStaggeredGridState()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val folders = remember { listOf(FileFolders.UPLOAD, FileFolders.AVATARS) }

    // 预先获取字符串资源
    val deletedToast = stringResource(R.string.setting_files_page_deleted_toast)
    val deleteFailedToast = stringResource(R.string.setting_files_page_delete_failed_toast)
    val cleanedToast = stringResource(R.string.setting_files_page_cleaned_toast)
    val cleanFailedToast = stringResource(R.string.setting_files_page_clean_failed_toast)

    var selectedFolder by remember { mutableStateOf(FileFolders.UPLOAD) }
    var pendingDelete by remember { mutableStateOf<ManagedFileEntity?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<Long>()) }
    var pendingBatchDelete by remember { mutableStateOf(false) }
    val files by filesManager.observe(selectedFolder).collectAsStateWithLifecycle(initialValue = emptyList())
    var showCleanSheet by remember { mutableStateOf(false) }
    var selectedCleanRange by remember { mutableStateOf(CleanRange.DAYS_7) }
    var pendingCleanPreview by remember { mutableStateOf<CleanPreview?>(null) }
    val pendingCleanAllConfirm = remember { ConfirmDialogState<Unit>() }

    // 清理真正执行：与预览同口径（见 cleanPreview），ALL 走 deleteAll。
    fun doClean() {
        scope.launch {
            val ok = runCatching {
                selectedCleanRange.days?.let { days ->
                filesManager.deleteOlderThan(
                    folder = selectedFolder,
                    cutoffMillis = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(days.toLong()),
                )
                } ?: filesManager.deleteAll(selectedFolder)
            }.getOrDefault(false)
            toaster.show(if (ok) cleanedToast else cleanFailedToast)
        }
    }

    if (pendingDelete != null) {
        val target = pendingDelete!!
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.setting_files_page_delete_file_title)) },
            text = { Text(target.displayName) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            // delete() throws when the disk file cannot be removed
                            // (the DB row is kept for retry); a throw here would be
                            // uncaught in this scope, so map it to the failure toast.
                            val ok =
                                runCatching { filesManager.delete(target.id, deleteFromDisk = true) }
                                    .getOrDefault(false)
                            if (ok) {
                                toaster.show(deletedToast)
                            } else {
                                toaster.show(deleteFailedToast)
                            }
                            pendingDelete = null
                        }
                    },
                ) {
                    Text(stringResource(R.string.setting_files_page_delete_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.setting_files_page_cancel_action))
                }
            },
        )
    }

    if (pendingBatchDelete) {
        AlertDialog(
            onDismissRequest = { pendingBatchDelete = false },
            title = { Text(stringResource(R.string.setting_files_page_batch_delete)) },
            text = { Text(stringResource(R.string.setting_files_page_batch_delete_confirm, selectedIds.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            var allOk = true
                            selectedIds.forEach { id ->
                                // delete() throws when the disk file cannot be removed;
                                // map it to a per-file failure instead of crashing
                                // this scope (same reason as the single-delete above).
                                if (!runCatching { filesManager.delete(id, deleteFromDisk = true) }.getOrDefault(false)) {
                                    allOk = false
                                }
                            }
                            if (allOk) {
                                toaster.show(deletedToast)
                            } else {
                                toaster.show(deleteFailedToast)
                            }
                            selectedIds = emptySet()
                            selectionMode = false
                            pendingBatchDelete = false
                        }
                    },
                ) {
                    Text(stringResource(R.string.setting_files_page_delete_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingBatchDelete = false }) {
                    Text(stringResource(R.string.setting_files_page_cancel_action))
                }
            },
        )
    }

    if (showCleanSheet) {
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        ModalBottomSheet(
            onDismissRequest = { showCleanSheet = false },
            sheetState = sheetState,
        ) {
            CleanFilesSheet(
                selectedRange = selectedCleanRange,
                onRangeSelected = { selectedCleanRange = it },
                preview = remember(files, selectedCleanRange) {
                    cleanPreview(files, selectedCleanRange, System.currentTimeMillis())
                },
                onClean = {
                    showCleanSheet = false
                    pendingCleanPreview = cleanPreview(files, selectedCleanRange, System.currentTimeMillis())
                },
            )
        }
    }

    pendingCleanPreview?.let { preview ->
        AlertDialog(
            onDismissRequest = { pendingCleanPreview = null },
            title = { Text(stringResource(R.string.setting_files_page_clean_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.setting_files_page_clean_preview,
                        preview.count,
                        preview.totalBytes.fileSizeToString(),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingCleanPreview = null
                        if (selectedCleanRange == CleanRange.ALL) {
                            pendingCleanAllConfirm.request()
                        } else {
                            doClean()
                        }
                    },
                ) {
                    Text(stringResource(R.string.setting_files_page_clean_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCleanPreview = null }) {
                    Text(stringResource(R.string.setting_files_page_cancel_action))
                }
            },
        )
    }

    if (pendingCleanAllConfirm.isShowing) {
        AlertDialog(
            onDismissRequest = { pendingCleanAllConfirm.dismiss() },
            title = { Text(stringResource(R.string.setting_files_page_clean_title)) },
            text = { Text(stringResource(R.string.setting_files_page_clean_confirmation)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingCleanAllConfirm.confirm()
                        doClean()
                    },
                ) {
                    Text(stringResource(R.string.setting_files_page_clean_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingCleanAllConfirm.dismiss() }) {
                    Text(stringResource(R.string.setting_files_page_cancel_action))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_files_page_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(
                        onClick = { showCleanSheet = true },
                        enabled = files.isNotEmpty(),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Clean,
                            contentDescription = stringResource(R.string.setting_files_page_clean_content_description),
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        val layoutDirection = LocalLayoutDirection.current
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(
                        top = innerPadding.calculateTopPadding(),
                        start = innerPadding.calculateStartPadding(layoutDirection),
                        end = innerPadding.calculateEndPadding(layoutDirection),
                    ),
        ) {
            if (files.isNotEmpty()) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (selectionMode) {
                        Text(stringResource(R.string.setting_files_page_selected_count, selectedIds.size))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (selectedIds.isNotEmpty()) {
                                TextButton(onClick = { pendingBatchDelete = true }) {
                                    Text(stringResource(R.string.setting_files_page_batch_delete))
                                }
                            }
                            TextButton(
                                onClick = {
                                    selectionMode = false
                                    selectedIds = emptySet()
                                },
                            ) {
                                Text(stringResource(R.string.setting_files_page_cancel))
                            }
                        }
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                selectionMode = true
                                selectedIds = files.map { it.id }.toSet()
                            },
                        ) {
                            Text(stringResource(R.string.setting_files_page_select_all))
                        }
                    }
                }
            }

            FolderRow(
                folders = folders,
                selectedFolder = selectedFolder,
                onFolderSelected = { selectedFolder = it },
            )

            if (files.isNotEmpty()) {
                val totalBytes = files.sumOf { it.sizeBytes }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = stringResource(
                            R.string.setting_files_page_total_size,
                            files.size,
                            totalBytes.fileSizeToString(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (totalBytes >= ATTACHMENT_SIZE_WARNING_BYTES) {
                        Text(
                            text = stringResource(R.string.setting_files_page_size_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            if (files.isEmpty()) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(stringResource(R.string.setting_files_page_no_files))
                }
            } else {
                LazyVerticalStaggeredGrid(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding =
                        PaddingValues(
                            start = 16.dp,
                            top = 16.dp,
                            end = 16.dp,
                            bottom = innerPadding.calculateBottomPadding() + 16.dp,
                        ),
                    verticalItemSpacing = 8.dp,
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                    state = gridState,
                    columns = StaggeredGridCells.Fixed(2),
                ) {
                    items(files, key = { it.id }) { file ->
                        FileItem(
                            file = file,
                            fileOnDisk = filesManager.getFile(file),
                            onDelete = { pendingDelete = file },
                            selectionMode = selectionMode,
                            selected = file.id in selectedIds,
                            onToggle = {
                                selectedIds =
                                    if (file.id in selectedIds) selectedIds - file.id else selectedIds + file.id
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Private attachment usage above this size shows a cleanup reminder. */
internal const val ATTACHMENT_SIZE_WARNING_BYTES = 500L * 1024 * 1024

internal enum class CleanRange(val days: Int?) {
    DAYS_7(7),
    DAYS_14(14),
    DAYS_30(30),
    ALL(null),
}

/** 本次清理的预览：待删文件数 + 总字节数。 */
internal data class CleanPreview(val count: Int, val totalBytes: Long)

/**
 * 按 [FilesManager.deleteOlderThan]/[FilesManager.deleteAll] 的口径算出本次清理会删的文件：
 * 按天数的档只取 [ManagedFileEntity.createdAt] 严格早于截止时间的文件（与 deleteOlderThan
 * 的 `< cutoffMillis` 一致，恰好等于截止时间的不删）；ALL 取当前分类的全部文件。
 */
internal fun cleanPreview(
    files: List<ManagedFileEntity>,
    range: CleanRange,
    nowMillis: Long,
): CleanPreview {
    val targets =
        when (val days = range.days) {
            null -> files
            else -> {
                val cutoff = nowMillis - TimeUnit.DAYS.toMillis(days.toLong())
                files.filter { it.createdAt < cutoff }
            }
        }
    return CleanPreview(targets.size, targets.sumOf { it.sizeBytes })
}

@Composable
private fun CleanFilesSheet(
    selectedRange: CleanRange,
    onRangeSelected: (CleanRange) -> Unit,
    preview: CleanPreview,
    onClean: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.setting_files_page_clean_title),
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            text = stringResource(R.string.setting_files_page_clean_range_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
        )

        CleanRange.entries.forEach { range ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onRangeSelected(range) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selectedRange == range,
                    onClick = { onRangeSelected(range) },
                )
                Text(
                    text = range.days?.let {
                        stringResource(R.string.setting_files_page_clean_older_than_days, it)
                    } ?: stringResource(R.string.setting_files_page_clean_all),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }

        Text(
            text = stringResource(
                R.string.setting_files_page_clean_preview,
                preview.count,
                preview.totalBytes.fileSizeToString(),
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        )
        TextButton(
            onClick = onClean,
            enabled = cleanDeleteButtonEnabled(preview.count),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
        ) {
            Text(stringResource(R.string.setting_files_page_clean_action))
        }
    }
}

@Composable
private fun FolderRow(
    folders: List<String>,
    selectedFolder: String,
    onFolderSelected: (String) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
    ) {
        folders.forEach { folder ->
            FilterChip(
                selected = selectedFolder == folder,
                onClick = { onFolderSelected(folder) },
                label = { Text(folderDisplayName(folder), maxLines = 1, softWrap = false) },
            )
        }
    }
}

@Composable
private fun folderDisplayName(folder: String): String =
    when (folder) {
        FileFolders.UPLOAD -> stringResource(R.string.setting_files_page_folder_upload)
        FileFolders.AVATARS -> stringResource(R.string.setting_files_page_folder_avatars)
        else -> folder
    }

@Composable
private fun FileItem(
    file: ManagedFileEntity,
    fileOnDisk: File,
    onDelete: () -> Unit,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onToggle: () -> Unit = {},
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(
                    if (selectionMode) {
                        Modifier.clickable { onToggle() }
                    } else {
                        Modifier
                    },
                ),
        shape = cardGroupItemShape(0, 1),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Column {
            Box(
                modifier = Modifier.fillMaxWidth(),
            ) {
                // 图片显示真缩略图；其余按 MIME 大类换图标，以前全是同一个 Image02。
                val category = fileTypeCategory(file.mimeType)
                if (category == FileTypeCategory.IMAGE) {
                    AsyncImage(
                        model = fileOnDisk,
                        contentDescription = file.displayName,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(4f / 3f),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(4f / 3f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector =
                                when (category) {
                                    FileTypeCategory.VIDEO -> HugeIcons.Video01
                                    FileTypeCategory.AUDIO -> HugeIcons.MusicNote03
                                    FileTypeCategory.DOCUMENT -> HugeIcons.File02
                                    FileTypeCategory.ARCHIVE -> HugeIcons.Archive02
                                    FileTypeCategory.TEXT -> HugeIcons.Text
                                    else -> HugeIcons.File01
                                },
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(48.dp),
                        )
                    }
                }

                if (selectionMode) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                        modifier =
                            Modifier
                                .align(Alignment.TopStart)
                                .padding(4.dp),
                    ) {
                        Checkbox(
                            checked = selected,
                            onCheckedChange = { onToggle() },
                        )
                    }
                } else {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.align(Alignment.TopEnd),
                    ) {
                        Icon(
                            HugeIcons.Delete01,
                            contentDescription = stringResource(R.string.setting_files_page_delete_content_description),
                        )
                    }
                }
            }

            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
            ) {
                Text(
                    text = file.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                // MIME 不再显示 `image/png` 这种技术串，改成人类可读的类型名 + 子类型。
                Text(
                    text =
                        stringResource(fileTypeCategoryLabel(file.mimeType)) +
                            " · " + file.mimeType.substringAfter("/").uppercase(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = file.sizeBytes.fileSizeToString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 时间：文件自身的修改时间（入库时取自文件 mtime，新上传的即上传时间）。
                Text(
                    text = Instant.ofEpochMilli(file.createdAt).toLocalDateTime(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
