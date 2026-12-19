package com.phantom.chessengine

import android.content.Context
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader

class EngineBridge(private val context: Context) {
    data class Line(val move: String, val cp: Int, val mate: Int?)

    private val binary = File(context.applicationInfo.nativeLibraryDir, "libstockfish.so")
    private var process: Process? = null
    private var writer: java.io.PrintWriter? = null
    private var reader: BufferedReader? = null

    @Synchronized
    fun start() {
        if (!binary.exists()) {
            throw IllegalStateException("Stockfish binary missing at ${binary.absolutePath}")
        }
        binary.setExecutable(true)
        val pb = ProcessBuilder(binary.absolutePath)
        pb.redirectErrorStream(true)
        val p = pb.start()
        process = p
        writer = java.io.PrintWriter(p.outputStream, true)
        reader = BufferedReader(InputStreamReader(p.inputStream))
        send("uci")
        readUntil("uciok", 5000)
        send("setoption name Threads value 2")
        send("setoption name Hash value 64")
        send("setoption name Skill Level value 20")
        send("isready")
        readUntil("readyok", 5000)
    }

    @Synchronized
    fun analyze(fen: String, n: Int = 1, movetimeMs: Int = 1200): List<Line> {
        send("setoption name MultiPV value $n")
        send("position fen $fen")
        send("go movetime $movetimeMs")
        val lines = mutableListOf<String>()
        val deadline = System.currentTimeMillis() + movetimeMs + 5000
        while (System.currentTimeMillis() < deadline) {
            val line = reader?.readLine() ?: break
            lines.add(line)
            if (line.startsWith("bestmove")) break
        }
        // For each multipv index keep the LAST occurrence (depth increases).
        val byMpv = java.util.TreeMap<Int, Line>()
        for (line in lines) {
            if (!line.startsWith("info")) continue
            if (!line.contains("multipv") || !line.contains(" score ")) continue
            val mpv = extractToken(line, "multipv")?.toIntOrNull() ?: continue
            val move = extractAfterPv(line) ?: continue
            val mate = extractMate(line)
            val cp = if (mate != null) {
                if (mate >= 0) 30000 - mate * 100 else -30000 - mate * 100
            } else {
                extractCp(line) ?: continue
            }
            byMpv[mpv] = Line(move, cp, mate)
        }
        return byMpv.values.toList()
    }

    @Synchronized
    fun topMoves(fen: String, n: Int = 5, movetimeMs: Int = 1000): List<Pair<String, Int>> =
        analyze(fen, n, movetimeMs).map { Pair(it.move, it.cp) }

    @Synchronized
    fun stop() {
        try { send("quit") } catch (_: Exception) { }
        try { process?.destroy() } catch (_: Exception) { }
        process = null
        writer = null
        reader = null
    }

    private fun send(cmd: String) {
        writer?.println(cmd)
        writer?.flush()
    }

    private fun readUntil(token: String, timeoutMs: Int) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = reader?.readLine() ?: return
            if (line.contains(token)) return
        }
    }

    private fun extractCp(line: String): Int? {
        val i = line.indexOf("score cp ")
        if (i < 0) return null
        return line.substring(i + 9).trim().split(" ").firstOrNull()?.toIntOrNull()
    }

    private fun extractMate(line: String): Int? {
        val i = line.indexOf("score mate ")
        if (i < 0) return null
        return line.substring(i + 11).trim().split(" ").firstOrNull()?.toIntOrNull()
    }

    private fun extractToken(line: String, key: String): String? {
        val i = line.indexOf(" $key ")
        if (i < 0) return null
        val after = line.substring(i + key.length + 2).trim()
        return after.split(" ").firstOrNull()
    }

    private fun extractAfterPv(line: String): String? {
        val i = line.indexOf(" pv ")
        if (i < 0) return null
        val after = line.substring(i + 4).trim()
        return after.split(" ").firstOrNull()
    }
}
