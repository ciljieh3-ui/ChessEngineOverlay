package com.phantom.chessengine

import android.content.SharedPreferences
import java.util.Calendar
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random

class MoveSelector(
    private val prefsSession: SharedPreferences,
    private val prefsCfg: SharedPreferences,
    private val engine: EngineBridge
) {
    data class Selection(val move: String, val thinkMs: Long, val uciIndex: Int)

    companion object {
        val WEIGHTS = mapOf(
            1000 to intArrayOf(30, 25, 20, 15, 10),
            1400 to intArrayOf(45, 25, 15, 10, 5),
            1800 to intArrayOf(60, 22, 10, 5, 3),
            2200 to intArrayOf(75, 15, 7, 2, 1)
        )
        val MEDIAN_MS = mapOf(
            1000 to 2000L, 1400 to 4000L, 1800 to 8000L, 2200 to 12000L
        )
    }

    fun select(fen: String): Selection? {
        val top = engine.topMoves(fen, 5, 1000)
        if (top.isEmpty()) return null
        val rating = prefsCfg.getInt("target_rating", 1400)
        val w = WEIGHTS[rating] ?: WEIGHTS[1400]!!
        var idx = weightedRoll(w, top.size)

        // session state
        var gamesToday = prefsSession.getInt("games_today", 0)
        var streak = prefsSession.getInt("streak", 0)
        var tilt = prefsSession.getBoolean("tilt", false)
        var dateIso = prefsSession.getString("date_iso", "") ?: ""
        val today = todayIso()
        if (dateIso != today) {
            gamesToday = 0
            streak = 0
            tilt = false
            dateIso = today
        }
        if (streak >= 5) idx = minOf(idx, 3)
        if (tilt) idx = minOf(idx, 2)

        val blundersRecent = prefsSession.getInt("blunders_recent", 0)
        if (blundersRecent == 0 && Random.nextDouble() < 0.15 && top.size >= 4) {
            idx = 3
        }
        if (idx > top.size - 1) idx = top.size - 1
        if (idx < 0) idx = 0

        var thinkMs = logNormal(MEDIAN_MS[rating] ?: 4000L, 0.7)
        thinkMs = thinkMs.coerceIn(500L, 60000L)
        if (isOpening(fen)) thinkMs = 1500L
        if (tacticPosition(top)) thinkMs = (thinkMs * 1.8).toLong()
        if (forcedMove(top)) thinkMs = (thinkMs * 0.4).toLong()
        if (tilt) thinkMs = (thinkMs * 0.5).toLong()

        val move = top[idx].first

        prefsSession.edit()
            .putInt("games_today", gamesToday)
            .putInt("streak", streak)
            .putBoolean("tilt", tilt)
            .putString("date_iso", dateIso)
            .apply()

        return Selection(move, thinkMs, idx)
    }

    fun onGameEnd(won: Boolean) {
        var gamesToday = prefsSession.getInt("games_today", 0)
        var streak = prefsSession.getInt("streak", 0)
        var tilt = prefsSession.getBoolean("tilt", false)
        gamesToday += 1
        streak = if (won) streak + 1 else 0
        if (streak == 0 && gamesToday >= 2) tilt = true
        if (streak > 0) tilt = false
        val editor = prefsSession.edit()
            .putInt("games_today", gamesToday)
            .putInt("streak", streak)
            .putBoolean("tilt", tilt)
        if (won) editor.putInt("blunders_recent", 0)
        editor.apply()
    }

    private fun isOpening(fen: String): Boolean {
        val fields = fen.split(" ")
        if (fields.size < 6) return false
        val fullmove = fields[5].toIntOrNull() ?: 1
        return fullmove <= 8
    }

    private fun tacticPosition(top: List<Pair<String, Int>>): Boolean {
        if (top.isEmpty()) return false
        val cp = top[0].second
        return cp > 300 || cp < -300
    }

    private fun forcedMove(top: List<Pair<String, Int>>): Boolean {
        return top.size < 2
    }

    private fun weightedRoll(weights: IntArray, size: Int): Int {
        val total = weights.take(size).sum().coerceAtLeast(1)
        var r = Random.nextDouble() * total
        var acc = 0
        for (i in 0 until size) {
            acc += weights[i]
            if (r < acc) return i
        }
        return size - 1
    }

    private fun logNormal(median: Long, sigma: Double): Long {
        val g = gaussian()
        return (exp(ln(median.toDouble()) + sigma * g)).toLong()
    }

    private fun gaussian(): Double {
        // Box-Muller
        val u1 = Random.nextDouble().coerceAtLeast(1e-12)
        val u2 = Random.nextDouble()
        return kotlin.math.sqrt(-2.0 * kotlin.math.ln(u1)) * kotlin.math.cos(2.0 * Math.PI * u2)
    }

    private fun todayIso(): String {
        val c = Calendar.getInstance()
        return "${c.get(Calendar.YEAR)}-${c.get(Calendar.MONTH) + 1}-${c.get(Calendar.DAY_OF_MONTH)}"
    }
}
