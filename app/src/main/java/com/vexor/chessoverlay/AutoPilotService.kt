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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Unattended auto pilot: reads the board off the screen, asks Stockfish for the best move
 * and plays it with accessibility gestures, then waits for the opponent and repeats.
 * Everything runs on the device. Logs under tag VEXOR.
 */
class AutoPilotService : Service() {

    companion object {
        const val TAG = "VEXOR"
        /** The only way the pilot may start: an explicit request carrying this action. */
        const val ACTION_START = "com.vexor.chessoverlay.START_PILOT"
        private const val CH = "vexor_autopilot"
        private const val NID = 9003
        @Volatile var running = false
        @Volatile var myWhite = true
        @Volatile var moveTimeMs = 1200L
        /** The last move the pilot put on the board, for anything that wants to show it is alive. */
        @Volatile var lastMove: String = ""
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
    private var resultWritten = false
    private var gameOverBoard = ""
    private var retaps = 0
    private var stuckSame = 0
    private var stuckTotal = 0
    private val posCounts = HashMap<String, Int>()
    private var lastStartTap = 0L
    private var bmpW = 1080
    private var bmpH = 2400
    /** True when the board is drawn from Black's side, so every read has to be rotated. */
    private var viewFlipped = false
    private var onnxReady = false
    private var onnxSide: Boolean? = null
    private var lowConf = 0
    private var readCount = 0
    private var promoFromBoard = ""
    private var dialogHandled = false
    private var minAgreement = 1f
    private var badBoards = 0
    private var lastShotSave = 0L
    // true only when the frame being played came out of the model, not the template reader
    @Volatile private var frameFromModel = false
    private var loggedGeom = false
    // the frame the pilot is looking at while it waits for its own move to land
    private var lastFrame: android.graphics.Bitmap? = null
    // the orientation is a property of the game, not of one frame: the model's per-frame
    // white-at-bottom guess is wrong on some skins and mirroring every tap silently
    @Volatile private var gameWhiteBottom: Boolean? = null
    private var orientationProbed = false
    private var loggedOrientMismatch = false
    // writing full-screen captures to app storage is opt-in, never on by default
    private var dumpCapture = false
    // guide mode reads and thinks but never taps: the same pilot, with its hands off
    @Volatile private var guideOnly = false
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    /**
     * The pilot has no foreground window of its own while chess.com is in front, so the
     * keep-screen-on overlay is not enough: the display can still time out or be turned off
     * and the board goes black. Hold the screen on for as long as the pilot runs.
     */
    private fun holdScreenOn() {
        try {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            if (wakeLock == null) {
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "vexor:pilot")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire()
                logLine("screen wake lock held")
            }
        } catch (t: Throwable) { logLine("screen wake lock failed: " + t.message) }
    }

