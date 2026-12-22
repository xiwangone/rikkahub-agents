package me.rerere.rikkahub.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import me.rerere.rikkahub.R

class RikkaHubWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { id -> manager.updateAppWidget(id, createViews(context, id)) }
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, javaClass))
            .forEach { AppWidgetManager.getInstance(context).updateAppWidget(it, createViews(context, it)) }
    }

    private fun createViews(context: Context, widgetId: Int): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_rikkahub)
        views.setOnClickPendingIntent(R.id.widget_new_chat, trampoline(context, widgetId, 1, false))
        views.setOnClickPendingIntent(R.id.widget_voice, trampoline(context, widgetId, 2, true))
        views.setOnClickPendingIntent(
            R.id.widget_recent,
            trampoline(context, widgetId, 3, false, recent = true),
        )
        views.setContentDescription(R.id.widget_new_chat, context.getString(R.string.widget_new_chat))
        views.setContentDescription(R.id.widget_voice, context.getString(R.string.widget_voice_input))
        views.setContentDescription(R.id.widget_recent, context.getString(R.string.widget_recent_chat))
        return views
    }

    private fun trampoline(
        context: Context,
        widgetId: Int,
        action: Int,
        voice: Boolean,
        recent: Boolean = false,
    ): PendingIntent =
        PendingIntent.getActivity(
            context,
            widgetId * 10 + action,
            Intent(context, WidgetActionActivity::class.java)
                .putExtra(WidgetActionActivity.EXTRA_OPEN_VOICE, voice)
                .putExtra(WidgetActionActivity.EXTRA_OPEN_RECENT, recent),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
