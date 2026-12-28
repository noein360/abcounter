package com.noein360.abcounter

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** ホーム画面のウィジェット：今日の種目、今週の達成、連続の週、今日やったか */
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
            val menu = Store.menuOf(context)
            val v = RemoteViews(context.packageName, R.layout.widget)
            v.setTextViewText(R.id.week, "${menu.shortName} ${s.weekDone}/${s.goal}")
            val todayIndex = java.time.LocalDate.now().dayOfWeek.value - 1  // 月=0
            DOTS.forEachIndexed { i, id ->
                val bg = when {
                    s.week[i] -> R.drawable.dot_on
                    i == todayIndex && menu != Store.Menu.REST -> R.drawable.dot_today  // 今日まだ：オレンジの枠
                    else -> R.drawable.dot_off
                }
                v.setInt(id, "setBackgroundResource", bg)
                v.setTextColor(id, if (s.week[i]) 0xFF0B0D10.toInt() else 0xFF9AA5B1.toInt())
            }
            // タップしたら、アプリを開いてそのまま始める
            val start = Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val open = PendingIntent.getActivity(
                context, 1, start,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            v.setOnClickPendingIntent(R.id.root, open)
            return v
        }
    }
}
