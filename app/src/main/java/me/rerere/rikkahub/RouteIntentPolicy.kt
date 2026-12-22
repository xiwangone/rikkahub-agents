package me.rerere.rikkahub

import android.content.Intent
import me.rerere.rikkahub.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.rikkahub.data.datastore.DEFAULT_GEMINI_OAUTH_PROVIDER_ID
import kotlin.uuid.Uuid

/** Consumes one-shot settings intents and returns destinations in their established priority order. */
internal fun Intent.consumeSettingsRouteDestinations(): List<Screen> = buildList {
    if (getBooleanExtra(RouteActivity.EXTRA_OPEN_CODEX_SETTINGS, false)) {
        add(Screen.SettingProviderDetail(DEFAULT_CODEX_PROVIDER_ID.toString()))
        removeExtra(RouteActivity.EXTRA_OPEN_CODEX_SETTINGS)
    }
    if (getBooleanExtra(RouteActivity.EXTRA_OPEN_CHATGPT_SETTINGS, false)) {
        getStringExtra(RouteActivity.EXTRA_CHATGPT_PROVIDER_ID)
            ?.takeIf { Uuid.parseOrNull(it) != null }
            ?.let { add(Screen.SettingProviderDetail(it)) }
        removeExtra(RouteActivity.EXTRA_OPEN_CHATGPT_SETTINGS)
        removeExtra(RouteActivity.EXTRA_CHATGPT_PROVIDER_ID)
    }
    if (getBooleanExtra(RouteActivity.EXTRA_OPEN_GEMINI_SETTINGS, false)) {
        add(Screen.SettingProviderDetail(DEFAULT_GEMINI_OAUTH_PROVIDER_ID.toString()))
        removeExtra(RouteActivity.EXTRA_OPEN_GEMINI_SETTINGS)
    }
    if (getBooleanExtra(RouteActivity.EXTRA_OPEN_WEB_SERVER_SETTINGS, false)) {
        add(Screen.SettingWebServer)
        removeExtra(RouteActivity.EXTRA_OPEN_WEB_SERVER_SETTINGS)
    }
}
