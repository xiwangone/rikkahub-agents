package me.rerere.rikkahub.utils

import me.rerere.rikkahub.R
import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "ContextUtil"

/**
 * Runs [block] on the main thread: directly when already there, otherwise via
 * [postToMain]. Split out as a pure dispatch so the thread choice is testable
 * without a Looper.
 */
internal fun runOnMainThread(
    isMainThread: Boolean,
    postToMain: (() -> Unit) -> Unit,
    block: () -> Unit,
) {
    if (isMainThread) block() else postToMain(block)
}

/**
 * Shows a toast from any thread. Toast requires a Looper thread, so callers on
 * background threads (tool execution, service scopes) must not call
 * [Toast.makeText] directly: it throws and the reminder never appears.
 * Failures go to [onFailure] instead of being swallowed.
 */
fun Context.showToastOnMainThread(
    message: CharSequence,
    duration: Int = Toast.LENGTH_SHORT,
    onFailure: (Throwable) -> Unit = { AppLog.w(TAG, "show toast failed: ${it.message}") },
) {
    val show: () -> Unit = {
        runCatching { Toast.makeText(this, message, duration).show() }.onFailure(onFailure)
    }
    runOnMainThread(
        isMainThread = Looper.myLooper() == Looper.getMainLooper(),
        postToMain = { Handler(Looper.getMainLooper()).post(it) },
        block = show,
    )
}

/** 剪贴板读取结果：区分无条目、非文本条目与真实文本（含空字符串）。 */
sealed class ClipboardContent {
    data class Text(val text: String) : ClipboardContent()
    data object Empty : ClipboardContent()
    data object NonText : ClipboardContent()
    data object Unavailable : ClipboardContent()
}

/** 纯分类逻辑，供单测覆盖各状态组合。 */
internal fun classifyClipboardItem(
    hasItem: Boolean,
    text: String?,
    hasNonTextPayload: Boolean,
): ClipboardContent = when {
    !hasItem -> ClipboardContent.Empty
    text != null -> ClipboardContent.Text(text)
    hasNonTextPayload -> ClipboardContent.NonText
    else -> ClipboardContent.Empty
}

/**
 * Read clipboard data, distinguishing empty / non-text / real text.
 * 非文本条目（图片、Uri、Intent 等）的 text 为 null，不能当作字符串 "null" 返回。
 */
fun Context.readClipboardContent(): ClipboardContent {
    val clipboardManager =
        getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            ?: return ClipboardContent.Unavailable
    val clip = try {
        clipboardManager.primaryClip
    } catch (e: SecurityException) {
        AppLog.w(TAG, "readClipboardContent failed", e)
        return ClipboardContent.Unavailable
    } ?: return ClipboardContent.Empty
    if (clip.itemCount == 0) return ClipboardContent.Empty
    val itemResult = runCatching { clip.getItemAt(0) }
    if (itemResult.isFailure) {
        itemResult.exceptionOrNull()?.let { AppLog.w(TAG, "readClipboardContent item failed", it) }
        return ClipboardContent.Unavailable
    }
    val item = itemResult.getOrNull() ?: return ClipboardContent.Empty
    return classifyClipboardItem(
        hasItem = true,
        text = item.text?.toString(),
        hasNonTextPayload = item.uri != null || item.intent != null || item.htmlText != null,
    )
}

/**
 * Write text into clipboard. Returns true only when the system accepted the clip;
 * callers that report success to the user/model must check the result.
 */
fun Context.writeClipboardText(
    text: String,
    sensitive: Boolean = false,
    label: String = "text",
): Boolean {
    val clipboardManager =
        getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    return runCatching {
        val clip = android.content.ClipData.newPlainText(label, text)
        if (sensitive) {
            val extras = android.os.PersistableBundle().apply {
                val key =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        android.content.ClipDescription.EXTRA_IS_SENSITIVE
                    } else {
                        "android.content.extra.IS_SENSITIVE"
                    }
                putBoolean(key, true)
            }
            clip.description.extras = extras
        }
        clipboardManager.setPrimaryClip(clip)
        // Never log the payload: clipboard writes routinely carry passwords/tokens, and
        // logcat is readable via adb and bugreports.
        AppLog.i(TAG, "writeClipboardText: ${text.length} chars (sensitive=$sensitive)")
    }.onFailure {
        AppLog.e(TAG, "writeClipboardText failed (${text.length} chars)", it)
        showToastOnMainThread(getString(R.string.toast_clipboard_write_failed))
    }.isSuccess
}

/**
 * Whether the app has been granted the "Usage access" special permission
 * (android.permission.PACKAGE_USAGE_STATS), required to query screen usage time.
 */
