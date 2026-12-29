package com.tcl.suboverlay

import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val ip = Formatter.formatIpAddress(wifi.connectionInfo.ipAddress)

        val tv = TextView(this).apply {
            textSize = 24f
            gravity = Gravity.CENTER
            text = if (Settings.canDrawOverlays(this@MainActivity)) {
                startForegroundService(Intent(this@MainActivity, SubtitleOverlayService::class.java))
                "외부자막 서비스가 실행되었습니다.\n\n스마트폰 브라우저에서 아래 주소로 접속하세요:\n\nhttp://$ip:8080\n\n이제 리모컨으로 HDMI 입력으로 전환하시면 됩니다."
            } else {
                "오버레이 권한이 없습니다.\nPC에서 ADB 명령어를 먼저 실행하세요:\n\nadb shell appops set com.tcl.suboverlay SYSTEM_ALERT_WINDOW allow"
            }
        }
        setContentView(tv)
    }
}
