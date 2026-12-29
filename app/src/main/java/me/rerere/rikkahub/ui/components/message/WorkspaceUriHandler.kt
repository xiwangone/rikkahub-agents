package me.rerere.rikkahub.ui.components.message

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import android.content.ActivityNotFoundException
import com.dokar.sonner.Toast as SonnerToast
import com.dokar.sonner.ToastType
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.workspaceFilePath
import me.rerere.rikkahub.utils.openFile
import org.koin.compose.koinInject

private const val TAG = "WorkspaceUriHandler"

// 本地文件基本瞬间导出完，超过这个时间才提示正在打开，免得闪一下
private val PROGRESS_DELAY = 300.milliseconds

/**
 * 消息内容使用的 [UriHandler]：指向主工作区文件的链接导出到缓存目录后交给系统应用打开，
 * 其余链接走原来的处理。其他绑定工作区的文件不在这里查找（提示词要求模型只写路径）。
 *
 * Markdown 组件会吞掉 openUri 抛出的异常，所以打不开时要在这里提示原因，
 * 否则点击看起来没有反应。
 */
@Composable
internal fun rememberWorkspaceUriHandler(workspaceId: String?): UriHandler {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val fallback = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val workspaceRepository: WorkspaceRepository = koinInject()
    return remember(context, resources, toaster, fallback, scope, workspaceRepository, workspaceId) {
        object : UriHandler {
            private var opening: Job? = null

            override fun openUri(uri: String) {
                val path = workspaceFilePath(uri, hasWorkspace = workspaceId != null)
                when {
                    path == null -> try {
                        fallback.openUri(uri)
                    } catch (e: ActivityNotFoundException) {
                        showError(uri, e)
                    } catch (e: IllegalArgumentException) {
                        showError(uri, e)
                    } catch (e: SecurityException) {
                        showError(uri, e)
                    }

                    workspaceId == null -> toaster.show(
                        message = resources.getString(R.string.chat_message_link_no_workspace),
                        type = ToastType.Error,
                    )

                    // 远程工作区可能要等几秒，期间重复点击不再导出一遍
                    opening?.isActive != true ->
                        opening = scope.launch { openWorkspaceFile(workspaceId, path) }
                }
            }

            private suspend fun openWorkspaceFile(workspaceId: String, path: String) {
                var progress: SonnerToast? = null
                val progressJob = scope.launch {
                    delay(PROGRESS_DELAY)
                    progress = toaster.show(
                        message = resources.getString(R.string.chat_message_link_opening),
                        // 导出完成或失败时主动 dismiss；给足时长避免远程导出中途自己消失
                        duration = 60.seconds,
                    )
                }
                try {
                    context.openFile(exportToCache(context, workspaceRepository, workspaceId, path))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    showError(path, e)
                } catch (e: IllegalStateException) {
                    showError(path, e)
                } catch (e: IllegalArgumentException) {
                    showError(path, e)
                } catch (e: ActivityNotFoundException) {
                    showError(path, e)
                } catch (e: SecurityException) {
                    showError(path, e)
                } finally {
                    progressJob.cancel()
                    progress?.let { toaster.dismiss(it) }
                }
            }

            private fun showError(target: String, error: Exception) {
                AppLog.w(TAG, "openUri: failed to open $target", error)
                toaster.show(
                    message = resources.getString(
                        R.string.chat_message_link_open_failed,
                        error.message ?: target,
                    ),
                    type = ToastType.Error,
                )
            }
        }
    }
}

private suspend fun exportToCache(
    context: Context,
    workspaceRepository: WorkspaceRepository,
    workspaceId: String,
    path: String,
): File {
    val file = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "workspace_share").apply { mkdirs() }
        // basename 可能是 "." / ".." / 空，落到缓存目录外或目录本身都不行，统一兜底名
        val name = path.substringAfterLast('/')
            .takeIf { it.isNotBlank() && it != "." && it != ".." }
            ?: "file"
        File(dir, name)
    }
    withContext(Dispatchers.IO) { file.outputStream() }.use { output ->
        workspaceRepository.exportAbsoluteFile(workspaceId, path, output)
    }
    return file
}
