package me.rerere.rikkahub.ui.activity

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * C11 regression: `photoURI` was a plain field, so a rotation or process
 * death while the camera was open lost the photo — the result callback had
 * nowhere to send it. The Uri is saved in `onSaveInstanceState` and restored
 * in `onCreate` now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ShortcutHandlerActivityTest {

    private fun shortcutIntent() =
        Intent(Intent.ACTION_VIEW, Uri.parse("rikkahub://shortcut"))

    private fun photoUri(activity: ShortcutHandlerActivity): Uri? {
        val field = ShortcutHandlerActivity::class.java.getDeclaredField("photoURI")
        field.isAccessible = true
        return field.get(activity) as? Uri
    }

    private fun setPhotoUri(activity: ShortcutHandlerActivity, uri: Uri?) {
        val field = ShortcutHandlerActivity::class.java.getDeclaredField("photoURI")
        field.isAccessible = true
        field.set(activity, uri)
    }

    @Test
    fun `photo uri survives recreation`() {
        val uri = Uri.parse("content://me.rerere.rikkahub.fileprovider/cache/shortcut.jpg")
        val controller = Robolectric.buildActivity(ShortcutHandlerActivity::class.java, shortcutIntent())
        controller.setup()
        setPhotoUri(controller.get(), uri)

        val saved = Bundle()
        controller.saveInstanceState(saved)
        controller.pause().stop().destroy()

        val recreated = Robolectric.buildActivity(ShortcutHandlerActivity::class.java, shortcutIntent())
        recreated.setup(saved)
        try {
            assertEquals(uri, photoUri(recreated.get()))
        } finally {
            recreated.pause().stop().destroy()
        }
    }

    @Test
    fun `no saved photo uri stays null after recreation`() {
        val controller = Robolectric.buildActivity(ShortcutHandlerActivity::class.java, shortcutIntent())
        controller.setup()
        val saved = Bundle()
        controller.saveInstanceState(saved)
        controller.pause().stop().destroy()

        val recreated = Robolectric.buildActivity(ShortcutHandlerActivity::class.java, shortcutIntent())
        recreated.setup(saved)
        try {
            assertEquals(null, photoUri(recreated.get()))
        } finally {
            recreated.pause().stop().destroy()
        }
    }
}
