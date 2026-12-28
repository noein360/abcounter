package com.noein360.abcounter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import kotlin.coroutines.resume
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * トレーニングを裏で進める。画面を消しても、ほかのアプリを使っていても動く。
 * 数え方は Web 版（index.html の countSet）と同じ：
 *   重力の向き（加速度の低域）を取り、構えたときの向きからの角度が
 *   swing 度以上増えて、そこから swing 度以上戻ったら1回。
 * 休みが終わったら通知で知らせ、画面に戻って「次のセットへ」（または通知をタップ）で次のセットに進む。
 */
class CounterService : Service() {

    data class Config(val target: Int, val sets: Int, val rest: Int, val swing: Double, val sound: Boolean,
                      val ex: String = "roller", val name: String = "腹筋ローラー", val maxSwing: Double = 90.0)

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_RESUME = "resume"

        private const val CH_SESSION_OLD = "session"   // 1つ前の版の通知（サイレント扱いで、上のバーにアイコンが出なかった）
        private const val CH_SESSION = "session2"
        private const val CH_REST = "rest_end"
        private const val ID_ONGOING = 10
        private const val ID_REST = 11
        private const val PREFS = "abcounter"
        private const val KEY_PENDING = "pendingSets"

        // 低域フィルタ。Web 版の「1回ごとに 0.15 ずつ寄せる」を 50 回/秒のときと同じ速さになるよう時間で決める。
        // 画面を消すとセンサーの値の届く間隔が変わる機種があるので、回数ではなく測った時刻で計算する
        private val TAU = -0.02 / Math.log(0.85)   // 約0.12秒
        private const val COUNTDOWN = 8         // 構えるまでの秒数

        /** 動いているあいだの最新の状態（JSON）。止まっていれば null */
        @Volatile var stateJson: String? = null
            private set
        /** 休みが終わって、次のセットを待っているところか */
        @Volatile var waiting = false
            private set
        /** 画面への知らせ先（MainActivity が設定する） */
        @Volatile var listener: ((String) -> Unit)? = null

        fun start(ctx: Context, configJson: String) {
            val i = Intent(ctx, CounterService::class.java).setAction(ACTION_START).putExtra("config", configJson)
            ctx.startForegroundService(i)
        }

        fun send(ctx: Context, action: String) {
            if (stateJson == null) return
            ctx.startService(Intent(ctx, CounterService::class.java).setAction(action))
        }

        /** 画面がまだ取り込んでいない記録を渡して、空にする */
        @Synchronized
        fun takePending(ctx: Context): String {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = p.getString(KEY_PENDING, "[]") ?: "[]"
            p.edit().remove(KEY_PENDING).commit()
            return s
        }

