package com.walker.medicationmanager

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.time.LocalDate

/** Home-screen widget: next dose + today's taken progress. Tap opens the app;
 *  the Taken button marks the next due slot's remaining meds as taken. */
class MedWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) updateWidget(context, appWidgetManager, id)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TAKE_NEXT) {
            val state = Store.load(context)
            val slot = state.nextDueSlot()
            if (slot != null) {
                val today = LocalDate.now()
                state.medsForSlot(slot)
                    .filterNot { state.isTaken(today, it.id, slot) }
                    .forEach { state.setTaken(it.id, slot, true) }
                Store.save(context, state)
                Reminders.dismissCompletedSlots(context, state)
            }
            updateAll(context)
        } else {
            super.onReceive(context, intent)
        }
    }

    companion object {
        const val ACTION_TAKE_NEXT = "com.walker.medicationmanager.TAKE_NEXT"

        fun updateAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, MedWidgetProvider::class.java))
                for (id in ids) updateWidget(context, manager, id)
            } catch (e: Exception) { }
        }

        private fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val state = Store.load(context)
            val views = RemoteViews(context.packageName, R.layout.widget_med)
            val (done, total, _) = state.adherence(LocalDate.now())
            views.setTextViewText(R.id.widget_title, "💊 Medication Manager")
            views.setTextViewText(
                R.id.widget_next,
                if (state.activeMeds().isEmpty()) "No medications yet — tap to add" else nextDoseText(state)
            )
            views.setTextViewText(
                R.id.widget_progress,
                if (total == 0) "Nothing scheduled today" else "Today: $done/$total taken"
            )
            val openIntent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                context, widgetId, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            val nextSlot = state.nextDueSlot()
            views.setTextViewText(
                R.id.widget_take_next,
                if (nextSlot == null) "✓ All taken today" else "✓ Taken — ${nextSlot.label}"
            )
            val takeIntent = Intent(context, MedWidgetProvider::class.java).setAction(ACTION_TAKE_NEXT)
            val takePi = PendingIntent.getBroadcast(
                context, 777, takeIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_take_next, takePi)
            manager.updateAppWidget(widgetId, views)
        }
    }
}