fun Context.hasUsageStatsPermission(): Boolean {
    val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    val mode =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName,
            )
        }
    return mode == AppOpsManager.MODE_ALLOWED
}

/**
 * Open the system "Usage access" settings page so the user can grant the
 * PACKAGE_USAGE_STATS permission manually.
 */
fun Context.openUsageAccessSettings() {
    runCatching {
        startActivity(
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }.onFailure {
        AppLog.e(TAG, "openUsageAccessSettings failed", it)
    }
}

fun Context.openAccessibilitySettings() {
    runCatching {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        AppLog.e(TAG, "openAccessibilitySettings failed", it)
    }
}

/**
 * Open a url
 */
fun Context.openUrl(url: String) {
    AppLog.i(TAG, "openUrl: $url")
    runCatching {
        val intent =
            CustomTabsIntent
                .Builder()
                .setShowTitle(true)
                .build()
        intent.launchUrl(this, url.toUri())
    }.onFailure {
        AppLog.d(TAG, "open url failed", it)
        showToastOnMainThread(getString(R.string.toast_open_url_failed, url))
    }
}

/**
 * 用系统应用打开文件，文件要在 FileProvider 能访问的目录里（如 cacheDir）。
 * 没有应用能处理时抛 ActivityNotFoundException，由调用方提示原因。
 */
fun Context.openFile(file: File) {
    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(intent, null))
}

fun Context.getActivity(): Activity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is Activity) {
            return context
        }
        context = context.baseContext
    }
    return null
}

fun Context.getComponentActivity(): ComponentActivity? {
    var context = this
    while (context is ContextWrapper) {
        if (context is ComponentActivity) {
            return context
        }
        context = context.baseContext
    }
    return null
}

fun Context.exportImage(
    activity: Activity?,
    bitmap: Bitmap,
    fileName: String = "Yao_${System.currentTimeMillis()}.png",
) {
    // 检查存储权限（Android 9及以下需要）
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            if (activity != null) {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1,
                )
            }
            // Report the failure instead of returning as if the image was
            // saved; callers show a failure message on exception.
            throw IOException("Storage permission not granted")
        }
    }

    // 保存到相册
    var outputStream: OutputStream? = null
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10及以上使用MediaStore API
            val contentValues =
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
                }
            val uri =
                contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    ?: error("MediaStore returned no URI for $fileName")
            outputStream = contentResolver.openOutputStream(uri)
                ?: error("Could not open output stream for $fileName")
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)) {
                "Failed to encode image as PNG"
            }
        } else {
            // Android 9及以下直接写入文件
            val imagesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val image = File(imagesDir, fileName)
            outputStream = FileOutputStream(image)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream)) {
                "Failed to encode image as PNG"
            }

            // 通知图库更新
            @Suppress("DEPRECATION") // MediaStore is the modern path; this still works for gallery refresh
            val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
            mediaScanIntent.data = Uri.fromFile(image)
            sendBroadcast(mediaScanIntent)
        }
        AppLog.i(TAG, "Image saved successfully: $fileName")
    } catch (e: IOException) {
        AppLog.e(TAG, "Failed to save image", e)
        throw e
    } catch (e: IllegalStateException) {
        AppLog.e(TAG, "Failed to save image", e)
        throw e
    } finally {
        outputStream?.close()
    }
}

fun Context.exportImageFile(
    activity: Activity?,
    file: File,
    fileName: String = "Yao_${System.currentTimeMillis()}.png",
) {
    // 检查存储权限（Android 9及以下需要）
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            if (activity != null) {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1,
                )
            }
            return
        }
    }

    // 保存到相册
    var outputStream: OutputStream? = null
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10及以上使用MediaStore API
            val contentValues =
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
                }
            val uri =
                contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
                    ?: error("MediaStore returned no URI for $fileName")
            outputStream = contentResolver.openOutputStream(uri)
                ?: error("Could not open output stream for $fileName")
            file.inputStream().copyTo(outputStream)
        } else {
            // Android 9及以下直接写入文件
            val imagesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val image = File(imagesDir, fileName)
            file.copyTo(image, overwrite = true)

            // 通知图库更新
            @Suppress("DEPRECATION") // MediaStore is the modern path; this still works for gallery refresh
            val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE)
            mediaScanIntent.data = Uri.fromFile(image)
            sendBroadcast(mediaScanIntent)
        }
        AppLog.i(TAG, "Image file saved successfully: $fileName")
    } catch (e: IOException) {
        AppLog.e(TAG, "Failed to save image file", e)
        throw e
    } catch (e: IllegalStateException) {
        AppLog.e(TAG, "Failed to save image file", e)
        throw e
    } finally {
        outputStream?.close()
    }
}
