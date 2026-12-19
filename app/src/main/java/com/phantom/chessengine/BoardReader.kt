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
 * - [readGrid] returns pieces in physical screen order (row 0 = top row on
 *   screen). Callers convert that to a FEN-style view with [toView] using the
 *   board flip state, so orientation and turn logic stay consistent.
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

        const val START_BOARD = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"

        private val CODES = listOf(
            "wp" to 'P', "bp" to 'p',
            "wn" to 'N', "bn" to 'n',
            "wb" to 'B', "bb" to 'b',
            "wr" to 'R', "br" to 'r',
            "wq" to 'Q', "bq" to 'q',
            "wk" to 'K', "bk" to 'k'
        )

        private val KNIGHT = arrayOf(
            intArrayOf(1, 2), intArrayOf(1, -2), intArrayOf(-1, 2), intArrayOf(-1, -2),
            intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(-2, 1), intArrayOf(-2, -1)
        )
        private val KING = arrayOf(
            intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
            intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1)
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

    /**
     * Reads the board at [rect] and returns pieces in physical screen order:
     * grid[row][col], row 0 = top row on screen, col 0 = left column on screen.
     */
    fun readGrid(screen: Bitmap, rect: RectF): Array<CharArray>? {
        if (sets.isEmpty()) return null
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
        val tpls = sets[setName] ?: return null
        val grid = Array(8) { CharArray(8) { '.' } }
        for (sr in 0 until 8) {
            for (sc in 0 until 8) {
                val cell = cells[sr][sc] ?: continue
                if (cell.fill < MIN_FILL) continue
                val (ch, score) = score(cell, tpls)
                if (score < MAX_SCORE) grid[sr][sc] = ch
            }
        }
        return grid
    }

    /** Converts the physical grid to FEN order (row 0 = rank 8, col 0 = file a). */
    fun toView(grid: Array<CharArray>, flipped: Boolean): Array<CharArray> {
        val out = Array(8) { CharArray(8) }
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val sr = if (flipped) 7 - r else r
                val sc = if (flipped) 7 - c else c
                out[r][c] = grid[sr][sc]
            }
        }
        return out
    }

    fun boardString(view: Array<CharArray>): String {
        val sb = StringBuilder()
        for (r in 0 until 8) {
            if (r > 0) sb.append('/')
            var empty = 0
            for (c in 0 until 8) {
                val ch = view[r][c]
                if (ch == '.') {
                    empty++
                } else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
        }
        return sb.toString()
    }

    fun isStartPosition(view: Array<CharArray>): Boolean =
        boardString(view) == START_BOARD

    fun sameView(a: Array<CharArray>, b: Array<CharArray>): Boolean {
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                if (a[r][c] != b[r][c]) return false
            }
        }
        return true
    }

    /** Basic sanity: one king each, max 16 pieces each, no pawn on rank 1 or 8. */
    fun isPlausible(view: Array<CharArray>): Boolean {
        var wk = 0
        var bk = 0
        var wc = 0
        var bc = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val ch = view[r][c]
                if (ch == '.') continue
                if (ch.isUpperCase()) wc++ else bc++
                if (ch == 'K') wk++
                if (ch == 'k') bk++
                if ((ch == 'P' || ch == 'p') && (r == 0 || r == 7)) return false
            }
        }
        return wk == 1 && bk == 1 && wc <= 16 && bc <= 16
    }

    /**
     * Looks at the two outer ranks on screen.
     * Returns false when white pieces sit at the bottom (normal board),
     * true when black pieces sit at the bottom (flipped board), null when unsure.
     */
    fun detectFlipped(grid: Array<CharArray>): Boolean? {
        var whiteTop = 0
        var blackTop = 0
        var whiteBottom = 0
        var blackBottom = 0
        for (c in 0 until 8) {
            for (r in 0..1) {
                val ch = grid[r][c]
                if (ch == '.') continue
                if (ch.isUpperCase()) whiteTop++ else blackTop++
            }
            for (r in 6..7) {
                val ch = grid[r][c]
                if (ch == '.') continue
                if (ch.isUpperCase()) whiteBottom++ else blackBottom++
            }
        }
        val normal = whiteBottom + blackTop
        val flipped = blackBottom + whiteTop
        if (normal >= 12 && normal - flipped >= 8) return false
        if (flipped >= 12 && flipped - normal >= 8) return true
        return null
    }

    /**
     * Infers which colour made the move from [prev] to [cur].
     * Returns 'w', 'b', or null when the change is not a clear single move.
     */
    fun inferMover(prev: Array<CharArray>, cur: Array<CharArray>): Char? {
        var changed = 0
        var appearedWhite = 0
        var appearedBlack = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val a = prev[r][c]
                val b = cur[r][c]
                if (a == b) continue
                changed++
                if (b != '.') {
                    if (b.isUpperCase()) appearedWhite++ else appearedBlack++
                }
            }
        }
        if (changed !in 1..5) return null
        if (appearedWhite > 0 && appearedBlack == 0) return 'w'
        if (appearedBlack > 0 && appearedWhite == 0) return 'b'
        return null
    }

    /** Returns the colour of the king that is currently attacked, or null. */
    fun checkSide(view: Array<CharArray>): Char? {
        val inCheck = BooleanArray(2)
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val ch = view[r][c]
                if (ch == 'K') inCheck[0] = attacked(view, r, c, true)
                if (ch == 'k') inCheck[1] = attacked(view, r, c, false)
            }
        }
        // Both kings in check is impossible; report nothing so the caller keeps its guess.
        if (inCheck[0] && inCheck[1]) return null
        if (inCheck[0]) return 'w'
        if (inCheck[1]) return 'b'
        return null
    }

    private fun attacked(view: Array<CharArray>, kr: Int, kc: Int, whiteKing: Boolean): Boolean {
        // Pawns. White pawns move toward decreasing rows, black pawns toward increasing rows.
        if (whiteKing) {
            for (dc in intArrayOf(-1, 1)) {
                val r = kr - 1
                val c = kc + dc
                if (r in 0..7 && c in 0..7 && view[r][c] == 'p') return true
            }
        } else {
            for (dc in intArrayOf(-1, 1)) {
                val r = kr + 1
                val c = kc + dc
                if (r in 0..7 && c in 0..7 && view[r][c] == 'P') return true
            }
        }
        // Knights.
        val knight = if (whiteKing) 'n' else 'N'
        for (d in KNIGHT) {
            val r = kr + d[0]
            val c = kc + d[1]
            if (r in 0..7 && c in 0..7 && view[r][c] == knight) return true
        }
        // King.
        val king = if (whiteKing) 'k' else 'K'
        for (d in KING) {
            val r = kr + d[0]
            val c = kc + d[1]
            if (r in 0..7 && c in 0..7 && view[r][c] == king) return true
        }
        // Sliding pieces.
        val rook = if (whiteKing) 'r' else 'R'
        val bishop = if (whiteKing) 'b' else 'B'
        val queen = if (whiteKing) 'q' else 'Q'
        val ortho = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))
        val diag = arrayOf(intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1))
        for (d in ortho) {
            var r = kr + d[0]
            var c = kc + d[1]
            while (r in 0..7 && c in 0..7) {
                val ch = view[r][c]
                if (ch != '.') {
                    if (ch == rook || ch == queen) return true
                    break
                }
                r += d[0]
                c += d[1]
            }
        }
        for (d in diag) {
            var r = kr + d[0]
            var c = kc + d[1]
            while (r in 0..7 && c in 0..7) {
                val ch = view[r][c]
                if (ch != '.') {
                    if (ch == bishop || ch == queen) return true
                    break
                }
                r += d[0]
                c += d[1]
            }
        }
        return false
    }

    /**
     * Describes one move from [prev] to [cur] by [mover] in short notation:
     * "e2e4", "g1f3", "d5xe6", "e7e8=Q" or "O-O".
     * Returns null when the change is not one simple move.
     */
    fun describeMove(prev: Array<CharArray>, cur: Array<CharArray>, mover: Char): String? {
        val white = mover == 'w'
        fun own(ch: Char) = ch != '.' && ch.isUpperCase() == white
        val home = if (white) 7 else 0
        val k = if (white) 'K' else 'k'
        val rk = if (white) 'R' else 'r'
        if (prev[home][4] == k && prev[home][7] == rk && cur[home][6] == k && cur[home][5] == rk) return "O-O"
        if (prev[home][4] == k && prev[home][0] == rk && cur[home][2] == k && cur[home][3] == rk) return "O-O-O"
        var fr = -1
        var fc = -1
        var tr = -1
        var tc = -1
        var fromN = 0
        var toN = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val a = prev[r][c]
                val b = cur[r][c]
                if (a == b) continue
                if (own(a) && b == '.') {
                    fr = r; fc = c; fromN++
                }
                if (own(b)) {
                    tr = r; tc = c; toN++
                }
            }
        }
        if (fromN != 1 || toN != 1) return null
        val piece = prev[fr][fc]
        val isPawn = piece == 'P' || piece == 'p'
        val target = prev[tr][tc]
        val enPassant = isPawn && fc != tc && target == '.'
        val capture = target != '.' || enPassant
        val sb = StringBuilder()
        if (!isPawn) sb.append(piece.uppercaseChar())
        sb.append('a' + fc).append('8' - fr)
        if (capture) sb.append('x')
        sb.append('a' + tc).append('8' - tr)
        val placed = cur[tr][tc]
        if (isPawn && placed != '.' && placed.uppercaseChar() != 'P') {
            sb.append('=').append(placed.uppercaseChar())
        }
        return sb.toString()
    }

    fun buildFen(view: Array<CharArray>, sideToMove: Char): String {
        val board = boardString(view)
        val castling = castlingRights(view)
        return "$board $sideToMove $castling - 0 1"
    }

    private fun castlingRights(view: Array<CharArray>): String {
        val sb = StringBuilder()
        if (view[7][4] == 'K' && view[7][7] == 'R') sb.append('K')
        if (view[7][4] == 'K' && view[7][0] == 'R') sb.append('Q')
        if (view[0][4] == 'k' && view[0][7] == 'r') sb.append('k')
        if (view[0][4] == 'k' && view[0][0] == 'r') sb.append('q')
        return if (sb.isEmpty()) "-" else sb.toString()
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
                for (k in q.indices) mask[k] = close(quant(q[k]), qa) || close(quant(q[k]), qb)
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
}
