/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.metrolist.android.R
import com.metrolist.android.voice.VoiceCommandActivity

/** Home-screen widget that opens Metrolist's internal voice command. */
class VoiceCommandWidgetReceiver : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pendingIntent =
            PendingIntent.getActivity(
                context,
                REQUEST_VOICE_COMMAND,
                Intent(context, VoiceCommandActivity::class.java)
                    .setAction(VoiceCommandActivity.ACTION_VOICE_COMMAND)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        appWidgetIds.forEach { appWidgetId ->
            val views = RemoteViews(context.packageName, R.layout.widget_voice_command)
            views.setOnClickPendingIntent(R.id.widget_voice_command_root, pendingIntent)
            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    private companion object {
        const val REQUEST_VOICE_COMMAND = 702
    }
}
