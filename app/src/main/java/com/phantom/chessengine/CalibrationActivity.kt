package com.phantom.chessengine

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class CalibrationActivity : AppCompatActivity() {
    private var screenBmp: Bitmap? = null
    private val points = mutableListOf<PointF>()
    private lateinit var imageView: ImageView
    private lateinit var markerView: View
    private lateinit var btnConfirm: Button
    private lateinit var btnUndo: Button
    private lateinit var btnCancel: Button
    private val cfg by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            Thread { acquireScreenshot(result.resultCode, result.data!!) }.start()
        } else {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun acquireScreenshot(code: Int, data: Intent) {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection: MediaProjection = mpm.getMediaProjection(code, data) ?: run { runOnUiThread { finish() }; return }
            val dm = resources.displayMetrics
            val reader = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, android.graphics.PixelFormat.RGBA_8888, 2)
            val vd = projection.createVirtualDisplay(
                "calib", dm.widthPixels, dm.heightPixels, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, null
            )
            // wait for frame
            var img: Image? = null
            for (i in 0 until 20) {
                try { img = reader.acquireLatestImage() } catch (_: Exception) { }
                if (img != null) break
                Thread.sleep(100)
            }
            if (img != null) {
                screenBmp = imageToBitmap(img!!, dm.widthPixels, dm.heightPixels)
                img.close()
            }
            try { vd.release() } catch (_: Exception) { }
            try { projection.stop() } catch (_: Exception) { }
            try { reader.close() } catch (_: Exception) { }
        } catch (_: Exception) { }
        if (screenBmp == null) { runOnUiThread { finish() }; return }
        runOnUiThread { buildUi() }
    }

    private fun buildUi() {
        val bmp = screenBmp!!
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val instr = TextView(this).apply {
            text = "Tap board corners: 1=TL 2=TR 3=BR 4=BL"
            textSize = 16f
        }
        root.addView(instr)
        val frame = FrameLayout(this)
        imageView = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            adjustViewBounds = true
        }
        frame.addView(imageView)
        markerView = object : View(this) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val p = android.graphics.Paint().apply { color = android.graphics.Color.RED; textSize = 40f }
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
        btnConfirm.setOnClickListener { confirm() }
    }

    private fun confirm() {
        val bmp = screenBmp ?: return
        if (points.size < 4) return
        // map view coords to bitmap coords using inverse matrix
        val matrix = imageView.imageMatrix
        val inverse = Matrix()
        matrix.invert(inverse)
        val bmpPts = FloatArray(8)
        for (i in 0 until 4) {
            val arr = floatArrayOf(points[i].x, points[i].y)
            inverse.mapPoints(arr)
            bmpPts[i * 2] = arr[0]
            bmpPts[i * 2 + 1] = arr[1]
        }
        val xs = listOf(bmpPts[0], bmpPts[2], bmpPts[4], bmpPts[6])
        val ys = listOf(bmpPts[1], bmpPts[3], bmpPts[5], bmpPts[7])
        val l = xs.minOrNull() ?: 0f
        val t = ys.minOrNull() ?: 0f
        val r = xs.maxOrNull() ?: bmp.width.toFloat()
        val b = ys.maxOrNull() ?: bmp.height.toFloat()
        val rect = android.graphics.RectF(l, t, r, b)
        val r2 = BoardReader(this, cfg)
        r2.saveBoardRect(rect)
        cfg.edit().putBoolean("board_flip", false).putString("side_to_move", "w").apply()
        finish()
    }

    private fun imageToBitmap(img: Image, w: Int, h: Int): Bitmap {
        val plane = img.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * w
        val padPx = if (pixelStride > 0) rowPadding / pixelStride else 0
        val bmpW = (w + padPx).coerceAtLeast(w)
        val bitmap = Bitmap.createBitmap(bmpW, h, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(bitmap, 0, 0, w, h)
    }
}
