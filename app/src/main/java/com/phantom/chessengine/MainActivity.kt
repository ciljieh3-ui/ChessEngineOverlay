package com.phantom.chessengine

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import java.io.File
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

class MainActivity : AppCompatActivity() {
    private lateinit var moveSelector: MoveSelector
    private val cfg by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val session by lazy { getSharedPreferences("session", Context.MODE_PRIVATE) }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startOverlayFlow() else Toast.makeText(this, "Notification permission needed", Toast.LENGTH_SHORT).show()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, CaptureService::class.java).apply {
                putExtra("code", result.resultCode)
                putExtra("data", result.data)
            }
            startForegroundService(svcIntent)
        } else {
            Toast.makeText(this, "Screen capture cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLastCrashIfAny()
        val engine = EngineBridge(this)
        moveSelector = MoveSelector(session, cfg, engine)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val btnCalibrate = Button(this).apply { text = "Calibrate board" }
        val btnSettings = Button(this).apply { text = "Settings" }
        val btnReset = Button(this).apply { text = "Reset session" }
        val btnStart = Button(this).apply { text = "Start engine overlay" }
        val btnWon = Button(this).apply { text = "Game ended: I won" }
        val btnLost = Button(this).apply { text = "Game ended: I lost" }

        btnCalibrate.setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java))
        }
        btnSettings.setOnClickListener { showSettingsDialog() }
        btnReset.setOnClickListener {
            session.edit().clear().apply()
            Toast.makeText(this, "Session reset", Toast.LENGTH_SHORT).show()
        }
        btnStart.setOnClickListener { startOverlayFlow() }
        btnWon.setOnClickListener {
            moveSelector.onGameEnd(true)
            OverlayService.update("—")
            Toast.makeText(this, "Recorded win", Toast.LENGTH_SHORT).show()
        }
        btnLost.setOnClickListener {
            moveSelector.onGameEnd(false)
            OverlayService.update("—")
            Toast.makeText(this, "Recorded loss", Toast.LENGTH_SHORT).show()
        }

        layout.addView(btnCalibrate); layout.addView(btnSettings); layout.addView(btnReset)
        layout.addView(btnStart); layout.addView(btnWon); layout.addView(btnLost)
        setContentView(layout)
    }

    private fun showSettingsDialog() {
        val rg = RadioGroup(this)
        listOf(1000, 1400, 1800, 2200).forEach { r ->
            val rb = RadioButton(this).apply { text = r.toString(); id = r }
            rg.addView(rb)
        }
        val current = cfg.getInt("target_rating", 1400)
        rg.check(current)
        AlertDialog.Builder(this)
            .setTitle("Target rating")
            .setView(rg)
            .setPositiveButton("OK") { _, _ ->
                val id = rg.checkedRadioButtonId
                if (id > 0) cfg.edit().putInt("target_rating", id).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLastCrashIfAny() {
        try {
            val f = File(filesDir, "last_crash.txt")
            if (!f.exists()) return
            val text = f.readText().take(4000)
            f.delete()
            AlertDialog.Builder(this)
                .setTitle("Previous crash")
                .setMessage(text)
                .setPositiveButton("OK", null)
                .show()
        } catch (_: Exception) { }
    }

    private fun startOverlayFlow() {
        if (!Settings.canDrawOverlays(this)) {
            val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(i)
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val perm = android.Manifest.permission.POST_NOTIFICATIONS
            if (ActivityCompat.checkSelfPermission(this, perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notifPermissionLauncher.launch(perm)
                return
            }
        }
        if (cfg.getFloat("board_l", -1f) < 0f) {
            Toast.makeText(this, "Calibrate first", Toast.LENGTH_SHORT).show()
            return
        }
        startService(Intent(this, OverlayService::class.java))
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
