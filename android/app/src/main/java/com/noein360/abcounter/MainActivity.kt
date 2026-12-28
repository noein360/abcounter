package com.noein360.abcounter

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.VibratorManager
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.launch
import org.json.JSONArray

/**
 * 画面は Web アプリ（assets/index.html）をそのまま使う。
 * Android でしかできないこと（バイブ、画面を消さない、ウィジェット、通知、Google Health）は
 * window.AbNative から呼べるようにしている。
 */
class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private var pageReady = false
    private var pendingAutoStart = false
    private var resumed = false
    // トレーニング（CounterService）の様子を画面に渡す
    private val sessionListener: (String) -> Unit = { s ->
        runOnUiThread { web.evaluateJavascript("window.onNativeSession && window.onNativeSession($s)", null) }
    }
    private val autoStartRunnable = Runnable {
        web.evaluateJavascript("window.autoStart && window.autoStart()", null)
    }

    // WebView にセンサーの値が来ないとき、こちらで読んで渡す
    private var accelOn = false
    private val accelListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val (x, y, z) = Triple(e.values[0], e.values[1], e.values[2])
            web.evaluateJavascript("window.onNativeAccel && window.onNativeAccel($x,$y,$z)", null)
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }
    private fun setAccel(on: Boolean) {
        if (on == accelOn) return
        val sm = getSystemService(android.hardware.SensorManager::class.java)
        if (on) {
            val acc = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) ?: return
            sm.registerListener(accelListener, acc, android.hardware.SensorManager.SENSOR_DELAY_GAME)
        } else sm.unregisterListener(accelListener)
        accelOn = on
    }

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
        const val EXTRA_RESUME = "resume"  // トレーニング中の通知から開いたとき
    }

    private val notifyPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val healthPermission =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
            val ok = granted.containsAll(Health.PERMISSIONS)
            Toast.makeText(this, if (ok) "Google Health と連携した" else "Google Health との連携は許可されなかった", Toast.LENGTH_SHORT).show()
            pushHealthStatus()
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(0xFF111418.toInt())
        // WebView は自分の余白を無視することがあるので、外側の枠で
        // 画面の上下（ステータスバー・ナビゲーションバー）のぶんを空ける
        val frame = FrameLayout(this).apply {
            setBackgroundColor(0xFF111418.toInt())
            addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        setContentView(frame)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            // キーボードが出ているときは、そのぶんも空けて入力欄が隠れないようにする
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        // https://appassets.androidplatform.net/assets/ でアプリ内のファイルを開く（センサーが使える https 扱いになる）
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        // alert() を画面に出す（これがないとエラーが表示されずに黙って戻る）
        web.webChromeClient = android.webkit.WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pushHealthStatus()
                pushOverlayStatus()
                maybeAutoStart()
            }
        }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.addJavascriptInterface(Bridge(), "AbNative")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        // 画面の作り直し（ダークモードの切り替えなど）のときは、勝手に始めない
        pendingAutoStart = savedInstanceState == null &&
            intent?.getBooleanExtra(EXTRA_AUTOSTART, false) == true
        intent?.removeExtra(EXTRA_AUTOSTART)

        CounterService.listener = sessionListener
        handleResume(intent)

        Reminder.ensureChannel(this)
        Reminder.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // アプリが開いたままのときにウィジェットをタップした場合
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleResume(intent)
        val auto = intent.getBooleanExtra(EXTRA_AUTOSTART, false)
        intent.removeExtra(EXTRA_AUTOSTART)
        setIntent(intent)
        if (auto) {
            pendingAutoStart = true
            maybeAutoStart()
        }
    }

    // ページの読み込みが終わり、画面が前に出てから始める（前に出る前だとセンサーの値が来ない）
    private fun maybeAutoStart() {
        if (!pendingAutoStart || !pageReady || !resumed) return
        pendingAutoStart = false
        // タップしていないと WebView が「操作中」にならず、センサーの値が来ないことがあるので、こちらで操作中にする
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.requestFocus()
        // 続けて呼ばれたら、前の予約は取り消して1回だけ始める
        web.removeCallbacks(autoStartRunnable)
        web.postDelayed(autoStartRunnable, 500)
    }

    /** 休み終わりの通知から開いたら、次のセットを始める */
    private fun handleResume(intent: android.content.Intent?) {
        if (intent?.getBooleanExtra(EXTRA_RESUME, false) != true) return
        intent.removeExtra(EXTRA_RESUME)
        if (CounterService.waiting) CounterService.send(this, CounterService.ACTION_RESUME)
    }

    override fun onDestroy() {
        if (CounterService.listener === sessionListener) CounterService.listener = null
        setAccel(false)
        super.onDestroy()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (pageReady) pushOverlayStatus()
        maybeAutoStart()
        AbWidget.updateAll(this)
    }

    // ---------- GitHub（改善メモ） ----------
    private var ghJob: kotlinx.coroutines.Job? = null

    private fun pushGh(o: org.json.JSONObject) = runOnUiThread {
        web.evaluateJavascript("window.onGh && window.onGh($o)", null)
    }

    private fun ghLink() {
        ghJob?.cancel()
        ghJob = lifecycleScope.launch {
            try {
                val dc = GitHub.requestCode()
                // 承認ページで入れるコードを、貼り付けられるようにコピーしておく
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("GitHub のコード", dc.userCode))
                pushGh(org.json.JSONObject().put("phase", "code").put("code", dc.userCode))
                runCatching {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(dc.uri)))
                }
                val login = GitHub.waitForToken(this@MainActivity, dc) { ghJob?.isActive != true }
                pushGh(org.json.JSONObject().put("phase", "linked").put("login", login))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                pushGh(org.json.JSONObject().put("phase", "error").put("message", e.message ?: "連携できなかった"))
            }
        }
    }

    private fun ghIssue(text: String) {
        lifecycleScope.launch {
            val o = org.json.JSONObject().put("phase", "sent")
            try {
                val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: "改善メモ"
                val title = if (first.length > 60) first.take(60) + "…" else first
                val body = text.trim() + "\n\n---\n" + GitHub.deviceInfo(this@MainActivity)
                o.put("ok", true).put("url", GitHub.createIssue(this@MainActivity, title, body))
            } catch (e: Exception) {
                o.put("ok", false).put("message", e.message ?: "送れなかった")
            }
            pushGh(o)
        }
    }

    /** 休み終わりに自動で戻れるか（「他のアプリの上に重ねて表示」の許可）を画面に伝える */
    private fun pushOverlayStatus() {
        val ok = android.provider.Settings.canDrawOverlays(this)
        web.evaluateJavascript("window.onOverlayStatus && window.onOverlayStatus($ok)", null)
    }

    /** 画面に、Google Health と連携できるか・しているかを伝える */
    private fun pushHealthStatus() {
        lifecycleScope.launch {
            val status = when {
                !Health.available(this@MainActivity) -> "unavailable"
                Health.granted(this@MainActivity) -> "granted"
                else -> "not_granted"
            }
            web.evaluateJavascript("window.onHealthStatus && window.onHealthStatus('$status')", null)
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun vibrate(patternJson: String) {
            val arr = runCatching { JSONArray(patternJson) }.getOrNull() ?: return
            // Web の [鳴る, 止まる, 鳴る, ...] を Android の [待つ, 鳴る, 止まる, ...] にする
            val timings = LongArray(arr.length() + 1) { if (it == 0) 0L else arr.optLong(it - 1) }
            if (timings.size < 2) return
            val vib = getSystemService(VibratorManager::class.java).defaultVibrator
            vib.vibrate(VibrationEffect.createWaveform(timings, -1))
        }

        /** 音楽・メディアの音量（Web の音はこの音量で鳴る）。0 なら音が聞こえない */
        @JavascriptInterface
        fun mediaVolume(): Int =
            getSystemService(android.media.AudioManager::class.java)
                .getStreamVolume(android.media.AudioManager.STREAM_MUSIC)

        // ---------- 裏で数えるトレーニング ----------
        @JavascriptInterface
        fun startSession(configJson: String) = CounterService.start(this@MainActivity, configJson)

        @JavascriptInterface
        fun stopSession() = CounterService.send(this@MainActivity, CounterService.ACTION_STOP)

        @JavascriptInterface
        fun resumeSession() = CounterService.send(this@MainActivity, CounterService.ACTION_RESUME)

        /** 裏で数えた記録のうち、画面がまだ取り込んでいないもの（JSON 配列） */
        @JavascriptInterface
        fun takePending(): String = CounterService.takePending(this@MainActivity)

        /** トレーニング中なら今の状態（JSON）、そうでなければ空文字 */
        @JavascriptInterface
        fun sessionState(): String = CounterService.stateJson ?: ""

        /** GitHub と連携していればユーザー名、していなければ空文字 */
        @JavascriptInterface
        fun ghLogin(): String = GitHub.login(this@MainActivity) ?: ""

        @JavascriptInterface
        fun ghLink() = runOnUiThread { this@MainActivity.ghLink() }

        @JavascriptInterface
        fun ghCancel() = runOnUiThread { ghJob?.cancel() }

        @JavascriptInterface
        fun ghUnlink() = GitHub.unlink(this@MainActivity)

        @JavascriptInterface
        fun ghIssue(text: String) = runOnUiThread { this@MainActivity.ghIssue(text) }

        @JavascriptInterface
        fun overlayAllowed(): Boolean = android.provider.Settings.canDrawOverlays(this@MainActivity)

        /** 「他のアプリの上に重ねて表示」の設定画面を開く */
        @JavascriptInterface
        fun openOverlaySettings() = runOnUiThread {
            runCatching {
                startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName"),
                    )
                )
            }
        }

        @JavascriptInterface
        fun startAccel() = runOnUiThread { setAccel(true) }

        @JavascriptInterface
        fun stopAccel() = runOnUiThread { setAccel(false) }

        @JavascriptInterface
        fun keepScreenOn(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        /** 曜日のメニュー（月〜日の7つ）。ウィジェットと通知が「今日は◯◯の日」を出すのに使う */
        @JavascriptInterface
        fun onPlanChanged(planJson: String) = Store.savePlan(this@MainActivity, planJson)

        @JavascriptInterface
        fun onLogChanged(logJson: String, weekGoal: Int) {
            val ctx = this@MainActivity
            Store.save(ctx, logJson, weekGoal)
            AbWidget.updateAll(ctx)
            if (Store.summary(ctx).doneToday) Reminder.cancelShown(ctx)
        }

        @JavascriptInterface
        fun recordSession(startMs: Double, endMs: Double, repsJson: String) {
            val reps = runCatching {
                val a = JSONArray(repsJson); List(a.length()) { a.getInt(it) }
            }.getOrDefault(emptyList())
            if (reps.isEmpty()) return
            lifecycleScope.launch {
                val ok = runCatching {
                    Health.recordSession(this@MainActivity, startMs.toLong(), endMs.toLong(), reps)
                }.getOrDefault(false)
                if (ok) Toast.makeText(this@MainActivity, "Google Health に記録した", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun requestHealthPermission() = runOnUiThread {
            if (Health.available(this@MainActivity)) healthPermission.launch(Health.PERMISSIONS)
            else Toast.makeText(this@MainActivity, "ヘルスコネクトが使えない", Toast.LENGTH_SHORT).show()
        }
    }
}
