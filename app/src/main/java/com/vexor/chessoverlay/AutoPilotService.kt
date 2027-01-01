package com.vexor.chessoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Unattended auto pilot: reads the board off the screen, asks Stockfish for the best move
 * and plays it with accessibility gestures, then waits for the opponent and repeats.
 * Everything runs on the device. Logs under tag VEXOR.
 */
class AutoPilotService : Service() {

    companion object {
        const val TAG = "VEXOR"
        private const val CH = "vexor_autopilot"
        private const val NID = 9003
        @Volatile var running = false
        @Volatile var myWhite = true
        @Volatile var moveTimeMs = 1200L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var rect: BoardReader.Rect? = null
    private var state: ChessEngine.State = ChessEngine.startPos()
    private var stockfish: StockfishEngine? = null
    private var firstRead = true
    private var pendingMove: String? = null
    private var pendingTs = 0L
    private var moveFailures = 0
    private var movesPlayed = 0
    private var idleSince = System.currentTimeMillis()
    private var detectFails = 0
    private var lastForeignPkg: String? = null
    private var lastCapTs = 0L
    private var nullSince = 0L
    private var nullCount = 0
    private var promoPending = false
    private var promoTries = 0
    private var promoX = 0f
    private var promoY = 0f
    private var gameOver = false

    override fun onBind(intent: Intent?): IBinder? = null

    private var keepOnView: android.view.View? = null

    /** A one-pixel invisible window with FLAG_KEEP_SCREEN_ON keeps the display awake without adb. */
    private fun addKeepScreenOn() {
        try {
            if (keepOnView != null) return
            val wm = getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
            val v = android.view.View(this)
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") android.view.WindowManager.LayoutParams.TYPE_PHONE
            val lp = android.view.WindowManager.LayoutParams(
                1, 1, type,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            wm.addView(v, lp)
            keepOnView = v
            logLine("keep-screen-on window added")
        } catch (e: Throwable) {
            logLine("keep-screen-on failed: " + e.message)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        addKeepScreenOn()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NID, notif("VEXOR auto pilot running"))
        val side = intent?.getStringExtra("side")
        if (side != null) myWhite = side != "black"
        val mt = intent?.getIntExtra("movetime", 0) ?: 0
        if (mt > 0) moveTimeMs = mt.toLong()
        if (!running) {
            running = true
            scope.launch { runLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        try { stockfish?.stop() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun notif(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH)
            .setContentTitle("VEXOR auto pilot")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_knight)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CH, "VEXOR auto pilot", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun boardStr(s: ChessEngine.State): String = String(s.board)

    /** Package of the window in front. We only ever tap inside the chess app. */
    private fun foregroundPkg(acc: AutoTapService): String? = try {
        acc.windows.firstOrNull { it.isActive }?.root?.packageName?.toString()
    } catch (_: Exception) { null }

    private fun logLine(line: String) {
        Log.i(TAG, line)
        try {
            val f = java.io.File(filesDir, "vexor-game.log")
            if (f.length() > 2_000_000) f.delete()
            f.appendText("${System.currentTimeMillis()} $line\n")
        } catch (_: Exception) {}
    }

    private fun setNotif(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NID, notif(text))
        } catch (_: Exception) {}
    }

    /** Small mainline book: if the game so far matches a prefix, play the next book move. */
    private val bookLines = ArrayList<List<String>>()
    private val bookFile by lazy { java.io.File(filesDir, "vexor-book.txt") }

    private fun loadBook() {
        if (bookLines.isNotEmpty()) return
        bookLines.addAll(book)
        try {
            if (bookFile.exists()) {
                bookFile.forEachLine { ln ->
                    val mv = ln.trim().split(" ").filter { it.length in 4..5 }
                    if (mv.size >= 2) bookLines.add(mv)
                }
            }
        } catch (_: Exception) {}
    }

    /** Learning: keep the opening of every game we won and prefer it next time. */
    private fun learnFromWin() {
        if (movesSoFar.size < 6) return
        val line = movesSoFar.take(12).joinToString(" ")
        try {
            if (!bookFile.exists()) bookFile.writeText("")
            if (!bookFile.readLines().any { it.trim() == line }) {
                bookFile.appendText(line + "\n")
                bookLines.add(movesSoFar.take(12).toList())
                logLine("LEARNED opening line: $line")
            }
        } catch (_: Exception) {}
    }

    private val book: List<List<String>> = listOf(
        listOf("e2e4","e7e5","g1f3","b8c6","f1b5","a7a6","b5a4","g8f6","e1g1","f8e7"),
        listOf("e2e4","e7e5","g1f3","b8c6","f1c4","f8c5","c2c3","g8f6","d2d4","e5d4"),
        listOf("e2e4","e7e5","g1f3","b8c6","d2d4","e5d4","f3d4","g8f6","d4c6","b7c6"),
        listOf("e2e4","c7c5","g1f3","d7d6","d2d4","c5d4","f3d4","g8f6","b1c3","a7a6"),
        listOf("e2e4","c7c5","g1f3","b8c6","d2d4","c5d4","f3d4","g8f6","b1c3","e7e5"),
        listOf("e2e4","e7e6","d2d4","d7d5","b1c3","g8f6","e4e5","f6d7"),
        listOf("e2e4","c7c6","d2d4","d7d5","b1c3","d5e4","c3e4","c8f5"),
        listOf("e2e4","d7d5","e4d5","d8d5","b1c3","d5a5","d2d4","g8f6"),
        listOf("d2d4","d7d5","c2c4","e7e6","b1c3","g8f6","c1g5","f8e7"),
        listOf("d2d4","d7d5","c2c4","c7c6","g1f3","g8f6","b1c3","d5c4"),
        listOf("d2d4","g8f6","c2c4","g7g6","b1c3","f8g7","e2e4","d7d6"),
        listOf("d2d4","g8f6","c2c4","e7e6","g1f3","b7b6","g2g3","c8b7"),
        listOf("g1f3","d7d5","g2g3","g8f6","f1g2","e7e6","e1g1","f8e7"),
        listOf("c2c4","e7e5","b1c3","g8f6","g2g3","d7d5","c4d5","f6d5")
    )
    private val movesSoFar = ArrayList<String>()

    private fun bookMove(): String? {
        loadBook()
        var best: String? = null
        for (line in bookLines) {
            if (line.size <= movesSoFar.size) continue
            var ok = true
            for (i in movesSoFar.indices) if (line[i] != movesSoFar[i]) { ok = false; break }
            if (!ok) continue
            val cand = line[movesSoFar.size]
            if (ChessEngine.applyUci(state, cand) == null) continue
            best = cand
            break
        }
        return best
    }

    private suspend fun runLoop() {
        BoardReader.ensureTemplates(this)
        loadBook()
        logLine("autopilot start myWhite=$myWhite moveTime=$moveTimeMs bookLines=${bookLines.size}")
        var lastBoard = ""
        var stable = 0
        var desync = 0
        while (currentCoroutineContext().isActive) {
            try {
                val acc = AutoTapService.instance
                if (acc == null) {
                    Log.w(TAG, "accessibility service not connected")
                    delay(2000)
                    continue
                }
                // Android allows one accessibility screenshot per ~333ms; stay above it
                val sinceCap = System.currentTimeMillis() - lastCapTs
                if (sinceCap < 360) delay(360 - sinceCap)
                lastCapTs = System.currentTimeMillis()
                val cap = ScreenCapture.capture(acc)
                val bmp = cap.bitmap
                if (bmp == null) {
                    Log.w(TAG, "capture failed: ${cap.error}")
                    delay(800)
                    continue
                }
                if (rect == null) {
                    rect = BoardReader.detectRect(bmp)
                    Log.i(TAG, "detected rect=$rect")
                    if (rect == null) {
                        detectFails++
                        if (detectFails >= 8) {
                            rect = BoardReader.Rect(0f, 715f, 135f)
                            Log.w(TAG, "detection failed $detectFails times, using fallback rect=$rect")
                        } else { bmp.recycle(); delay(1200); continue }
                    }
                }
                val w = bmp.width
                val h = bmp.height
                val px = IntArray(w * h)
                bmp.getPixels(px, 0, w, 0, 0, w, h)
                bmp.recycle()
                val rd = BoardReader.read(px, w, h, rect!!)
                if (rd == null) {
                    if (promoPending && promoTries < 6) {
                        // the promotion picker is covering the board: try each candidate slot
                        val r3 = rect ?: BoardReader.Rect(0f, 715f, 135f)
                        val cand = when (promoTries) {
                            0 -> floatArrayOf(promoX, promoY - r3.sq * 0.6f)
                            1 -> floatArrayOf(promoX, promoY - r3.sq * 1.2f)
                            2 -> floatArrayOf(r3.x0 + r3.sq * 4f, r3.y0 + r3.sq * 7.5f)
                            3 -> floatArrayOf(r3.x0 + r3.sq * 3f, r3.y0 + r3.sq * 7.5f)
                            4 -> floatArrayOf(r3.x0 + r3.sq * 5f, r3.y0 + r3.sq * 7.5f)
                            else -> floatArrayOf(promoX, promoY + r3.sq * 0.6f)
                        }
                        promoTries++
                        logLine("promo picker: tap candidate $promoTries at " + cand[0].toInt() + "," + cand[1].toInt())
                        acc.tap(cand[0], cand[1], 60L) { ok -> Log.i(TAG, "promo cand ok=$ok") }
                        delay(900)
                        continue
                    }
                    if (nullSince == 0L) nullSince = System.currentTimeMillis()
                    nullCount++
                    if (nullCount % 25 == 0) {
                        rect = null
                        logLine("re-detecting board rect after $nullCount unreadable reads")
                    }
                    val stuck = System.currentTimeMillis() - nullSince
                    if (stuck > 20000 && pendingMove == null) {
                        writeResult("UNKNOWN", "board unreadable for 20s")
                        gameOver = true
                    }
                    Log.w(TAG, "read returned null ($nullCount)")
                    delay(600)
                    continue
                }
                nullSince = 0L; nullCount = 0
                if (promoPending) { promoPending = false; promoTries = 0; logLine("promo picker closed") }
                if (rd.board != lastBoard) {
                    lastBoard = rd.board
                    stable = 0
                    delay(250)
                    continue
                }
                stable++
                if (stable < 2) { delay(200); continue }

                val fg = foregroundPkg(acc)
                if (fg != null && fg != "com.chess") {
                    if (fg != lastForeignPkg) {
                        logLine("FOREIGN_APP $fg - not tapping, waiting for chess.com")
                        lastForeignPkg = fg
                    }
                    delay(1500)
                    continue
                }
                lastForeignPkg = null

                if (gameOver) {
                    // try to start the next game by itself: Rematch, then New Bot
                    val r2 = rect ?: BoardReader.Rect(0f, 715f, 135f)
                    val y = r2.y0 + r2.sq * 8f + r2.sq * 2.2f
                    logLine("game over, tapping Rematch to start another game")
                    acc.tap(r2.x0 + r2.sq * 5.7f, y, 60L) { ok -> Log.i(TAG, "rematch tap ok=$ok") }
                    delay(4000)
                    val cap2 = ScreenCapture.capture(acc)
                    val b2 = cap2.bitmap
                    if (b2 != null) {
                        val w2 = b2.width; val h2 = b2.height
                        val p2 = IntArray(w2 * h2)
                        b2.getPixels(p2, 0, w2, 0, 0, w2, h2)
                        b2.recycle()
                        val rd2 = BoardReader.read(p2, w2, h2, r2)
                        if (rd2 != null && rd2.board.startsWith("rnbqkbnr")) {
                            state = ChessEngine.startPos()
                            gameOver = false
                            movesPlayed = 0
                            movesSoFar.clear()
                            pendingMove = null
                            lastBoard = rd2.board
                            logLine("NEW GAME started, state reset")
                            delay(1200)
                            continue
                        }
                    }
                    logLine("rematch did not start a new game")
                    delay(5000)
                    continue
                }
                val expected = boardStr(state)
                if (firstRead) {
                    firstRead = false
                    resyncFrom(rd.board)
                    Log.i(TAG, "initial position: ${ChessEngine.toFen(state)} ${rd.debug}")
                    delay(300)
                    continue
                }

                if (rd.board == expected) {
                    val pending = pendingMove
                    if (pending != null) {
                        if (System.currentTimeMillis() - pendingTs > 4000) {
                            moveFailures++
                            pendingMove = null
                            Log.w(TAG, "move $pending did not appear on the board (failures=$moveFailures)")
                            // never flip the turn on a failure counter; just try the same move again
                            moveFailures = 0
                        }
                        delay(350)
                        continue
                    }
                    if (state.whiteToMove == myWhite) {
                        val uci = bestMoveUci()
                        if (uci != null) {
                            tapMove(acc, uci)
                            pendingMove = uci
                            pendingTs = System.currentTimeMillis()
                            // the result dialog covers the board, so a mating move is
                            // detected here instead of waiting for the board to confirm
                            val ns = ChessEngine.applyUci(state, uci)
                            if (ns != null && ChessEngine.isMate(ns)) {
                                state = ns
                                writeResult("WIN", "mate")
                                gameOver = true
                                delay(300)
                                continue
                            }
                        } else delay(700)
                    } else {
                        if (System.currentTimeMillis() - idleSince > 30000) {
                            logLine("IDLE30 fen=${ChessEngine.toFen(state)} moves=$movesPlayed")
                            setNotif("idle: game may be over after $movesPlayed moves")
                            idleSince = System.currentTimeMillis()
                        }
                        delay(400)
                    }
                } else {
                    val pending = pendingMove
                    if (pending != null) {
                        val ns = ChessEngine.applyUci(state, pending)
                        if (ns != null && boardStr(ns) == rd.board) {
                            state = ns
                            pendingMove = null
                            moveFailures = 0
                            movesPlayed++
                            movesSoFar.add(pending)
                            idleSince = System.currentTimeMillis()
                            logLine("MYMOVE $pending #$movesPlayed fen=${ChessEngine.toFen(state)}")
                            checkGameOver()
                            setNotif("move $movesPlayed: $pending")
                            continue
                        }
                    }
                    val m = findMoveTo(expected, rd.board)
                    if (m != null) {
                        state = ChessEngine.apply(state, m)
                        movesSoFar.add(m.uci())
                        idleSince = System.currentTimeMillis()
                        logLine("OPPMOVE ${m.uci()} fen=${ChessEngine.toFen(state)}")
                        checkGameOver()
                    } else {
                        desync++
                        Log.w(TAG, "DESYNC read=${rd.board} expected=$expected ${rd.debug}")
                        if (desync % 8 == 0) {
                            resyncFrom(rd.board)
                            Log.w(TAG, "resynced to ${ChessEngine.toFen(state)}")
                        }
                        delay(900)
                    }
                }
            } catch (e: Throwable) {
                logLine("loop error: " + e.toString() + " | " + e.stackTraceToString().take(600))
                delay(1500)
            }
        }
    }

    private fun writeResult(result: String, why: String) {
        val line = "RESULT $result ($why) moves=$movesPlayed fen=${ChessEngine.toFen(state)} at=${System.currentTimeMillis()}"
        logLine(line)
        try {
            java.io.File(filesDir, "vexor-results.txt").appendText(line + "\n")
        } catch (_: Exception) {}
        setNotif("game over: $result after $movesPlayed moves")
        if (result == "WIN") learnFromWin()
    }

    /** Records the result in a small file the next run can read, and stops playing. */
    private fun checkGameOver() {
        val mate = ChessEngine.isMate(state)
        val stale = ChessEngine.isStalemate(state)
        if (!mate && !stale) return
        val iAmWhite = myWhite
        val result = when {
            mate && state.whiteToMove == iAmWhite -> "LOSS"
            mate -> "WIN"
            else -> "DRAW"
        }
        writeResult(result, if (mate) "mate" else "stalemate")
        gameOver = true
    }

    private fun findMoveTo(expected: String, read: String): ChessEngine.Move? {
        for (m in ChessEngine.legalMoves(state)) {
            val ns = ChessEngine.apply(state, m)
            if (boardStr(ns) == read) return m
        }
        return null
    }

    private fun resyncFrom(read: String) {
        val s = ChessEngine.State()
        for (i in 0 until 64) s.board[i] = read.getOrElse(i) { '.' }
        s.whiteToMove = myWhite
        s.castleWK = s.board[60] == 'K' && s.board[63] == 'R'
        s.castleWQ = s.board[60] == 'K' && s.board[56] == 'R'
        s.castleBK = s.board[4] == 'k' && s.board[7] == 'r'
        s.castleBQ = s.board[4] == 'k' && s.board[0] == 'r'
        s.enPassant = -1
        state = s
        pendingMove = null
    }

    private fun bestMoveUci(): String? {
        bookMove()?.let { bm ->
            logLine("BOOK $bm (plies=${movesSoFar.size})")
            return bm
        }
        if (stockfish == null) stockfish = StockfishEngine(this)
        val sf = stockfish!!
        if (!sf.isReady()) {
            if (!sf.start()) {
                Log.e(TAG, "stockfish failed to start")
                return null
            }
        }
        val fen = ChessEngine.toFen(state)
        val res = sf.bestMove(fen, emptyList(), 0, moveTimeMs)
        val uci = res?.bestMove
        if (uci == null || uci.length < 4) {
            Log.e(TAG, "no best move (fen=$fen)")
            return null
        }
        logLine("THINK $uci cp=${res.scoreCp} mate=${res.mate} depth=${res.depth} fen=$fen")
        return uci
    }

    private suspend fun tapMove(acc: AutoTapService, uci: String) {
        val r = rect ?: return
        val from = ChessEngine.sqIndex(uci.substring(0, 2))
        val to = ChessEngine.sqIndex(uci.substring(2, 4))
        if (from < 0 || to < 0) { Log.e(TAG, "bad uci $uci"); return }
        val fr = from / 8; val fc = from % 8
        val tr = to / 8; val tc = to % 8
        acc.tap(r.cx(fc), r.cy(fr), 60L) { ok -> Log.i(TAG, "tap $uci from ok=$ok") }
        delay(320)
        acc.tap(r.cx(tc), r.cy(tr), 60L) { ok -> Log.i(TAG, "tap $uci to ok=$ok") }
        if (uci.length > 4) {
            delay(700)
            logLine("PROMOTION $uci - picker expected")
            promoPending = true
            promoTries = 0
            promoX = r.cx(tc)
            promoY = r.cy(tr)
        }
    }
}
