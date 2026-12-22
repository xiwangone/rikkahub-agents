package me.rerere.rikkahub.widget

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.koin.android.ext.android.inject
import kotlin.uuid.Uuid

/** Resolves a widget action off the main thread, then delegates navigation to RouteActivity. */
class WidgetActionActivity : ComponentActivity() {
    private val conversationRepository by inject<ConversationRepository>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val openVoice = intent.getBooleanExtra(EXTRA_OPEN_VOICE, false)
        val openRecent = intent.getBooleanExtra(EXTRA_OPEN_RECENT, false)
        lifecycleScope.launch {
            val conversationId = if (openRecent) {
                val recentId = conversationRepository.getMostRecentlyUpdatedConversationId()
                val parsedId = recentId?.let { Uuid.parseOrNull(it) }
                val exists = parsedId?.let { conversationRepository.existsConversationById(it) } == true
                recentConversationTarget(recentId, exists) ?: Uuid.random().toString()
            } else {
                Uuid.random().toString()
            }
            startActivity(
                Intent(this@WidgetActionActivity, RouteActivity::class.java)
                    .putExtra(EXTRA_CONVERSATION_ID, conversationId)
                    .putExtra(EXTRA_WIDGET_CONVERSATION, true)
                    .putExtra(EXTRA_START_DICTATION, openVoice)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            finish()
        }
    }

    companion object {
        const val EXTRA_CONVERSATION_ID = "conversationId"
        const val EXTRA_START_DICTATION = "rikkahub_start_dictation"
        const val EXTRA_WIDGET_CONVERSATION = "rikkahub_widget_conversation"
        const val EXTRA_OPEN_VOICE = "rikkahub_widget_open_voice"
        const val EXTRA_OPEN_RECENT = "rikkahub_widget_open_recent"
    }
}
