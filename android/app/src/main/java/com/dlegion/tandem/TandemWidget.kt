package com.dlegion.tandem

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Home-screen widget: is the iPhone connected, its battery, unread texts and missed calls. */
class TandemWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray): Unit = CrashReporter.guard { update(ctx) }

    companion object {
        private var last: String? = null

        /** Redraws every Tandem widget. Cheap; skipped when nothing changed. */
        fun update(ctx: Context): Unit = CrashReporter.guard {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, TandemWidget::class.java))
            if (ids.isEmpty()) return

            val direct = Hub.direct.status.value
            val server = Hub.client.state.value
            val battery = Hub.direct.battery.value
            val status = when {
                direct == DirectLink.Status.CONNECTED -> "Connected nearby"
                server.link == Link.CONNECTED && server.phone != null -> "Connected via home server"
                server.link == Link.CONNECTED -> "Server on · iPhone away"
                server.link == Link.PAUSED || direct == DirectLink.Status.WAITING -> "Looking for your iPhone"
                else -> "Not connected"
            }
            val unread = Hub.client.messages.value.count { it.incoming && !it.read }
            val missed = CallLog.unseenMissed()
            val counts = listOfNotNull(
                "$unread unread".takeIf { unread > 0 },
                "$missed missed".takeIf { missed > 0 },
            ).joinToString(" · ").ifEmpty { "All caught up" }
            val batteryText = battery?.let { "$it%" } ?: ""

            val key = "$status|$counts|$batteryText"
            if (key == last) return
            last = key

            val views = RemoteViews(ctx.packageName, R.layout.widget_tandem).apply {
                setTextViewText(R.id.widget_status, status)
                setTextViewText(R.id.widget_counts, counts)
                setTextViewText(R.id.widget_battery, batteryText)
                setOnClickPendingIntent(
                    R.id.widget_root,
                    PendingIntent.getActivity(
                        ctx, 501, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
            }
            mgr.updateAppWidget(ids, views)
        }
    }
}
