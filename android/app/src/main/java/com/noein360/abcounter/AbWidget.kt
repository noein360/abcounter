package com.noein360.abcounter

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** ホーム画面のウィジェット：今週の達成、連続の週、今日やったか */
class AbWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, views(context)) }
    }

    companion object {
        private val DOTS = intArrayOf(R.id.d0, R.id.d1, R.id.d2, R.id.d3, R.id.d4, R.id.d5, R.id.d6)

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, AbWidget::class.java))
            if (ids.isEmpty()) return
            val v = views(context)
            ids.forEach { manager.updateAppWidget(it, v) }
        }

        private fun views(context: Context): RemoteViews {
            val s = Store.summary(context)
            val v = RemoteViews(context.packageName, R.layout.widget)
            v.setTextViewText(R.id.week, "今週 ${s.weekDone} / ${s.goal} 日")
            v.setTextViewText(R.id.streak, if (s.streak > 0) "${s.streak}週つづけて達成" else "")
            v.setTextViewText(R.id.today, if (s.doneToday) "今日はやった" else "今日はまだ")
            v.setInt(R.id.today, "setBackgroundResource",
                if (s.doneToday) R.drawable.pill_on else R.drawable.pill_off)
            v.setTextColor(R.id.today, if (s.doneToday) 0xFF0B0D10.toInt() else 0xFFE8ECF1.toInt())
            DOTS.forEachIndexed { i, id ->
                v.setInt(id, "setBackgroundResource", if (s.week[i]) R.drawable.dot_on else R.drawable.dot_off)
                v.setTextColor(id, if (s.week[i]) 0xFF0B0D10.toInt() else 0xFF9AA5B1.toInt())
            }
            val open = PendingIntent.getActivity(
                context, 1, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            v.setOnClickPendingIntent(R.id.root, open)
            return v
        }
    }
}
