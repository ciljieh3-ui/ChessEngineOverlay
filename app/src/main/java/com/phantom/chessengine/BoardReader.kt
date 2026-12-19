package com.phantom.chessengine

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF

class BoardReader(private val context: Context, private val prefs: SharedPreferences) {
    private val templates: Map<Char, Bitmap> = loadTemplates()

    private fun loadTemplates(): Map<Char, Bitmap> {
        val names = mapOf(
            'P' to "wp.png", 'p' to "bp.png",
            'N' to "wn.png", 'n' to "bn.png",
            'B' to "wb.png", 'b' to "bb.png",
            'R' to "wr.png", 'r' to "br.png",
            'Q' to "wq.png", 'q' to "bq.png",
            'K' to "wk.png", 'k' to "bk.png"
        )
        val out = mutableMapOf<Char, Bitmap>()
        for ((k, v) in names) {
            try {
                context.assets.open("pieces/$v").use { s ->
                    val bmp = android.graphics.BitmapFactory.decodeStream(s)
                    if (bmp != null) out[k] = scale(bmp, 32, 32)
                }
            } catch (_: Exception) { }
        }
        return out
    }

    fun boardRect(): RectF? {
        val l = prefs.getFloat("board_l", -1f)
        if (l < 0f) return null
        val t = prefs.getFloat("board_t", -1f)
        val r = prefs.getFloat("board_r", -1f)
        val b = prefs.getFloat("board_b", -1f)
        return RectF(l, t, r, b)
    }

    fun saveBoardRect(rect: RectF) {
        prefs.edit()
            .putFloat("board_l", rect.left)
            .putFloat("board_t", rect.top)
            .putFloat("board_r", rect.right)
            .putFloat("board_b", rect.bottom)
            .apply()
    }

    fun readFen(screen: Bitmap, sideToMove: Char, flipped: Boolean): String {
        val rect = boardRect() ?: return "8/8/8/8/8/8/8/8 $sideToMove KQkq - 0 1"
        val l = rect.left.toInt().coerceIn(0, screen.width - 1)
        val t = rect.top.toInt().coerceIn(0, screen.height - 1)
        val r = rect.right.toInt().coerceIn(l + 1, screen.width)
        val b = rect.bottom.toInt().coerceIn(t + 1, screen.height)
        val board = Bitmap.createBitmap(screen, l, t, r - l, b - t)
        val cell = (board.width / 8).coerceAtLeast(1)
        val grid = Array(8) { CharArray(8) { '.' } }
        for (row in 0 until 8) {
            for (col in 0 until 8) {
                val x = col * cell
                val y = row * cell
                val w = if (col == 7) board.width - x else cell
                val h = if (row == 7) board.height - y else cell
                val cellBmp = Bitmap.createBitmap(board, x, y, w, h)
                val scaled = scale(cellBmp, 32, 32)
                grid[row][col] = classify(scaled)
                cellBmp.recycle()
                scaled.recycle()
            }
        }
        board.recycle()
        // Build ranks indexed by chess rank (0=rank1 .. 7=rank8), then output rank8..rank1.
        val byRank = Array(8) { StringBuilder() }
        for (screenRow in 0 until 8) {
            val chessRank = if (flipped) screenRow else 7 - screenRow
            val sb = StringBuilder()
            for (screenCol in 0 until 8) {
                val chessCol = if (flipped) 7 - screenCol else screenCol
                sb.append(grid[screenRow][screenCol])
            }
            // reverse file order if flipped
            val line = if (flipped) sb.reverse().toString() else sb.toString()
            byRank[chessRank].append(line)
        }
        val outRanks = (7 downTo 0).map { byRank[it].toString() }
        val fenBoard = outRanks.joinToString("/")
        return "$fenBoard $sideToMove KQkq - 0 1"
    }

    private fun classify(cell: Bitmap): Char {
        if (variance(cell) < 400.0) return '.'
        var bestChar = '.'
        var bestScore = Double.MAX_VALUE
        for ((ch, tmpl) in templates) {
            val s = meanAbsDiff(cell, tmpl)
            if (s < bestScore) {
                bestScore = s
                bestChar = ch
            }
        }
        if (bestScore > 55.0) return '.'
        return bestChar
    }

    private fun variance(bmp: Bitmap): Double {
        var sum = 0.0
        var sumsq = 0.0
        val n = bmp.width * bmp.height
        for (y in 0 until bmp.height) {
            for (x in 0 until bmp.width) {
                val c = bmp.getPixel(x, y)
                val g = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3.0
                sum += g
                sumsq += g * g
            }
        }
        val mean = sum / n
        return sumsq / n - mean * mean
    }

    private fun meanAbsDiff(a: Bitmap, b: Bitmap): Double {
        val aw = a.width; val ah = a.height
        val bw = b.width; val bh = b.height
        // assume same size
        var total = 0.0
        val n = aw * ah
        for (y in 0 until ah) {
            for (x in 0 until aw) {
                val ca = a.getPixel(x, y)
                val cb = b.getPixel(x, y)
                total += Math.abs(Color.red(ca) - Color.red(cb))
                total += Math.abs(Color.green(ca) - Color.green(cb))
                total += Math.abs(Color.blue(ca) - Color.blue(cb))
            }
        }
        return total / (n * 3.0)
    }

    fun scale(src: Bitmap, w: Int, h: Int): Bitmap {
        return Bitmap.createScaledBitmap(src, w, h, true)
    }
}
