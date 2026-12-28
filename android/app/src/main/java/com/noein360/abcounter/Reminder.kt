package com.noein360.abcounter

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.app.Notification
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** 毎日20時の通知。その日もうやっていたら、または休息の日なら鳴らさない。 */
object Reminder {
    private const val CHANNEL = "reminder"
    private const val NOTIFY_ID = 1
    val TIME: LocalTime = LocalTime.of(20, 0)

    /** 次の20時に ReminderReceiver が呼ばれるように予約する（数分の幅を許して電池にやさしくする） */
    fun schedule(context: Context) {
        val now = LocalDateTime.now()
        var next = LocalDateTime.of(LocalDate.now(), TIME)
        if (!next.isAfter(now)) next = next.plusDays(1)
        val at = next.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val am = context.getSystemService(AlarmManager::class.java)
        am.setWindow(AlarmManager.RTC_WAKEUP, at, 5 * 60 * 1000L, pending(context))
        scheduleMidnight(context)
    }

    /** 日付が変わったらすぐウィジェットの「今日」を切り替えるため、次の0時に MidnightReceiver を呼ぶ */
    fun scheduleMidnight(context: Context) {
        val at = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault())
            .toInstant().toEpochMilli() + 5_000L
        val pi = PendingIntent.getBroadcast(
            context, 2, Intent(context, MidnightReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 起こすほどではないので、画面がついたときでもいい（RTC）
        context.getSystemService(AlarmManager::class.java)
            .setWindow(AlarmManager.RTC, at, 60_000L, pi)
    }

    private fun pending(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "毎日のリマインダー", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply { description = "毎日20時に、まだやっていない日だけ知らせる" }
            )
        }
    }

    /** 今の状況に合わせた文面 */
    fun message(s: Store.Summary): String {
        val left = s.goal - s.weekDone
        return when {
            left <= 0 -> "今週はもう目標達成。やるならボーナス"
            left == 1 -> "今週あと1日で達成" + if (s.streak > 0) "（${s.streak}週つづけて達成中）" else ""
            else -> "今週 ${s.weekDone} / ${s.goal} 日。今日やる？"
        }
    }

    fun notifyIfNeeded(context: Context) {
        val s = Store.summary(context)
        if (s.doneToday) return
        val menu = Store.menuOf(context)
        if (menu == Store.Menu.REST) return
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("今日は${menu.fullName}の日")
            .setContentText(message(s))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, n)
    }

    fun cancelShown(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(NOTIFY_ID)
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminder.notifyIfNeeded(context)
        AbWidget.updateAll(context)
        Reminder.schedule(context)
    }
}

class MidnightReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AbWidget.updateAll(context)
        Reminder.scheduleMidnight(context)
    }
}

/** 再起動やアプリの更新のあとに、予約をかけ直す */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminder.schedule(context)
        AbWidget.updateAll(context)
    }
}
