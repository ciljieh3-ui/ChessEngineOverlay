package com.phantom.chessengine

import android.content.Context
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class EngineBridge(private val context: Context) {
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
    fun topMoves(fen: String, n: Int = 5, movetimeMs: Int = 1000): List<Pair<String, Int>> {
        send("position fen $fen")
        send("go movetime $movetimeMs multipv $n")
        val lines = mutableListOf<String>()
        val deadline = System.currentTimeMillis() + movetimeMs + 5000
        while (System.currentTimeMillis() < deadline) {
            val line = reader?.readLine() ?: break
            lines.add(line)
            if (line.startsWith("bestmove")) break
        }
        // For each multipv index keep the LAST occurrence (depth increases).
        val byMpv = linkedMapOf<Int, Pair<String, Int>>()
        for (line in lines) {
            if (!line.startsWith("info")) continue
            if (!line.contains("multipv")) continue
            if (!line.contains("score")) continue
            val mpv = extractToken(line, "multipv")?.toIntOrNull() ?: continue
            val move = extractAfterPv(line) ?: continue
            val cp = parseScore(line) ?: continue
            byMpv[mpv] = Pair(move, cp)
        }
        return byMpv.toSortedMap().values.toList()
    }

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

    // UCI mate score conversion: mate M -> +(30000 - |M|*100) if we are mating.
    private fun parseScore(line: String): Int? {
        val idx = line.indexOf("score")
        if (idx < 0) return null
        val rest = line.substring(idx)
        val parts = rest.split(" ")
        // parts[0]=score, parts[1]=cp|mate, parts[2]=value
        if (parts.size < 3) return null
        return if (parts[1] == "cp") {
            parts[2].toIntOrNull()
        } else if (parts[1] == "mate") {
            val m = parts[2].toIntOrNull() ?: return null
            if (m >= 0) 30000 - m * 100 else -30000 - m * 100
        } else null
    }

    private fun extractToken(line: String, key: String): String? {
        val i = line.indexOf(key)
        if (i < 0) return null
        val after = line.substring(i + key.length).trim()
        return after.split(" ").firstOrNull()
    }

    private fun extractAfterPv(line: String): String? {
        val i = line.indexOf(" pv ")
        if (i < 0) return null
        val after = line.substring(i + 4).trim()
        return after.split(" ").firstOrNull()
    }
}
