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
        const val ACTION_LOAD_SRT = "action_load_srt"
        const val EXTRA_SHIFT_MS = "extra_shift_ms"
        const val EXTRA_SRT_TEXT = "extra_srt_text"
        const val EXTRA_SUB_NAME = "extra_sub_name"
        const val PORT = 8765

        @Volatile
        var isRunning = false
        @Volatile
        var isPaused = false
        @Volatile
        var cueCount = 0
        @Volatile
        var offsetMs = 0L
        @Volatile
        var currentSubtitleName: String = "없음"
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
            ACTION_LOAD_SRT -> {
                val raw = intent.getStringExtra(EXTRA_SRT_TEXT).orEmpty()
                val name = intent.getStringExtra(EXTRA_SUB_NAME) ?: "선택된 자막.srt"
                loadSubtitleText(raw, name)
            }
        }
        return START_STICKY
    }

    private fun loadSubtitleText(raw: String, name: String) {
        val parsed = SubtitleParser.parseSrt(raw)
        cues = parsed
        cueCount = parsed.size
        currentSubtitleName = name
        offsetMs = 0L
        isPaused = false
        playbackBaseElapsedMs = SystemClock.elapsedRealtime()
        subtitleView?.text = if (parsed.isNotEmpty()) {
            "자막 로드됨: $name (${parsed.size}줄)"
        } else {
            "자막을 읽지 못했습니다: $name"
        }
    }

    private fun currentMediaMs(): Long {
        if (isPaused) return pausedAtMediaMs
        return (SystemClock.elapsedRealtime() - playbackBaseElapsedMs).coerceAtLeast(0L)
    }

    private fun updateSubtitleText() {
        val view = subtitleView ?: return
        if (cues.isEmpty()) {
            view.text = "앱에서 .srt 파일을 선택하세요"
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
            .setContentText("자막: $currentSubtitleName")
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
                    loadSubtitleText(decoded, "원격전송.srt")
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "OK: ${cueCount} cues loaded")
                } catch (e: Exception) {
                    newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "ERR: ${e.message}")
                }
            }

            val html = """
                <!doctype html>
                <html><head><meta charset="utf-8"><title>TvSubOverlay</title></head>
                <body style="font-family:sans-serif;max-width:640px;margin:40px auto;">
                  <h2>TvSubOverlay SRT 전송</h2>
                  <input type="file" id="fileInput" accept=".srt,.txt"><br><br>
                  <textarea id="srt" rows="12" style="width:100%;"></textarea><br><br>
                  <button onclick="send()">TV로 전송</button>
                  <p id="status"></p>
                  <script>
                    document.getElementById('fileInput').addEventListener('change', async (e) => {
                      const f = e.target.files[0];
                      if (f) document.getElementById('srt').value = await f.text();
                    });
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
