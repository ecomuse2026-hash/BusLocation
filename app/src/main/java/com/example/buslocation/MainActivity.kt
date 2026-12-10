package com.example.buslocation

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.regex.Pattern

class MainActivity : Activity() {

    private val URL_A = "https://navi.meitetsu-bus.co.jp/mb/DepQR.aspx?p=186611003"
    private val URL_B = "https://navi.meitetsu-bus.co.jp/mb/DepQR.aspx?p=186612003"

    private lateinit var webView: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null

    private val executor = Executors.newFixedThreadPool(2)
    private var currentFuture: Future<*>? = null

    @Volatile private var nextBusHHMM: String? = null
    private val pulsingKeys = mutableSetOf<String>()

    private lateinit var tts: TextToSpeech
    private var ttsReady = false

    private val busPattern: Pattern = Pattern.compile(
        "\u5b9a\u523b[\uff1a:]\\s*(\\d{2}:\\d{2})\\s*(.+?)\\s*\u7cfb\u7d71[\uff1a:]\\s*\\[([^\\]]+)\\]\\s*\u884c\u5148[\uff1a:]\\s*(.+?)(?=\u5b9a\u523b[\uff1a:]|\\z)",
        Pattern.DOTALL
    )
    private val nowPattern: Pattern = Pattern.compile(
        "\\[\\s*(\\d{2}:\\d{2})\\s*\u73fe\u5728\\s*\\]"
    )
    private val tagPattern: Pattern = Pattern.compile("<[^>]*>")
    private val scriptRegex = Regex("(?is)<script.*?</script>")
    private val styleRegex  = Regex("(?is)<style.*?</style>")

