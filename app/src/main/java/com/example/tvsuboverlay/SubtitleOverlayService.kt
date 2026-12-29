package com.example.tvsuboverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.nio.charset.StandardCharsets

class SubtitleOverlayService : Service() {

    companion object {
        const val ACTION_START = "action_start"
        const val ACTION_STOP = "action_stop"
        const val ACTION_TOGGLE_PAUSE = "action_toggle_pause"
        const val ACTION_SHIFT_MS = "action_shift_ms"
        const val EXTRA_SHIFT_MS = "extra_shift_ms"
        const val PORT = 8765

        @Volatile
        var isRunning = false
        @Volatile
        var isPaused = false
        @Volatile
        var cueCount = 0
        @Volatile
        var offsetMs = 0L
    }

    private var windowManager: WindowManager? = null
    private var subtitleView: TextView? = null
    private var server: SubtitleHttpServer? = null

    private val handler = Handler(Looper.getMainLooper())
    private var cues: List<SubtitleCue> = emptyList()
    private var playbackBaseElapsedMs = 0L
    private var pausedAtMediaMs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            updateSubtitleText()
            handler.postDelayed(this, 150L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat()
        attachOverlayView()
        startHttpServer()
        isRunning = true
        playbackBaseElapsedMs = SystemClock.elapsedRealtime()
        handler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> {
                val nowMedia = currentMediaMs()
                isPaused = !isPaused
                if (isPaused) {
                    pausedAtMediaMs = nowMedia
                } else {
                    playbackBaseElapsedMs = SystemClock.elapsedRealtime() - pausedAtMediaMs
                }
            }
            ACTION_SHIFT_MS -> {
                val delta = intent.getLongExtra(EXTRA_SHIFT_MS, 0L)
                offsetMs += delta
            }
        }
        return START_STICKY
    }

    private fun currentMediaMs(): Long {
        if (isPaused) return pausedAtMediaMs
        return (SystemClock.elapsedRealtime() - playbackBaseElapsedMs).coerceAtLeast(0L)
    }

    private fun updateSubtitleText() {
        val view = subtitleView ?: return
        if (cues.isEmpty()) {
            view.text = "폰/PC 브라우저에서 IP:8765 로 .srt 자막을 전송하세요"
            return
        }
        val t = currentMediaMs() + offsetMs
        val active = cues.firstOrNull { t in it.startMs..it.endMs }
        view.text = active?.text ?: ""
    }

    private fun attachOverlayView() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val tv = TextView(this).apply {
            text = "TvSubOverlay 준비됨"
            setTextColor(Color.WHITE)
            textSize = 28f
            gravity = Gravity.CENTER
            setPadding(36, 16, 36, 16)
            setBackgroundColor(Color.parseColor("#AA000000"))
        }

        val typeFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            typeFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 70
        }

        wm.addView(tv, params)
        subtitleView = tv
    }

    private fun startHttpServer() {
        val http = SubtitleHttpServer(PORT)
        http.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        server = http
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "tvsub_channel",
                "TV Subtitle Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat() {
        val notification: Notification = NotificationCompat.Builder(this, "tvsub_channel")
            .setContentTitle("TvSubOverlay 실행 중")
            .setContentText("포트 $PORT 에서 자막 수신 대기 중")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        isRunning = false
        isPaused = false
        handler.removeCallbacks(ticker)
        server?.stop()
        server = null
        subtitleView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        subtitleView = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private inner class SubtitleHttpServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.POST && session.uri == "/upload") {
                return try {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val rawSrt = files["postData"] ?: session.parms["srt"] ?: ""
                    val decoded = String(rawSrt.toByteArray(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
                    val parsed = SubtitleParser.parseSrt(decoded)
                    cues = parsed
                    cueCount = parsed.size
                    offsetMs = 0L
                    isPaused = false
                    playbackBaseElapsedMs = SystemClock.elapsedRealtime()
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "OK: ${parsed.size} cues loaded")
                } catch (e: Exception) {
                    newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "ERR: ${e.message}")
                }
            }

            val html = """
                <!doctype html>
                <html><head><meta charset="utf-8"><title>TvSubOverlay</title></head>
                <body style="font-family:sans-serif;max-width:640px;margin:40px auto;">
                  <h2>TvSubOverlay SRT 전송</h2>
                  <textarea id="srt" rows="14" style="width:100%;" placeholder="1&#10;00:00:01,000 --> 00:00:04,000&#10;자막 내용"></textarea><br><br>
                  <button onclick="send()">TV로 전송</button>
                  <p id="status"></p>
                  <script>
                    async function send() {
                      const res = await fetch('/upload', {
                        method: 'POST',
                        body: document.getElementById('srt').value
                      });
                      document.getElementById('status').innerText = await res.text();
                    }
                  </script>
                </body></html>
            """.trimIndent()
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        }
    }
}
