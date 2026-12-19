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
    private lateinit var moveSelector: MoveSelector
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
                "com.phantom.chessengine.TOGGLE_SIDE" -> sideToMove = if (sideToMove == 'w') 'b' else 'w'
                "com.phantom.chessengine.TOGGLE_FLIP" -> flipped = !flipped
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        reader = BoardReader(this, cfgPrefs)
        engine = EngineBridge(this)
        moveSelector = MoveSelector(sessionPrefs, cfgPrefs, engine)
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
        while (scope.isActive) {
            try {
                val img = ir.acquireLatestImage()
                if (img != null) {
                    val bmp = try {
                        imageToBitmap(img, w, h)
                    } finally {
                        try { img.close() } catch (_: Exception) { }
                    }
                    try {
                        val fen = reader.readFen(bmp, sideToMove, flipped)
                        val sel = moveSelector.select(fen)
                        if (sel != null) {
                            OverlayService.update("${sel.move} (${sel.uciIndex + 1}/5, ${sel.thinkMs}ms)")
                            OverlayService.updateEngineInfo(sel.move, 0)
                            delay(sel.thinkMs)
                        } else {
                            delay(700)
                        }
                    } catch (_: Exception) {
                        delay(700)
                    } finally {
                        bmp.recycle()
                    }
                } else {
                    delay(700)
                }
            } catch (_: Exception) {
                delay(700)
            }
        }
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
