package com.noein360.abcounter

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * アプリから GitHub のイシュー（改善メモ）を書く。
 * ログインは GitHub App のデバイスフロー：アプリに出たコードを GitHub のページで入れて承認する。
 * GitHub App は「このリポジトリのイシューだけ」に絞って登録してあり、トークンの期限切れはオフにしてある。
 */
object GitHub {
    /** GitHub App の Client ID（秘密ではない。登録した GitHub App のページに出ている） */
    const val CLIENT_ID = "Iv23lisYvDneJdNrCRsd"
    const val REPO = "noein360/abcounter"

    private const val PREFS = "abcounter"
    private const val KEY_TOKEN = "ghToken"
    private const val KEY_LOGIN = "ghLogin"

    fun login(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LOGIN, null)
            ?.takeIf { token(ctx) != null }

    private fun token(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)

    fun unlink(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TOKEN).remove(KEY_LOGIN).apply()
    }

    data class DeviceCode(val deviceCode: String, val userCode: String, val uri: String, val interval: Int, val expiresIn: Int)

    /** 1. コードをもらう */
    suspend fun requestCode(): DeviceCode = withContext(Dispatchers.IO) {
        val o = postForm("https://github.com/login/device/code", mapOf("client_id" to CLIENT_ID))
        if (o.has("error")) throw Exception(o.optString("error_description", o.optString("error")))
        DeviceCode(
            o.getString("device_code"), o.getString("user_code"),
            o.optString("verification_uri", "https://github.com/login/device"),
            o.optInt("interval", 5), o.optInt("expires_in", 900),
        )
    }

    /** 2. 承認されるまで待って、トークンを保存する。戻り値は GitHub のユーザー名 */
    suspend fun waitForToken(ctx: Context, dc: DeviceCode, cancelled: () -> Boolean): String = withContext(Dispatchers.IO) {
        var interval = dc.interval
        val until = System.currentTimeMillis() + dc.expiresIn * 1000L
        while (System.currentTimeMillis() < until) {
            delay(interval * 1000L)
            if (cancelled()) throw Exception("取り消した")
            // 承認ページを開いているあいだはアプリが裏に回り、機種の設定によっては通信が止められる。
            // つながらなくても期限まで確かめ続け、アプリに戻ってきたときに連携を終える
            val o = try {
                postForm(
                    "https://github.com/login/oauth/access_token",
                    mapOf(
                        "client_id" to CLIENT_ID,
                        "device_code" to dc.deviceCode,
                        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                    ),
                )
            } catch (e: java.io.IOException) {
                continue
            }
            val token = o.optString("access_token")
            if (token.isNotEmpty()) {
                var login: String? = null
                while (login == null && System.currentTimeMillis() < until) {
                    if (cancelled()) throw Exception("取り消した")
                    try {
                        login = JSONObject(request("GET", "https://api.github.com/user", token, null).second).getString("login")
                    } catch (e: java.io.IOException) {
                        delay(2000)
                    }
                }
                if (login == null) throw Exception("通信できなかった。もう一度やり直して")
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_TOKEN, token).putString(KEY_LOGIN, login).apply()
                return@withContext login
            }
            when (o.optString("error")) {
                "authorization_pending" -> {}
                "slow_down" -> interval = o.optInt("interval", interval + 5)
                "expired_token" -> throw Exception("コードの期限が切れた。もう一度やり直して")
                "access_denied" -> throw Exception("承認されなかった")
                else -> throw Exception(o.optString("error_description", o.optString("error", "連携できなかった")))
            }
        }
        throw Exception("コードの期限が切れた。もう一度やり直して")
    }

    /** イシューを立てる。戻り値はイシューの URL */
    suspend fun createIssue(ctx: Context, title: String, body: String): String = withContext(Dispatchers.IO) {
        val token = token(ctx) ?: throw Exception("GitHub と連携していない")
        val payload = JSONObject().put("title", title).put("body", body).toString()
        val (code, text) = request("POST", "https://api.github.com/repos/$REPO/issues", token, payload)
        when (code) {
            201 -> JSONObject(text).optString("html_url")
            401 -> { unlink(ctx); throw Exception("連携が切れていた。もう一度 GitHub と連携して") }
            403, 404 -> throw Exception("書き込めなかった（GitHub App がこのリポジトリに入っているか確認）")
            else -> throw Exception("送れなかった（$code）")
        }
    }

    /** 改善メモの末尾に付ける、アプリと機種の情報 */
    fun deviceInfo(ctx: Context): String {
        val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
        return "アプリ $v / ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE}"
    }

    private fun postForm(url: String, form: Map<String, String>): JSONObject {
        val body = form.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000; c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
            val s = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "{}"
            return JSONObject(s)
        } finally { c.disconnect() }
    }

    private fun request(method: String, url: String, token: String, json: String?): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15000; c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (json != null) {
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.doOutput = true
                c.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = c.responseCode
            val s = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
            return code to s
        } finally { c.disconnect() }
    }
}
