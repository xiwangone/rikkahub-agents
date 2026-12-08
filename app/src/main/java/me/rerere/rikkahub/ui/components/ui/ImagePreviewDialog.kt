package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.compose.rememberAsyncImagePainter
import com.dokar.sonner.ToastType
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject

@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val filesManager: FilesManager = koinInject()
    val state = rememberZoomablePagerState(initialPage = initialPage) { images.size }
    val toaster = LocalToaster.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val savingText = stringResource(R.string.image_preview_saving)
    val savedText = stringResource(R.string.image_preview_saved)
    val saveFailedText = stringResource(R.string.image_preview_save_failed)
    // 保存进行中：写相册是异步的（MediaStore 每次 insert 都新起一行），连点会存两份。
    var saving by remember { mutableStateOf(false) }
    Dialog(
        onDismissRequest = onDismissRequest,
        properties =
            DialogProperties(
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = false,
            ),
    ) {
        Box {
            ImagePager(
                modifier = Modifier.fillMaxSize(),
                pagerState = state,
                imageLoader = { index ->
                    val painter = rememberAsyncImagePainter(images[index])
                    return@ImagePager Pair(painter, painter.intrinsicSize)
                },
            )

            Row(
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(1f)
                        .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(
                    enabled = !saving,
                    onClick = {
                        if (saving) return@IconButton
                        saving = true
                        lifecycleOwner.lifecycleScope.launch {
                            try {
                                runCatching {
                                    toaster.show(savingText)
                                    val imgUrl = images[state.currentPage]
                                    filesManager.saveMessageImage(context, imgUrl)
                                    toaster.show(
                                        message = savedText,
                                        type = ToastType.Success,
                                    )
                                }.onFailure {
                                    if (it is CancellationException) throw it
                                    AppLog.e("ImagePreviewDialog", "Failed to save image", it)
                                    toaster.show(
                                        message = saveFailedText,
                                        type = ToastType.Error,
                                    )
                                }
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) {
                    Icon(
                        HugeIcons.Download01,
                        stringResource(R.string.accessibility_save_image),
                        tint = Color.White,
                    )
                }
            }
        }
    }
}
