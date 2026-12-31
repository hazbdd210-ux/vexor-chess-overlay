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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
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

    private suspend fun runLoop() {
        BoardReader.ensureTemplates(this)
        Log.i(TAG, "autopilot start myWhite=$myWhite moveTime=$moveTimeMs")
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
                    Log.w(TAG, "read returned null")
                    delay(600)
                    continue
                }
                if (rd.board != lastBoard) {
                    lastBoard = rd.board
                    stable = 0
                    delay(250)
                    continue
                }
                stable++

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
                            if (moveFailures >= 3) {
                                state.whiteToMove = !state.whiteToMove
                                moveFailures = 0
                                Log.w(TAG, "flipping turn assumption, now ${if (state.whiteToMove) "white" else "black"} to move")
                            }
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
                        } else delay(700)
                    } else {
                        if (System.currentTimeMillis() - idleSince > 30000) {
                            Log.i(TAG, "no opponent move for 30s (game over?) fen=${ChessEngine.toFen(state)}")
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
                            idleSince = System.currentTimeMillis()
                            Log.i(TAG, "CONFIRMED my move #$movesPlayed $pending -> ${ChessEngine.toFen(state)}")
                            continue
                        }
                    }
                    val m = findMoveTo(expected, rd.board)
                    if (m != null) {
                        state = ChessEngine.apply(state, m)
                        idleSince = System.currentTimeMillis()
                        Log.i(TAG, "opponent played ${m.uci()} -> ${ChessEngine.toFen(state)}")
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
            } catch (e: Exception) {
                Log.e(TAG, "loop error: ${e.message}")
                delay(1000)
            }
        }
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
        Log.i(TAG, "THINK $uci cp=${res.scoreCp} mate=${res.mate} depth=${res.depth} fen=$fen")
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
            delay(600)
            Log.i(TAG, "PROMOTION $uci")
            acc.tap(r.cx(tc), r.cy(tr) - r.sq * 1.1f, 60L) { ok -> Log.i(TAG, "promo tap ok=$ok") }
        }
    }
}
