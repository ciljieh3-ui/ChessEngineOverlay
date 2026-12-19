package com.phantom.chessengine

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class OverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var root: LinearLayout? = null
    private var moveText: TextView? = null
    private var engineText: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var engineInfoVisible = false

    companion object {
        @Volatile private var instance: OverlayService? = null
        fun update(text: String) {
            instance?.moveText?.post { instance?.moveText?.text = text }
        }
        fun updateEngineInfo(uci: String, cp: Int) {
            instance?.engineText?.post { instance?.engineText?.text = "sf: $uci $cp" }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 100
        lp.y = 100
        params = lp

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(12, 12, 12, 12)
        }
        val mt = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            text = "—"
        }
        moveText = mt
        val et = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.LTGRAY)
            text = ""
            visibility = View.GONE
        }
        engineText = et

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnWb = Button(this).apply { text = "W/B"; layoutParams = LinearLayout.LayoutParams(48.dpToPx(), 48.dpToPx()) }
        val btnFlip = Button(this).apply { text = "FLIP"; layoutParams = LinearLayout.LayoutParams(48.dpToPx(), 48.dpToPx()) }
        val btnEng = Button(this).apply { text = "ENG"; layoutParams = LinearLayout.LayoutParams(48.dpToPx(), 48.dpToPx()) }
        val btnX = Button(this).apply { text = "X"; layoutParams = LinearLayout.LayoutParams(48.dpToPx(), 48.dpToPx()) }

        btnWb.setOnClickListener {
            sendBroadcast(Intent("com.phantom.chessengine.TOGGLE_SIDE"))
        }
        btnFlip.setOnClickListener {
            sendBroadcast(Intent("com.phantom.chessengine.TOGGLE_FLIP"))
        }
        btnEng.setOnClickListener {
            engineInfoVisible = !engineInfoVisible
            engineText?.visibility = if (engineInfoVisible) View.VISIBLE else View.GONE
        }
        btnX.setOnClickListener {
            stopService(Intent(this@OverlayService, CaptureService::class.java))
            stopSelf()
        }

        row.addView(btnWb); row.addView(btnFlip); row.addView(btnEng); row.addView(btnX)
        layout.addView(mt); layout.addView(et); layout.addView(row)
        root = layout

        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        layout.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params!!.x; startY = params!!.y
                    touchX = event.rawX; touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params!!.x = startX + (event.rawX - touchX).toInt()
                    params!!.y = startY + (event.rawY - touchY).toInt()
                    windowManager?.updateViewLayout(root, params)
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(root, lp)
    }

    override fun onDestroy() {
        super.onDestroy()
        root?.let { windowManager?.removeView(it) }
        root = null
        instance = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()
}
