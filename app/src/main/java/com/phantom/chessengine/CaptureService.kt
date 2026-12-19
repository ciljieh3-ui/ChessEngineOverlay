package com.phantom.chessengine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.graphics.Bitmap
import android.graphics.PixelFormat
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
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.roundToInt

class CaptureService : Service() {
    companion object {
        const val ACTION_CALIB_DONE = "com.phantom.chessengine.CALIB_DONE"
        const val CALIB_FILE = "calib_screen.png"
    }

    private var projection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + job)
    private lateinit var reader: BoardReader
    private lateinit var engine: EngineBridge
    private var sideToMove: Char = 'w'
    private var flipped: Boolean = false
    private val cfgPrefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }
    private val sessionPrefs by lazy { getSharedPreferences("session", Context.MODE_PRIVATE) }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Capture stopped by the system or the user. Cleanup happens in onDestroy.
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                "com.phantom.chessengine.TOGGLE_SIDE" -> {
                    sideToMove = if (sideToMove == 'w') 'b' else 'w'
                    cfgPrefs.edit().putString("side_to_move", sideToMove.toString()).apply()
                    forceReanalyze = true
                }
                "com.phantom.chessengine.TOGGLE_FLIP" -> {
                    flipped = !flipped
                    cfgPrefs.edit().putBoolean("board_flip", flipped).apply()
                    forceReanalyze = true
                }
            }
        }
    }

    @Volatile private var forceReanalyze = false

    override fun onCreate() {
        super.onCreate()
        reader = BoardReader(this, cfgPrefs)
        engine = EngineBridge(this)
        sideToMove = cfgPrefs.getString("side_to_move", "w")?.firstOrNull() ?: 'w'
        flipped = cfgPrefs.getBoolean("board_flip", false)
        val filter = IntentFilter().apply {
            addAction("com.phantom.chessengine.TOGGLE_SIDE")
            addAction("com.phantom.chessengine.TOGGLE_FLIP")
        }
        registerReceiver(receiver, filter)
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
        val dm = resources.displayMetrics
        val ir = try {
            ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 3)
        } catch (_: Exception) { null }
        if (ir == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        imageReader = ir
        val vd = try {
            proj.createVirtualDisplay(
                "chesscap", dm.widthPixels, dm.heightPixels, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                ir.surface, null, null
            )
        } catch (_: Exception) { null }
        if (vd == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        virtualDisplay = vd
        if (calibrate) {
            scope.launch { captureForCalibration(ir, dm.widthPixels, dm.heightPixels) }
        } else {
            scope.launch {
                try { engine.start() } catch (_: Exception) { }
                captureLoop(ir, dm.widthPixels, dm.heightPixels)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun captureForCalibration(ir: ImageReader, w: Int, h: Int) {
        var bmp: Bitmap? = null
        for (i in 0 until 30) {
            try {
                val img = ir.acquireLatestImage()
                if (img != null) {
                    try {
                        bmp = imageToBitmap(img, w, h)
                    } finally {
                        try { img.close() } catch (_: Exception) { }
                    }
                    if (bmp != null) break
                }
            } catch (_: Exception) { }
            delay(100)
        }
        if (bmp != null) {
            try {
                FileOutputStream(File(cacheDir, CALIB_FILE)).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            } catch (_: Exception) { }
        }
        sendBroadcast(Intent(ACTION_CALIB_DONE).setPackage(packageName))
        stopSelf()
    }

    private suspend fun captureLoop(ir: ImageReader, w: Int, h: Int) {
        var lastBoard = ""
        var lastFen = ""
        var activeRect: RectF? = null
        while (scope.isActive) {
            try {
                // Hide our own overlay so the capture shows only the game app.
                OverlayService.setVisible(false)
                delay(70)
                val img = ir.acquireLatestImage()
                OverlayService.setVisible(true)
                if (img != null) {
                    val bmp = try {
                        imageToBitmap(img, w, h)
                    } finally {
                        try { img.close() } catch (_: Exception) { }
                    }
                    try {
                        var board = ""
                        // 1) Reuse the last board area while it still gives a valid board.
                        activeRect?.let { rect ->
                            board = safeRead(bmp, rect)
                            if (!reader.isValidBoard(board)) board = ""
                        }
                        // 2) Auto-detect the board area.
                        if (board.isEmpty()) {
                            reader.resetSet()
                            val auto = reader.detectBoard(bmp)
                            if (auto != null) {
                                board = safeRead(bmp, auto)
                                if (reader.isValidBoard(board)) {
                                    activeRect = auto
                                } else {
                                    board = ""
                                    activeRect = null
                                }
                            }
                        }
                        // 3) Manual calibration as fallback.
                        if (board.isEmpty()) {
                            val manual = reader.boardRect()
                            if (manual != null) {
                                board = safeRead(bmp, manual)
                                if (reader.isValidBoard(board)) activeRect = manual else board = ""
                            }
                        }
                        if (board.isEmpty()) {
                            lastBoard = ""
                            lastFen = ""
                            OverlayService.clearArrow()
                            OverlayService.update("Papan tidak ditemukan")
                        } else {
                            if (forceReanalyze) {
                                forceReanalyze = false
                                lastBoard = ""
                            }
                            if (board != lastBoard) {
                                val prev = lastBoard
                                lastBoard = board
                                if (prev.isNotEmpty() && reader.isValidBoard(prev)) {
                                    // Board changed: the side to move switched.
                                    sideToMove = if (sideToMove == 'w') 'b' else 'w'
                                    cfgPrefs.edit().putString("side_to_move", sideToMove.toString()).apply()
                                }
                                val fen = reader.buildFen(board, sideToMove)
                                if (fen != lastFen) {
                                    lastFen = fen
                                    analyzeAndShow(fen, activeRect)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        bmp.recycle()
                    }
                }
            } catch (_: Exception) {
                OverlayService.setVisible(true)
            }
            delay(400)
        }
    }

    private fun safeRead(bmp: Bitmap, rect: RectF): String {
        return try { reader.readBoard(bmp, flipped, rect) } catch (_: Exception) { "" }
    }

    private fun analyzeAndShow(fen: String, rect: RectF?) {
        val lines = engine.analyze(fen, 1, 1200)
        val best = lines.firstOrNull() ?: return
        val label = formatEval(best)
        val from = squareIndex(best.move, 0)
        val to = squareIndex(best.move, 2)
        if (from >= 0 && to >= 0 && rect != null) {
            OverlayService.setArrow(from, to, label, rect, flipped)
        }
        OverlayService.update("${best.move}   $label")
    }

    private fun formatEval(line: EngineBridge.Line): String {
        val mate = line.mate
        if (mate != null) {
            return if (mate > 0) "M$mate 100%" else "M${-mate} 0%"
        }
        val win = 100.0 / (1.0 + Math.exp(-0.00368208 * line.cp))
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
        try { virtualDisplay?.release() } catch (_: Exception) { }
        try { projection?.stop() } catch (_: Exception) { }
        try { imageReader?.close() } catch (_: Exception) { }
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
