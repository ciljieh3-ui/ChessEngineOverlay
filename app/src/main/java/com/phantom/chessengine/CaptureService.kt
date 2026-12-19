package com.phantom.chessengine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class CaptureService : Service() {
    companion object {
        const val ACTION_CALIB_DONE = "com.phantom.chessengine.CALIB_DONE"
        const val CALIB_FILE = "calib_screen.png"
        private const val ACTION_TOGGLE_SIDE = "com.phantom.chessengine.TOGGLE_SIDE"
        private const val ACTION_TOGGLE_FLIP = "com.phantom.chessengine.TOGGLE_FLIP"
        private const val ACTION_CYCLE_LEVEL = "com.phantom.chessengine.CYCLE_LEVEL"
        private const val HIDE_MS = 55L
        private const val POLL_MS = 220L
        private const val DIFF_SAMPLES = 80
        private const val DIFF_THRESHOLD = 26
    }

    private data class ScreenInfo(val w: Int, val h: Int, val rotation: Int, val dpi: Int)

    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var capW = 0
    private var capH = 0
    private var capRotation = 0
    private var capDpi = 0
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)
    private lateinit var reader: BoardReader
    private lateinit var engine: EngineBridge
    @Volatile private var engineReady = false
    private var sideToMove: Char = 'w'
    private var flipped: Boolean = false
    private var flipManual: Boolean = false
    private var playerColor: Char = 'w'
    private val cfgPrefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    @Volatile private var toggleSideRequested = false
    @Volatile private var flipRequested = false
    @Volatile private var cycleLevelRequested = false
    @Volatile private var reevaluate = false

    // Engine strength profiles (like ChessArrow engine profiles).
    // Each level changes how long Stockfish may think.
    private val levelNames = arrayOf("Kuat", "Sedang", "Lemah", "Kilat")
    private val levelTimes = intArrayOf(1000, 500, 200, 60)
    private var levelIdx = 0

    // Board tracking state, owned by the capture loop.
    private var activeRect: RectF? = null
    private var lastPhysical: Array<CharArray>? = null
    private var lastView: Array<CharArray>? = null
    private var baseline: IntArray? = null
    private var resyncNeeded = true
    private var pendingView: Array<CharArray>? = null
    private var pendingCheck = false
    private var pendingMover: Char? = null
    private var pendingSan: String? = null
    private var lastPanelMain = ""
    private var lastPanelEval = ""

    // Moves played in this game, in order, with the colour that made each move.
    private val moves = ArrayList<Pair<Char, String>>()
    private var panelMoves = ""
    private var lastPanelMoves = ""

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Capture stopped by the system or the user. Cleanup happens in onDestroy.
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_TOGGLE_SIDE -> toggleSideRequested = true
                ACTION_TOGGLE_FLIP -> flipRequested = true
                ACTION_CYCLE_LEVEL -> cycleLevelRequested = true
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        reader = BoardReader(this, cfgPrefs)
        engine = EngineBridge(this)
        sideToMove = cfgPrefs.getString("side_to_move", "w")?.firstOrNull() ?: 'w'
        flipped = cfgPrefs.getBoolean("board_flip", false)
        flipManual = cfgPrefs.getBoolean("flip_manual", false)
        playerColor = if (flipped) 'b' else 'w'
        levelIdx = cfgPrefs.getInt("engine_level", 0).coerceIn(0, levelTimes.size - 1)
        val filter = IntentFilter().apply {
            addAction(ACTION_TOGGLE_SIDE)
            addAction(ACTION_TOGGLE_FLIP)
            addAction(ACTION_CYCLE_LEVEL)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must become foreground fast, and before MediaProjection is requested on Android 14+.
        try {
            startForeground(1, buildNotification())
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        val data = intent?.getParcelableExtra("data") as? Intent
        val code = intent?.getIntExtra("code", 0) ?: 0
        val calibrate = intent?.getBooleanExtra("calibrate", false) ?: false
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try { mpm.getMediaProjection(code, data) } catch (_: Exception) { null }
        if (proj == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        projection = proj
        // Android 14+ requires a callback before createVirtualDisplay.
        try { proj.registerCallback(projectionCallback, Handler(Looper.getMainLooper())) } catch (_: Exception) { }
        if (!openCapture(currentScreen())) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (calibrate) {
            scope.launch { captureForCalibration() }
        } else {
            scope.launch {
                engineReady = try { engine.start(); true } catch (_: Exception) { false }
                captureLoop()
            }
        }
        return START_NOT_STICKY
    }

    private fun currentScreen(): ScreenInfo {
        val dm = getSystemService(DisplayManager::class.java)
        val d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val p = Point()
        @Suppress("DEPRECATION")
        d.getRealSize(p)
        return ScreenInfo(p.x, p.y, d.rotation, resources.displayMetrics.densityDpi)
    }

    private fun openCapture(scr: ScreenInfo): Boolean {
        closeCapture()
        val proj = projection ?: return false
        val ir = try {
            ImageReader.newInstance(scr.w, scr.h, PixelFormat.RGBA_8888, 3)
        } catch (_: Exception) {
            null
        }
        if (ir == null) return false
        val vd = try {
            proj.createVirtualDisplay(
                "chesscap", scr.w, scr.h, scr.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                ir.surface, null, null
            )
        } catch (_: Exception) {
            null
        }
        if (vd == null) {
            try { ir.close() } catch (_: Exception) { }
            return false
        }
        imageReader = ir
        virtualDisplay = vd
        capW = scr.w
        capH = scr.h
        capRotation = scr.rotation
        capDpi = scr.dpi
        return true
    }

    private fun closeCapture() {
        try { virtualDisplay?.release() } catch (_: Exception) { }
        try { imageReader?.close() } catch (_: Exception) { }
        virtualDisplay = null
        imageReader = null
    }

    private suspend fun captureForCalibration() {
        var bmp: Bitmap? = null
        for (i in 0 until 30) {
            val img = try { imageReader?.acquireLatestImage() } catch (_: Exception) { null }
            if (img != null) {
                try {
                    bmp = imageToBitmap(img, capW, capH)
                } catch (_: Exception) {
                    bmp = null
                } finally {
                    try { img.close() } catch (_: Exception) { }
                }
                if (bmp != null) break
            }
            delay(100)
        }
        if (bmp != null) {
            try {
                FileOutputStream(File(cacheDir, CALIB_FILE)).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            } catch (_: Exception) { }
            try { bmp.recycle() } catch (_: Exception) { }
        }
        sendBroadcast(Intent(ACTION_CALIB_DONE).setPackage(packageName))
        stopSelf()
    }

    private suspend fun captureLoop() {
        var missCount = 0
        var lastDetectAt = 0L

        while (scope.isActive) {
            try {
                // Follow device rotation / display size changes.
                val scr = currentScreen()
                if (scr.w != capW || scr.h != capH || scr.rotation != capRotation) {
                    if (!openCapture(scr)) {
                        delay(300)
                        continue
                    }
                    activeRect = null
                    lastPhysical = null
                    lastView = null
                    baseline = null
                    pendingView = null
                    pendingCheck = false
                    pendingMover = null
                    pendingSan = null
                    resyncNeeded = true
                    missCount = 0
                    lastPanelMain = ""
                    lastPanelEval = ""
                    OverlayService.clearArrow()
                }
                if (imageReader == null) {
                    delay(300)
                    continue
                }
                val ir = imageReader!!

                // Panel buttons.
                if (toggleSideRequested) {
                    toggleSideRequested = false
                    sideToMove = if (sideToMove == 'w') 'b' else 'w'
                    cfgPrefs.edit().putString("side_to_move", sideToMove.toString()).apply()
                    reevaluate = true
                }
                if (flipRequested) {
                    flipRequested = false
                    flipped = !flipped
                    flipManual = true
                    playerColor = if (flipped) 'b' else 'w'
                    cfgPrefs.edit().putBoolean("board_flip", flipped).putBoolean("flip_manual", true).apply()
                    lastView = lastPhysical?.let { reader.toView(it, flipped) }
                    reevaluate = true
                }
                if (cycleLevelRequested) {
                    cycleLevelRequested = false
                    levelIdx = (levelIdx + 1) % levelTimes.size
                    cfgPrefs.edit().putInt("engine_level", levelIdx).apply()
                    reevaluate = true
                }
                if (reevaluate) {
                    reevaluate = false
                    val lv = lastView
                    val ar = activeRect
                    if (lv != null && ar != null) showForTurn(lv, ar)
                    baseline = null
                    resyncNeeded = true
                    delay(POLL_MS)
                    continue
                }

                val rect = activeRect
                if (rect == null) {
                    // Find the board. Done rarely so the overlay does not blink while searching.
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastDetectAt >= 700L) {
                        lastDetectAt = now
                        val bmp = grabClean(ir, hidePanel = true)
                        if (bmp != null) {
                            try {
                                reader.resetSet()
                                val found = reader.detectBoard(bmp)
                                if (found != null) {
                                    val grid = reader.readGrid(bmp, found)
                                    if (grid != null) {
                                        applyAutoFlip(grid)
                                        val view = reader.toView(grid, flipped)
                                        if (reader.isPlausible(view)) {
                                            activeRect = found
                                            lastPhysical = grid
                                            lastView = view
                                            missCount = 0
                                            handleFirstBoard(view, found)
                                            baseline = null
                                            resyncNeeded = true
                                            delay(POLL_MS)
                                            continue
                                        }
                                    }
                                    reader.resetSet()
                                }
                            } finally {
                                try { bmp.recycle() } catch (_: Exception) { }
                            }
                            if (activeRect == null) missCount++
                        }
                    }
                    if (activeRect == null) {
                        if (missCount >= 2) setPanel("Mencari papan...", "")
                        delay(120)
                        continue
                    }
                }

                val board = activeRect!!
                val hidePanel = panelOverlaps(board)

                if (resyncNeeded) {
                    // Take a fresh visible-overlay reference frame after the arrow/panel settled.
                    delay(140)
                    val bmp = grabVisible(ir)
                    if (bmp != null) {
                        baseline = signature(bmp, board)
                        try { bmp.recycle() } catch (_: Exception) { }
                    }
                    resyncNeeded = false
                    delay(POLL_MS)
                    continue
                }

                if (pendingCheck) {
                    // Verify an ambiguous board with one more clean read.
                    pendingCheck = false
                    val expected = pendingView
                    val bmp = grabClean(ir, hidePanel)
                    if (bmp != null) {
                        try {
                            val grid = reader.readGrid(bmp, board)
                            if (grid != null) {
                                applyAutoFlip(grid)
                                val view = reader.toView(grid, flipped)
                                if (reader.isPlausible(view)) {
                                    applyNewView(grid, view, board, expected)
                                } else {
                                    reader.resetSet()
                                    pendingView = null
                                    pendingMover = null
                                    pendingSan = null
                                }
                            } else {
                                reader.resetSet()
                                pendingView = null
                                pendingMover = null
                                pendingSan = null
                            }
                        } finally {
                            try { bmp.recycle() } catch (_: Exception) { }
                        }
                    } else {
                        pendingView = null
                        pendingMover = null
                        pendingSan = null
                    }
                    baseline = null
                    resyncNeeded = true
                    delay(POLL_MS)
                    continue
                }

                // Poll with the overlay visible: the arrow and panel are static, so any
                // pixel change inside the board area means the game screen changed.
                val bmp = grabVisible(ir)
                if (bmp != null) {
                    val sig = signature(bmp, board)
                    try { bmp.recycle() } catch (_: Exception) { }
                    if (sig != null) {
                        val base = baseline
                        if (base == null) {
                            baseline = sig
                            delay(POLL_MS)
                            continue
                        }
                        if (signatureDiff(base, sig) <= DIFF_THRESHOLD) {
                            baseline = sig
                            delay(POLL_MS)
                            continue
                        }
                        // Change seen: let the move animation finish, hide briefly, read clean.
                        val clean = grabClean(ir, hidePanel, settleMs = 180L)
                        if (clean != null) {
                            try {
                                val grid = reader.readGrid(clean, board)
                                if (grid != null) {
                                    applyAutoFlip(grid)
                                    val view = reader.toView(grid, flipped)
                                    if (reader.isPlausible(view)) {
                                        applyNewView(grid, view, board, null)
                                    } else {
                                        reader.resetSet()
                                    }
                                } else {
                                    reader.resetSet()
                                }
                            } finally {
                                try { clean.recycle() } catch (_: Exception) { }
                            }
                        }
                        baseline = null
                        resyncNeeded = true
                    }
                }
            } catch (_: Exception) {
                try { OverlayService.setCaptureHidden(false, true) } catch (_: Exception) { }
            }
            delay(POLL_MS)
        }
    }

    /** Updates the flip flag from the home-rank pattern unless the user set it manually. */
    private fun applyAutoFlip(grid: Array<CharArray>) {
        if (flipManual) return
        val auto = reader.detectFlipped(grid) ?: return
        if (auto != flipped) {
            flipped = auto
            playerColor = if (flipped) 'b' else 'w'
            cfgPrefs.edit().putBoolean("board_flip", flipped).apply()
        }
    }

    private fun handleFirstBoard(view: Array<CharArray>, rect: RectF) {
        val saved = cfgPrefs.getString("side_to_move", null)?.firstOrNull()
        val check = reader.checkSide(view)
        sideToMove = when {
            reader.isStartPosition(view) -> 'w'
            check != null -> check
            saved == 'w' || saved == 'b' -> saved
            else -> playerColor
        }
        cfgPrefs.edit().putString("side_to_move", sideToMove.toString()).apply()
        showForTurn(view, rect)
    }

    private fun applyNewView(grid: Array<CharArray>, view: Array<CharArray>, rect: RectF, expected: Array<CharArray>?) {
        if (expected != null && !reader.sameView(expected, view)) {
            // Board changed again while verifying; verify the new position instead.
            pendingView = view
            pendingCheck = true
            lastPhysical = grid
            return
        }
        val prev = lastView
        if (prev == null) {
            lastPhysical = grid
            lastView = view
            handleFirstBoard(view, rect)
            return
        }
        if (reader.sameView(prev, view)) {
            lastPhysical = grid
            return
        }
        if (reader.isStartPosition(view)) {
            sideToMove = 'w'
            cfgPrefs.edit().putString("side_to_move", "w").apply()
            lastPhysical = grid
            lastView = view
            pendingView = null
            pendingMover = null
            pendingSan = null
            resetMoves()
            showForTurn(view, rect)
            return
        }
        val mover = reader.inferMover(prev, view)
        if (mover != null) {
            val newSide = if (mover == 'w') 'b' else 'w'
            val san = reader.describeMove(prev, view, mover) ?: "\u2026"
            val check = reader.checkSide(view)
            if (check != null && check != newSide) {
                // Contradiction: do not trust a single noisy read.
                pendingView = view
                pendingMover = mover
                pendingSan = san
                pendingCheck = true
                lastPhysical = grid
                return
            }
            sideToMove = newSide
            cfgPrefs.edit().putString("side_to_move", sideToMove.toString()).apply()
            lastPhysical = grid
            lastView = view
            pendingView = null
            pendingMover = null
            pendingSan = null
            appendMove(mover, san)
            showForTurn(view, rect)
            return
        }
        if (expected != null) {
            // Confirmed ambiguous change (undo, new game, fast two-move sequence).
            pendingMover?.let { m -> pendingSan?.let { s -> appendMove(m, s) } }
            pendingMover = null
            pendingSan = null
            val check = reader.checkSide(view)
            if (check != null) {
                sideToMove = check
                cfgPrefs.edit().putString("side_to_move", sideToMove.toString()).apply()
            }
            lastPhysical = grid
            lastView = view
            pendingView = null
            showForTurn(view, rect)
            return
        }
        // Ambiguous change: confirm with one more clean read before touching the arrow.
        pendingView = view
        pendingMover = null
        pendingSan = null
        pendingCheck = true
        lastPhysical = grid
    }

    private fun showForTurn(view: Array<CharArray>, rect: RectF) {
        if (sideToMove != playerColor) {
            OverlayService.clearArrow()
            setPanel("Menunggu lawan...", "")
            return
        }
        if (!engineReady) {
            OverlayService.clearArrow()
            setPanel("Mesin belum siap", "")
            return
        }
        val fen = reader.buildFen(view, sideToMove)
        val thinkMs = levelTimes[levelIdx]
        val lines = try { engine.analyze(fen, 2, thinkMs) } catch (_: Exception) { emptyList() }
        val best = lines.firstOrNull()
        if (best == null) {
            OverlayService.clearArrow()
            setPanel("Tidak ada langkah", "")
            return
        }
        val label = formatEval(best)
        val from = squareIndex(best.move, 0)
        val to = squareIndex(best.move, 2)
        val alt = lines.getOrNull(1)?.takeIf { it.move != best.move }
        val from2 = if (alt != null) squareIndex(alt.move, 0) else -1
        val to2 = if (alt != null) squareIndex(alt.move, 2) else -1
        if (from >= 0 && to >= 0) {
            OverlayService.setArrow(from, to, label, rect, flipped, from2, to2)
        } else {
            OverlayService.clearArrow()
        }
        val lvName = levelNames[levelIdx]
        val evalText = if (alt != null && from2 >= 0 && to2 >= 0) {
            "$lvName  \u2022  $label  \u2022  ${alt.move} ${formatEval(alt)}"
        } else {
            "$lvName  \u2022  $label"
        }
        setPanel(best.move, evalText)
    }

    private fun setPanel(main: String, eval: String = "") {
        if (main == lastPanelMain && eval == lastPanelEval && panelMoves == lastPanelMoves) return
        lastPanelMain = main
        lastPanelEval = eval
        lastPanelMoves = panelMoves
        OverlayService.update(main, eval, panelMoves)
    }

    private fun resetMoves() {
        moves.clear()
        panelMoves = ""
    }

    private fun appendMove(mover: Char, san: String) {
        moves.add(Pair(mover, san))
        panelMoves = tailMoves(formatMoveList())
    }

    private fun formatMoveList(): String {
        if (moves.isEmpty()) return ""
        val sb = StringBuilder()
        var num = 1
        for (i in moves.indices) {
            val mover = moves[i].first
            val san = moves[i].second
            if (mover == 'w') {
                sb.append(num).append(". ").append(san).append(' ')
            } else {
                if (i == 0) sb.append(num).append("... ")
                sb.append(san).append(' ')
                num++
            }
        }
        return sb.toString().trim()
    }

    /** Keeps the newest moves so the text fits in the panel. */
    private fun tailMoves(full: String, max: Int = 140): String {
        if (full.length <= max) return full
        var cut = full.length - max
        val space = full.indexOf(' ', cut)
        if (space in 0 until full.length - 1) cut = space + 1
        return "\u2026 " + full.substring(cut)
    }

    private fun panelOverlaps(rect: RectF): Boolean {
        val pr = OverlayService.panelRect() ?: return true
        return RectF.intersects(pr, rect)
    }

    private fun grabVisible(ir: ImageReader): Bitmap? {
        val img = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return null
        return try {
            imageToBitmap(img, capW, capH)
        } catch (_: Exception) {
            null
        } finally {
            try { img.close() } catch (_: Exception) { }
        }
    }

    /** Hides the overlay for a few frames and returns a capture without it. */
    private suspend fun grabClean(ir: ImageReader, hidePanel: Boolean, settleMs: Long = 0L): Bitmap? {
        if (settleMs > 0) delay(settleMs)
        OverlayService.setCaptureHidden(true, hidePanel)
        delay(HIDE_MS)
        val img = try { ir.acquireLatestImage() } catch (_: Exception) { null }
        val bmp = if (img != null) {
            try {
                imageToBitmap(img, capW, capH)
            } catch (_: Exception) {
                null
            } finally {
                try { img.close() } catch (_: Exception) { }
            }
        } else null
        OverlayService.setCaptureHidden(false, hidePanel)
        return bmp
    }

    /** Small colour sample grid of the board area, used to spot screen changes cheaply. */
    private fun signature(bmp: Bitmap, rect: RectF): IntArray? {
        val l = rect.left.toInt().coerceIn(0, bmp.width - 2)
        val t = rect.top.toInt().coerceIn(0, bmp.height - 2)
        val r = rect.right.toInt().coerceIn(l + 2, bmp.width)
        val b = rect.bottom.toInt().coerceIn(t + 2, bmp.height)
        val bw = r - l
        val bh = b - t
        if (bw <= 0 || bh <= 0) return null
        val out = IntArray(DIFF_SAMPLES * DIFF_SAMPLES)
        for (j in 0 until DIFF_SAMPLES) {
            val y = t + ((j * 2 + 1) * bh) / (DIFF_SAMPLES * 2)
            for (i in 0 until DIFF_SAMPLES) {
                val x = l + ((i * 2 + 1) * bw) / (DIFF_SAMPLES * 2)
                out[j * DIFF_SAMPLES + i] = bmp.getPixel(x, y)
            }
        }
        return out
    }

    private fun signatureDiff(a: IntArray, b: IntArray): Int {
        if (a.size != b.size) return Int.MAX_VALUE
        var n = 0
        for (k in a.indices) {
            val p = a[k]
            val q = b[k]
            val dr = abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF))
            val dg = abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF))
            val db = abs((p and 0xFF) - (q and 0xFF))
            if (dr > 40 || dg > 40 || db > 40) n++
        }
        return n
    }

    private fun formatEval(line: EngineBridge.Line): String {
        val mate = line.mate
        if (mate != null) {
            return if (mate > 0) "M$mate 100%" else "M${-mate} 0%"
        }
        val win = (100.0 / (1.0 + Math.exp(-0.00368208 * line.cp))).coerceIn(0.0, 100.0)
        val pawns = String.format(Locale.US, "%+.1f", line.cp / 100.0)
        return "$pawns ${win.roundToInt()}%"
    }

    /** "e2" -> 0..63 with a1=0. Returns -1 for invalid input. */
    private fun squareIndex(move: String, offset: Int): Int {
        if (move.length < offset + 2) return -1
        val f = move[offset] - 'a'
        val r = move[offset + 1] - '1'
        if (f !in 0..7 || r !in 0..7) return -1
        return r * 8 + f
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(receiver) } catch (_: Exception) { }
        job.cancel()
        try { engine.stop() } catch (_: Exception) { }
        try { projection?.unregisterCallback(projectionCallback) } catch (_: Exception) { }
        closeCapture()
        try { projection?.stop() } catch (_: Exception) { }
        projection = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val channelId = "cap"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Capture", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("ChessEngine")
            .setContentText("Capturing")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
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
