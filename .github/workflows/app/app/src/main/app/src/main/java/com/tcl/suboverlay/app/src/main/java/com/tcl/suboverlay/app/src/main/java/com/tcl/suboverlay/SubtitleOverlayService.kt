package com.tcl.suboverlay

import android.app.*
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.*
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import fi.iki.elonen.NanoHTTPD
import java.io.File

class SubtitleOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleView: TextView
    private lateinit var layoutParams: WindowManager.LayoutParams
    private var webServer: RemoteWebServer? = null

    private val handler = Handler(Looper.getMainLooper())
    private var subtitles: List<SubItem> = emptyList()
    private var isPlaying = false
    private var currentPosMs = 0L
    private var lastTickTime = 0L
    private var offsetMs = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (isPlaying) {
                val now = SystemClock.elapsedRealtime()
                currentPosMs += (now - lastTickTime)
                lastTickTime = now
                updateSubtitleText()
            }
            handler.postDelayed(this, 80)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        setupOverlayView()
        webServer = RemoteWebServer(8080).apply { start() }
        handler.post(tickRunnable)
    }

    private fun startForegroundNotification() {
        val channelId = "sub_overlay_channel"
        val channel = NotificationChannel(channelId, "외부자막", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("외부자막 실행 중")
            .setContentText("스마트폰에서 :8080 포트로 접속하세요.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        startForeground(1, notification)
    }

    private fun setupOverlayView() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        subtitleView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setShadowLayer(6f, 2f, 2f, Color.BLACK)
            setPadding(40, 12, 40, 12)
            text = ""
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 90
        }
        windowManager.addView(subtitleView, layoutParams)
    }

    private fun updateSubtitleText() {
        val target = currentPosMs + offsetMs
        val match = subtitles.firstOrNull { target in it.startMs..it.endMs }
        subtitleView.text = match?.text ?: ""
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(tickRunnable)
        webServer?.stop()
        if (::subtitleView.isInitialized) windowManager.removeView(subtitleView)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    inner class RemoteWebServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri
            if (session.method == Method.POST && uri == "/upload") {
                val files = HashMap<String, String>()
                session.parseBody(files)
                val tempPath = files["subfile"]
                val origName = session.parameters["subfile"]?.firstOrNull() ?: "sub.srt"
                if (tempPath != null) {
                    val bytes = File(tempPath).readBytes()
                    val decoded = SubtitleParser.decodeBytes(bytes)
                    subtitles = SubtitleParser.parse(decoded, origName)
                    currentPosMs = 0L
                    offsetMs = 0L
                    isPlaying = true
                    lastTickTime = SystemClock.elapsedRealtime()
                    handler.post { updateSubtitleText() }
                }
                return newFixedLengthResponse(Response.Status.REDIRECT, "text/plain", "").apply {
                    addHeader("Location", "/")
                }
            }

            if (uri == "/api") {
                val cmd = session.parameters["cmd"]?.firstOrNull() ?: ""
                handler.post {
                    when (cmd) {
                        "toggle" -> {
                            isPlaying = !isPlaying
                            lastTickTime = SystemClock.elapsedRealtime()
                        }
                        "rw10" -> currentPosMs = (currentPosMs - 10000).coerceAtLeast(0)
                        "ff10" -> currentPosMs += 10000
                        "sync_m5" -> offsetMs -= 500
                        "sync_m1" -> offsetMs -= 100
                        "sync_p1" -> offsetMs += 100
                        "sync_p5" -> offsetMs += 500
                        "size_up" -> subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, subtitleView.textSize + 4)
                        "size_dn" -> subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, (subtitleView.textSize - 4).coerceAtLeast(24f))
                        "pos_up" -> { layoutParams.y += 20; windowManager.updateViewLayout(subtitleView, layoutParams) }
                        "pos_dn" -> { layoutParams.y = (layoutParams.y - 20).coerceAtLeast(0); windowManager.updateViewLayout(subtitleView, layoutParams) }
                    }
                    updateSubtitleText()
                }
                val stateText = "${formatTime(currentPosMs)} | 싱크 ${offsetMs / 1000.0}초 | ${if (isPlaying) "재생중" else "일시정지"}"
                return newFixedLengthResponse(stateText)
            }

            val html = """
                <!DOCTYPE html><html lang="ko"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>TCL 외부자막 리모컨</title>
                <style>
                  body{background:#121214;color:#eee;font-family:sans-serif;padding:16px;text-align:center}
                  button,.filebtn{background:#252529;color:#fff;border:1px solid #3a3a40;padding:14px;border-radius:10px;font-size:15px;margin:4px}
                  .primary{background:#e5c354;color:#111;font-weight:bold;width:90%}
                  .row{display:flex;justify-content:center;gap:6px;margin:10px 0}
                  .row button{flex:1}
                  #status{color:#e5c354;margin:12px 0;font-size:14px}
                </style></head><body>
                  <h3>TCL 75C845 외부자막</h3>
                  <form action="/upload" method="post" enctype="multipart/form-data">
                    <input type="file" name="subfile" accept=".srt,.smi" required style="margin-bottom:8px"><br>
                    <button type="submit" class="primary">자막 올리고 재생 시작</button>
                  </form>
                  <div id="status">대기 중 (${subtitles.size}줄 로드됨)</div>
                  <div class="row">
                    <button onclick="send('rw10')">10초 뒤로</button>
                    <button onclick="send('toggle')" style="background:#e5c354;color:#111;font-weight:bold">재생/정지</button>
                    <button onclick="send('ff10')">10초 앞으로</button>
                  </div>
                  <div class="row">
                    <button onclick="send('sync_m5')">-0.5초</button>
                    <button onclick="send('sync_m1')">-0.1초</button>
                    <button onclick="send('sync_p1')">+0.1초</button>
                    <button onclick="send('sync_p5')">+0.5초</button>
                  </div>
                  <div class="row">
                    <button onclick="send('size_dn')">글자 작게</button>
                    <button onclick="send('size_up')">글자 크게</button>
                    <button onclick="send('pos_up')">위치 위로</button>
                    <button onclick="send('pos_dn')">위치 아래</button>
                  </div>
                  <script>
                    function send(c){fetch('/api?cmd='+c).then(r=>r.text()).then(t=>document.getElementById('status').innerText=t);}
                    setInterval(()=>send(''), 1000);
                  </script>
                </body></html>
            """.trimIndent()
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        }

        private fun formatTime(ms: Long): String {
            val s = ms / 1000
            return String.format("%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        }
    }
}
