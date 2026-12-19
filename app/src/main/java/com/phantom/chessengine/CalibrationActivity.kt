package com.phantom.chessengine

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class CalibrationActivity : AppCompatActivity() {
    private var screenBmp: Bitmap? = null
    private val points = mutableListOf<PointF>()
    private lateinit var imageView: ImageView
    private lateinit var markerView: View
    private lateinit var btnConfirm: Button
    private lateinit var btnUndo: Button
    private lateinit var btnCancel: Button
    private val cfg by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { finish() }

    private val calibReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            onCaptureDone()
        }
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svc = Intent(this, CaptureService::class.java).apply {
                putExtra("code", result.resultCode)
                putExtra("data", result.data)
                putExtra("calibrate", true)
            }
            try {
                startForegroundService(svc)
                handler.postDelayed(timeout, 12000)
            } catch (_: Exception) {
                finish()
            }
        } else {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(
            this, calibReceiver, IntentFilter(CaptureService.ACTION_CALIB_DONE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(calibReceiver) } catch (_: Exception) { }
        super.onDestroy()
    }

    private fun onCaptureDone() {
        handler.removeCallbacks(timeout)
        if (isFinishing || isDestroyed) return
        val file = File(cacheDir, CaptureService.CALIB_FILE)
        val bmp = try { BitmapFactory.decodeFile(file.absolutePath) } catch (_: Exception) { null }
        try { file.delete() } catch (_: Exception) { }
        if (bmp == null) {
            finish()
        } else {
            screenBmp = bmp
            buildUi(bmp)
        }
    }

    private fun buildUi(bmp: Bitmap) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val instr = TextView(this).apply {
            text = "Tap board corners: 1=TL 2=TR 3=BR 4=BL"
            textSize = 16f
            setTextColor(Color.WHITE)
        }
        root.addView(instr)
        val frame = FrameLayout(this)
        imageView = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        frame.addView(imageView)
        markerView = object : View(this) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val p = android.graphics.Paint().apply { color = Color.RED; textSize = 40f }
                points.forEachIndexed { i, pt ->
                    canvas.drawText("${i + 1}", pt.x, pt.y, p)
                    canvas.drawCircle(pt.x, pt.y, 12f, p)
                }
            }
        }
        frame.addView(markerView)
        root.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnUndo = Button(this).apply { text = "Undo" }
        btnConfirm = Button(this).apply { text = "Confirm"; isEnabled = false }
        btnCancel = Button(this).apply { text = "Cancel" }
        row.addView(btnUndo); row.addView(btnConfirm); row.addView(btnCancel)
        root.addView(row)
        setContentView(root)

        imageView.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN) {
                points.add(PointF(ev.x, ev.y))
                if (points.size >= 4) btnConfirm.isEnabled = true
                markerView.invalidate()
            }
            true
        }
        btnUndo.setOnClickListener {
            if (points.isNotEmpty()) points.removeAt(points.lastIndex)
            btnConfirm.isEnabled = points.size >= 4
            markerView.invalidate()
        }
        btnCancel.setOnClickListener { finish() }
        btnConfirm.setOnClickListener { confirm(bmp) }
    }

    private fun confirm(bmp: Bitmap) {
        if (points.size < 4) return
        val vw = imageView.width.toFloat()
        val vh = imageView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        // ImageView uses CENTER_INSIDE: map view coordinates back to bitmap coordinates.
        val scale = minOf(vw / bmp.width, vh / bmp.height)
        val dx = (vw - bmp.width * scale) / 2f
        val dy = (vh - bmp.height * scale) / 2f
        val xs = points.take(4).map { ((it.x - dx) / scale).coerceIn(0f, bmp.width.toFloat()) }
        val ys = points.take(4).map { ((it.y - dy) / scale).coerceIn(0f, bmp.height.toFloat()) }
        val rect = RectF(xs.min(), ys.min(), xs.max(), ys.max())
        if (rect.width() < 10f || rect.height() < 10f) return
        BoardReader(this, cfg).saveBoardRect(rect)
        cfg.edit().putBoolean("board_flip", false).putBoolean("flip_manual", false).putString("side_to_move", "w").apply()
        finish()
    }
}