        @Synchronized
        private fun addPending(ctx: Context, e: JSONObject) {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = runCatching { JSONArray(p.getString(KEY_PENDING, "[]")) }.getOrElse { JSONArray() }
            arr.put(e)
            p.edit().putString(KEY_PENDING, arr.toString()).commit()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private var job: Job? = null
    private var stop = false
    private var resumeSignal: CompletableDeferred<Unit>? = null
    private var finishSet: (() -> Unit)? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var cfg = Config(10, 3, 90, 15.0, true)
    private var lastNotifyKey = ""
    private var ongoing: Notification? = null

    // ---------- センサー ----------
    private var grav: DoubleArray? = null
    private var base: DoubleArray? = null
    private var lastTs = 0L
    /** 角度と、その値をセンサーが測った時刻（ミリ秒） */
    private var onAngle: ((Double, Long) -> Unit)? = null
    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val v = doubleArrayOf(e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble())
            val g = grav
            val dt = ((e.timestamp - lastTs) / 1e9).coerceIn(0.0, 1.0)
            lastTs = e.timestamp
            grav = if (g == null) v else {
                val alpha = 1 - exp(-dt / TAU)
                DoubleArray(3) { g[it] + alpha * (v[it] - g[it]) }
            }
            onAngle?.invoke(angleFromBase(), e.timestamp / 1_000_000)
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun angleBetween(a: DoubleArray, b: DoubleArray): Double {
        val n = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]) * sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
        if (n == 0.0) return 0.0
        val c = ((a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / n).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(c))
    }

    private fun angleFromBase(): Double {
        val g = grav ?: return 0.0
        val b = base ?: return 0.0
        return angleBetween(g, b)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                ensureChannels()
                // startForegroundService で呼ばれたら、必ず通知を出して前面のサービスにする
                goForeground(ongoing ?: buildOngoing("準備中", null))
                if (job == null) {
                    cfg = parseConfig(intent.getStringExtra("config"))
                    begin()
                }
            }
            ACTION_STOP -> requestStop()
            ACTION_RESUME -> resumeSignal?.complete(Unit)
            else -> if (job == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun parseConfig(json: String?): Config = runCatching {
        val o = JSONObject(json ?: "{}")
        Config(
            target = o.optInt("target", 10).coerceIn(1, 100),
            sets = o.optInt("sets", 3).coerceIn(1, 10),
            rest = o.optInt("rest", 90).coerceIn(10, 600),
            swing = o.optDouble("swing", 15.0).coerceIn(5.0, 90.0),
            sound = o.optBoolean("sound", true),
            ex = o.optString("ex", "roller"),
            name = o.optString("name", "腹筋ローラー"),
            // これより大きい動きはポケットの出し入れとみなす
            maxSwing = o.optDouble("maxSwing", 90.0).coerceIn(30.0, 170.0),
        )
    }.getOrDefault(Config(10, 3, 90, 15.0, true))

    private fun goForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                startForeground(ID_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
            } catch (e: Exception) {
                // 機種によって「健康」の種類が使えないときの予備
                startForeground(ID_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else {
            startForeground(ID_ONGOING, n)
        }
    }

    private fun begin() {
        stop = false
        grav = null
        base = null
        lastTs = 0L
        // 画面を消しても CPU とセンサーが止まらないように（最長2時間で自動的に外れる）
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "abcounter:session")
            .apply { acquire(2 * 60 * 60 * 1000L) }
        val sm = getSystemService(SensorManager::class.java)
        // 画面が消えていても値を溜めずにすぐ届けてもらう（起こす種類のセンサーがあればそちら）
        (sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))?.let {
            sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME, 0)
        }
        job = scope.launch { runSession() }
    }

    private suspend fun runSession() {
        val startedAt = System.currentTimeMillis()
        val done = mutableListOf<Int>()
        var error: String? = null
        try {
            for (i in 0 until 100) { if (grav != null || stop) break; delay(50) }
            if (grav == null && !stop) { error = "センサーの値が来ない"; return }
            var s = 1
            while (s <= cfg.sets && !stop) {
                for (t in COUNTDOWN downTo 1) {
                    if (stop) break
                    post("countdown", s, remain = t)
                    delay(1000)
                }
                if (stop) break
                post("still", s)
                waitStill()
                base = grav?.copyOf()
                vGo()
                post("count", s, count = 0)
                val (reps, range) = countSet(s)
                if (reps > 0) { done += reps; record(reps, range) }
                if (stop) break
                if (s < cfg.sets) {
                    vSetDone()
                    val endAt = System.currentTimeMillis() + cfg.rest * 1000L
                    while (!stop) {
                        val left = endAt - System.currentTimeMillis()
                        if (left <= 0) break
                        post("rest", s, remain = ((left + 999) / 1000).toInt(), restEnd = endAt)
                        delay(min(left, 500L))
                    }
                    if (stop) break
                    // 休みが終わったら、戻ってくるのを待たずに次のセットのカウントダウンに入る
                    vRestEnd()
                    bringBack()
                } else {
                    vAllDone()
                }
                s++
            }
        } finally {
            finish(startedAt, done, error)
        }
    }

    /** スマホの向きが0.6秒ほど変わらなくなるまで待つ（最大3秒） */
    private suspend fun waitStill() {
        var ref = grav?.copyOf() ?: return
        var since = SystemClock.uptimeMillis()
        val until = since + 3000
        while (SystemClock.uptimeMillis() < until && !stop) {
            delay(100)
            val g = grav ?: continue
            if (angleBetween(g, ref) > 3) { ref = g.copyOf(); since = SystemClock.uptimeMillis() }
            else if (SystemClock.uptimeMillis() - since > 600) return
        }
    }

    /** 1セットぶん数える。目標の回数に届くか、やめると終わる */
    private suspend fun countSet(set: Int): Pair<Int, Int> = suspendCancellableCoroutine { cont ->
        var reps = 0
        var up = false
        var low = Double.POSITIVE_INFINITY
        var peak = Double.NEGATIVE_INFINITY
        var lastRep = 0L
        var range = 0.0
        var finished = false
        val swing = cfg.swing
        val fin = {
            if (!finished) {
                finished = true
                onAngle = null
                finishSet = null
                cont.resume(reps to range.roundToInt())
            }
        }
        finishSet = fin
        onAngle = { a, now ->
            if (stop) fin()
            else if (!up) {
                low = min(low, a)
                if (a > low + swing) { up = true; peak = a }
            } else {
                peak = max(peak, a)
                if (a < peak - swing && peak - low > cfg.maxSwing) {
                    up = false; low = a   // ポケットの出し入れは数えない
                } else if (a < peak - swing && now - lastRep > 700) {
                    range = max(range, peak - low)
                    up = false; low = a; lastRep = now; reps++
                    post("count", set, count = reps)
                    vRep(reps)
                    if (reps >= cfg.target) { onAngle = null; main.postDelayed({ fin() }, 300) }
                }
            }
        }
        cont.invokeOnCancellation { onAngle = null; finishSet = null }
    }

    /** 休みが終わったあと、画面に戻って「次のセットへ」を押すか通知をタップするまで待つ */
    private suspend fun waitResume(set: Int) {
        val d = CompletableDeferred<Unit>()
        resumeSignal = d
        waiting = true
        post("wait", set)
        showRestEnd(set)
        bringBack()
        if (!stop) d.await()
        resumeSignal = null
        waiting = false
        getSystemService(NotificationManager::class.java).cancel(ID_REST)
    }

    /**
     * 休み終わりに、ほかのアプリを使っていたらこのアプリの画面を前に出す
     * （「他のアプリの上に重ねて表示」が許可されているときだけできる）。
     * 画面が消えているときは何もしない。次のセットはどちらでも勝手に始まる。
     */
    private fun bringBack() {
        if (stop || !Settings.canDrawOverlays(this)) return
        if (!getSystemService(PowerManager::class.java).isInteractive) return
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        }
    }

    private fun requestStop() {
        if (job == null) return
        stop = true
        buzz(300)
        finishSet?.invoke()
        resumeSignal?.complete(Unit)
    }

    /** 1セットの記録を残す。画面にはあとで渡し、ウィジェットにはすぐ反映する */
    private fun record(reps: Int, range: Int) {
        val e = JSONObject()
            .put("date", LocalDate.now().toString())
            .put("time", Instant.now().toString())
            .put("reps", reps)
            .put("range", range)
            .put("ex", cfg.ex)
        addPending(this, e)
        Store.append(this, e)
        AbWidget.updateAll(this)
        if (Store.summary(this).doneToday) Reminder.cancelShown(this)
    }

    private fun finish(startedAt: Long, done: List<Int>, error: String?) {
        onAngle = null
        finishSet = null
        getSystemService(SensorManager::class.java).unregisterListener(sensorListener)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        waiting = false
        getSystemService(NotificationManager::class.java).cancel(ID_REST)
        val end = JSONObject()
            .put("phase", "end")
            .put("ex", cfg.ex)
            .put("done", JSONArray(done))
            .put("startedAt", startedAt)
            .put("endedAt", System.currentTimeMillis())
        if (error != null) end.put("message", error)
        stateJson = null
        listener?.invoke(end.toString())
        val endedAt = System.currentTimeMillis()
        if (done.isNotEmpty() && scope.isActive) {
            scope.launch {
                val ok = runCatching { Health.recordSession(this@CounterService, startedAt, endedAt, done, cfg.name) }
                    .getOrDefault(false)
                if (ok) Toast.makeText(this@CounterService, "Google Health に記録した", Toast.LENGTH_SHORT).show()
                shutdown()
            }
        } else {
            shutdown()
        }
    }

    private fun shutdown() {
        job = null
        ongoing = null
        lastNotifyKey = ""
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        getSystemService(SensorManager::class.java).unregisterListener(sensorListener)
        wakeLock?.let { if (it.isHeld) it.release() }
        scope.cancel()
        stateJson = null
        waiting = false
        super.onDestroy()
    }

    // ---------- 画面と通知への知らせ ----------
    private fun post(phase: String, set: Int, count: Int = -1, remain: Int = -1, restEnd: Long = 0) {
        val o = JSONObject()
            .put("phase", phase)
            .put("ex", cfg.ex)
            .put("set", set)
            .put("sets", cfg.sets)
            .put("target", cfg.target)
            .put("count", count)
            .put("remain", remain)
        val s = o.toString()
        stateJson = s
        listener?.invoke(s)
        updateOngoing(phase, set, count, remain, restEnd)
    }

    private fun updateOngoing(phase: String, set: Int, count: Int, remain: Int, restEnd: Long) {
        val head = "$set/${cfg.sets}セット"
        val (text, chrono) = when (phase) {
            "countdown" -> "$head　構えて $remain" to null
            "still" -> head to null
            "count" -> "$head　$count 回" to null
            "rest" -> "休み　次は ${set + 1}/${cfg.sets}セット" to restEnd
            "wait" -> "休み終わり。タップして次のセットへ" to null
            else -> head to null
        }
        // 休みの残りは通知の側で数えるので、同じ内容なら出し直さない
        val key = "$phase|$text|$chrono"
        if (key == lastNotifyKey) return
        lastNotifyKey = key
        val n = buildOngoing(text, chrono)
        ongoing = n
        getSystemService(NotificationManager::class.java).notify(ID_ONGOING, n)
    }

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_SESSION_OLD) != null) nm.deleteNotificationChannel(CH_SESSION_OLD)
        if (nm.getNotificationChannel(CH_SESSION) == null) {
            // 「通常」の重要度にして上のバーにアイコンを出す。音とバイブは出さない
            nm.createNotificationChannel(
                NotificationChannel(CH_SESSION, "トレーニング中", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "トレーニング中の回数と休みの残り時間"
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
        if (nm.getNotificationChannel(CH_REST) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH_REST, "休み終わり", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "休みが終わったら知らせる（音とバイブはアプリが鳴らす）"
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
    }

    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        this, 3,
        Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_RESUME, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun buildOngoing(text: String, chronoEnd: Long?): Notification {
        val stopPi = PendingIntent.getService(
            this, 4, Intent(this, CounterService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(this, CH_SESSION)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(cfg.name)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent())
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_notify), "やめる", stopPi).build()
            )
        if (chronoEnd != null) {
            b.setUsesChronometer(true).setChronometerCountDown(true).setWhen(chronoEnd).setShowWhen(true)
        } else {
            b.setShowWhen(false)
        }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    private fun showRestEnd(set: Int) {
        val n = Notification.Builder(this, CH_REST)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("休み終わり")
            .setContentText("タップして次のセットへ（${set + 1}/${cfg.sets}セット）")
            .setContentIntent(openIntent())
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .build()
        getSystemService(NotificationManager::class.java).notify(ID_REST, n)
    }

    // ---------- バイブと音（Web 版の V と同じ鳴らし方） ----------
    private fun vRep(n: Int) {
        if (n % 5 == 0) { buzz(250, 120, 250); beep(listOf(1320 to 120, 1320 to 120)) }
        else { buzz(250); beep(listOf(880 to 120)) }
    }
    private fun vGo() { buzz(60, 80, 60); beep(listOf(660 to 80, 990 to 120), 40) }
    private fun vSetDone() { buzz(500, 150, 500); beep(listOf(990 to 200, 1320 to 400), 60) }
    private fun vRestEnd() { buzz(200, 100, 200, 100, 200); beep(listOf(880 to 150, 880 to 150, 1320 to 300)) }
    private fun vAllDone() { buzz(800, 200, 800, 200, 800); beep(listOf(990 to 200, 1320 to 200, 1760 to 500), 60) }

    /** [鳴る, 止まる, 鳴る, ...]（ミリ秒） */
    private fun buzz(vararg pattern: Long) {
        val timings = LongArray(pattern.size + 1) { if (it == 0) 0L else pattern[it - 1] }
        runCatching {
            getSystemService(VibratorManager::class.java).defaultVibrator
                .vibrate(VibrationEffect.createWaveform(timings, -1))
        }
    }
    private fun buzz(ms: Int) = buzz(ms.toLong())
    private fun buzz(a: Int, b: Int, c: Int) = buzz(a.toLong(), b.toLong(), c.toLong())
    private fun buzz(a: Int, b: Int, c: Int, d: Int, e: Int) =
        buzz(a.toLong(), b.toLong(), c.toLong(), d.toLong(), e.toLong())

    /** 矩形波のピッ。tones は (周波数Hz, 長さms)、gap は音と音のあいだ ms */
    private fun beep(tones: List<Pair<Int, Int>>, gap: Int = 90) {
        if (!cfg.sound) return
        runCatching {
            val rate = 44100
            val lens = tones.map { rate * it.second / 1000 }
            val gapLen = rate * gap / 1000
            val total = lens.sum() + gapLen * (tones.size - 1) + rate / 50
            val buf = ShortArray(total)
            var pos = 0
            tones.forEachIndexed { i, (freq, _) ->
                val n = lens[i]
                val period = rate.toDouble() / freq
                val rampUp = rate / 100      // 10ms
                val rampDown = rate / 50     // 20ms
                for (k in 0 until n) {
                    val env = when {
                        k < rampUp -> k.toDouble() / rampUp
                        k > n - rampDown -> (n - k).toDouble() / rampDown
                        else -> 1.0
                    }
                    val sq = if ((k % period) < period / 2) 1.0 else -1.0
                    buf[pos + k] = (sq * env * 0.35 * Short.MAX_VALUE).toInt().toShort()
                }
                pos += n + gapLen
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(buf.size * 2)
                .build()
            track.write(buf, 0, buf.size)
            track.play()
            val ms = total * 1000L / rate + 200
            main.postDelayed({ runCatching { track.stop() }; track.release() }, ms)
        }
    }
}
