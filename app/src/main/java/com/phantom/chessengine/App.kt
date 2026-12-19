package com.phantom.chessengine

import android.app.Application
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val f = File(filesDir, "last_crash.txt")
                f.writeText(e.stackTraceToString())
            } catch (_: Exception) { }
            prev?.uncaughtException(t, e)
        }
    }
}
