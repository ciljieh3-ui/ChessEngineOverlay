package com.phantom.chessengine

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads a chess board from a screen capture.
 *
 * - Finds the board area automatically (checkerboard detection).
 * - Recognises pieces by silhouette + brightness matching against bundled
 *   chess.com piece sets. The right piece set is picked automatically.
 */
class BoardReader(private val context: Context, private val prefs: SharedPreferences) {

    data class Template(val mask: BooleanArray, val lum: Double)
    data class Cell(val mask: BooleanArray, val fill: Double, val lum: Double)

    companion object {
        private const val N = 32
        private const val NN = N * N
        private const val INNER = 0.12f
        private const val FG_DIFF = 45
        private const val MIN_FILL = 0.06
        private const val MAX_SCORE = 0.95
        private const val COLOR_WEIGHT = 0.6

        private val CODES = listOf(
            "wp" to 'P', "bp" to 'p',
            "wn" to 'N', "bn" to 'n',
            "wb" to 'B', "bb" to 'b',
            "wr" to 'R', "br" to 'r',
            "wq" to 'Q', "bq" to 'q',
            "wk" to 'K', "bk" to 'k'
        )
    }

    @Volatile private var currentSet: String? = null

    private val sets: Map<String, Map<Char, Template>> by lazy { loadTemplates() }

    fun resetSet() {
        currentSet = null
    }

