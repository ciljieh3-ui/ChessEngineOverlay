package com.phantom.chessengine

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class OverlayService : Service() {
    data class ArrowState(
        val from: Int,
        val to: Int,
        val label: String,
        val rect: RectF,
        val flipped: Boolean,
        val from2: Int = -1,
        val to2: Int = -1
    )

    private var windowManager: WindowManager? = null
    private var panel: FrameLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var arrowView: ArrowView? = null
    private var moveText: TextView? = null
    private var evalText: TextView? = null
    private var movesText: TextView? = null
    private var btnRow: LinearLayout? = null
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("overlay", Context.MODE_PRIVATE) }

    @Volatile private var panelRectCache: RectF? = null

    companion object {
        @Volatile private var instance: OverlayService? = null

        fun update(text: String, eval: String = "", moves: String = "") {
            instance?.handler?.post { instance?.setTexts(text, eval, moves) }
        }

        fun setArrow(
            from: Int, to: Int, label: String, rect: RectF, flipped: Boolean,
            from2: Int = -1, to2: Int = -1
        ) {
            instance?.handler?.post {
                instance?.arrowView?.let {
                    it.state = ArrowState(from, to, label, RectF(rect), flipped, from2, to2)
                    it.invalidate()
                }
            }
        }

        fun clearArrow() {
            instance?.handler?.post {
                instance?.arrowView?.let {
                    it.state = null
                    it.invalidate()
                }
            }
        }

        /**
         * Hides our windows briefly so a screen capture does not include them.
         * The panel is only hidden when it overlaps the board area.
         */
        fun setCaptureHidden(hidden: Boolean, hidePanel: Boolean) {
            instance?.handler?.post {
                val inst = instance ?: return@post
                if (hidden) {
                    inst.arrowView?.visibility = View.INVISIBLE
                    if (hidePanel) inst.panel?.visibility = View.INVISIBLE
                } else {
                    inst.arrowView?.visibility = View.VISIBLE
                    inst.panel?.visibility = View.VISIBLE
                }
            }
        }

        /** Last known panel bounds in screen pixels, or null when unknown. */
        fun panelRect(): RectF? = instance?.panelRectCache
    }

    private fun setTexts(main: String, eval: String, moves: String) {
        moveText?.text = main
        evalText?.text = eval
        movesText?.text = moves
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addArrowWindow()
        addPanelWindow()
    }

    private fun addArrowWindow() {
        val view = ArrowView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        try {
            windowManager?.addView(view, lp)
            arrowView = view
        } catch (_: Exception) { }
    }

    private fun updatePanelRect(v: View) {
        try {
            if (v.width <= 0 || v.height <= 0) return
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            panelRectCache = RectF(
                loc[0].toFloat(), loc[1].toFloat(),
                (loc[0] + v.width).toFloat(), (loc[1] + v.height).toFloat()
            )
        } catch (_: Exception) { }
    }

    private fun addPanelWindow() {
        val w = prefs.getInt("panel_w", dp(230)).coerceAtLeast(dp(140))
        val h = prefs.getInt("panel_h", dp(200)).coerceAtLeast(dp(90))
        val lp = WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = prefs.getInt("panel_x", dp(16))
        lp.y = prefs.getInt("panel_y", dp(120))
        panelParams = lp

        val root = FrameLayout(this)
        val bg = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor("#D9111827"))
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
        root.background = bg

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val mt = TextView(this).apply {
            text = "\u2014"
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 2
        }
        moveText = mt
        val et = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#86EFAC"))
            maxLines = 2
        }
        evalText = et
        val mv = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#CBD5E1"))
            maxLines = 8
            setPadding(0, dp(2), 0, 0)
        }
        movesText = mv
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow = row

        val btnWb = makeButton("W/B") { sendBroadcast(Intent("com.phantom.chessengine.TOGGLE_SIDE").setPackage(packageName)) }
        val btnFlip = makeButton("FLIP") { sendBroadcast(Intent("com.phantom.chessengine.TOGGLE_FLIP").setPackage(packageName)) }
        val btnLevel = makeButton("LVL") { sendBroadcast(Intent("com.phantom.chessengine.CYCLE_LEVEL").setPackage(packageName)) }
        val btnX = makeButton("X") {
            stopService(Intent(this@OverlayService, CaptureService::class.java))
            stopSelf()
        }
        row.addView(btnWb)
        row.addView(btnFlip)
        row.addView(btnLevel)
        row.addView(btnX)
        content.addView(mt)
        content.addView(et)
        content.addView(mv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        content.addView(row)
        root.addView(content, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Resize grip at bottom-right corner.
        val grip = TextView(this).apply {
            text = "\u25E2"
            setTextColor(Color.parseColor("#CCFFFFFF"))
            gravity = Gravity.CENTER
        }
        root.addView(grip, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.END or Gravity.BOTTOM))

        applyTextSizes(lp.width)
        panel = root

        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> root.post { updatePanelRect(root) } }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        content.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x; startY = lp.y
                    touchX = event.rawX; touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (event.rawX - touchX).toInt()
                    lp.y = startY + (event.rawY - touchY).toInt()
                    windowManager?.updateViewLayout(root, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    prefs.edit().putInt("panel_x", lp.x).putInt("panel_y", lp.y).apply()
                    root.post { updatePanelRect(root) }
                    true
                }
                else -> false
            }
        }

        var startW = 0
        var startH = 0
        var gripX = 0f
        var gripY = 0f
        grip.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startW = lp.width; startH = lp.height
                    gripX = event.rawX; gripY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val maxW = resources.displayMetrics.widthPixels - dp(24)
                    val maxH = resources.displayMetrics.heightPixels - dp(24)
                    lp.width = (startW + (event.rawX - gripX).toInt()).coerceIn(dp(140), maxW)
                    lp.height = (startH + (event.rawY - gripY).toInt()).coerceIn(dp(90), maxH)
                    applyTextSizes(lp.width)
                    windowManager?.updateViewLayout(root, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    prefs.edit().putInt("panel_w", lp.width).putInt("panel_h", lp.height).apply()
                    root.post { updatePanelRect(root) }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(root, lp)
            root.post { updatePanelRect(root) }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun applyTextSizes(panelW: Int) {
        moveText?.setTextSize(TypedValue.COMPLEX_UNIT_PX, panelW * 0.13f)
        evalText?.setTextSize(TypedValue.COMPLEX_UNIT_PX, panelW * 0.068f)
        movesText?.setTextSize(TypedValue.COMPLEX_UNIT_PX, panelW * 0.065f)
        btnRow?.let { row ->
            val bh = max(dp(26), (panelW * 0.16f).toInt())
            for (i in 0 until row.childCount) {
                val v = row.getChildAt(i)
                v.layoutParams = LinearLayout.LayoutParams(0, bh, 1f)
            }
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            setPadding(0, 0, 0, 0)
            minWidth = 0
            minimumWidth = 0
            isAllCaps = false
            setOnClickListener { onClick() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        panel?.let { try { windowManager?.removeView(it) } catch (_: Exception) { } }
        arrowView?.let { try { windowManager?.removeView(it) } catch (_: Exception) { } }
        panel = null
        arrowView = null
        panelRectCache = null
        instance = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private class ArrowView(context: Context) : View(context) {
        var state: ArrowState? = null
        private val pFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val pStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val pBadge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#DD111827")
        }
        private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val s = state ?: return
            val rect = s.rect
            if (rect.width() < 8f || rect.height() < 8f) return
            val cw = rect.width() / 8f
            val ch = rect.height() / 8f
            val cell = min(cw, ch)

            fun center(sq: Int): PointF {
                val file = sq % 8
                val rank = sq / 8
                val col = if (s.flipped) 7 - file else file
                val row = if (s.flipped) rank else 7 - rank
                return PointF(rect.left + (col + 0.5f) * cw, rect.top + (row + 0.5f) * ch)
            }

            fun drawArrow(a: PointF, b: PointF, color: Int, widthScale: Float) {
                val dx = b.x - a.x
                val dy = b.y - a.y
                val len = hypot(dx, dy)
                if (len <= 1f) return
                val ux = dx / len
                val uy = dy / len
                val sx = a.x + ux * cell * 0.22f
                val sy = a.y + uy * cell * 0.22f
                val ex = b.x - ux * cell * 0.18f
                val ey = b.y - uy * cell * 0.18f
                val head = cell * 0.42f
                val bodyW = cell * 0.13f * widthScale
                val bx = ex - ux * head * 0.75f
                val by = ey - uy * head * 0.75f
                val px = -uy
                val py = ux
                val hw = head * 0.62f
                val path = Path().apply {
                    moveTo(ex + ux * head * 0.25f, ey + uy * head * 0.25f)
                    lineTo(bx + px * hw, by + py * hw)
                    lineTo(bx - px * hw, by - py * hw)
                    close()
                }
                // Dark outline pass.
                pStroke.color = Color.parseColor("#B3000000")
                pStroke.strokeWidth = bodyW + cell * 0.06f
                canvas.drawLine(sx, sy, bx, by, pStroke)
                pStroke.strokeWidth = cell * 0.06f
                canvas.drawPath(path, pStroke)
                pFill.color = Color.parseColor("#B3000000")
                canvas.drawPath(path, pFill)
                // Colour pass.
                pStroke.color = color
                pStroke.strokeWidth = bodyW
                canvas.drawLine(sx, sy, bx, by, pStroke)
                pFill.color = color
                pStroke.strokeWidth = cell * 0.025f
                canvas.drawPath(path, pFill)
                canvas.drawPath(path, pStroke)
            }

            // Backup arrow first (blue), then the main arrow (green) on top.
            if (s.from2 >= 0 && s.to2 >= 0) {
                drawArrow(center(s.from2), center(s.to2), Color.parseColor("#E63B82F6"), 0.9f)
            }
            if (s.from >= 0 && s.to >= 0) {
                drawArrow(center(s.from), center(s.to), Color.parseColor("#E622C55E"), 1f)
            }

            // Eval badge near the top-left inside the board.
            val label = s.label
            if (label.isNotEmpty()) {
                pText.textSize = cell * 0.34f
                val tw = pText.measureText(label)
                val padH = cell * 0.16f
                val padV = cell * 0.10f
                val fm = pText.fontMetrics
                val th = fm.descent - fm.ascent
                val bw = tw + padH * 2
                val bh = th + padV * 2
                val bx0 = (rect.left + cell * 0.12f).coerceAtLeast(4f)
                val by0 = (rect.top + cell * 0.12f).coerceAtLeast(4f)
                val rr = cell * 0.14f
                val box = RectF(bx0, by0, bx0 + bw, by0 + bh)
                canvas.drawRoundRect(box, rr, rr, pBadge)
                val baseline = by0 + padV - fm.ascent
                canvas.drawText(label, bx0 + bw / 2f, baseline, pText)
            }
        }
    }
}
