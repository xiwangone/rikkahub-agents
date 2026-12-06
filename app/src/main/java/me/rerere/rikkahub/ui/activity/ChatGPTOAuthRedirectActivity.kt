package me.rerere.rikkahub.ui.activity

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import me.rerere.rikkahub.RouteActivity

class ChatGPTOAuthRedirectActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Only accept the declared entry VIEW rikkahub://chatgpt/oauth;
        // other intents finish without opening the settings page. The
        // provider id comes from the callback page query string, so the
        // login returns to the ChatGPT provider it started from.
        val data = intent?.data
        val providerId = data?.getQueryParameter("provider")
        val isValidEntry =
            intent?.action == Intent.ACTION_VIEW &&
                data?.scheme == "rikkahub" &&
                data?.host == "chatgpt" &&
                data?.path == "/oauth" &&
                !providerId.isNullOrBlank()
        if (!isValidEntry) {
            finish()
            return
        }
        startActivity(
            Intent(this, RouteActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(RouteActivity.EXTRA_OPEN_CHATGPT_SETTINGS, true)
                putExtra(RouteActivity.EXTRA_CHATGPT_PROVIDER_ID, providerId)
            },
        )
        finish()
    }
}
