package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon as AndroidIcon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import me.rerere.rikkahub.R

abstract class RikkaHubTileService : TileService() {
    protected abstract val tileLabel: Int
    protected abstract val tileIcon: Int
    protected abstract val openVoice: Boolean

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = getString(tileLabel)
            icon = AndroidIcon.createWithResource(this@RikkaHubTileService, tileIcon)
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { launchEntry() }
        } else {
            launchEntry()
        }
    }

    // API 34 以下的回退分支只能用已废弃的 Intent 重载。
    @Suppress("StartActivityAndCollapseDeprecated")
    private fun launchEntry() {
        val intent = Intent(this, WidgetActionActivity::class.java)
            .putExtra(WidgetActionActivity.EXTRA_OPEN_VOICE, openVoice)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                if (openVoice) 4102 else 4101,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            startActivityAndCollapse(intent)
        }
    }
}

class NewChatTileService : RikkaHubTileService() {
    override val tileLabel: Int = R.string.qs_new_chat
    override val tileIcon: Int = R.drawable.ic_qs_chat
    override val openVoice: Boolean = false
}

class VoiceInputTileService : RikkaHubTileService() {
    override val tileLabel: Int = R.string.qs_voice_input
    override val tileIcon: Int = R.drawable.ic_qs_voice
    override val openVoice: Boolean = true
}