    private fun releaseScreenOn() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                logLine("screen wake lock released")
            }
        } catch (t: Throwable) { logLine("screen wake lock release failed: " + t.message) }
    }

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
        loadPrefs()
        loadLearnedFromDisk()
        onnxReady = OnnxBoardReader.load(this)
        logLine(if (onnxReady) "board reader: onnx models loaded" else "board reader: onnx failed (" + OnnxBoardReader.error() + "), falling back to templates")
        logLine("capture path: AccessibilityService.takeScreenshot")
        createChannel()
        addKeepScreenOn()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NID, notif("VEXOR auto pilot running"))
        // nothing starts the pilot by itself: not a reboot, not a sticky restart, not another app
        // reaching this service. Only an explicit START request runs a game.
        if (intent?.action != ACTION_START) {
            logLine("pilot start refused: no " + ACTION_START + " action")
            try { stopForeground(true) } catch (_: Throwable) {}
            stopSelf()
            return START_NOT_STICKY
        }
        // the side is derived from the board at anchor time; the extra is only a debug override
        // a debug hook: read image files with the model and log the placement, no pilot loop
        val selftest = intent?.getStringExtra("selftest")
        if (selftest != null) {
            Thread {
                try {
                    val target = java.io.File(selftest)
                    val files = if (target.isDirectory)
                        (target.listFiles { f -> f.name.lowercase().endsWith(".png") } ?: emptyArray())
                            .sortedBy { it.name }
                    else listOf(target)
                    for (f in files) {
                        val bmp = android.graphics.BitmapFactory.decodeFile(f.absolutePath)
                        if (bmp == null) { logLine("SELFTEST " + f.name + " could not decode"); continue }
                        val sc = OnnxBoardReader.scan(bmp)
                        if (sc == null) logLine("SELFTEST " + f.name + " null (reader not ready: " + OnnxBoardReader.error() + ")")
                        else logLine("SELFTEST " + f.name + " in_view=" + sc.inView + " white_bottom=" + sc.whiteAtBottom + " turns=" + sc.quarterTurns + " minconf=" + sc.minConfidence + " board=" + sc.board)
                    }
                    logLine("SELFTEST done")
                } catch (t: Throwable) { logLine("SELFTEST failed: " + t.message) }
            }.start()
            return START_NOT_STICKY
        }
        dumpCapture = intent.getBooleanExtra("dumpcapture", false)
        guideOnly = intent.getBooleanExtra("guide", false)
        armWatchdog()
        val side = intent?.getStringExtra("side")
        if (side != null) { myWhite = side != "black"; viewFlipped = !myWhite }
        val mt = intent?.getIntExtra("movetime", 0) ?: 0
        if (mt > 0) { moveTimeMs = mt.toLong(); savePrefs() }
        if (!running) {
            running = true
            holdScreenOn()
            scope.launch { watchdog() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseScreenOn()
        try { lastFrame?.recycle() } catch (_: Throwable) {}
        lastFrame = null
        running = false
        // asked to stop, so the watchdog must not report it as a death
        try { prefs().edit().putBoolean("pilotActive", false).apply() } catch (_: Exception) {}
        disarmWatchdog()
        try { scope.cancel() } catch (_: Exception) {}
        // the engine lock must never be taken on the main thread
        val sf = stockfish
        stockfish = null
        Thread { try { sf?.stop() } catch (_: Exception) {} }.start()
        super.onDestroy()
    }

    /** A run that dies without being stopped leaves the board to the opponent; say so out loud. */
    private fun armWatchdog() {
        try {
            prefs().edit().putBoolean("pilotActive", true).apply()
            val am = getSystemService(android.app.AlarmManager::class.java)
            val every = 15 * 60 * 1000L
            am.setInexactRepeating(
                android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + every, every, watchdogIntent()
            )
        } catch (_: Exception) {}
    }

    private fun disarmWatchdog() {
        try { getSystemService(android.app.AlarmManager::class.java).cancel(watchdogIntent()) } catch (_: Exception) {}
    }

    private fun watchdogIntent(): PendingIntent = PendingIntent.getBroadcast(
        this, 0, Intent(this, PilotWatchdogReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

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

    /** Keeps the pilot alive: if the loop ever dies, log it, show it and start it again. */
    private suspend fun watchdog() {
        while (running) {
            try {
                runLoop()
            } catch (e: kotlinx.coroutines.CancellationException) {
                break
            } catch (e: Throwable) {
                logLine("WATCHDOG loop died: " + e.toString() + " | " + e.stackTraceToString().take(800))
                setNotif("pilot error, restarting: " + (e.message ?: e.toString()))
            }
            if (!running) break
            logLine("WATCHDOG restarting the pilot loop")
            delay(3000)
        }
    }

    private class Proof(val st: ChessEngine.State, val uci: String, val mine: Boolean)

    /**
     * The proof gate. A read may only move the game forward if the position it shows is reachable
     * from the last confirmed position by exactly one legal move (ours if it is the pending move,
     * otherwise the opponent's). Anything else is a misread and is ignored - never applied, never
     * used to flip the turn.
     */
    private fun proveMove(read: String): Proof? {
        val pending = pendingMove
        if (pending != null) {
            val ns = ChessEngine.applyUci(state, pending)
            if (ns != null) {
                if (boardStr(ns) == read) return Proof(ns, pending, true)
                // the opponent answered before we looked: accept our move plus one legal reply
                for (m in ChessEngine.legalMoves(ns)) {
                    val two = ChessEngine.apply(ns, m)
                    if (boardStr(two) == read) {
                        logLine("proved two plies: " + pending + " then " + m.uci())
                        return Proof(two, pending, true)
                    }
                }
            }
        }
        val hits = ArrayList<ChessEngine.Move>()
        for (m in ChessEngine.legalMoves(state)) {
            if (boardStr(ChessEngine.apply(state, m)) == read) hits.add(m)
        }
        if (hits.size > 1) { logLine("ambiguous read: " + hits.size + " legal moves fit, not acting"); return null }
        if (hits.isEmpty()) return null
        val m = hits[0]
        return Proof(ChessEngine.apply(state, m), m.uci(), m.uci() == pending)
    }

    /** A position 1-2 plies from the confirmed one that matches the read, trying both parities. */
    private fun reanchorFrom(read: String): ChessEngine.State? {
        for (turn in booleanArrayOf(state.whiteToMove, !state.whiteToMove)) {
            val base = state.copy(whiteToMove = turn)
            for (m in ChessEngine.legalMoves(base)) {
                val one = ChessEngine.apply(base, m)
                if (boardStr(one) == read) return one
                for (m2 in ChessEngine.legalMoves(one)) {
                    val two = ChessEngine.apply(one, m2)
                    if (boardStr(two) == read) return two
                }
            }
        }
        return null
    }

    /**
     * The side follows from the screen: chess.com draws our own pieces at the bottom, so the
     * two rows nearest the player (indices 48..63 in screen order) say whose side we are on.
     * A start position decides it exactly; anything else uses the majority of the near rows.
     */
    private fun deriveSideFromBoard(raw: String): Boolean {
        if (raw == START_BOARD) return true
        if (raw == START_BOARD.reversed()) return false
        // mid-game boards cannot decide the side: an endgame can have more of one colour near the
        // player and that would flip the side and make every later read unprovable
        return myWhite
    }

    /** First read of the session: the only time a position is taken on trust. */
    private fun anchorFrom(raw: String, fromModel: Boolean) {
        val derived = if (fromModel) (onnxSide ?: deriveSideFromBoard(raw)) else deriveSideFromBoard(raw)
        if (derived != myWhite) logLine("side derived from the board: " + (if (derived) "white" else "black"))
        myWhite = derived
        viewFlipped = !myWhite
        savePrefs()
        // the model hands back a board with White at the bottom already; only the template read needs turning
        val b = if (!fromModel && viewFlipped) raw.reversed() else raw
        gameWhiteBottom = myWhite
        orientationProbed = false
        loggedOrientMismatch = false
        resyncFrom(b, myWhite)
        logLine("anchor: " + ChessEngine.toFen(state) + " (we play " + (if (myWhite) "white" else "black") + ")")
    }

    private fun learnedFile() = java.io.File(filesDir, "pieces_learned.bin")

    /** A calibrated set is kept on disk so the next game on the same skin needs no start position. */
    private fun saveLearnedToDisk(t: Array<FloatArray>) {
        try {
            libraryFile().writeBytes(BoardReader.encodeLibrary())
        } catch (e: Exception) { logLine("could not save the learned library: " + e.message) }
    }

    private fun libraryFile() = java.io.File(filesDir, "pieces_library.bin")

    private fun loadLearnedFromDisk() {
        try {
            val lib = libraryFile()
            if (lib.exists()) {
                val entries = BoardReader.decodeLibrary(lib.readBytes())
                if (entries != null && entries.isNotEmpty()) {
                    for (e in entries) BoardReader.addEntry(e.t, e.thr, e.rect)
                    logLine("loaded " + entries.size + " learned set(s) from the library")
                    return
                }
            }
            val f = learnedFile()
            if (!f.exists()) return
            val t = BoardReader.decode(f.readBytes()) ?: return
            val thr = prefs().getFloat("occThreshold", 0f)
            BoardReader.addEntry(t, if (thr > 1f) thr else BoardReader.occThreshold(), null)
            logLine("migrated the old learned set into the library")
        } catch (e: Exception) { logLine("could not load the learned library: " + e.message) }
    }

    private fun prefs() = getSharedPreferences("vexor", MODE_PRIVATE)
    private fun savePrefs() {
        try { prefs().edit().putBoolean("myWhite", myWhite).putLong("moveTime", moveTimeMs).apply() } catch (_: Exception) {}
    }
    private fun loadPrefs() {
        try {
            val p = prefs()
            if (p.contains("moveTime")) moveTimeMs = p.getLong("moveTime", moveTimeMs)
            if (p.contains("myWhite")) { myWhite = p.getBoolean("myWhite", myWhite); viewFlipped = !myWhite }
        } catch (_: Exception) {}
    }

    /** Promotion choices come from the accessibility tree; the strip falls back to the file geometry. */
    private fun tapPromotion(acc: AutoTapService) {
        val node = findButton(acc, Regex("(?i)^(queen|promote to queen)$"))
        if (node != null) {
            logLine("promotion: tapping \"" + node.second + "\" from the accessibility tree")
            acc.tap(node.first[0], node.first[1], 60L) { ok -> Log.i(TAG, "promo node ok=$ok") }
            return
        }
        val r = rect ?: return
        // the picker is drawn from the promotion square towards the middle of the board, so a
        // Black promotion near the bottom needs the strip going up, not down
        val promoRow = ((promoY - r.y0) / r.sq).toInt().coerceIn(0, 7)
        val dir = if (promoRow >= 4) -1 else 1
        val dy = dir * (promoTries - 1).coerceIn(0, 3) * r.sq
        val x = promoX
        val y = promoY + dy
        logLine("promotion: no node, tapping slot " + promoTries + " at " + x.toInt() + "," + y.toInt())
        acc.tap(x, y, 60L) { ok -> Log.i(TAG, "promo slot ok=$ok") }
    }

    private suspend fun runLoop() {
        BoardReader.ensureTemplates(this)
        loadBook()
        logLine("autopilot start myWhite=$myWhite moveTime=$moveTimeMs bookLines=${bookLines.size}")
        var lastBoard = ""
        var stable = 0
        var desync = 0
        var lastRectDetect = 0L
        while (currentCoroutineContext().isActive && running) {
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
                bmpW = bmp.width; bmpH = bmp.height
                // one copy only, and only once the move has already failed to appear: copying on
                // every pending frame churns 10MB a frame and slows the loop that waits for it
                if (pendingMove != null && lastFrame == null &&
                    System.currentTimeMillis() - pendingTs > 3000) {
                    try {
                        lastFrame = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    } catch (_: Throwable) { lastFrame = null }
                }
                // whatever happens below, nothing may be tapped while another app is in front
                val fg0 = foregroundPkg(acc)
                if (fg0 != null && fg0 != "com.chess") {
                    if (fg0 != lastForeignPkg) logLine("FOREIGN_APP $fg0 - not tapping, waiting for chess.com")
                    lastForeignPkg = fg0
                    bmp.recycle()
                    delay(1500)
                    continue
                }
                lastForeignPkg = null
                var onnxScan: OnnxBoardReader.Scan? = null
                if (onnxReady) {
                    val sc = OnnxBoardReader.scan(bmp)
                    if (sc != null && sc.inView >= 0.5f && !plausibleBoard(sc.board)) {
                        badBoards++
                        if (badBoards == 1 || badBoards % 25 == 0) {
                            logLine("onnx: implausible board refused (" + badBoards + " so far): " + sc.board)
                        }
                    }
                    if (sc != null && sc.inView >= 0.5f && plausibleBoard(sc.board)) {
                        onnxScan = sc
                        rect = BoardReader.Rect(sc.corners[0], sc.corners[1], sc.square)
                        val gwb = gameWhiteBottom
                        if (gwb != null && sc.whiteAtBottom != gwb && !loggedOrientMismatch) {
                            loggedOrientMismatch = true
                            logLine("ORIENTATION: the model reads white_bottom=" + sc.whiteAtBottom +
                                " but this game is white_bottom=" + gwb + " - keeping the game's and logging it once")
                        }
                        if (!loggedGeom) {
                            loggedGeom = true
                            val dm = resources.displayMetrics
                            logLine("geometry: frame=" + bmpW + "x" + bmpH + " display=" + dm.widthPixels + "x" + dm.heightPixels +
                                " rect=(" + sc.corners[0].toInt() + "," + sc.corners[1].toInt() + ") sq=" + sc.square.toInt() +
                                " in_view=" + sc.inView)
                        }
                        if (sc.agreement < minAgreement) minAgreement = sc.agreement
                        // the side is decided once per game and only an exact start position may set
                        // it: the model's side-at-the-bottom is its least reliable output, and a
                        // mid-game flip would have the pilot playing the opponent's moves
                        if (isStartBoard(sc.board)) {
                            if (sc.whiteAtBottom != myWhite) {
                                logLine("side from the start position: " + (if (sc.whiteAtBottom) "white" else "black"))
                            }
                            onnxSide = sc.whiteAtBottom
                        }
                    } else {
                        Log.w(TAG, "onnx: no board in view (" + (sc?.inView ?: -1f) + ")")
                        // keep the pilot's own view of the screen: the adb screenshot reads fine, so
                        // if the pilot sees something else we need to see what it is
                        if (dumpCapture && System.currentTimeMillis() - lastShotSave > 3000) {
                            lastShotSave = System.currentTimeMillis()
                            try {
                                val ok = java.io.FileOutputStream(java.io.File(filesDir, "pilot-shot.png")).use { out ->
                                    bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                                }
                                if (ok) logLine("saved the pilot's own capture (" + bmp.width + "x" + bmp.height + ") to files/pilot-shot.png")
                                else logLine("the capture could not be encoded (compress returned false)")
                            } catch (t: Throwable) { logLine("could not save the capture: " + t.message) }
                        }
                    }
                }

                frameFromModel = onnxScan != null

                // the board rect always comes from the image: on a timer, and again after any failed read
                if (onnxScan == null && (rect == null || System.currentTimeMillis() - lastRectDetect > 60000)) {
                    lastRectDetect = System.currentTimeMillis()
                    val r = BoardReader.detectRect(bmp)
                    if (r != null) {
                        if (rect != r) logLine("board rect=$r")
                        rect = r
                    } else if (rect == null) {
                        val w0 = bmp.width
                        val h0 = bmp.height
                        val px0 = IntArray(w0 * h0)
                        bmp.getPixels(px0, 0, w0, 0, 0, w0, h0)
                        bmp.recycle()
                        if (handleResultDialog(acc)) { delay(2500); continue }
                        // a start position on screen is the best evidence there is: learn this skin fresh
                        val fresh = BoardReader.calibrateScan(px0, w0, h0)
                        if (fresh != null) {
                            val prevT = BoardReader.currentLearned()
                            val prevThr = BoardReader.occThreshold()
                            BoardReader.setLearned(fresh.second.templates)
                            BoardReader.setOccThreshold(fresh.second.threshold)
                            val check = BoardReader.read(px0, w0, h0, fresh.first)
                            if (check != null && isStartBoard(check.board)) {
                                rect = fresh.first
                                viewFlipped = fresh.second.flipped
                                BoardReader.addEntry(fresh.second.templates, fresh.second.threshold, fresh.first)
                                saveLearnedToDisk(fresh.second.templates)
                                logLine("CALIBRATED on a new skin: board at " + fresh.first + " (flipped=" + fresh.second.flipped + ", verified, saved to the library)")
                                delay(300)
                                continue
                            }
                            BoardReader.setLearned(prevT)
                            BoardReader.setOccThreshold(prevThr)
                            logLine("calibration self-check failed on the scan (" + (check?.board ?: "null") + "), keeping the previous set")
                        }
                        // a set remembers the rectangle it was learned at: try those before searching
                        for (e in BoardReader.libraryEntries()) {
                            val er = e.rect ?: continue
                            val hit = BoardReader.readAll(px0, w0, h0, er).firstOrNull()
                            if (hit != null) {
                                rect = er
                                BoardReader.adopt(hit.first)
                                logLine("board rect from the library: " + er + " read=" + hit.second.board)
                                break
                            }
                        }
                        if (rect != null) { delay(200); continue }
                        // a textured skin defeats the colour finder; the learned set can still place the board
                        val known = BoardReader.currentLearned()
                        if (known != null) {
                            val found = BoardReader.findRectByTemplates(px0, w0, h0, known)
                            if (found != null) {
                                val probe = BoardReader.read(px0, w0, h0, found)
                                if (probe != null) {
                                    rect = found
                                    logLine("board rect found by search: " + found + " read=" + probe.board)
                                    delay(200)
                                    continue
                                }
                                logLine("searched rect at " + found + " but the read was rejected")
                            }
                        }
                        Log.w(TAG, "no board on screen yet")
                        delay(700)
                        continue
                    }
                }

                val w = bmp.width
                val h = bmp.height
                val px: IntArray
                val rd: BoardReader.Read?
                if (onnxScan != null) {
                    px = IntArray(0)
                    rd = BoardReader.Read(onnxScan.board, onnxScan.minConfidence, "onnx")
                    bmp.recycle()
                } else {
                    px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    bmp.recycle()
                    rd = BoardReader.read(px, w, h, rect!!)
                }
                // every tap is gated on how sure the reader is about every square
                if (onnxScan != null && rd != null && (rd.minScore < 0.80f || onnxScan.agreement < 0.85f) && !promoPending) {
                    lowConf++
                    Log.w(TAG, "onnx doubtful read conf=" + rd.minScore + " agreement=" + onnxScan.agreement + " (" + lowConf + ") board=" + rd.board)
                    // the board is not usable, which is exactly the state a result dialog leaves
                    if (lowConf % 3 == 1 && handleResultDialog(acc)) { delay(2500); continue }
                    if (lowConf >= 10) {
                        logLine("onnx: ten doubtful reads in a row - re-anchoring from a fresh read")
                        lowConf = 0
                        desync = 0
                        rect = null
                        lastRectDetect = 0L
                        delay(600)
                        continue
                    }
                    delay(400)
                    continue
                }
                lowConf = 0
                if (rd == null && onnxScan == null) {
                    // an unknown board skin: if this is the start position, learn its pieces right here
                    val cal = BoardReader.calibrate(px, w, h, rect!!)
                    if (cal != null) {
                        val prevT = BoardReader.currentLearned()
                        val prevThr = BoardReader.occThreshold()
                        BoardReader.setLearned(cal.templates)
                        BoardReader.setOccThreshold(cal.threshold)
                        // self-check: the learned set must read the start position back exactly
                        val check = BoardReader.read(px, w, h, rect!!)
                        if (check == null || !isStartBoard(check.board)) {
                            BoardReader.setLearned(prevT)
                            BoardReader.setOccThreshold(prevThr)
                            logLine("calibration self-check failed (" + (check?.board ?: "null") + "), keeping the previous set")
                            delay(400)
                            continue
                        }
                        viewFlipped = cal.flipped
                        BoardReader.addEntry(cal.templates, cal.threshold, rect!!)
                        saveLearnedToDisk(cal.templates)
                        logLine("CALIBRATED from the start position (flipped=" + cal.flipped + ", verified, saved)")
                        delay(300)
                        continue
                    }
                    if (promoPending && promoTries < 5) {
                        promoTries++
                        tapPromotion(acc)
                        delay(800)
                        continue
                    }
                    if (nullSince == 0L) nullSince = System.currentTimeMillis()
                    nullCount++
                    // a result dialog covers the board at the end of a game: the tree still knows
                    if (nullCount % 5 == 0 && handleResultDialog(acc)) { delay(2500); continue }
                    if (nullCount % 10 == 0) {
                        rect = null
                        lastRectDetect = 0L
                        logLine("re-detecting the board rect after $nullCount unreadable reads")
                    }
                    if (System.currentTimeMillis() - nullSince > 20000 && pendingMove == null) {
                        logLine("board unreadable for 20s - still waiting, no result written")
                        setNotif("waiting: the board has not been readable for 20s")
                        nullSince = System.currentTimeMillis()
                    }
                    Log.w(TAG, "read returned null ($nullCount)")
                    delay(600)
                    continue
                }
                if (rd == null) {
                    delay(400)
                    continue
                }
                nullSince = 0L; nullCount = 0
                // chess.com draws the board from our own side, so a Black game reads 180-rotated
                val board = if (onnxScan == null && viewFlipped) rd.board.reversed() else rd.board
                if (board != lastBoard) {
                    lastBoard = board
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

                // ---- from here on nothing happens without proof ----
                val expected = boardStr(state)
                if (firstRead) {
                    firstRead = false
                    anchorFrom(rd.board, onnxScan != null)
                    delay(300)
                    continue
                }

                // the picker garbles the read the moment the from-to tap lands: choose the piece
                // here, before those reads are allowed to look like a desync
                // once the queen is chosen the board reads the promoted position, which is still
                // promoPending: without this check the tap branch would fire again at the opponent
                if (promoPending && pendingMove != null) {
                    val after = ChessEngine.applyUci(state, pendingMove!!)
                    if (after != null && boardStr(after) == board) {
                        logLine("promotion already landed: " + pendingMove)
                        promoPending = false
                        promoTries = 0
                    }
                }
                if (promoPending && promoTries >= 5) {
                    // five tries and the piece never appeared: this is the stuck path, not a new move
                    stuckTotal++
                    logLine("promotion: gave up after five tries (stuck " + stuckTotal + "/3)")
                    promoPending = false
                    promoTries = 0
                    pendingMove = null
                    if (stuckTotal >= 3) {
                        logLine("STUCK: the board never accepted the promotion at " + ChessEngine.toFen(state))
                        setNotif("stuck: the promotion never landed, pilot stopped")
                        writeResult("STUCK", "promotion never accepted")
                        running = false
                        stopSelf()
                        break
                    }
                    rect = null
                    lastRectDetect = 0L
                    delay(800)
                    continue
                }
                if (promoPending && pendingMove != null && promoTries < 5 &&
                    System.currentTimeMillis() - pendingTs > 600) {
                    promoTries++
                    logLine("promotion pending - choosing the queen (try " + promoTries + ")")
                    tapPromotion(acc)
                    pendingTs = System.currentTimeMillis()
                    delay(900)
                    continue
                }

                if (board != expected) {
                    if (isStartBoard(board)) {
                        logLine("new game on the board (start position)")
                        // the raw read decides the side: the normalised board is already un-rotated
                        resetForNewGame(rd.board, onnxScan != null)
                        lastBoard = board
                        delay(600)
                        continue
                    }
                    val proof = proveMove(board)
                    if (proof == null) {
                        desync++
                        Log.w(TAG, "UNPROVABLE read=${board} expected=$expected ${rd.debug}")
                        // a refusal must never turn into an indefinite wait: re-detect, re-read, then re-anchor
                        rect = null
                        lastRectDetect = 0L
                        if (desync >= 8) {
                            val re = reanchorFrom(board)
                            if (re != null) {
                                state = re
                                pendingMove = null
                                retaps = 0
                                stuckSame = 0
                                logLine("RE-ANCHOR reachable in two plies: fen=" + ChessEngine.toFen(state))
                            } else {
                                logLine("RE-ANCHOR not reachable: was " + expected + " now " + board)
                                anchorFrom(rd.board, onnxScan != null)
                            }
                            desync = 0
                            delay(400)
                            continue
                        }
                        logLine("unprovable board x$desync - re-detecting the rect and re-reading")
                        delay(500)
                        continue
                    }
                    desync = 0
                    stuckSame = 0
                    if (promoPending) { promoPending = false; promoTries = 0; logLine("promotion resolved by the proof") }
                    state = proof.st
                    if (onnxScan == null) BoardReader.reinforce(px, w, h, rect!!, board)
                    pendingMove = null
                    retaps = 0
                    idleSince = System.currentTimeMillis()
                    movesSoFar.add(proof.uci)
                    if (proof.mine) {
                        movesPlayed++
                        logLine("MYMOVE ${proof.uci} #$movesPlayed fen=${ChessEngine.toFen(state)}")
                        setNotif("move $movesPlayed: ${proof.uci}")
                    } else {
                        logLine("OPPMOVE ${proof.uci} fen=${ChessEngine.toFen(state)}")
                    }
                    checkGameOver()
                    delay(200)
                    continue
                }

                // the read equals the confirmed position
                desync = 0
                if (gameOver) {
                    if (gameOverBoard.isEmpty() && !dialogHandled) {
                        // the result was unknown, not a finished game: a readable board means play on
                        logLine("readable board after an unknown result - resuming")
                        gameOver = false
                        resultWritten = false
                        anchorFrom(rd.board, onnxScan != null)
                        delay(300)
                        continue
                    }
                    if (System.currentTimeMillis() - lastStartTap < 9000) { delay(600); continue }
                    lastStartTap = System.currentTimeMillis()
                    val btn = findButton(acc, REMATCH_RE) ?: findButton(acc, ANY_START_RE)
                    if (btn != null && guideOnly) {
                        logLine("game over: guide mode, not pressing \"" + btn.second + "\"")
                    } else if (btn != null) {
                        logLine("game over: tapping \"" + btn.second + "\" from the accessibility tree at " +
                            btn.first[0].toInt() + "," + btn.first[1].toInt())
                        acc.tap(btn.first[0], btn.first[1], 60L) { ok -> Log.i(TAG, "start-game tap ok=$ok") }
                    } else {
                        logLine("game over: no start button in the accessibility tree, waiting")
                    }
                    delay(3500)
                    continue
                }

                if (pendingMove != null) {
                    val age = System.currentTimeMillis() - pendingTs
                    if (age > 3000 && retaps < 2 && !promoPending) {
                        retaps++
                        logLine("tap unconfirmed after " + age + "ms, re-tapping " + pendingMove + " (retap " + retaps + "/2)")
                        tapMove(acc, pendingMove!!)
                        pendingTs = System.currentTimeMillis()
                        delay(400)
                        continue
                    }
                    if (age > 3000 && !orientationProbed && !promoPending && frameFromModel) {
                        // the board took none of the taps: either the position is wrong or the
                        // board is the other way up. Try the mirror once before giving up.
                        orientationProbed = true
                        gameWhiteBottom = !(gameWhiteBottom ?: myWhite)
                        retaps = 0
                        logLine("ORIENTATION PROBE: " + pendingMove + " did not land, retrying with white_bottom=" + gameWhiteBottom)
                        tapMove(acc, pendingMove!!)
                        pendingTs = System.currentTimeMillis()
                        delay(400)
                        continue
                    }
                    if (age > 3000) {
                        stuckSame++
                        logLine("move " + pendingMove + " never appeared after 2 retaps (stuck " + stuckSame + "/3); the position stays confirmed")
                        pendingMove = null
                        retaps = 0
                        if (stuckSame >= 3) {
                            // the board rejects our move: our turn or our position is wrong.
                            // recover once by trusting a fresh read, then give up honestly.
                            stuckTotal++
                            if (stuckTotal >= 3) {
                                logLine("STUCK: the board rejects every move at " + ChessEngine.toFen(state) + " - stopping the pilot")
                                setNotif("stuck: could not play a move, pilot stopped")
                                writeResult("STUCK", "move rejected three times at the same position")
                                running = false
                                stopSelf()
                                break
                            }
                            logLine("STUCK-RECOVER #" + stuckTotal + ": re-anchoring from the read board")
                            try {
                                val frame = lastFrame
                                if (frame == null || frame.isRecycled) {
                                    logLine("no frame was kept for the stuck dump")
                                } else {
                                    val ok = java.io.FileOutputStream(java.io.File(filesDir, "stuck.png")).use { out ->
                                        frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                                    }
                                    logLine(if (ok) "stuck frame saved to files/stuck.png (" + frame.width + "x" + frame.height + ")" else "stuck frame could not be encoded")
                                }
                            } catch (t: Throwable) { logLine("could not save the stuck frame: " + t.message) }
                            try { lastFrame?.recycle() } catch (_: Throwable) {}
                            lastFrame = null
                            anchorFrom(rd.board, onnxScan != null)
                            stuckSame = 0
                            delay(1200)
                            continue
                        }
                        delay(600)
                        continue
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
                        retaps = 0

                        // the result is written only when the proof path confirms the move
                    } else delay(700)
                } else {
                    if (System.currentTimeMillis() - idleSince > 30000) {
                        logLine("IDLE30 fen=${ChessEngine.toFen(state)} moves=$movesPlayed")
                        setNotif("idle: waiting for the opponent after $movesPlayed moves")
                        // the game may have ended without a mate on the board (resign, timeout, draw):
                        // a start-game button in the tree is the proof
                        val btn = findButton(acc, ANY_START_RE)
                        if (btn != null) {
                            // a start-game button means the game is over, but the wording is the only
                            // thing that can give a verdict: let the dialog handler decide
                            logLine("idle with a start button in the tree (\"" + btn.second + "\") - asking the dialog handler")
                            if (handleResultDialog(acc)) { delay(2500); continue }
                        }
                        idleSince = System.currentTimeMillis()
                    }
                    delay(400)
                }
            } catch (e: Throwable) {
                logLine("loop error: " + e.toString() + " | " + e.stackTraceToString().take(600))
                delay(1500)
            }
        }
    }

    private fun writeResult(result: String, why: String) {
        if (resultWritten) return
        resultWritten = true
        gameOverBoard = boardStr(state)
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
        if (!mate && !stale) {
            if (ChessEngine.insufficientMaterial(state)) { writeResult("DRAW", "insufficient material"); gameOver = true; return }
            if (ChessEngine.fiftyMove(state)) { writeResult("DRAW", "fifty-move rule"); gameOver = true; return }
            val key = boardStr(state) + (if (state.whiteToMove) " w" else " b")
            val n = (posCounts[key] ?: 0) + 1
            posCounts[key] = n
            if (n >= 3) { writeResult("DRAW", "threefold repetition"); gameOver = true }
            return
        }
        val iAmWhite = myWhite
        val result = when {
            mate && state.whiteToMove == iAmWhite -> "LOSS"
            mate -> "WIN"
            else -> "DRAW"
        }
        writeResult(result, if (mate) "mate" else "stalemate")
        gameOver = true
    }

    /** A board a real game could be in: both kings, no impossible pawns. */
    private fun plausibleBoard(b: String): Boolean {
        if (b.length != 64) return false
        if (b.count { it == 'K' } != 1 || b.count { it == 'k' } != 1) return false
        if (b.count { it == 'P' } > 8 || b.count { it == 'p' } > 8) return false
        for (i in 0 until 8) if (b[i] == 'P' || b[i] == 'p') return false
        for (i in 56 until 64) if (b[i] == 'P' || b[i] == 'p') return false
        return true
    }

    private val START_BOARD: String = "rnbqkbnr" + "pppppppp" + ".".repeat(32) + "PPPPPPPP" + "RNBQKBNR"

    /** The start position seen from either side (chess.com shows your own pieces at the bottom). */
    private fun isStartBoard(b: String): Boolean = b == START_BOARD || b == START_BOARD.reversed()

    /** Start of a new game: forget everything about the old one. */
    private fun resetForNewGame(rawBoard: String, fromModel: Boolean) {
        myWhite = if (fromModel) (onnxSide ?: deriveSideFromBoard(rawBoard)) else deriveSideFromBoard(rawBoard)
        gameWhiteBottom = myWhite
        orientationProbed = false
        viewFlipped = !myWhite
        if (minAgreement < 1f) logLine("lowest four-way agreement this game: " + minAgreement)
        minAgreement = 1f
        dialogHandled = false
        readCount = 0
        promoFromBoard = ""
        state = ChessEngine.startPos()
        state.whiteToMove = true
        promoPending = false
        promoTries = 0
        movesSoFar.clear()
        posCounts.clear()
        stuckSame = 0
        stuckTotal = 0
        idleSince = System.currentTimeMillis()
        nullSince = 0L
        nullCount = 0
        movesPlayed = 0
        pendingMove = null
        retaps = 0
        gameOver = false
        resultWritten = false
        gameOverBoard = ""
        promoPending = false
        promoTries = 0
        desyncLast = rawBoard
    }

    private var desyncLast = ""

    private val REMATCH_RE = Regex("(?i)^(rematch|play again|new game|next game|new bot|play bots?)$")
    private val ANY_START_RE = Regex("(?i)(rematch|play again|new game|new bot)")
    // "play" and "continue" are deliberately absent: the home screen has a Play button and
    // treating that as a result dialog would abandon a game that is still going
    private val REMATCH_ONLY_RE = Regex("(?i)^(rematch|play again|new game|next game|new bot|play bots?)$")

    /** All visible text in the window tree, joined. Used to read the result dialog. */
    private fun treeText(acc: AutoTapService): String {
        val sb = StringBuilder()
        try {
            for (win in acc.windows) {
                val root = try { win.root } catch (_: Exception) { null } ?: continue
                collectText(root, sb, 0)
            }
        } catch (_: Exception) {}
        return sb.toString()
    }

    private fun collectText(n: android.view.accessibility.AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (n == null || depth > 40) return
        try {
            n.text?.let { if (it.isNotBlank()) sb.append(it).append(' ') }
            n.contentDescription?.let { if (it.isNotBlank()) sb.append(it).append(' ') }
            for (i in 0 until n.childCount) collectText(n.getChild(i), sb, depth + 1)
        } catch (_: Exception) {}
    }

    /** True when the result dialog was found and handled (verdict written, next game pressed). */
    private fun handleResultDialog(acc: AutoTapService): Boolean {
        // a guide run watches: it must not press Rematch and start a game by itself
        if (guideOnly) return false
        // prefer Rematch: it replays the same game immediately, while "New Bot" opens a setup screen
        val rematch = findButton(acc, REMATCH_ONLY_RE)
        val verdict = dialogVerdict(acc)
        // a button alone is not a result: the aborted-game and setup screens also have one
        // only a dialog that offers Rematch is a result dialog; loose text elsewhere is not proof
        val dlg = rematch ?: return false
        // a button that says "rematch" is not a result: the wording has to be there too, in the
        // same window, or a live game tree with a rematch-like node would end a game that is going
        if (verdict == "UNKNOWN") {
            Log.i(TAG, "dialog-like button \"" + dlg.second + "\" but no verdict in the tree - ignoring")
            return false
        }
        if (!resultWritten) {
            logLine("game over from the dialog (\"" + dlg.second + "\") verdict=" + verdict)
            writeResult(verdict, "result dialog: " + dlg.second)
        }
        gameOver = true
        gameOverBoard = ""
        dialogHandled = true
        if (System.currentTimeMillis() - lastStartTap > 9000) {
            lastStartTap = System.currentTimeMillis()
            logLine("pressing \"" + dlg.second + "\" to start the next game")
            acc.tap(dlg.first[0], dlg.first[1], 60L) { ok -> Log.i(TAG, "next-game tap ok=$ok") }
        }
        return true
    }

    /** WIN / LOSS / DRAW from the dialog wording; UNKNOWN when it does not say. */
    private fun dialogVerdict(acc: AutoTapService): String {
        val t = treeText(acc).lowercase()
        return when {
            t.contains("you beat") || t.contains("you won") || t.contains("victory") -> "WIN"
            t.contains("you lost") || t.contains("you lose") || t.contains("you resigned") -> "LOSS"
            t.contains("draw") || t.contains("stalemate") || t.contains("insufficient") -> "DRAW"
            // chess.com also words it as "<bot> won by checkmate" / "resigned" / "defeat"
            t.contains(" won ") || t.contains("resigned") || t.contains("defeat") || t.contains("by checkmate") -> "LOSS"
            else -> "UNKNOWN"
        }
    }

    private fun findButton(acc: AutoTapService, re: Regex): Pair<FloatArray, String>? {
        try {
            for (win in acc.windows) {
                val root = try { win.root } catch (_: Exception) { null } ?: continue
                val hit = walkForButton(root, re, 0)
                if (hit != null) return hit
            }
        } catch (_: Exception) {}
        return null
    }

    private fun walkForButton(n: android.view.accessibility.AccessibilityNodeInfo?, re: Regex, depth: Int): Pair<FloatArray, String>? {
        if (n == null || depth > 40) return null
        try {
            val label = (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim()
            if (label.isNotEmpty() && re.containsMatchIn(label) && n.isVisibleToUser) {
                val r = android.graphics.Rect()
                n.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    return Pair(floatArrayOf(r.exactCenterX(), r.exactCenterY()), label)
                }
            }
            for (i in 0 until n.childCount) {
                val h = walkForButton(n.getChild(i), re, depth + 1)
                if (h != null) return h
            }
        } catch (_: Exception) {}
        return null
    }

    private fun resyncFrom(read: String, turn: Boolean = myWhite) {
        val s = ChessEngine.State()
        for (i in 0 until 64) s.board[i] = read.getOrElse(i) { '.' }
        s.whiteToMove = turn
        promoPending = false
        promoTries = 0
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
        // our board is normalised White at the bottom; when the game is drawn from Black's side
        // every square sits half a turn away on the screen
        // the orientation belongs to the game, not to one frame: a single wrong white-at-bottom
        // guess mirrors every tap and the board never changes
        val screenWhite = gameWhiteBottom ?: myWhite
        val sfr = if (screenWhite) fr else 7 - fr
        val sfc = if (screenWhite) fc else 7 - fc
        val str = if (screenWhite) tr else 7 - tr
        val stc = if (screenWhite) tc else 7 - tc
        // chain the destination tap in the from-tap's completion so the two never race
        lastMove = uci
        lastFrame?.recycle()
        lastFrame = null
        logLine("tap " + uci + " from=(" + r.cx(sfc).toInt() + "," + r.cy(sfr).toInt() + ") to=(" +
            r.cx(stc).toInt() + "," + r.cy(str).toInt() + ") rect=(" + r.x0.toInt() + "," + r.y0.toInt() + ") sq=" + r.sq.toInt() +
            " white_bottom=" + screenWhite)
        if (guideOnly) {
            logLine("GUIDE " + uci + " (best move, not tapped)")
            return
        }
        acc.tapMove(r.cx(sfc), r.cy(sfr), r.cx(stc), r.cy(str), 220L) { ok -> Log.i(TAG, "tapMove $uci ok=$ok") }
        delay(500)
        if (uci.length > 4) {
            delay(700)
            logLine("PROMOTION $uci - picker expected")
            promoPending = true
            promoTries = 0
            promoX = r.cx(stc)
            promoY = r.cy(str)
        }
    }
}
