package me.rerere.rikkahub.ui.activity

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.utils.InternalShareHandoff
import java.io.File

class ShortcutHandlerActivity : ComponentActivity() {
    private var photoURI: Uri? = null

    companion object {
        private const val KEY_PHOTO_URI = "shortcut_photo_uri"
    }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            if (isGranted) {
                launchCamera()
            } else {
                finish()
            }
        }

    private val takePictureLauncher =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
            if (success) {
                photoURI?.let {
                    val intent =
                        Intent(this, RouteActivity::class.java).apply {
                            action = Intent.ACTION_SEND
                            putExtra(Intent.EXTRA_STREAM, it)
                            // 照片引用指向自身 provider：附一次性进程内令牌，
                            // 与外部发送方伪造的同形引用区分。
                            putExtra(
                                InternalShareHandoff.EXTRA_TOKEN,
                                InternalShareHandoff.register(it.toString()),
                            )
                        }
                    startActivity(intent)
                }
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The camera result is delivered to the recreated activity, but the field
        // holding its target Uri is not: without restoring it here, a rotation
        // or process death while the camera is open loses the photo.
        photoURI = savedInstanceState?.getString(KEY_PHOTO_URI)?.toUri() ?: photoURI
        if (savedInstanceState != null) {
            // Recreated mid-flow (permission/camera already in flight): the
            // pending result is re-delivered to the launcher, so do not restart
            // the permission/camera flow on top of it.
            return
        }
        // 只接受 manifest 里声明的快捷方式入口 VIEW rikkahub://shortcut，
        // 其他 action 或 data 直接结束，不拉起相机授权。
        val data = intent?.data
        if (intent?.action != Intent.ACTION_VIEW || data?.scheme != "rikkahub" || data?.host != "shortcut") {
            finish()
            return
        }
        requestPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        photoURI?.let { outState.putString(KEY_PHOTO_URI, it.toString()) }
    }

    private fun launchCamera() {
        val imageFile = File(cacheDir, "shortcut_camera_image_${System.currentTimeMillis()}.jpg")
        photoURI = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", imageFile)
        photoURI?.let {
            takePictureLauncher.launch(it)
        } ?: finish()
    }
}
