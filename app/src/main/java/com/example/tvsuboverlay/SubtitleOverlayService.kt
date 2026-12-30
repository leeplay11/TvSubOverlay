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
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.hierynomus.msfs.api.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.EnumSet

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
        val cfg = loadSmbConfig()
        if (cfg.host.isBlank() || cfg.share.isBlank()) {
            return JSONObject().put("error", "SMB 호스트(IP)와 공유 폴더명을 입력하세요.")
        }
        val client = SMBClient()
        return try {
            client.connect(cfg.host).use { session ->
                val auth = if (cfg.username.isBlank()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(cfg.username, cfg.password.toCharArray(), "")
                }
                val conn = session.authenticate(auth)
                (conn.connectShare(cfg.share) as DiskShare).use { disk ->
                    val list = disk.list(cfg.folder)
                    val files = JSONArray()
                    for (info in list) {
                        val name = info.fileName
                        if (name == "." || name == "..") continue
                        val lower = name.lowercase()
                        if (lower.endsWith(".srt") || lower.endsWith(".smi")) {
                            val relPath = if (cfg.folder.isBlank()) name else "${cfg.folder}/$name"
                            files.put(JSONObject().put("name", name).put("path", relPath))
                        }
                    }
                    JSONObject().put("files", files)
                }
            }
        } catch (e: Exception) {
            JSONObject().put("error", "SMB 연결 실패: ${e.message}")
        }
    }

    private fun loadSmbSubtitle(relPath: String, name: String): String {
        val cfg = loadSmbConfig()
        val client = SMBClient()
        return try {
            client.connect(cfg.host).use { session ->
                val auth = if (cfg.username.isBlank()) {
                    AuthenticationContext.anonymous()
                } else {
                    AuthenticationContext(cfg.username, cfg.password.toCharArray(), "")
                }
                val conn = session.authenticate(auth)
                (conn.connectShare(cfg.share) as DiskShare).use { disk ->
                    val file = disk.openFile(
                        relPath,
                        EnumSet.of(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null
                    )
                    val bytes = file.use { f -> f.inputStream.use { it.readBytes() } }
                    val decoded = decodeBytesWithFallback(bytes)
                    loadSubtitleText(decoded, name)
                    "OK: $name (${cueCount}줄 로드됨)"
                }
            }
        } catch (e: Exception) {
            "ERR: ${e.message}"
        }
    }

    private fun decodeBytesWithFallback(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        return if (utf8.contains('\uFFFD')) {
            try {
                String(bytes, Charset.forName("EUC-KR"))
            } catch (_: Exception) {
                utf8
            }
        } else {
            utf8
        }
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
            WindowManager
