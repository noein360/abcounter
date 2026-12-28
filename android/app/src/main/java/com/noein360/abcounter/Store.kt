package com.noein360.abcounter

import android.content.Context
import org.json.JSONArray
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/**
 * 記録の写し。記録の本体は画面（WebView）の localStorage にあり、
 * 変わるたびに画面からここへ送られてくる。ウィジェットと通知はここを読む。
 */
object Store {
    private const val PREFS = "abcounter"
    private const val KEY_LOG = "log"
    private const val KEY_GOAL = "weekGoal"

    fun save(context: Context, logJson: String, weekGoal: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_LOG, logJson)
            .putInt(KEY_GOAL, weekGoal.coerceIn(1, 7))
            .apply()
    }

    /** トレーニング中（CounterService）に1セットぶん足す。画面に戻れば画面の記録で上書きされる */
    @Synchronized
    fun append(context: Context, entry: org.json.JSONObject) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY_LOG, "[]")) }.getOrElse { JSONArray() }
        arr.put(entry)
        prefs.edit().putString(KEY_LOG, arr.toString()).apply()
    }

    // ---------- 曜日のメニュー ----------
    private const val KEY_PLAN = "plan"
    private val DEFAULT_PLAN = listOf("roller", "pushup", "squat", "roller", "pushup", "squat", "rest")

    /** 種目。fullName は通知に、shortName は狭いウィジェットに出す */
    enum class Menu(val id: String, val fullName: String, val shortName: String) {
        ROLLER("roller", "腹筋ローラー", "ローラー"),
        PUSHUP("pushup", "腕立て", "腕立て"),
        SQUAT("squat", "スクワット", "スクワット"),
        REST("rest", "休息", "休息"),
    }

    fun savePlan(context: Context, planJson: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PLAN, planJson).apply()
    }

    fun menuOf(context: Context, day: LocalDate = LocalDate.now()): Menu {
        val i = day.dayOfWeek.value - 1  // 月=0
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PLAN, null)
        val id = runCatching { JSONArray(saved).getString(i) }.getOrNull()
        return Menu.entries.find { it.id == id } ?: Menu.entries.first { it.id == DEFAULT_PLAN[i] }
    }

    data class Summary(
        val goal: Int,
        val weekDone: Int,
        val streak: Int,
        val doneToday: Boolean,
        val week: BooleanArray, // 月〜日
        val totalReps: Int,
    )

    fun summary(context: Context, today: LocalDate = LocalDate.now()): Summary {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val goal = prefs.getInt(KEY_GOAL, 2)
        val days = mutableSetOf<LocalDate>()
        var totalReps = 0
        val arr = runCatching { JSONArray(prefs.getString(KEY_LOG, "[]")) }.getOrElse { JSONArray() }
        for (i in 0 until arr.length()) {
            // 壊れた記録が1件あっても、ほかの記録は読めるように1件ずつ
            runCatching {
                val e = arr.getJSONObject(i)
                val d = LocalDate.parse(e.getString("date"))
                days += d
                totalReps += e.optInt("reps", 0)
            }
        }
        // 週は月曜はじまり（画面と同じ）
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val week = BooleanArray(7) { monday.plusDays(it.toLong()) in days }
        val weekDone = week.count { it }
        fun daysIn(weekStart: LocalDate) = (0..6).count { weekStart.plusDays(it.toLong()) in days }
        // 達成した週の連続（今週は達成していれば数える。まだなら先週まで）
        var streak = if (weekDone >= goal) 1 else 0
        var w = monday.minusWeeks(1)
        while (daysIn(w) >= goal && streak < 520) {
            streak++
            w = w.minusWeeks(1)
        }
        return Summary(goal, weekDone, streak, today in days, week, totalReps)
    }
}