    // TTS初期化（retryTextを渡すと、初期化完了後にその文を読み上げる）
    private fun initTts(retryText: String? = null) {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts.language = Locale.JAPAN
                ttsReady = true
                if (retryText != null) {
                    tts.speak(retryText, TextToSpeech.QUEUE_ADD, null, null)
                }
            } else {
                Toast.makeText(this, "TTS初期化失敗($status)", Toast.LENGTH_LONG).show()
            }
        }
    }

    // 読み上げ（失敗したらTTSを作り直して読み直す）
    private fun speakText(text: String) {
        val r = tts.speak(text, TextToSpeech.QUEUE_ADD, null, null)
        if (r != TextToSpeech.SUCCESS) {
            Toast.makeText(this, "TTSエラー($r)：再初期化します", Toast.LENGTH_LONG).show()
            ttsReady = false
            try { tts.shutdown() } catch (e: Throwable) {}
            initTts(text)
        }
    }

    // 行き先ごとの案内文（該当しない行き先はチャイムのみ）
    private fun announcementFor(destination: String): String? = when {
        destination.contains("市民病院") ->
            "まもなく、市民病院行きの、発車時刻です。このバスは一宮駅にとまります。"
        destination.contains("一宮駅") ->
            "まもなく、一宮駅行きの、発車時刻です。"
        destination.contains("木曽川庁舎") ->
            "まもなく、木曽川庁舎行きの、発車時刻です。"
        destination.contains("尾西庁舎") ->
            "まもなく、びさい庁舎行きの、発車時刻です。"
        else -> null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.KITKAT) {
            window.decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE

        initTts()

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                fetchAndPush()
                scheduleNext()
            }
        }
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onDestroy() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
        currentFuture?.cancel(true)
        executor.shutdownNow()
        webView.stopLoading()
        webView.destroy()
        tts.shutdown()
        super.onDestroy()
    }

    private fun scheduleNext() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                fetchAndPush()
                scheduleNext()
            }
        }
        tickRunnable = runnable

        val cal = Calendar.getInstance()
        val msElapsed = cal.get(Calendar.SECOND) * 1000L + cal.get(Calendar.MILLISECOND)
        val msToNextMinute = 60_000L - msElapsed

        val delayMs = if (isHighFrequencyMode(cal)) {
            minOf(10_000L, msToNextMinute)
        } else {
            msToNextMinute
        }

        handler.postAtTime(runnable, SystemClock.uptimeMillis() + delayMs)
    }

    private fun isHighFrequencyMode(cal: Calendar): Boolean {
        val next = nextBusHHMM ?: return false
        val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val nextMinutes = (next.substring(0, 2).toIntOrNull() ?: return false) * 60 +
                          (next.substring(3, 5).toIntOrNull() ?: return false)
        return nextMinutes <= nowMinutes - 1
    }

    private fun fetchAndPush() {
        if (currentFuture?.isDone == false) return
        currentFuture = executor.submit {
            if (Thread.currentThread().isInterrupted) return@submit
            try {
                val futureA = executor.submit(Callable { fetchUrl("A", URL_A) })
                val futureB = executor.submit(Callable { fetchUrl("B", URL_B) })
                val resultA = futureA.get()
                val resultB = futureB.get()

                if (Thread.currentThread().isInterrupted) return@submit

                val cal = Calendar.getInstance()
                val nowTotalSeconds = cal.get(Calendar.HOUR_OF_DAY) * 3600 +
                                      cal.get(Calendar.MINUTE) * 60 +
                                      cal.get(Calendar.SECOND)

                var minTime: String? = null
                val currentKeys = mutableSetOf<String>()
                var chimeNeeded = false
                val announcements = linkedSetOf<String>()
                val unmatched = linkedSetOf<String>()

                for (res in listOf(resultA, resultB)) {
                    val buses = res.optJSONArray("buses") ?: continue
                    for (i in 0 until buses.length()) {
                        val bus         = buses.getJSONObject(i)
                        val status      = bus.optString("status")
                        val depTime     = bus.optString("depTime")
                        val systemNo    = bus.optString("systemNo")
                        val destination = bus.optString("destination")
                        val key = "${depTime}_${destination}_${systemNo}"
                        currentKeys.add(key)

                        if (depTime.isNotEmpty() && (minTime == null || depTime < minTime!!)) {
                            minTime = depTime
                        }

                        val isDeparted = status.contains("\u767a\u8eca\u6e08")
                        val isWaiting  = status.contains("\u767a\u8eca\u5f85\u3061")
                        val depTotalSeconds =
                            (depTime.substring(0, 2).toIntOrNull() ?: 0) * 3600 +
                            (depTime.substring(3, 5).toIntOrNull() ?: 0) * 60
                        val secondsUntil = depTotalSeconds - nowTotalSeconds

                        when {
                            isDeparted -> pulsingKeys.remove(key)
                            isWaiting || secondsUntil <= 60 -> {
                                if (!pulsingKeys.contains(key)) {
                                    chimeNeeded = true
                                    val ann = announcementFor(destination)
                                    if (ann != null) announcements.add(ann) else unmatched.add(destination)
                                }
                                pulsingKeys.add(key)
                            }
                        }

                        bus.put("shouldPulse", pulsingKeys.contains(key) && !isDeparted)
                    }
                }

                pulsingKeys.retainAll(currentKeys)
                nextBusHHMM = minTime

                val result = JSONArray()
                result.put(resultA)
                result.put(resultB)
                val payload = result.toString()

                handler.post {
                    webView.evaluateJavascript(
                        "window.updateBusData(${JSONObject.quote(payload)});", null
                    )
                    if (chimeNeeded) {
                        webView.evaluateJavascript(
                            "window.playChime && window.playChime();", null
                        )
                        if (unmatched.isNotEmpty()) {
                            Toast.makeText(
                                this@MainActivity,
                                "案内文なし: " + unmatched.joinToString(" / "),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        if (announcements.isNotEmpty()) {
                            // チャイム（約1.4秒）が終わってから、各案内を2回ずつ読み上げ
                            handler.postDelayed({
                                if (!ttsReady) {
                                    Toast.makeText(this@MainActivity, "TTS未準備", Toast.LENGTH_LONG).show()
                                } else {
                                    for (text in announcements) {
                                        repeat(2) { speakText(text) }
                                    }
                                }
                            }, 1500)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (Thread.currentThread().isInterrupted) return@submit
                Log.e("BusLocation", "fetch error: ${t.message}")
                handler.post {
                    webView.evaluateJavascript(
                        "window.updateError && window.updateError(${JSONObject.quote(t.message ?: "\u901a\u4fe1\u30a8\u30e9\u30fc")});",
                        null
                    )
                }
            }
        }
    }

    private fun fetchUrl(id: String, urlStr: String): JSONObject {
        val bytes = downloadBytes(urlStr)
        val html = String(bytes, Charset.forName("Shift_JIS"))
        val text = stripTags(html)

        val result = JSONObject()
        result.put("id", id)

        val nowMatcher = nowPattern.matcher(text)
        if (nowMatcher.find()) {
            result.put("updateTime", nowMatcher.group(1))
        }

        if (text.contains("\u672c\u65e5\u306e\u904b\u884c\u3092\u7d42\u4e86")) {
            result.put("finished", true)
        }

        val buses = JSONArray()
        val busMatcher = busPattern.matcher(text)
        while (busMatcher.find()) {
            val bus = JSONObject()
            bus.put("depTime",     busMatcher.group(1))
            bus.put("status",      busMatcher.group(2)?.trim())
            bus.put("systemNo",    busMatcher.group(3)?.trim())
            bus.put("destination", busMatcher.group(4)?.trim())
            buses.put(bus)
        }
        result.put("buses", buses)
        return result
    }

    private fun downloadBytes(urlStr: String): ByteArray {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout    = 10000
        conn.requestMethod  = "GET"
        try {
            conn.connect()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            BufferedInputStream(conn.inputStream).use { inp ->
                var n: Int
                while (inp.read(buf).also { n = it } != -1) out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun stripTags(html: String): String {
        var s = html.replace(scriptRegex, " ")
        s = s.replace(styleRegex, " ")
        s = tagPattern.matcher(s).replaceAll(" ")
        s = s.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;",  "<")
            .replace("&gt;",  ">")
        return s
    }
}
