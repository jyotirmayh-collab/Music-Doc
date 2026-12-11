package com.halfrpm.musicdock

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var status: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        fun text(s: String, size: Float = 16f) = TextView(this).apply { text = s; textSize = size; setPadding(0, pad / 2, 0, pad / 2) }
        fun button(s: String, f: () -> Unit) = Button(this).apply { text = s; setOnClickListener { f() } }
        col.addView(text("Music Dock", 24f))
        col.addView(text("Sends what is playing on this phone (YouTube Music, Spotify...) to the dock over Bluetooth."))
        col.addView(button("1. Allow Bluetooth") {
            val p = if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            requestPermissions(p, 1)
        })
        col.addView(button("2. Allow notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
        col.addView(button("If step 2 is greyed out: App info") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        status = text("", 18f)
        col.addView(status)
        setContentView(col)
    }

    override fun onResume() {
        super.onResume()
        h.post(object : Runnable {
            override fun run() { status.text = DockService.status; h.postDelayed(this, 1000) }
        })
    }

    override fun onPause() { super.onPause(); h.removeCallbacksAndMessages(null) }
}
