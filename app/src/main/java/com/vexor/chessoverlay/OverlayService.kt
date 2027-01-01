package com.vexor.chessoverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        private const val CHANNEL_ID = "vexor_chess_overlay"
        private const val NOTIF_ID = 9002
    }

    private enum class Mode { STOPPED, GUIDE, AUTO }

    private lateinit var wm: WindowManager
    private var panelView: View? = null
    private var markerView: MoveMarkerView? = null
    private var touchCatchView: View? = null
    private var panelLp: WindowManager.LayoutParams? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var calcJob: Job? = null
    private var loopJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var a8: Pair<Float, Float>? = null
    private var h1: Pair<Float, Float>? = null
    private var boardFlipped: Boolean = false

    private var currentState: ChessEngine.State = ChessEngine.startPos()
    private var lastBest: ChessEngine.Move? = null
    private val history = ArrayList<String>()
    private val redoStack = ArrayList<String>()

    private var mySideWhite: Boolean = true
    private var lastDetectedSig: String = ""
    private var lastReadConfidence: Float = 0f
    private var lastReadDebug: String = ""
    private var lastActionTs: Long = 0L
    private var pendingMoveUci: String? = null
    private var sameFailCount: Int = 0
    private var mode: Mode = Mode.STOPPED
    private var stockfish: StockfishEngine? = null

    // UI refs
    private var statusTv: TextView? = null
    private var bestTv: TextView? = null
    private var evalTv: TextView? = null
    private var lineTv: TextView? = null
    private var tickRef: Handler? = null
    private var tickRunnable: Runnable? = null
    private var historyTv: TextView? = null
    private var boardView: BoardView? = null
    private var spSide: Spinner? = null
    private var spEngine: Spinner? = null
    private var spAlgo: Spinner? = null
    private var spDepth: Spinner? = null
    private var spTime: Spinner? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY }
            else -> {
                startForeground(NOTIF_ID, notification())
                if (panelView == null) showPanel()
            }
        }
        return START_STICKY
    }

    private fun notification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Vexor Chess Overlay")
            .setContentText("Running. Use Auto / Guide / Stop.")
            .setSmallIcon(R.drawable.ic_knight)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Chess Overlay", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Keeps the chess overlay active"
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun showPanel() {
        val inflater = getSystemService(Context.LAYOUT_INFLATER_SERVICE) as LayoutInflater
        val view = inflater.inflate(R.layout.overlay_view, null)
        panelView = view
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 20
        lp.y = 140
        panelLp = lp
        setupPanel(view)
        wm.addView(view, lp)

        markerView = MoveMarkerView(this)
        val mlp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        mlp.gravity = Gravity.TOP or Gravity.START
        wm.addView(markerView, mlp)
    }

    private var bubbleView: View? = null

    /** One stop, from every place: the panel button, the bubble, or an explicit stop of the app. */
    private fun stopPilot(): Boolean {
        val was = AutoPilotService.running
        try { stopService(Intent(this, AutoPilotService::class.java)) } catch (_: Exception) {}
        return was
    }

    private fun hidePanel() {
        try { panelView?.let { wm.removeView(it) } } catch (_: Exception) {}
        showBubble()
    }

    /** Bring the panel back after it was hidden; the pilot was never touched. */
    private fun bringPanelBack() {
        hideBubble()
        val v = panelView ?: return
        val lp = panelLp ?: return
        try { wm.addView(v, lp) } catch (_: Exception) {}
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun showBubble() {
        if (bubbleView != null) return
        val b = TextView(this).apply {
            text = "V"
            setTextColor(0xFF101010.toInt())
            textSize = 16f
            gravity = Gravity.CENTER
            setBackgroundColor(0xCCFFD54F.toInt())
            setPadding(30, 14, 30, 14)
            setOnClickListener { bringPanelBack() }
            setOnLongClickListener { stopPilot(); hideBubble(); toast("Pilot stopped"); true }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 20
        lp.y = 220
        try { wm.addView(b, lp); bubbleView = b } catch (_: Exception) {}
    }

    private fun hideBubble() {
        try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) {}
        bubbleView = null
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun whoAmI(): String = if (mySideWhite) "White" else "Black"
    private fun turnName(): String = if (currentState.whiteToMove) "White" else "Black"
    private fun isMyTurn(): Boolean = currentState.whiteToMove == mySideWhite
    private fun boardSignature(s: ChessEngine.State): String = String(s.board) + "|" + (if (s.whiteToMove) "w" else "b")
    private fun sqName(i: Int): String = ChessEngine.sq(i)

    private fun setupPanel(view: View) {
        statusTv = view.findViewById(R.id.status)
        bestTv = view.findViewById(R.id.bestMove)
        evalTv = view.findViewById(R.id.evalText)
        lineTv = view.findViewById(R.id.lineText)
        historyTv = view.findViewById(R.id.historyText)
        boardView = view.findViewById(R.id.boardView)
        val fenInput = view.findViewById<EditText>(R.id.fenInput)
        spSide = view.findViewById(R.id.spSide)
        spEngine = view.findViewById(R.id.spEngine)
        spAlgo = view.findViewById(R.id.spAlgo)
        spDepth = view.findViewById(R.id.spDepth)
        spTime = view.findViewById(R.id.spTime)
        val btnSetA8 = view.findViewById<Button>(R.id.btnSetA8)
        val btnSetH1 = view.findViewById<Button>(R.id.btnSetH1)
        val btnFlip = view.findViewById<Button>(R.id.btnFlip)
        val btnMin = view.findViewById<TextView>(R.id.btnMinimize)
        val btnMenu = view.findViewById<Button>(R.id.btnMenu)
        val advanced = view.findViewById<View>(R.id.advancedPanel)
        val btnApplyFen = view.findViewById<Button>(R.id.btnApplyFen)
        val btnUndo = view.findViewById<Button>(R.id.btnUndo)
        val btnReset = view.findViewById<Button>(R.id.btnReset)
        val btnReadBoard = view.findViewById<Button>(R.id.btnReadBoard)
        val btnSyncTurn = view.findViewById<Button>(R.id.btnSyncTurn)
        val btnIPlayed = view.findViewById<Button>(R.id.btnDetect)
        val btnAutoPlay = view.findViewById<Button>(R.id.btnAutoPlay)
        val btnGuide = view.findViewById<Button>(R.id.btnGuide)
        val btnStopMode = view.findViewById<Button>(R.id.btnStopMode)
        val title = view.findViewById<TextView>(R.id.title)
        val body = view.findViewById<View>(R.id.body)

        spSide?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("White (me)", "Black (me)"))
        spEngine?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Stockfish (strong)", "Built-in Engine"))
        val algoNames = listOf(
            "Iterative (PVS+TT+Q)", "PVS (TT)", "Alpha-Beta + TT", "Alpha-Beta", "NegaScout",
            "Negamax", "Minimax", "Quiescence AB", "Aspiration Windows", "MTD(f)",
            "Expectimax", "MCTS", "LC0-style (MCTS+eval)", "Greedy (1-ply)", "Random"
        )
        spAlgo?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, algoNames)
        spDepth?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("1","2","3","4","5","6","7","8"))
        spDepth?.setSelection(4) // 5
        spTime?.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("300ms","700ms","1.5s","3s","5s","8s"))
        spTime?.setSelection(2)

        fun updateUi() {
            historyTv?.text = "Me: ${whoAmI()} | Turn: ${turnName()}${if (isMyTurn()) " (YOU)" else " (opponent)"}\nHistory: ${if (history.isEmpty()) "-" else history.takeLast(14).joinToString(" ")}"
            boardView?.state = currentState
            boardView?.bestMove = lastBest
            boardView?.flipped = boardFlipped
            btnIPlayed.text = "I Played"
        }

        boardView?.onUserMove = { move ->
            val ns = ChessEngine.applyUci(currentState, move.uci())
            if (ns != null) {
                currentState = ns
                history.add(move.uci())
                redoStack.clear()
                lastBest = null
                boardView?.lastMove = move
                lastDetectedSig = boardSignature(currentState)
                statusTv?.text = "Manual: ${move.uci()} | Turn: ${turnName()}"
                updateUi()
            }
        }

        updateUi()

        btnMin.setOnClickListener { body.visibility = if (body.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        btnMenu.setOnClickListener {
            advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            btnMenu.text = if (advanced.visibility == View.VISIBLE) "Hide Settings" else "Settings / Calibrate / Board"
        }

        // drag
        var dx = 0f; var dy = 0f; var startX = 0; var startY = 0
        title.setOnTouchListener { _, ev ->
            val lp = panelLp ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { dx = ev.rawX; dy = ev.rawY; startX = lp.x; startY = lp.y; true }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (ev.rawX - dx).toInt()
                    lp.y = startY + (ev.rawY - dy).toInt()
                    try { wm.updateViewLayout(panelView, lp) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        btnSetA8.setOnClickListener {
            statusTv?.text = "Tap CENTER of a8 on Chess.com board..."
            showTouchCatcher { x, y -> a8 = Pair(x, y); statusTv?.text = "a8 set. Now tap Set H1 and touch h1."; toast("a8 captured") }
        }
        btnSetH1.setOnClickListener {
            statusTv?.text = "Tap CENTER of h1 on Chess.com board..."
            showTouchCatcher { x, y -> h1 = Pair(x, y); statusTv?.text = "Board calibrated. Choose Auto or Guide."; toast("h1 captured") }
        }
        btnFlip.setOnClickListener {
            boardFlipped = !boardFlipped
            boardView?.flipped = boardFlipped
            statusTv?.text = "Flipped: $boardFlipped"
            lastBest?.let { drawMove(it) }
            updateUi()
        }

        spSide?.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                mySideWhite = (position == 0)
                boardFlipped = !mySideWhite
                boardView?.flipped = boardFlipped
                updateUi()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnApplyFen.setOnClickListener {
            val fen = fenInput.text?.toString()?.trim().orEmpty()
            if (fen.isEmpty()) { toast("Enter FEN"); return@setOnClickListener }
            try {
                currentState = ChessEngine.fromFen(fen)
                history.clear(); redoStack.clear(); lastBest = null
                boardView?.lastMove = null
                lastDetectedSig = boardSignature(currentState)
                statusTv?.text = "FEN loaded. Turn: ${turnName()}"
                updateUi()
            } catch (e: Exception) { toast("Bad FEN") }
        }
        btnUndo.setOnClickListener {
            if (history.isEmpty()) { toast("Nothing to undo"); return@setOnClickListener }
            val last = history.removeAt(history.size - 1)
            redoStack.add(last)
            var s = ChessEngine.startPos()
            val fen = fenInput.text?.toString()?.trim().orEmpty()
            if (fen.isNotEmpty()) { try { s = ChessEngine.fromFen(fen) } catch (_: Exception) { s = ChessEngine.startPos() } }
            for (m in history) { val ns = ChessEngine.applyUci(s, m); if (ns != null) s = ns }
            currentState = s
            lastBest = null
            boardView?.lastMove = null
            lastDetectedSig = boardSignature(currentState)
            statusTv?.text = "Undid $last"
            updateUi()
        }
        btnReset.setOnClickListener {
            currentState = ChessEngine.startPos()
            history.clear(); redoStack.clear(); lastBest = null
            boardView?.lastMove = null; boardView?.bestMove = null
            markerView?.setPoints(null, null)
            lastDetectedSig = boardSignature(currentState)
            bestTv?.text = "Best: -"; evalTv?.text = "Eval: -"; lineTv?.text = "Line: -"
            statusTv?.text = "Reset."
            updateUi()
        }

        btnReadBoard.setOnClickListener { scope.launch { readBoardOnceBlocking(showToast = true) } }
        btnIPlayed.setOnClickListener {
            val m = lastBest
            if (m != null) {
                val ns = ChessEngine.applyUci(currentState, m.uci())
                if (ns != null) {
                    currentState = ns
                    history.add(m.uci())
                    redoStack.clear()
                    boardView?.lastMove = m
                    lastBest = null
                    boardView?.bestMove = null
                    lastDetectedSig = boardSignature(currentState)
                    statusTv?.text = "Marked played: ${m.uci()}"
                    updateUi()
                }
            } else {
                toast("No best move to mark")
            }
        }
        btnSyncTurn.setOnClickListener { currentState.whiteToMove = mySideWhite; statusTv?.text = "Turn set to ${turnName()}"; updateUi() }

        btnAutoPlay.setOnClickListener {
            // one AUTO path for everyone: the button starts the same pilot the service runs,
            // with the model reading the board. No manual A8/H1 calibration, and no second
            // capture loop in the overlay fighting the service's screenshots.
            if (AutoPilotService.running) {
                toast("The auto pilot is already running.")
                return@setOnClickListener
            }
            mode = Mode.STOPPED
            loopJob?.cancel(); calcJob?.cancel()
            try {
                val svc = Intent(this, AutoPilotService::class.java).setAction(AutoPilotService.ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
                statusTv?.text = "AUTO: the pilot is reading the board and playing your moves."
                toast("Auto pilot started")
            } catch (t: Throwable) {
                statusTv?.text = "Could not start the pilot: " + t.message
                toast("Could not start the pilot")
            }
            updateUi()
        }
        btnGuide.setOnClickListener {
            // same pilot as AUTO, with its hands off: it reads the board and says the move,
            // nothing to calibrate and no second reader
            if (AutoPilotService.running) {
                toast("The auto pilot is already running.")
                return@setOnClickListener
            }
            mode = Mode.STOPPED
            loopJob?.cancel(); calcJob?.cancel()
            try {
                val svc = Intent(this, AutoPilotService::class.java)
                    .setAction(AutoPilotService.ACTION_START)
                    .putExtra("guide", true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
                statusTv?.text = "GUIDE: the pilot is reading the board and will not tap."
                toast("Guide mode on")
            } catch (t: Throwable) {
                statusTv?.text = "Could not start the pilot: " + t.message
                toast("Could not start the pilot")
            }
            updateUi()
        }
        btnStopMode.setOnClickListener {
            mode = Mode.STOPPED
            loopJob?.cancel(); calcJob?.cancel()
            val wasPilot = stopPilot()
            hideBubble()
            statusTv?.text = if (wasPilot) "Stopped the pilot." else "Stopped."
            toast(if (wasPilot) "Pilot stopped" else "Stopped")
            updateUi()
        }

        // hiding the panel puts it away and leaves the pilot playing: a small bubble stays on
        // the board so he can bring the panel back or stop the run from there
        view.findViewById<Button>(R.id.btnHide).setOnClickListener { hidePanel() }

        // while the pilot is playing, three empty fields read as a broken app: show one line
        // that carries the last move instead, so the panel proves the pilot is alive
        val tickHandler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                try {
                    val pilot = AutoPilotService.running
                    val gone = if (pilot) View.GONE else View.VISIBLE
                    bestTv?.visibility = gone
                    evalTv?.visibility = gone
                    lineTv?.visibility = gone
                    if (pilot) {
                        val m = AutoPilotService.lastMove
                        statusTv?.text = "AUTO: pilot running - last move: " + (if (m.isEmpty()) "waiting for the first one" else m)
                    }
                } catch (_: Throwable) {}
                tickHandler.postDelayed(this, 1500)
            }
        }
        tickHandler.postDelayed(tick, 1500)
        tickRunnable = tick
        tickRef = tickHandler

        // default mode guide (simple). The loop is NOT started automatically:
        // AutoPilotService owns capture and play, and a second capture loop with its own
        // engine was fighting it and corrupting the pilot's screenshots.
        mode = Mode.GUIDE
        statusTv?.text = "Ready. Press Auto or Guide to start this overlay (the auto pilot must be off)."
        updateUi()
    }

    private fun currentAlgo(): ChessEngine.Algo = when (spAlgo?.selectedItemPosition ?: 0) {
        0 -> ChessEngine.Algo.ITERATIVE; 1 -> ChessEngine.Algo.PVS; 2 -> ChessEngine.Algo.ALPHABETA_TT
        3 -> ChessEngine.Algo.ALPHABETA; 4 -> ChessEngine.Algo.NEGASCOUT; 5 -> ChessEngine.Algo.NEGAMAX
        6 -> ChessEngine.Algo.MINIMAX; 7 -> ChessEngine.Algo.QUIESCENCE; 8 -> ChessEngine.Algo.ASPIRATION
        9 -> ChessEngine.Algo.MTD_F; 10 -> ChessEngine.Algo.EXPECTIMAX; 11 -> ChessEngine.Algo.MCTS
        12 -> ChessEngine.Algo.LC0_MCTS; 13 -> ChessEngine.Algo.GREEDY; else -> ChessEngine.Algo.RANDOM
    }
    private fun currentDepth(): Int = (spDepth?.selectedItem?.toString()?.toIntOrNull() ?: 5)
    private fun currentTimeMs(): Long = when (spTime?.selectedItemPosition ?: 2) {
        0 -> 300L; 1 -> 700L; 2 -> 1500L; 3 -> 3000L; 4 -> 5000L; else -> 8000L
    }

    private fun ensureAccessibilityForAuto(): Boolean {
        if (AutoTapService.isEnabled()) return true
        toast("Enable Accessibility: Vexor Chess Overlay")
        try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        return false
    }

    private fun startLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive) {
                val m = mode
                if (m == Mode.STOPPED) { delay(500); continue }
                try {
                    if (a8 == null || h1 == null) {
                        withContext(Dispatchers.Main) { statusTv?.text = "Next: press Settings -> Set A8 then Set H1 (calibrate board)." }
                        delay(1200)
                        continue
                    }

                    // Read board (best effort)
                    readBoardOnceBlocking(showToast = false)

                    // If we have a pending move, don't spam taps until board confirms or timeout
                    val pending = pendingMoveUci
                    if (pending != null) {
                        val age = System.currentTimeMillis() - lastActionTs
                        if (age < 4500) {
                            withContext(Dispatchers.Main) { statusTv?.text = "Verifying move $pending..." }
                            delay(700)
                            continue
                        } else {
                            // timeout: clear pending and resync cautiously
                            pendingMoveUci = null
                            sameFailCount++
                            withContext(Dispatchers.Main) { statusTv?.text = "Move not confirmed. Re-reading board..." }
                            delay(500)
                            continue
                        }
                    }

                    if (sameFailCount >= 3) {
                        withContext(Dispatchers.Main) { statusTv?.text = "Out of sync. Use Read Board / Undo / Reset in Settings." }
                        delay(1500)
                        continue
                    }

                    if (!isMyTurn()) {
                        withContext(Dispatchers.Main) { statusTv?.text = "Waiting for opponent... (Me: ${whoAmI()}, Turn: ${turnName()})" }
                        delay(850)
                        continue
                    }

                    // confidence gate for auto mode
                    if (m == Mode.AUTO && lastReadConfidence > 0f && lastReadConfidence < 0.45f) {
                        withContext(Dispatchers.Main) { statusTv?.text = "Board read unstable (${lastReadDebug}). Fix calibration/sync." }
                        delay(1200)
                        continue
                    }

                    val acted = computeAndAct(autoTap = (m == Mode.AUTO))
                    delay(if (acted) 900 else 800)
                } catch (_: Exception) {
                    delay(1000)
                }
            }
        }
    }

    private suspend fun computeAndAct(autoTap: Boolean): Boolean {
        if (calcJob?.isActive == true) return false
        val useStockfish = (spEngine?.selectedItemPosition ?: 0) == 0
        val depth = currentDepth()
        val timeMs = currentTimeMs()
        val algo = currentAlgo()
        withContext(Dispatchers.Main) { statusTv?.text = if (useStockfish) "Thinking (Stockfish)..." else "Thinking (${algo.name})..." }

        val result = withContext(Dispatchers.Default) {
            calcJob = Job() // marker
            val r = if (useStockfish) {
                try {
                    if (stockfish == null) stockfish = StockfishEngine(this@OverlayService)
                    val sf = stockfish!!
                    if (!sf.isReady()) sf.start()
                    if (sf.isReady()) {
                        val fen = ChessEngine.toFen(currentState)
                        val sfRes = sf.bestMove(fen, emptyList(), depth, timeMs)
                        val uci = sfRes?.bestMove
                        val move = if (uci != null) ChessEngine.legalMoves(currentState).find { it.uci() == uci } else null
                        if (move != null) {
                            val score = when {
                                sfRes?.mate != null -> if (sfRes.mate > 0) 100000 - sfRes.mate else -100000 - kotlin.math.abs(sfRes.mate)
                                sfRes?.scoreCp != null -> sfRes.scoreCp
                                else -> 0
                            }
                            ChessEngine.Result(move, score, emptyList(), 0L, depthReached = sfRes?.depth ?: depth, algo = ChessEngine.Algo.ITERATIVE, elapsedMs = 0L)
                        } else ChessEngine.bestMove(currentState, algo, max(2, depth), max(700L, timeMs))
                    } else ChessEngine.bestMove(currentState, algo, max(2, depth), max(700L, timeMs))
                } catch (_: Exception) { ChessEngine.bestMove(currentState, algo, max(2, depth), max(700L, timeMs)) }
            } else {
                ChessEngine.bestMove(currentState, algo, depth, timeMs)
            }
            r
        }
        calcJob = null

        val move = result.best ?: run {
            withContext(Dispatchers.Main) {
                val mate = ChessEngine.isMate(currentState)
                val stale = ChessEngine.isStalemate(currentState)
                statusTv?.text = when { mate -> "Checkmate." ; stale -> "Stalemate." ; else -> "No legal move." }
            }
            return false
        }

        withContext(Dispatchers.Main) {
            lastBest = move
            boardView?.bestMove = move
            bestTv?.text = "Best: ${move.uci()} (${sqName(move.from)}-${sqName(move.to)})"
            val evalPawns = result.score / 100.0
            val label = if (useStockfish) "Stockfish" else algo.name
            evalTv?.text = "Eval: ${"%.2f".format(evalPawns)} | d=${result.depthReached} | $label"
            lineTv?.text = "Line: ${result.line.take(6).joinToString(" ") { it.uci() }}"
            drawMove(move)
            boardView?.invalidate()
        }

        if (autoTap) {
            val okAcc = withContext(Dispatchers.Main) { ensureAccessibilityForAuto() }
            if (!okAcc) return false
            val tapped = tapMoveOnScreenSuspend(move)
            if (tapped) {
                withContext(Dispatchers.Main) {
                    // Mark pending; apply only after board read confirms (or timeout recovery)
                    pendingMoveUci = move.uci()
                    lastActionTs = System.currentTimeMillis()
                    statusTv?.text = "Tapped ${move.uci()}. Verifying..."
                }
                return true
            } else {
                withContext(Dispatchers.Main) { statusTv?.text = "Tap failed. Calibrate a8/h1 and retry." }
                return false
            }
        } else {
            withContext(Dispatchers.Main) { statusTv?.text = "Guide: play ${move.uci()} (shown by arrow)." }
            return true
        }
    }

    private fun applyMoveInternal(move: ChessEngine.Move) {
        val ns = ChessEngine.applyUci(currentState, move.uci()) ?: return
        currentState = ns
        history.add(move.uci())
        redoStack.clear()
        boardView?.lastMove = move
        lastBest = null
        boardView?.bestMove = null
        lastDetectedSig = boardSignature(currentState)
        bestTv?.text = "Played: ${move.uci()}"
        historyTv?.text = "Me: ${whoAmI()} | Turn: ${turnName()}${if (isMyTurn()) " (YOU)" else " (opponent)"}\nHistory: ${if (history.isEmpty()) "-" else history.takeLast(14).joinToString(" ")}"
        boardView?.state = currentState
    }

    private suspend fun tapMoveOnScreenSuspend(move: ChessEngine.Move): Boolean {
        val a = a8; val h = h1
        if (a == null || h == null) { withContext(Dispatchers.Main) { toast("Calibrate a8/h1 first") }; return false }
        if (!AutoTapService.isEnabled()) return false
        val from = squareCenter(move.from, a, h)
        val to = squareCenter(move.to, a, h)
        return suspendCancellableCoroutine { cont ->
            val svc = AutoTapService.instance
            if (svc == null) {
                if (cont.isActive) cont.resume(false)
            } else {
                svc.tapMove(from.first, from.second, to.first, to.second, 220L) { ok ->
                    if (cont.isActive) cont.resume(ok)
                }
            }
        }
    }

    private suspend fun readBoardOnceBlocking(showToast: Boolean) {
        val a = a8 ?: return
        val h = h1 ?: return
        val svc = AutoTapService.instance ?: return
        val res = withContext(Dispatchers.Default) { ScreenCapture.capture(svc, 2000) }
        val bmp = res.bitmap ?: run {
            if (showToast) withContext(Dispatchers.Main) { statusTv?.text = "Read failed: ${res.error}" }
            return
        }
        val read = withContext(Dispatchers.Default) { BoardRecognizer.readBoard(bmp, a, h, boardFlipped) }
        bmp.recycle()
        val st = read.state ?: run {
            if (showToast) withContext(Dispatchers.Main) { statusTv?.text = "Read failed: ${read.debug}" }
            return
        }
        withContext(Dispatchers.Main) { applyReadResult(read) }
    }

    private fun applyReadResult(read: BoardRecognizer.ReadResult) {
        val st = read.state ?: return
        lastReadConfidence = read.confidence
        lastReadDebug = read.debug
        val sig = boardSignature(st)
        if (sig == lastDetectedSig) return

        // 1) Exact one-move match from current state (best case)
        val inferred = inferMoveByDiff(currentState, st)
        if (inferred != null) {
            currentState = ChessEngine.apply(currentState, inferred)
            history.add(inferred.uci())
            redoStack.clear()
            boardView?.lastMove = inferred
            lastBest = null
            boardView?.bestMove = null
            lastDetectedSig = boardSignature(currentState)
            pendingMoveUci = null
            sameFailCount = 0
            statusTv?.text = "Detected: ${inferred.uci()} | Turn: ${turnName()}"
            boardView?.state = currentState
            historyTv?.text = "Me: ${whoAmI()} | Turn: ${turnName()}${if (isMyTurn()) " (YOU)" else " (opponent)"}\nHistory: ${if (history.isEmpty()) "-" else history.takeLast(14).joinToString(" ")}"
            return
        }

        // 2) If we recently tapped a move, accept read only if it matches that move result
        val pending = pendingMoveUci
        if (pending != null) {
            val applied = ChessEngine.applyUci(currentState, pending)
            if (applied != null && boardSignature(applied) == sig) {
                val played = ChessEngine.legalMoves(currentState).find { it.uci() == pending }
                currentState = applied
                history.add(pending)
                redoStack.clear()
                boardView?.lastMove = played
                lastBest = null
                boardView?.bestMove = null
                lastDetectedSig = boardSignature(currentState)
                pendingMoveUci = null
                sameFailCount = 0
                statusTv?.text = "Verified played: $pending | Turn: ${turnName()}"
                boardView?.state = currentState
                historyTv?.text = "Me: ${whoAmI()} | Turn: ${turnName()}${if (isMyTurn()) " (YOU)" else " (opponent)"}\nHistory: ${if (history.isEmpty()) "-" else history.takeLast(14).joinToString(" ")}"
                return
            }
        }

        // 3) Low-confidence snapshot: do NOT overwrite game state
        if (read.confidence < 0.62f) {
            statusTv?.text = "Read low confidence (${read.debug}). Not syncing."
            return
        }

        // 4) Accept snapshot only if it looks plausible and differs a lot (manual correction / new game)
        val wb = read.whiteBottom
        if (wb != null) {
            boardFlipped = !wb
            boardView?.flipped = boardFlipped
            // guess side only at start position-like snapshot
            if (looksLikeStart(st)) {
                mySideWhite = wb
                spSide?.setSelection(if (mySideWhite) 0 else 1)
            }
        }
        st.whiteToMove = currentState.whiteToMove
        // don't keep bad castles/ep from vision; reset safely
        st.enPassant = -1
        currentState = st
        lastBest = null
        boardView?.bestMove = null
        lastDetectedSig = sig
        statusTv?.text = "Board synced (${read.debug}). Check turn/side."
        boardView?.state = currentState
    }

    private fun inferMoveByDiff(old: ChessEngine.State, newS: ChessEngine.State): ChessEngine.Move? {
        val legal = ChessEngine.legalMoves(old)
        val matches = ArrayList<ChessEngine.Move>()
        for (m in legal) {
            val ns = ChessEngine.apply(old, m)
            if (boardSignature(ns) == boardSignature(newS)) matches.add(m)
        }
        return if (matches.size == 1) matches[0] else null
    }

    private fun looksLikeStart(s: ChessEngine.State): Boolean {
        val start = ChessEngine.startPos()
        var same = 0
        for (i in 0 until 64) if (s.board[i] == start.board[i]) same++
        return same >= 56
    }

    private fun drawMove(m: ChessEngine.Move) {
        val mv = markerView ?: return
        val a = a8; val h = h1
        if (a == null || h == null) { mv.setPoints(null, null); return }
        mv.setPoints(squareCenter(m.from, a, h), squareCenter(m.to, a, h))
    }

    private fun squareCenter(index: Int, a8c: Pair<Float, Float>, h1c: Pair<Float, Float>): Pair<Float, Float> {
        val row = index / 8
        val col = index % 8
        val effRow = if (boardFlipped) 7 - row else row
        val effCol = if (boardFlipped) 7 - col else col
        val xStep = (h1c.first - a8c.first) / 7f
        val yStep = (h1c.second - a8c.second) / 7f
        return Pair(a8c.first + effCol * xStep, a8c.second + effRow * yStep)
    }

    private fun showTouchCatcher(onTap: (Float, Float) -> Unit) {
        removeTouchCatcher()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val v = FrameLayout(this).apply { setBackgroundColor(0x3300FF00.toInt()) }
        val hint = TextView(this).apply {
            text = "Tap target square center"
            setTextColor(0xFFFFFFFF.toInt()); textSize = 16f; setPadding(40, 140, 40, 40)
        }
        v.addView(hint, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        v.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_UP) { val x = ev.rawX; val y = ev.rawY; removeTouchCatcher(); onTap(x, y); true } else true
        }
        touchCatchView = v
        wm.addView(v, lp)
    }

    private fun removeTouchCatcher() {
        touchCatchView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        touchCatchView = null
    }

    override fun onDestroy() {
        try { tickRunnable?.let { tickRef?.removeCallbacks(it) } } catch (_: Exception) {}
        hideBubble()
        super.onDestroy()
        calcJob?.cancel()
        loopJob?.cancel()
        try { stockfish?.stop() } catch (_: Exception) {}
        scope.cancel()
        removeTouchCatcher()
        try { panelView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { markerView?.let { wm.removeView(it) } } catch (_: Exception) {}
        panelView = null
        markerView = null
    }
}
