package com.phantom.chessengine

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max

/**
 * Reads the chess.com board from a screen capture.
 * Pieces are recognised by silhouette matching against the bundled "neo" piece set.
 * Works with any flat-colour board theme because each square's background colour
 * is estimated from the square border before matching.
 */
class BoardReader(private val context: Context, private val prefs: SharedPreferences) {

    companion object {
        private const val N = 32
        private const val INNER = 0.12f
        private const val FG_DIFF = 45
        private const val MIN_FILL = 0.06
        private const val WHITE_LUM = 135.0
        private const val MAX_DIST = 0.85

        private val NAMES = mapOf(
            'P' to "wp.png", 'p' to "bp.png",
            'N' to "wn.png", 'n' to "bn.png",
            'B' to "wb.png", 'b' to "bb.png",
            'R' to "wr.png", 'r' to "br.png",
            'Q' to "wq.png", 'q' to "bq.png",
            'K' to "wk.png", 'k' to "bk.png"
        )
    }

    private val templates: Map<Char, Array<BooleanArray>> = loadTemplates()

    private fun loadTemplates(): Map<Char, Array<BooleanArray>> {
        val out = mutableMapOf<Char, Array<BooleanArray>>()
        for ((ch, name) in NAMES) {
            try {
                context.assets.open("pieces/$name").use { stream ->
                    val src = android.graphics.BitmapFactory.decodeStream(stream) ?: return@use
                    val x0 = (src.width * INNER).toInt()
                    val y0 = (src.height * INNER).toInt()
                    val w = src.width - 2 * x0
                    val h = src.height - 2 * y0
                    if (w > 2 && h > 2) {
                        val mask = Array(N) { BooleanArray(N) }
                        for (j in 0 until N) {
                            for (i in 0 until N) {
                                var a = 0
                                for (sy in 0..1) for (sx in 0..1) {
                                    val px = (x0 + ((i * 2 + sx) * w) / (N * 2)).coerceIn(0, src.width - 1)
                                    val py = (y0 + ((j * 2 + sy) * h) / (N * 2)).coerceIn(0, src.height - 1)
                                    a += Color.alpha(src.getPixel(px, py))
                                }
                                mask[j][i] = a / 4 > 128
                            }
                        }
                        out[ch] = mask
                    }
                    src.recycle()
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
        if (r <= l || b <= t) return null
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

    /** Returns the 8-row FEN board part, e.g. "rnbqkbnr/pppppppp/8/.../RNBQKBNR". */
    fun readBoard(screen: Bitmap, flipped: Boolean): String {
        val rect = boardRect() ?: return ""
        val l = rect.left.toInt().coerceIn(0, screen.width - 2)
        val t = rect.top.toInt().coerceIn(0, screen.height - 2)
        val r = rect.right.toInt().coerceIn(l + 2, screen.width)
        val b = rect.bottom.toInt().coerceIn(t + 2, screen.height)
        val bw = r - l
        val bh = b - t
        val grid = Array(8) { CharArray(8) { '.' } }
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val cw = if (sc == 7) bw - (sc * bw) / 8 else ((sc + 1) * bw) / 8 - (sc * bw) / 8
                val ch = if (sr == 7) bh - (sr * bh) / 8 else ((sr + 1) * bh) / 8 - (sr * bh) / 8
                val cx = l + (sc * bw) / 8
                val cy = t + (sr * bh) / 8
                grid[sr][sc] = classifyCell(screen, cx, cy, cw, ch)
            }
        }
        val out = ArrayList<String>(8)
        for (orow in 0 until 8) {
            val sr = if (flipped) 7 - orow else orow
            val sb = StringBuilder()
            var empty = 0
            for (ocol in 0 until 8) {
                val sc = if (flipped) 7 - ocol else ocol
                val ch = grid[sr][sc]
                if (ch == '.') {
                    empty++
                } else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
            out.add(sb.toString())
        }
        return out.joinToString("/")
    }

    fun buildFen(board: String, sideToMove: Char): String {
        val castling = castlingRights(board)
        return "$board $sideToMove $castling - 0 1"
    }

    fun readFen(screen: Bitmap, sideToMove: Char, flipped: Boolean): String {
        val board = readBoard(screen, flipped)
        if (board.isEmpty()) return "8/8/8/8/8/8/8/8 $sideToMove - - 0 1"
        return buildFen(board, sideToMove)
    }

    fun isValidBoard(board: String): Boolean {
        if (templates.isEmpty()) return false
        val rows = board.split("/")
        if (rows.size != 8) return false
        var wk = 0
        var bk = 0
        for (row in rows) {
            val expanded = expandRow(row) ?: return false
            for (c in expanded) {
                if (c == 'K') wk++
                if (c == 'k') bk++
            }
        }
        return wk == 1 && bk == 1
    }

    private fun expandRow(row: String): String? {
        val sb = StringBuilder()
        for (c in row) {
            when {
                c.isDigit() -> repeat(c - '0') { sb.append('.') }
                c in "pnbrqkPNBRQK" -> sb.append(c)
                else -> return null
            }
        }
        return if (sb.length == 8) sb.toString() else null
    }

    private fun castlingRights(board: String): String {
        val rows = board.split("/")
        if (rows.size != 8) return "-"
        val rank8 = expandRow(rows[0]) ?: return "-"
        val rank1 = expandRow(rows[7]) ?: return "-"
        val sb = StringBuilder()
        if (rank1[4] == 'K' && rank1[7] == 'R') sb.append('K')
        if (rank1[4] == 'K' && rank1[0] == 'R') sb.append('Q')
        if (rank8[4] == 'k' && rank8[7] == 'r') sb.append('k')
        if (rank8[4] == 'k' && rank8[0] == 'r') sb.append('q')
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    private fun classifyCell(screen: Bitmap, l: Int, t: Int, w: Int, h: Int): Char {
        if (templates.isEmpty() || w < 4 || h < 4) return '.'
        val ix0 = (w * INNER).toInt()
        val iy0 = (h * INNER).toInt()
        val iw = w - 2 * ix0
        val ih = h - 2 * iy0
        if (iw <= 2 || ih <= 2) return '.'
        val bg = background(screen, l, t, w, h)
        val mask = Array(N) { BooleanArray(N) }
        var fg = 0
        var lumSum = 0.0
        for (j in 0 until N) {
            val sy = (t + iy0 + ((j * 2 + 1) * ih) / (N * 2)).coerceIn(t, t + h - 1)
            for (i in 0 until N) {
                val sx = (l + ix0 + ((i * 2 + 1) * iw) / (N * 2)).coerceIn(l, l + w - 1)
                val c = screen.getPixel(sx, sy)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val d = max(abs(r - bg[0]), max(abs(g - bg[1]), abs(b - bg[2])))
                if (d > FG_DIFF) {
                    mask[j][i] = true
                    fg++
                    lumSum += 0.299 * r + 0.587 * g + 0.114 * b
                }
            }
        }
        if (fg.toDouble() / (N * N) < MIN_FILL) return '.'
        val white = lumSum / fg > WHITE_LUM
        val candidates = if (white) "PNBRQK" else "pnbrqk"
        var best = '.'
        var bestD = Double.MAX_VALUE
        for (ch in candidates) {
            val tm = templates[ch] ?: continue
            var uni = 0
            var xor = 0
            for (j in 0 until N) {
                for (i in 0 until N) {
                    val a = mask[j][i]
                    val b = tm[j][i]
                    if (a || b) uni++
                    if (a != b) xor++
                }
            }
            val d = xor.toDouble() / max(uni, 1)
            if (d < bestD) { bestD = d; best = ch }
        }
        return if (bestD < MAX_DIST) best else '.'
    }

    /** Median colour of the square's outer ring (background colour). */
    private fun background(screen: Bitmap, l: Int, t: Int, w: Int, h: Int): IntArray {
        val m = (minOf(w, h) * 0.07f).toInt().coerceAtLeast(1)
        val step = (minOf(w, h) / 18).coerceAtLeast(1)
        val ring = ArrayList<Int>()
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if (x < m || x >= w - m || y < m || y >= h - m) {
                    ring.add(screen.getPixel(l + x, t + y))
                }
                x += step
            }
            y += step
        }
        if (ring.isEmpty()) return intArrayOf(0, 0, 0)
        ring.sortBy { Color.red(it) + Color.green(it) + Color.blue(it) }
        val c = ring[ring.size / 2]
        return intArrayOf(Color.red(c), Color.green(c), Color.blue(c))
    }
}
