package com.vexor.chessoverlay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        val btnPermission = findViewById<Button>(R.id.btnPermission)
        val btnStart = findViewById<Button>(R.id.btnStart)
        val btnOpenChess = findViewById<Button>(R.id.btnOpenChess)
        val btnAccessibility = findViewById<Button>(R.id.btnAccessibility)
        val btnNotif = findViewById<Button>(R.id.btnNotif)

        btnPermission.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Enable: Vexor Chess Overlay", Toast.LENGTH_LONG).show()
        }

        btnNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                } else {
                    Toast.makeText(this, "Notifications already allowed", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "Notifications not required on this Android version", Toast.LENGTH_SHORT).show()
            }
        }

        btnStart.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                statusText.text = "Overlay permission required. Press button 1."
                Toast.makeText(this, "Grant overlay permission first", Toast.LENGTH_SHORT).show()
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                startActivity(intent)
                return@setOnClickListener
            }
            val svc = Intent(this, OverlayService::class.java).apply { action = OverlayService.ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            statusText.text = "Overlay started. Use Auto / Guide / Stop buttons on screen."
            Toast.makeText(this, "Overlay started", Toast.LENGTH_SHORT).show()
            // Open chess.com for convenience
            openChess()
        }

        btnOpenChess.setOnClickListener { openChess() }

        // Ask for notification permission up front on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun openChess() {
        val pkg = "com.chess"
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            startActivity(launch)
        } else {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.chess.com/play")))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // opening the app while the pilot is playing brings the panel back, Stop included
        try {
            if (AutoPilotService.running && Settings.canDrawOverlays(this)) {
                val svc = Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_SHOW_PANEL)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
            }
        } catch (_: Exception) {}
    }

    private fun refreshStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val accOk = AutoTapService.isEnabled()
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

        val sb = StringBuilder()
        sb.append("Permissions:\n")
        sb.append("• Overlay: ").append(if (overlayOk) "OK" else "MISSING").append('\n')
        sb.append("• Accessibility (auto tap/read): ").append(if (accOk) "OK" else "MISSING").append('\n')
        sb.append("• Notifications: ").append(if (notifOk) "OK" else "OPTIONAL/MISSING").append("\n\n")
        sb.append("Supported: Samsung A53 / Android 11+. For best auto-play enable Overlay + Accessibility, then calibrate a8/h1.")
        statusText.text = sb.toString()
    }
}
