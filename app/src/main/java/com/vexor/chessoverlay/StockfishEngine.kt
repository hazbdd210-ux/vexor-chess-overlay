package com.vexor.chessoverlay

import android.content.Context
import android.util.Log
import android.os.Build
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

class StockfishEngine(private val context: Context) {

    data class SFResult(
        val bestMove: String?,
        val ponder: String?,
        val scoreCp: Int?,
        val mate: Int?,
        val depth: Int,
        val pv: List<String>,
        val rawInfo: String
    )

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val ready = AtomicBoolean(false)
    /** True between "go" and the bestmove line; if we bail out early the engine is still searching. */
    private var searching = false
    private val lock = Any()

    fun isReady(): Boolean = ready.get() && process?.isAlive == true

    fun start(): Boolean {
        synchronized(lock) {
            if (isReady()) return true
            if (process != null) stop()   // never leave an old, half-dead engine behind
            try {
                val bin = ensureBinary() ?: return false
                val pb = ProcessBuilder(bin.absolutePath)
                pb.redirectErrorStream(true)
                pb.directory(context.filesDir)
                process = pb.start()
                writer = BufferedWriter(OutputStreamWriter(process!!.outputStream))
                reader = BufferedReader(InputStreamReader(process!!.inputStream))
                send("uci")
                val ok = waitFor("uciok", 5000)
                if (!ok) { stop(); return false }
                send("setoption name Threads value 1")   // one thread is faster at our depths on phones (measured)
                send("setoption name Hash value 64")
                // Syzygy endgame tablebases: used if the user drops .rtbw/.rtbz files in this folder
                try {
                    val tb = File(context.filesDir, "syzygy")
                    if (!tb.exists()) tb.mkdirs()
                    val hasTb = (tb.listFiles() ?: emptyArray()).any { it.name.endsWith(".rtbw") || it.name.endsWith(".rtbz") }
                    if (hasTb) send("setoption name SyzygyPath value ${tb.absolutePath}")
                } catch (_: Exception) {}
                send("setoption name Skill Level value 20")
                send("setoption name UCI_LimitStrength value false")
                send("isready")
                val readyOk = waitFor("readyok", 5000)
                ready.set(readyOk)
                return readyOk
            } catch (e: Exception) {
                stop()
                return false
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            try { send("quit") } catch (_: Exception) {}
            try { writer?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            try { process?.destroy() } catch (_: Exception) {}
            try { process?.destroyForcibly() } catch (_: Exception) {}
            process = null
            writer = null
            reader = null
            ready.set(false)
            searching = false
        }
    }

    fun newGame() {
        synchronized(lock) {
            if (!isReady()) return
            send("ucinewgame")
            send("isready")
            waitFor("readyok", 3000)
        }
    }

    fun bestMove(fen: String?, movesUci: List<String>, depth: Int, movetimeMs: Long): SFResult? {
        synchronized(lock) {
            if (!isReady()) return null
            try {
                if (searching) drainStale() else drain()
                val pos = if (fen.isNullOrBlank()) {
                    if (movesUci.isEmpty()) "position startpos" else "position startpos moves ${movesUci.joinToString(" ")}"
                } else {
                    if (movesUci.isEmpty()) "position fen $fen" else "position fen $fen moves ${movesUci.joinToString(" ")}"
                }
                send(pos)
                val go = if (depth > 0) "go depth $depth movetime $movetimeMs" else "go movetime $movetimeMs"
                send(go)
                searching = true

                var best: String? = null
                var ponder: String? = null
                var scoreCp: Int? = null
                var mate: Int? = null
                var lastDepth = 0
                var pv: List<String> = emptyList()
                var lastInfo = ""
                val deadline = System.currentTimeMillis() + movetimeMs + 7000L

                while (System.currentTimeMillis() < deadline) {
                    val line = readLineTimeout(300) ?: continue
                    if (line.startsWith("info ")) {
                        lastInfo = line
                        val d = Regex("\\bdepth (\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                        if (d != null) lastDepth = d
                        val cp = Regex("\\bscore cp (-?\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                        val mt = Regex("\\bscore mate (-?\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                        if (cp != null) { scoreCp = cp; mate = null }
                        if (mt != null) { mate = mt }
                        val pvMatch = Regex("\\bpv (.+)$").find(line)?.groupValues?.get(1)
                        if (pvMatch != null) pv = pvMatch.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    } else if (line.startsWith("bestmove")) {
                        val parts = line.split(Regex("\\s+"))
                        best = parts.getOrNull(1)?.takeIf { it != "(none)" && it != "0000" }
                        searching = false
                        val pi = parts.indexOf("ponder")
                        ponder = if (pi >= 0) parts.getOrNull(pi + 1)?.takeIf { it != "0000" } else null
                        break
                    }
                }
                if (best == null && searching) {
                    val late = drainStale()
                    if (late != null) {
                        val parts = late.split(Regex("\\s+"))
                        best = parts.getOrNull(1)?.takeIf { it != "(none)" && it != "0000" }
                        Log.w("VEXOR", "late bestmove after stop: " + late)
                    }
                }
                return SFResult(best, ponder, scoreCp, mate, lastDepth, pv, lastInfo)
            } catch (e: Exception) {
                return null
            }
        }
    }

    private fun ensureBinary(): File? {
        // Android 10+ refuses to execute anything in the app's data dir. A binary shipped as a
        // native library is extracted into nativeLibraryDir on install and IS executable.
        try {
            val lib = File(context.applicationInfo.nativeLibraryDir, "libstockfish.so")
            if (lib.exists() && lib.canExecute() && lib.length() > 1000000) return lib
        } catch (_: Exception) {}
        val preferred = File(context.filesDir, "stockfish_engine")
        if (preferred.exists() && preferred.canExecute() && preferred.length() > 1000000) return preferred

        val abis = Build.SUPPORTED_ABIS?.toList() ?: emptyList()
        val candidates = mutableListOf<String>()
        if (abis.any { it.contains("arm64") || it.contains("x86_64") }) candidates.add("stockfish")
        if (abis.any { it.contains("armeabi") || it.contains("x86") }) candidates.add("stockfish_armv7")
        // fallbacks
        candidates.add("stockfish")
        candidates.add("stockfish_armv7")

        for (name in candidates.distinct()) {
            try {
                val out = File(context.filesDir, if (name == "stockfish") "stockfish_engine" else "stockfish_engine_armv7")
                if (!(out.exists() && out.canExecute() && out.length() > 1000000)) {
                    context.assets.open(name).use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                    out.setExecutable(true, true)
                    out.setReadable(true, true)
                }
                // quick smoke test: can execute?
                if (out.exists() && out.length() > 1000000) {
                    if (canExecuteBinary(out)) {
                        // normalize name to stockfish_engine for reuse
                        if (out.name != "stockfish_engine") {
                            out.copyTo(preferred, overwrite = true)
                            preferred.setExecutable(true, true)
                            return preferred
                        }
                        return out
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun canExecuteBinary(file: File): Boolean {
        return try {
            val p = ProcessBuilder(file.absolutePath).redirectErrorStream(true).start()
            // stockfish will wait for UCI; kill immediately - if it started, it's executable on this ABI
            Thread.sleep(150)
            val aliveOrStarted = true
            p.destroy()
            try { p.destroyForcibly() } catch (_: Exception) {}
            aliveOrStarted
        } catch (_: Exception) {
            false
        }
    }

    private fun send(cmd: String) {
        val w = writer ?: return
        w.write(cmd)
        w.write("\n")
        w.flush()
    }

    private fun waitFor(token: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = readLineTimeout(200) ?: continue
            if (line.contains(token)) return true
        }
        return false
    }

    /** Stop a search that is still running and swallow its bestmove so the next position/go is clean. */
    private fun drainStale(): String? {
        var bm: String? = null
        try {
            send("stop")
            val r = reader ?: return null
            val deadline = System.currentTimeMillis() + 2500
            while (System.currentTimeMillis() < deadline) {
                if (!r.ready()) { Thread.sleep(15); continue }
                val line = r.readLine() ?: break
                if (line.startsWith("bestmove")) { bm = line; break }
            }
        } catch (_: Exception) {}
        searching = false
        return bm
    }

    private fun drain() {
        try {
            val r = reader ?: return
            while (r.ready()) { r.readLine() ?: break }
        } catch (_: Exception) {}
    }

    private fun readLineTimeout(timeoutMs: Long): String? {
        val r = reader ?: return null
        val deadline = System.currentTimeMillis() + timeoutMs
        return try {
            while (System.currentTimeMillis() < deadline) {
                if (r.ready()) return r.readLine()
                Thread.sleep(20)
            }
            null
        } catch (_: Exception) { null }
    }
}