    private fun loadTemplates(): Map<String, Map<Char, Template>> {
        val out = linkedMapOf<String, Map<Char, Template>>()
        val names = try { context.assets.list("pieces")?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        for (name in names.sorted()) {
            val files = try { context.assets.list("pieces/$name")?.toSet() ?: emptySet() } catch (_: Exception) { emptySet() }
            if (files.isEmpty()) continue
            val map = linkedMapOf<Char, Template>()
            for ((code, ch) in CODES) {
                val fname = "$code.png"
                if (fname !in files) continue
                try {
                    context.assets.open("pieces/$name/$fname").use { stream ->
                        val src = android.graphics.BitmapFactory.decodeStream(stream) ?: return@use
                        map[ch] = buildTemplate(src)
                        src.recycle()
                    }
                } catch (_: Exception) { }
            }
            if (map.size == 12) out[name] = map
        }
        return out
    }

    private fun buildTemplate(src: Bitmap): Template {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        var lumSum = 0.0
        var cnt = 0
        for (p in px) {
            if (((p ushr 24) and 0xFF) > 128) {
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                lumSum += 0.299 * r + 0.587 * g + 0.114 * b
                cnt++
            }
        }
        val lum = if (cnt > 0) lumSum / cnt else 0.0
        val x0 = (w * INNER).toInt()
        val y0 = (h * INNER).toInt()
        val iw = w - 2 * x0
        val ih = h - 2 * y0
        val mask = BooleanArray(NN)
        for (j in 0 until N) {
            for (i in 0 until N) {
                var a = 0
                for (sy in 0..1) for (sx in 0..1) {
                    val xx = (x0 + ((i * 2 + sx) * iw) / (N * 2)).coerceIn(0, w - 1)
                    val yy = (y0 + ((j * 2 + sy) * ih) / (N * 2)).coerceIn(0, h - 1)
                    a += (px[yy * w + xx] ushr 24) and 0xFF
                }
                mask[j * N + i] = a / 4 > 128
            }
        }
        return Template(mask, lum)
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
    fun readBoard(screen: Bitmap, flipped: Boolean, rect: RectF): String {
        if (sets.isEmpty()) return ""
        val l = rect.left.toInt().coerceIn(0, screen.width - 2)
        val t = rect.top.toInt().coerceIn(0, screen.height - 2)
        val r = rect.right.toInt().coerceIn(l + 2, screen.width)
        val b = rect.bottom.toInt().coerceIn(t + 2, screen.height)
        val bw = r - l
        val bh = b - t
        val cells = Array(8) { arrayOfNulls<Cell>(8) }
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val cx = l + (sc * bw) / 8
                val cy = t + (sr * bh) / 8
                val cw = ((sc + 1) * bw) / 8 - (sc * bw) / 8
                val ch = ((sr + 1) * bh) / 8 - (sr * bh) / 8
                cells[sr][sc] = cellFeatures(screen, cx, cy, cw, ch)
            }
        }
        var setName = currentSet
        if (setName == null || setName !in sets) {
            setName = pickSet(cells)
            currentSet = setName
        }
        val tpls = sets[setName] ?: return ""
        val grid = Array(8) { CharArray(8) { '.' } }
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val cell = cells[sr][sc] ?: continue
                if (cell.fill < MIN_FILL) continue
                val (ch, score) = score(cell, tpls)
                if (score < MAX_SCORE) grid[sr][sc] = ch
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

    private fun pickSet(cells: Array<Array<Cell?>>): String {
        val samples = ArrayList<Cell>()
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val c = cells[sr][sc] ?: continue
                if (c.fill >= MIN_FILL) samples.add(c)
                if (samples.size >= 16) break
            }
            if (samples.size >= 16) break
        }
        if (samples.isEmpty()) return sets.keys.first()
        var bestSet = sets.keys.first()
        var bestTotal = Double.MAX_VALUE
        for ((name, tpls) in sets) {
            var total = 0.0
            for (c in samples) total += score(c, tpls).second
            if (total < bestTotal) { bestTotal = total; bestSet = name }
        }
        return bestSet
    }

    private fun score(cell: Cell, tpls: Map<Char, Template>): Pair<Char, Double> {
        var best = '.'
        var bestScore = Double.MAX_VALUE
        for ((ch, tpl) in tpls) {
            val tm = tpl.mask
            val cm = cell.mask
            var uni = 0
            var xor = 0
            for (k in 0 until NN) {
                val a = cm[k]
                val b = tm[k]
                if (a || b) uni++
                if (a != b) xor++
            }
            val shape = xor.toDouble() / max(uni, 1)
            val col = abs(cell.lum - tpl.lum) / 255.0
            val s = shape + COLOR_WEIGHT * col
            if (s < bestScore) { bestScore = s; best = ch }
        }
        return Pair(best, bestScore)
    }

    private fun cellFeatures(screen: Bitmap, l: Int, t: Int, w: Int, h: Int): Cell? {
        if (w < 4 || h < 4) return null
        val ix0 = (w * INNER).toInt()
        val iy0 = (h * INNER).toInt()
        val iw = w - 2 * ix0
        val ih = h - 2 * iy0
        if (iw <= 2 || ih <= 2) return null
        val bg = background(screen, l, t, w, h)
        val mask = BooleanArray(NN)
        var fg = 0
        var lumSum = 0.0
        for (j in 0 until N) {
            val sy = (t + iy0 + ((j * 2 + 1) * ih) / (N * 2)).coerceIn(t, t + h - 1)
            for (i in 0 until N) {
                val sx = (l + ix0 + ((i * 2 + 1) * iw) / (N * 2)).coerceIn(l, l + w - 1)
                val c = screen.getPixel(sx, sy)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val d = max(abs(r - bg[0]), max(abs(g - bg[1]), abs(b - bg[2])))
                if (d > FG_DIFF) {
                    mask[j * N + i] = true
                    fg++
                    lumSum += 0.299 * r + 0.587 * g + 0.114 * b
                }
            }
        }
        val fill = fg.toDouble() / NN
        val lum = if (fg > 0) lumSum / fg else 0.0
        return Cell(mask, fill, lum)
    }

    /** Median colour of the square's outer ring (background colour). */
    private fun background(screen: Bitmap, l: Int, t: Int, w: Int, h: Int): IntArray {
        val m = (min(w, h) * 0.07f).toInt().coerceAtLeast(1)
        val step = (min(w, h) / 18).coerceAtLeast(1)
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

    /**
     * Finds the board rectangle automatically.
     * Looks for two dominant colours that form an 8x8 checkerboard square.
     */
    fun detectBoard(screen: Bitmap): RectF? {
        val W = screen.width
        val H = screen.height
        if (W < 64 || H < 64) return null
        val step = max(1, min(W, H) / 270)
        val sw = W / step
        val sh = H / step
        if (sw < 32 || sh < 32) return null
        val q = IntArray(sw * sh)
        val hist = HashMap<Int, Int>()
        val rowBuf = IntArray(W)
        for (sy in 0 until sh) {
            val y = sy * step
            try {
                screen.getPixels(rowBuf, 0, W, 0, y, W, 1)
            } catch (_: Exception) {
                continue
            }
            for (sx in 0 until sw) {
                val key = quant(rowBuf[sx * step])
                q[sy * sw + sx] = key
                hist[key] = (hist[key] ?: 0) + 1
            }
        }
        val top = hist.entries.sortedByDescending { it.value }.take(10).map { it.key }
        if (top.size < 2) return null
        val mask = BooleanArray(sw * sh)
        var best: FloatArray? = null
        for (i in top.indices) {
            for (j in i + 1 until top.size) {
                val qa = top[i]
                val qb = top[j]
                for (k in q.indices) mask[k] = close(q[k], qa) || close(q[k], qb)
                val cols = IntArray(sw)
                val rows = IntArray(sh)
                for (y in 0 until sh) {
                    val base = y * sw
                    for (x in 0 until sw) {
                        if (mask[base + x]) {
                            cols[x]++
                            rows[y]++
                        }
                    }
                }
                val mc = cols.maxOrNull() ?: 0
                val mr = rows.maxOrNull() ?: 0
                if (mc < sh * 0.15 || mr < sw * 0.15) continue
                val cr = longestRun(cols, mc * 0.12) ?: continue
                val rr = longestRun(rows, mr * 0.12) ?: continue
                val x0 = cr[0] * step
                val x1 = (cr[1] + 1) * step
                val y0 = rr[0] * step
                val y1 = (rr[1] + 1) * step
                val bw = x1 - x0
                val bh = y1 - y0
                if (bw < W * 0.25) continue
                if (abs(bw - bh) > max(bw, bh) * 0.06) continue
                if (!checkerOk(screen, x0, y0, x1, y1, qa, qb)) continue
                if (best == null || bw > best[4]) {
                    best = floatArrayOf(x0.toFloat(), y0.toFloat(), x1.toFloat(), y1.toFloat(), bw.toFloat())
                }
            }
        }
        val b = best ?: return null
        return RectF(b[0], b[1], b[2], b[3])
    }

    private fun quant(c: Int): Int {
        return (((c shr 19) and 31) shl 10) or (((c shr 11) and 31) shl 5) or ((c shr 3) and 31)
    }

    private fun close(key: Int, target: Int): Boolean {
        return abs(((key shr 10) and 31) - ((target shr 10) and 31)) <= 1 &&
            abs(((key shr 5) and 31) - ((target shr 5) and 31)) <= 1 &&
            abs((key and 31) - (target and 31)) <= 1
    }

    private fun longestRun(arr: IntArray, thr: Double): IntArray? {
        var bestStart = -1
        var bestEnd = -1
        var start = -1
        var end = -1
        var gap = 0
        for (k in arr.indices) {
            if (arr[k] >= thr) {
                if (start < 0) start = k
                end = k
                gap = 0
            } else if (start >= 0) {
                gap++
                if (gap > 2) {
                    if (end - start > bestEnd - bestStart) { bestStart = start; bestEnd = end }
                    start = -1
                    gap = 0
                }
            }
        }
        if (start >= 0 && end - start > bestEnd - bestStart) { bestStart = start; bestEnd = end }
        return if (bestStart >= 0) intArrayOf(bestStart, bestEnd) else null
    }

    private fun checkerOk(screen: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int, qa: Int, qb: Int): Boolean {
        val bw = x1 - x0
        val bh = y1 - y0
        if (bw <= 0 || bh <= 0) return false
        val cw = bw / 8f
        val ch = bh / 8f
        var goodA = 0
        var goodB = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val sx = (x0 + c * cw + cw * 0.22f).toInt().coerceIn(0, screen.width - 1)
                val sy = (y0 + r * ch + ch * 0.22f).toInt().coerceIn(0, screen.height - 1)
                val key = quant(screen.getPixel(sx, sy))
                val isA = close(key, qa)
                val isB = close(key, qb)
                val even = ((r + c) % 2 == 0)
                if ((even && isA) || (!even && isB)) goodA++
                if ((even && isB) || (!even && isA)) goodB++
            }
        }
        return max(goodA, goodB) >= 56
    }

    fun buildFen(board: String, sideToMove: Char): String {
        val castling = castlingRights(board)
        return "$board $sideToMove $castling - 0 1"
    }

    fun isValidBoard(board: String): Boolean {
        if (sets.isEmpty()) return false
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
}
