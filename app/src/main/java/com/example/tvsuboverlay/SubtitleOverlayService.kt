package com.example.tvsuboverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

class SubtitleOverlayService : Service() {

    companion object {
        const val ACTION_START = "action_start"
        const val ACTION_STOP = "action_stop"
        const val ACTION_TOGGLE_PAUSE = "action_toggle_pause"
        const val ACTION_TOGGLE_VISIBILITY = "action_toggle_visibility"
        const val ACTION_SHIFT_MS = "action_shift_ms"
        const val ACTION_LOAD_SUB = "action_load_sub"
        const val EXTRA_SHIFT_MS = "extra_shift_ms"
        const val EXTRA_SUB_TEXT = "extra_sub_text"
        const val EXTRA_SUB_NAME = "extra_sub_name"
        const val PORT = 8765

        @Volatile var isRunning = false
        @Volatile var isPaused = false
        @Volatile var isVisible = true
        @Volatile var cueCount = 0
        @Volatile var offsetMs = 0L
        @Volatile var currentSubtitleName: String = "없음"
    }

    private data class SmbConfig(
        val host: String,
        val share: String,
        val folder: String,
        val username: String,
        val password: String
    )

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
        isVisible = true
        playbackBaseElapsedMs = SystemClock.elapsedRealtime()
        handler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_VISIBILITY -> toggleVisibility()
            ACTION_SHIFT_MS -> {
                val delta = intent.getLongExtra(EXTRA_SHIFT_MS, 0L)
                offsetMs += delta
            }
            ACTION_LOAD_SUB -> {
                val raw = intent.getStringExtra(EXTRA_SUB_TEXT).orEmpty()
                val name = intent.getStringExtra(EXTRA_SUB_NAME) ?: "자막.srt"
                loadSubtitleText(raw, name)
            }
        }
        return START_STICKY
    }

    private fun togglePause() {
        val nowMedia = currentMediaMs()
        isPaused = !isPaused
        if (isPaused) {
            pausedAtMediaMs = nowMedia
        } else {
            playbackBaseElapsedMs = SystemClock.elapsedRealtime() - pausedAtMediaMs
        }
    }

    private fun toggleVisibility() {
        isVisible = !isVisible
        handler.post {
            subtitleView?.visibility = if (isVisible) View.VISIBLE else View.GONE
        }
    }

    private fun loadSubtitleText(raw: String, fileName: String) {
        val parsed = SubtitleParser.parseSubtitle(raw, fileName)
        cues = parsed
        cueCount = parsed.size
        currentSubtitleName = fileName
        offsetMs = 0L
        isPaused = false
        isVisible = true
        playbackBaseElapsedMs = SystemClock.elapsedRealtime()
        val msg = if (parsed.isNotEmpty()) {
            "자막 로드됨: $fileName (${parsed.size}줄)"
        } else {
            "자막을 읽지 못했습니다: $fileName"
        }
        handler.post {
            subtitleView?.visibility = View.VISIBLE
            subtitleView?.text = msg
        }
    }

    private fun loadSmbConfig(): SmbConfig {
        val prefs = getSharedPreferences("tvsub_prefs", MODE_PRIVATE)
        return SmbConfig(
            host = prefs.getString("smb_host", "192.168.219.158").orEmpty(),
            share = prefs.getString("smb_share", "subtitles").orEmpty(),
            folder = prefs.getString("smb_folder", "").orEmpty(),
            username = prefs.getString("smb_user", "").orEmpty(),
            password = prefs.getString("smb_pass", "").orEmpty()
        )
    }

    private fun saveSmbConfig(cfg: SmbConfig) {
        getSharedPreferences("tvsub_prefs", MODE_PRIVATE).edit()
            .putString("smb_host", cfg.host.trim())
            .putString("smb_share", cfg.share.trim())
            .putString("smb_folder", cfg.folder.trim().trim('/'))
            .putString("smb_user", cfg.username.trim())
            .putString("smb_pass", cfg.password)
            .apply()
    }

    private fun listSmbSubtitleFiles(): JSONObject {
        return JSONObject()
            .put("error", "빌드 안정화를 위해 SMB 자동 목록은 임시 비활성화됨. 아래 '직접 파일 전송'을 사용해 주세요.")
            .put("files", JSONArray())
    }

    private fun loadSmbSubtitle(relPath: String, name: String): String {
        return "ERR: SMB 자동 로드는 임시 비활성화됨 ($name). 웹에서 직접 업로드해 주세요."
    }

    private fun currentMediaMs(): Long {
        if (isPaused) return pausedAtMediaMs
        return (SystemClock.elapsedRealtime() - playbackBaseElapsedMs).coerceAtLeast(0L)
    }

    private fun updateSubtitleText() {
        val view = subtitleView ?: return
        if (!isVisible) {
            view.visibility = View.GONE
            return
        }
        view.visibility = View.VISIBLE
        if (cues.isEmpty()) {
            view.text = ""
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
            text = ""
            setTextColor(Color.WHITE)
            textSize = 30f
            gravity = Gravity.CENTER
            setPadding(36, 12, 36, 12)
            setBackgroundColor(Color.TRANSPARENT)
            setShadowLayer(6f, 2f, 2f, Color.BLACK)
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
            y = 48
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
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        isRunning = false
        isPaused = false
        isVisible = false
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
            return when {
                session.method == Method.POST && session.uri == "/smb_config" -> {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val obj = JSONObject((files["postData"] ?: "{}").ifBlank { "{}" })
                    val cfg = SmbConfig(
                        host = obj.optString("host"),
                        share = obj.optString("share"),
                        folder = obj.optString("folder"),
                        username = obj.optString("username"),
                        password = obj.optString("password")
                    )
                    saveSmbConfig(cfg)
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "SMB 설정 저장됨")
                }
                session.uri == "/smb_list" -> {
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", listSmbSubtitleFiles().toString())
                }
                session.method == Method.POST && session.uri == "/smb_load" -> {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val obj = JSONObject((files["postData"] ?: "{}").ifBlank { "{}" })
                    val res = loadSmbSubtitle(obj.optString("path"), obj.optString("name", "자막.srt"))
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", res)
                }
                session.method == Method.POST && session.uri == "/upload" -> {
                    try {
                        val files = HashMap<String, String>()
                        session.parseBody(files)
                        val raw = files["postData"] ?: session.parms["srt"] ?: ""
                        val name = session.parms["name"] ?: "원격전송.srt"
                        val decoded = String(raw.toByteArray(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
                        loadSubtitleText(decoded, name)
                        newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "OK: ${cueCount} cues loaded")
                    } catch (e: Exception) {
                        newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "ERR: ${e.message}")
                    }
                }
                session.uri == "/toggle_visibility" -> {
                    toggleVisibility()
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "자막 표시: ${if (isVisible) "ON" else "OFF"}")
                }
                session.uri == "/toggle_pause" -> {
                    togglePause()
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "상태: ${if (isPaused) "일시정지" else "재생 중"}")
                }
                session.uri == "/shift" -> {
                    val ms = session.parms["ms"]?.toLongOrNull() ?: 0L
                    offsetMs += ms
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "오프셋: ${offsetMs}ms")
                }
                session.uri == "/stop" -> {
                    handler.post { stopSelf() }
                    newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "오버레이 완전 종료됨")
                }
                else -> {
                    val cfg = loadSmbConfig()
                    val html = """
                        <!doctype html>
                        <html><head><meta charset="utf-8">
                        <meta name="viewport" content="width=device-width,initial-scale=1">
                        <title>TvSubOverlay 리모컨</title>
                        <style>
                          body{font-family:sans-serif;max-width:640px;margin:18px auto;padding:0 14px;background:#121212;color:#eee;}
                          button{padding:11px 14px;margin:4px 2px;font-size:14px;border-radius:8px;border:none;background:#2f6fed;color:#fff;cursor:pointer;}
                          button.gray{background:#444;} button.red{background:#c93737;}
                          input{width:100%;box-sizing:border-box;padding:10px;margin:4px 0;border-radius:6px;border:1px solid #444;background:#1e1e1e;color:#fff;}
                          .row{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0;}
                          #status{margin-top:12px;padding:10px;background:#1e1e1e;border-radius:6px;color:#9ef09e;}
                        </style></head>
                        <body>
                          <h2>TvSubOverlay 컨트롤러</h2>
                          <div class="row">
                            <button onclick="cmd('/toggle_visibility')">자막 보이기/숨기기</button>
                            <button class="gray" onclick="cmd('/toggle_pause')">재생/일시정지</button>
                            <button class="gray" onclick="cmd('/shift?ms=-500')">싱크 -0.5초</button>
                            <button class="gray" onclick="cmd('/shift?ms=500')">싱크 +0.5초</button>
                            <button class="red" onclick="cmd('/stop')">오버레이 끄기</button>
                          </div>
                          <h3>직접 파일 전송 (.srt / .smi)</h3>
                          <input type="file" id="fileInput" accept=".srt,.smi,.txt">
                          <div id="status">준비됨 (SMB 설정 저장: ${esc(cfg.host)}/${esc(cfg.share)})</div>
                          <script>
                            async function cmd(p){
                              const r = await fetch(p);
                              document.getElementById('status').innerText = await r.text();
                            }
                            document.getElementById('fileInput').addEventListener('change', async (e) => {
                              const f = e.target.files[0];
                              if (!f) return;
                              const text = await f.text();
                              const r = await fetch('/upload?name=' + encodeURIComponent(f.name), {method:'POST', body:text});
                              document.getElementById('status').innerText = await r.text();
                            });
                          </script>
                        </body></html>
                    """.trimIndent()
                    newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
                }
            }
        }

        private fun esc(s: String): String =
            s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
