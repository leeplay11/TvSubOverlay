package com.example.tvsuboverlay

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.nio.charset.Charset
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val pickSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }

        val name = queryDisplayName(uri) ?: "자막.srt"
        val rawText = readTextWithFallback(uri)
        ensureOverlayServiceStarted()

        val loadIntent = Intent(this, SubtitleOverlayService::class.java).apply {
            action = SubtitleOverlayService.ACTION_LOAD_SRT
            putExtra(SubtitleOverlayService.EXTRA_SUB_NAME, name)
            putExtra(SubtitleOverlayService.EXTRA_SRT_TEXT, rawText)
        }
        startService(loadIntent)
        refreshStatus("불러옴: $name")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val title = TextView(this).apply {
            text = "TvSubOverlay"
            textSize = 32f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        statusText = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 32)
        }

        val permBtn = Button(this).apply {
            text = "1. 다른 앱 위에 표시 권한 열기"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
            }
        }

        val startBtn = Button(this).apply {
            text = "2. 자막 오버레이 시작"
            setOnClickListener {
                if (!hasOverlayPermission()) {
                    refreshStatus("먼저 '다른 앱 위에 표시' 권한을 허용하세요.")
                    return@setOnClickListener
                }
                ensureOverlayServiceStarted()
                refreshStatus("오버레이 시작됨")
            }
        }

        val pickBtn = Button(this).apply {
            text = "3. TV에서 .srt 자막 파일 선택"
            setOnClickListener {
                if (!hasOverlayPermission()) {
                    refreshStatus("먼저 '다른 앱 위에 표시' 권한을 허용하세요.")
                    return@setOnClickListener
                }
                pickSubtitleLauncher.launch(arrayOf("*/*"))
            }
        }

        val pauseBtn = Button(this).apply {
            text = "재생 / 일시정지"
            setOnClickListener {
                startService(Intent(this@MainActivity, SubtitleOverlayService::class.java).apply {
                    action = SubtitleOverlayService.ACTION_TOGGLE_PAUSE
                })
                refreshStatus("일시정지 상태 토글됨")
            }
        }

        val minusBtn = Button(this).apply {
            text = "싱크 -0.5초"
            setOnClickListener {
                startService(Intent(this@MainActivity, SubtitleOverlayService::class.java).apply {
                    action = SubtitleOverlayService.ACTION_SHIFT_MS
                    putExtra(SubtitleOverlayService.EXTRA_SHIFT_MS, -500L)
                })
                refreshStatus("싱크 -500ms 적용")
            }
        }

        val plusBtn = Button(this).apply {
            text = "싱크 +0.5초"
            setOnClickListener {
                startService(Intent(this@MainActivity, SubtitleOverlayService::class.java).apply {
                    action = SubtitleOverlayService.ACTION_SHIFT_MS
                    putExtra(SubtitleOverlayService.EXTRA_SHIFT_MS, 500L)
                })
                refreshStatus("싱크 +500ms 적용")
            }
        }

        val stopBtn = Button(this).apply {
            text = "오버레이 종료"
            setOnClickListener {
                stopService(Intent(this@MainActivity, SubtitleOverlayService::class.java))
                refreshStatus("오버레이 종료됨")
            }
        }

        listOf(title, statusText, permBtn, startBtn, pickBtn, pauseBtn, minusBtn, plusBtn, stopBtn).forEach {
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 14 }
            root.addView(it, lp)
        }

        setContentView(root)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun hasOverlayPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(this) else true

    private fun ensureOverlayServiceStarted() {
        val intent = Intent(this, SubtitleOverlayService::class.java).apply {
            action = SubtitleOverlayService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }

    private fun readTextWithFallback(uri: Uri): String {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return ""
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

    private fun refreshStatus(note: String? = null) {
        val ip = getLocalIpv4()
        val perm = hasOverlayPermission()
        val base = "파일: ${SubtitleOverlayService.currentSubtitleName} (${SubtitleOverlayService.cueCount}줄)\n" +
            "권한: ${if (perm) "허용됨" else "필요"} | 실행: ${if (SubtitleOverlayService.isRunning) "ON" else "OFF"} | " +
            "오프셋: ${SubtitleOverlayService.offsetMs}ms\n" +
            "보조 웹: http://$ip:${SubtitleOverlayService.PORT}"
        statusText.text = if (note != null) "$base\n$note" else base
    }

    private fun getLocalIpv4(): String {
        return try {
            @Suppress("DEPRECATION")
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ip = wm.connectionInfo.ipAddress
            if (ip == 0) "확인불가"
            else String.format(
                Locale.US,
                "%d.%d.%d.%d",
                ip and 0xff,
                ip shr 8 and 0xff,
                ip shr 16 and 0xff,
                ip shr 24 and 0xff
            )
        } catch (_: Exception) {
            "확인불가"
        }
    }
}
