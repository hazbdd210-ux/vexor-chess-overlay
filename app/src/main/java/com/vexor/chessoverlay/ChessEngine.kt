package com.vexor.chessoverlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Self-contained chess engine (no external deps).
 * Board: 8x8 array, indices 0=a8 .. 63=h1.
 * Supports legal move generation, check detection, castling, en passant, promotion.
 *
 * Algorithms / modes:
 *  - RANDOM: random legal move
 *  - GREEDY: 1-ply material/tactical pick
 *  - MINIMAX: plain minimax
 *  - NEGAMAX: plain negamax
 *  - ALPHABETA: negamax alpha-beta
 *  - ALPHABETA_TT: alpha-beta + transposition table
 *  - PVS: principal variation search + TT
 *  - NEGASCOUT: PVS/NegaScout variant (same family, exposed separately)
 *  - ITERATIVE: iterative deepening over PVS
 *  - ASPIRATION: iterative deepening with aspiration windows
 *  - MTD_F: MTD(f) (zero-window searches)
 *  - QUIESCENCE: alpha-beta with quiescence extension
 *  - EXPECTIMAX: expectimax (models opponent as mixed random/best)
 *  - MCTS: lightweight Monte Carlo Tree Search
 */
object ChessEngine {

    enum class Algo {
        RANDOM,
        GREEDY,
        MINIMAX,
        NEGAMAX,
        ALPHABETA,
        ALPHABETA_TT,
        PVS,
        NEGASCOUT,
        ITERATIVE,
        ASPIRATION,
        MTD_F,
        QUIESCENCE,
        EXPECTIMAX,
        MCTS,
        LC0_MCTS
    }

    data class Move(
        val from: Int, // 0..63
        val to: Int,
        val promo: Char? = null,
        val capture: Char? = null,
        val isCastle: Boolean = false,
        val isEnPassant: Boolean = false,
        val isDoublePawn: Boolean = false
    ) {
        fun uci(): String {
            val p = promo?.lowercaseChar()?.toString() ?: ""
            return sq(from) + sq(to) + p
        }
        fun sanLike(): String {
            val cap = if (capture != null || isEnPassant) "x" else "-"
            val pr = promo?.let { "=${it.uppercaseChar()}" } ?: ""
            return "${sq(from)}$cap${sq(to)}$pr"
        }
    }

    data class Result(
        val best: Move?,
        val score: Int,
        val line: List<Move>,
        val nodes: Long,
        val depthReached: Int = 0,
        val algo: Algo = Algo.PVS,
        val elapsedMs: Long = 0
    )

    data class State(
        val board: CharArray = CharArray(64) { '.' },
        var whiteToMove: Boolean = true,
        var castleWK: Boolean = true,
        var castleWQ: Boolean = true,
        var castleBK: Boolean = true,
        var castleBQ: Boolean = true,
        var enPassant: Int = -1, // target square index
        var halfmove: Int = 0,
        var fullmove: Int = 1
    ) {
        fun copy(): State = State(
            board.copyOf(), whiteToMove, castleWK, castleWQ, castleBK, castleBQ, enPassant, halfmove, fullmove
        )
    }

    private data class TTEntry(val depth: Int, val score: Int, val flag: Int, val best: Move?)
    private const val EXACT = 0
    private const val LOWER = 1
    private const val UPPER = 2

    private val PIECE_VAL = mapOf(
        'P' to 100, 'N' to 320, 'B' to 330, 'R' to 500, 'Q' to 900, 'K' to 20000,
        'p' to -100, 'n' to -320, 'b' to -330, 'r' to -500, 'q' to -900, 'k' to -20000
    )

    private val PST_P = intArrayOf(
        0,0,0,0,0,0,0,0,
        50,50,50,50,50,50,50,50,
        10,10,20,30,30,20,10,10,
        5,5,10,25,25,10,5,5,
        0,0,0,20,20,0,0,0,
        5,-5,-10,0,0,-10,-5,5,
        5,10,10,-20,-20,10,10,5,
        0,0,0,0,0,0,0,0
    )
    private val PST_N = intArrayOf(
        -50,-40,-30,-30,-30,-30,-40,-50,
        -40,-20,0,0,0,0,-20,-40,
        -30,0,10,15,15,10,0,-30,
        -30,5,15,20,20,15,5,-30,
        -30,0,15,20,20,15,0,-30,
        -30,5,10,15,15,10,5,-30,
        -40,-20,0,5,5,0,-20,-40,
        -50,-40,-30,-30,-30,-30,-40,-50
    )
    private val PST_B = intArrayOf(
        -20,-10,-10,-10,-10,-10,-10,-20,
        -10,0,0,0,0,0,0,-10,
        -10,0,5,10,10,5,0,-10,
        -10,5,5,10,10,5,5,-10,
        -10,0,10,10,10,10,0,-10,
        -10,10,10,10,10,10,10,-10,
        -10,5,0,0,0,0,5,-10,
        -20,-10,-10,-10,-10,-10,-10,-20
    )
    private val PST_R = intArrayOf(
        0,0,0,0,0,0,0,0,
        5,10,10,10,10,10,10,5,
        -5,0,0,0,0,0,0,-5,
        -5,0,0,0,0,0,0,-5,
        -5,0,0,0,0,0,0,-5,
        -5,0,0,0,0,0,0,-5,
        -5,0,0,0,0,0,0,-5,
        0,0,0,5,5,0,0,0
    )
    private val PST_Q = intArrayOf(
        -20,-10,-10,-5,-5,-10,-10,-20,
        -10,0,0,0,0,0,0,-10,
        -10,0,5,5,5,5,0,-10,
        -5,0,5,5,5,5,0,-5,
        0,0,5,5,5,5,0,-5,
        -10,5,5,5,5,5,0,-10,
        -10,0,5,0,0,0,0,-10,
        -20,-10,-10,-5,-5,-10,-10,-20
    )
    private val PST_K_MID = intArrayOf(
        -30,-40,-40,-50,-50,-40,-40,-30,
        -30,-40,-40,-50,-50,-40,-40,-30,
        -30,-40,-40,-50,-50,-40,-40,-30,
        -30,-40,-40,-50,-50,-40,-40,-30,
        -20,-30,-30,-40,-40,-30,-30,-20,
        -10,-20,-20,-20,-20,-20,-20,-10,
        20,20,0,0,0,0,20,20,
        20,30,10,0,0,10,30,20
    )

    private val KNIGHT_D = intArrayOf(-17,-15,-10,-6,6,10,15,17)
    private val KING_D = intArrayOf(-9,-8,-7,-1,1,7,8,9)
    private val BISHOP_D = intArrayOf(-9,-7,7,9)
    private val ROOK_D = intArrayOf(-8,-1,1,8)

    private val tt = HashMap<String, TTEntry>(4096)

    fun startPos(): State = fromFen("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")

    fun fromFen(fen: String): State {
        val s = State()
        for (i in 0 until 64) s.board[i] = '.'
        val parts = fen.trim().split(Regex("\\s+"))
        val rows = parts[0].split("/")
        for (r in 0 until 8) {
            var f = 0
            for (ch in rows.getOrElse(r) { "8" }) {
                if (ch.isDigit()) {
                    val n = ch - '0'
                    for (k in 0 until n) { if (f < 8) s.board[r * 8 + f++] = '.' }
                } else {
                    if (f < 8) s.board[r * 8 + f++] = ch
                }
            }
        }
        s.whiteToMove = parts.getOrNull(1)?.lowercase() != "b"
        val cast = parts.getOrNull(2) ?: "-"
        s.castleWK = 'K' in cast
        s.castleWQ = 'Q' in cast
        s.castleBK = 'k' in cast
        s.castleBQ = 'q' in cast
        val ep = parts.getOrNull(3) ?: "-"
        s.enPassant = if (ep == "-") -1 else sqIndex(ep)
        s.halfmove = parts.getOrNull(4)?.toIntOrNull() ?: 0
        s.fullmove = parts.getOrNull(5)?.toIntOrNull() ?: 1
        return s
    }

    fun toFen(s: State): String {
        val sb = StringBuilder()
        for (r in 0 until 8) {
            var empty = 0
            for (f in 0 until 8) {
                val c = s.board[r * 8 + f]
                if (c == '.') empty++ else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(c)
                }
            }
            if (empty > 0) sb.append(empty)
            if (r < 7) sb.append('/')
        }
        sb.append(if (s.whiteToMove) " w " else " b ")
        var cast = ""
        if (s.castleWK) cast += "K"
        if (s.castleWQ) cast += "Q"
        if (s.castleBK) cast += "k"
        if (s.castleBQ) cast += "q"
        sb.append(if (cast.isEmpty()) "-" else cast)
        sb.append(" ")
        sb.append(if (s.enPassant == -1) "-" else sq(s.enPassant))
        sb.append(" ${s.halfmove} ${s.fullmove}")
        return sb.toString()
    }

    fun sq(i: Int): String {
        val f = i % 8
        val r = i / 8
        return "${('a' + f)}${8 - r}"
    }

    fun sqIndex(s: String): Int {
        if (s.length < 2) return -1
        val f = s[0].lowercaseChar() - 'a'
        val rRank = s[1] - '0'
        if (f !in 0..7 || rRank !in 1..8) return -1
        val r = 8 - rRank
        return r * 8 + f
    }

    private fun isWhite(p: Char) = p in 'A'..'Z'
    private fun isBlack(p: Char) = p in 'a'..'z'
    private fun sidePiece(s: State, i: Int): Boolean {
        val p = s.board[i]
        return if (s.whiteToMove) isWhite(p) else isBlack(p)
    }
    private fun enemyPiece(s: State, i: Int): Boolean {
        val p = s.board[i]
        return if (s.whiteToMove) isBlack(p) else isWhite(p)
    }

    private fun onBoard(r: Int, f: Int) = r in 0..7 && f in 0..7
    private fun idx(r: Int, f: Int) = r * 8 + f
    private fun row(i: Int) = i / 8
    private fun col(i: Int) = i % 8

    fun legalMoves(s: State): List<Move> {
        val pseudo = pseudoMoves(s)
        val out = ArrayList<Move>(pseudo.size)
        for (m in pseudo) {
            val ns = apply(s, m)
            val movedWhite = !ns.whiteToMove
            if (!inCheck(ns, movedWhite)) out.add(m)
        }
        return out
    }

    fun legalMovesUci(s: State): List<String> = legalMoves(s).map { it.uci() }

    fun inCheck(s: State): Boolean = inCheck(s, s.whiteToMove)

    fun isMate(s: State): Boolean = inCheck(s) && legalMoves(s).isEmpty()
    fun isStalemate(s: State): Boolean = !inCheck(s) && legalMoves(s).isEmpty()

    /** No sequence of legal moves can produce mate: K v K, K+minor v K, K+B v K+B. */
    fun insufficientMaterial(s: State): Boolean {
        var minors = 0
        var bishopsWhite = 0
        var bishopsBlack = 0
        for (c in s.board) {
            when (c) {
                'p', 'P', 'r', 'R', 'q', 'Q' -> return false
                'n', 'N' -> minors++
                'b' -> { minors++; bishopsWhite++ }
                'B' -> { minors++; bishopsBlack++ }
            }
        }
        if (minors <= 1) return true
        if (minors != 2 || bishopsWhite != 1 || bishopsBlack != 1) return false
        // K+B v K+B is only dead when the bishops are on the SAME colour squares
        var w = -1
        var bl = -1
        for (i in 0 until 64) {
            val c = s.board[i]
            if (c == 'B') w = (i / 8 + i % 8) % 2
            if (c == 'b') bl = (i / 8 + i % 8) % 2
        }
        return w >= 0 && w == bl
    }

    /** Draw by the fifty-move rule (100 half-moves without a pawn move or capture). */
    fun fiftyMove(s: State): Boolean = s.halfmove >= 100

    private fun pseudoMoves(s: State): List<Move> {
        val moves = ArrayList<Move>(64)
        for (i in 0 until 64) {
            val p = s.board[i]
            if (p == '.') continue
            if (s.whiteToMove && !isWhite(p)) continue
            if (!s.whiteToMove && !isBlack(p)) continue
            when (p.lowercaseChar()) {
                'p' -> genPawn(s, i, moves)
                'n' -> genKnight(s, i, moves)
                'b' -> genSlide(s, i, moves, BISHOP_D)
                'r' -> genSlide(s, i, moves, ROOK_D)
                'q' -> genSlide(s, i, moves, BISHOP_D + ROOK_D)
                'k' -> genKing(s, i, moves)
            }
        }
        return moves
    }

    private fun genPawn(s: State, i: Int, moves: MutableList<Move>) {
        val white = isWhite(s.board[i])
        val dir = if (white) -1 else 1
        val startRow = if (white) 6 else 1
        val promoRow = if (white) 0 else 7
        val r = row(i); val f = col(i)
        val r1 = r + dir
        if (onBoard(r1, f)) {
            val to = idx(r1, f)
            if (s.board[to] == '.') {
                addPawnMove(s, i, to, promoRow, moves)
                val r2 = r + 2 * dir
                if (r == startRow && onBoard(r2, f)) {
                    val to2 = idx(r2, f)
                    if (s.board[to2] == '.') moves.add(Move(i, to2, isDoublePawn = true))
                }
            }
        }
        for (df in intArrayOf(-1, 1)) {
            val cf = f + df
            val cr = r + dir
            if (!onBoard(cr, cf)) continue
            val to = idx(cr, cf)
            if (enemyPiece(s, to)) {
                addPawnMove(s, i, to, promoRow, moves, capture = s.board[to])
            } else if (to == s.enPassant && s.enPassant != -1) {
                val capSq = idx(r, cf)
                moves.add(Move(i, to, capture = s.board[capSq], isEnPassant = true))
            }
        }
    }

    private fun addPawnMove(s: State, from: Int, to: Int, promoRow: Int, moves: MutableList<Move>, capture: Char? = null) {
        if (row(to) == promoRow) {
            for (p in charArrayOf('Q', 'R', 'B', 'N')) {
                val promo = if (isWhite(s.board[from])) p else p.lowercaseChar()
                moves.add(Move(from, to, promo = promo, capture = capture))
            }
        } else {
            moves.add(Move(from, to, capture = capture))
        }
    }

    private fun genKnight(s: State, i: Int, moves: MutableList<Move>) {
        val r = row(i); val f = col(i)
        for (d in KNIGHT_D) {
            val to = i + d
            if (to !in 0..63) continue
            val tr = row(to); val tf = col(to)
            if (abs(tr - r) + abs(tf - f) != 3) continue
            if (abs(tr - r) > 2 || abs(tf - f) > 2) continue
            if (sidePiece(s, to)) continue
            moves.add(Move(i, to, capture = if (s.board[to] == '.') null else s.board[to]))
        }
    }

    private fun genSlide(s: State, i: Int, moves: MutableList<Move>, dirs: IntArray) {
        val r = row(i); val f = col(i)
        for (d in dirs) {
            var tr = r + dr(d)
            var tf = f + df(d)
            while (onBoard(tr, tf)) {
                val to = idx(tr, tf)
                if (sidePiece(s, to)) break
                moves.add(Move(i, to, capture = if (s.board[to] == '.') null else s.board[to]))
                if (enemyPiece(s, to)) break
                tr += dr(d); tf += df(d)
            }
        }
    }

    private fun dr(d: Int) = when (d) { -9,-8,-7 -> -1; -1,1 -> 0; 7,8,9 -> 1; else -> 0 }
    private fun df(d: Int) = when (d) { -9,-1,7 -> -1; -8,8 -> 0; -7,1,9 -> 1; else -> 0 }

    private fun genKing(s: State, i: Int, moves: MutableList<Move>) {
        val r = row(i); val f = col(i)
        for (d in KING_D) {
            val tr = r + dr(d); val tf = f + df(d)
            if (!onBoard(tr, tf)) continue
            val to = idx(tr, tf)
            if (sidePiece(s, to)) continue
            moves.add(Move(i, to, capture = if (s.board[to] == '.') null else s.board[to]))
        }
        val white = isWhite(s.board[i])
        if (white && i == 60) {
            if (s.castleWK && s.board[63] == 'R' && s.board[61] == '.' && s.board[62] == '.' && !squareAttacked(s, 60, false) && !squareAttacked(s, 61, false) && !squareAttacked(s, 62, false)) {
                moves.add(Move(60, 62, isCastle = true))
            }
            if (s.castleWQ && s.board[56] == 'R' && s.board[59] == '.' && s.board[58] == '.' && s.board[57] == '.' && !squareAttacked(s, 60, false) && !squareAttacked(s, 59, false) && !squareAttacked(s, 58, false)) {
                moves.add(Move(60, 58, isCastle = true))
            }
        } else if (!white && i == 4) {
            if (s.castleBK && s.board[7] == 'r' && s.board[5] == '.' && s.board[6] == '.' && !squareAttacked(s, 4, true) && !squareAttacked(s, 5, true) && !squareAttacked(s, 6, true)) {
                moves.add(Move(4, 6, isCastle = true))
            }
            if (s.castleBQ && s.board[0] == 'r' && s.board[3] == '.' && s.board[2] == '.' && s.board[1] == '.' && !squareAttacked(s, 4, true) && !squareAttacked(s, 3, true) && !squareAttacked(s, 2, true)) {
                moves.add(Move(4, 2, isCastle = true))
            }
        }
    }

    fun apply(s: State, m: Move): State {
        val ns = s.copy()
        val p = ns.board[m.from]
        if (m.from == 60 || m.to == 60) { ns.castleWK = false; ns.castleWQ = false }
        if (m.from == 4 || m.to == 4) { ns.castleBK = false; ns.castleBQ = false }
        if (m.from == 63 || m.to == 63) ns.castleWK = false
        if (m.from == 56 || m.to == 56) ns.castleWQ = false
        if (m.from == 7 || m.to == 7) ns.castleBK = false
        if (m.from == 0 || m.to == 0) ns.castleBQ = false

        if (m.isEnPassant) {
            val capSq = if (isWhite(p)) m.to + 8 else m.to - 8
            ns.board[capSq] = '.'
        }

        ns.board[m.to] = m.promo ?: p
        ns.board[m.from] = '.'

        if (m.isCastle) {
            when (m.to) {
                62 -> { ns.board[61] = 'R'; ns.board[63] = '.' }
                58 -> { ns.board[59] = 'R'; ns.board[56] = '.' }
                6  -> { ns.board[5] = 'r'; ns.board[7] = '.' }
                2  -> { ns.board[3] = 'r'; ns.board[0] = '.' }
            }
        }

        ns.enPassant = if (m.isDoublePawn) {
            if (isWhite(p)) m.from - 8 else m.from + 8
        } else -1

        if (p.lowercaseChar() == 'p' || m.capture != null || m.isEnPassant) ns.halfmove = 0 else ns.halfmove++
        if (!s.whiteToMove) ns.fullmove++
        ns.whiteToMove = !s.whiteToMove
        return ns
    }

    private fun inCheck(s: State, whiteKing: Boolean): Boolean {
        val king = if (whiteKing) 'K' else 'k'
        var kingSq = -1
        for (i in 0 until 64) if (s.board[i] == king) { kingSq = i; break }
        if (kingSq == -1) return true
        return squareAttacked(s, kingSq, byWhite = !whiteKing)
    }

    private fun squareAttacked(s: State, sqi: Int, byWhite: Boolean): Boolean {
        val r = row(sqi); val f = col(sqi)
        val pawnDir = if (byWhite) 1 else -1
        for (dfp in intArrayOf(-1, 1)) {
            val pr = r + pawnDir; val pf = f + dfp
            if (onBoard(pr, pf)) {
                val p = s.board[idx(pr, pf)]
                if (byWhite && p == 'P') return true
                if (!byWhite && p == 'p') return true
            }
        }
        for (d in KNIGHT_D) {
            val to = sqi + d
            if (to !in 0..63) continue
            val tr = row(to); val tf = col(to)
            if (abs(tr - r) + abs(tf - f) != 3) continue
            if (abs(tr - r) > 2 || abs(tf - f) > 2) continue
            val p = s.board[to]
            if (byWhite && p == 'N') return true
            if (!byWhite && p == 'n') return true
        }
        for (d in BISHOP_D) {
            var tr = r + dr(d); var tf = f + df(d)
            while (onBoard(tr, tf)) {
                val p = s.board[idx(tr, tf)]
                if (p != '.') {
                    if (byWhite && (p == 'B' || p == 'Q')) return true
                    if (!byWhite && (p == 'b' || p == 'q')) return true
                    break
                }
                tr += dr(d); tf += df(d)
            }
        }
        for (d in ROOK_D) {
            var tr = r + dr(d); var tf = f + df(d)
            while (onBoard(tr, tf)) {
                val p = s.board[idx(tr, tf)]
                if (p != '.') {
                    if (byWhite && (p == 'R' || p == 'Q')) return true
                    if (!byWhite && (p == 'r' || p == 'q')) return true
                    break
                }
                tr += dr(d); tf += df(d)
            }
        }
        for (d in KING_D) {
            val tr = r + dr(d); val tf = f + df(d)
            if (!onBoard(tr, tf)) continue
            val p = s.board[idx(tr, tf)]
            if (byWhite && p == 'K') return true
            if (!byWhite && p == 'k') return true
        }
        return false
    }

    fun evaluate(s: State): Int {
        var score = 0
        var whiteBishops = 0
        var blackBishops = 0
        val whitePawns = IntArray(8)
        val blackPawns = IntArray(8)
        for (i in 0 until 64) {
            val p = s.board[i]
            if (p == '.') continue
            score += PIECE_VAL[p] ?: 0
            score += pst(p, i)
            when (p) {
                'B' -> whiteBishops++
                'b' -> blackBishops++
                'P' -> whitePawns[col(i)]++
                'p' -> blackPawns[col(i)]++
            }
        }
        if (whiteBishops >= 2) score += 25
        if (blackBishops >= 2) score -= 25
        score += pawnStructureScore(whitePawns, true)
        score -= pawnStructureScore(blackPawns, false)
        score += kingSafetyScore(s, true) - kingSafetyScore(s, false)
        score += mobilityBonus(s) / 10
        if (s.whiteToMove) score += 10 else score -= 10
        return score
    }

    private fun pawnStructureScore(files: IntArray, white: Boolean): Int {
        var s = 0
        for (f in 0 until 8) {
            val c = files[f]
            if (c > 1) s -= (c - 1) * 15 // doubled
            if (c > 0) {
                val hasNeighbor = (f > 0 && files[f - 1] > 0) || (f < 7 && files[f + 1] > 0)
                if (!hasNeighbor) s -= 12 // isolated
            }
        }
        // passed pawns rough bonus
        // (actual pass detection is costly here; use central-file presence as small proxy)
        for (f in 2..5) if (files[f] > 0) s += 4
        return s
    }

    private fun kingSafetyScore(s: State, white: Boolean): Int {
        val king = if (white) 'K' else 'k'
        var k = -1
        for (i in 0 until 64) if (s.board[i] == king) { k = i; break }
        if (k == -1) return -100
        val r = row(k); val f = col(k)
        var score = 0
        // pawn shield
        val dir = if (white) -1 else 1
        for (df in -1..1) {
            val rr = r + dir
            val ff = f + df
            if (onBoard(rr, ff)) {
                val p = s.board[idx(rr, ff)]
                if (p == (if (white) 'P' else 'p')) score += 10
            }
        }
        // open file near king penalty
        var pawnNear = 0
        for (df in -1..1) {
            val ff = f + df
            if (ff !in 0..7) continue
            for (rr in 0..7) {
                val p = s.board[idx(rr, ff)]
                if (p == (if (white) 'P' else 'p')) pawnNear++
            }
        }
        if (pawnNear == 0) score -= 18
        return score
    }

    private fun mobilityBonus(s: State): Int {
        // cheap mobility approximation: count pseudo moves for both sides (small weight)
        val my = pseudoMoves(s).size
        val other = s.copy().also { it.whiteToMove = !it.whiteToMove }
        val their = pseudoMoves(other).size
        return (my - their)
    }

    private fun pst(p: Char, i: Int): Int {
        val white = isWhite(p)
        val idx = if (white) i else mirror(i)
        val v = when (p.lowercaseChar()) {
            'p' -> PST_P[idx]
            'n' -> PST_N[idx]
            'b' -> PST_B[idx]
            'r' -> PST_R[idx]
            'q' -> PST_Q[idx]
            'k' -> PST_K_MID[idx]
            else -> 0
        }
        return if (white) v else -v
    }
    private fun mirror(i: Int): Int {
        val r = row(i); val f = col(i)
        return (7 - r) * 8 + f
    }

    // ---------------- search ----------------
    private var nodes: Long = 0
    private var stopAt: Long = Long.MAX_VALUE

    fun bestMove(s: State, algo: Algo, depth: Int, timeMs: Long = 4000): Result {
        nodes = 0
        stopAt = System.currentTimeMillis() + timeMs
        tt.clear()
        val t0 = System.currentTimeMillis()
        val d = depth.coerceIn(1, 7)
        val res = when (algo) {
            Algo.RANDOM -> randomMove(s)
            Algo.GREEDY -> greedyRoot(s)
            Algo.MINIMAX -> minimaxRoot(s, d)
            Algo.NEGAMAX -> negamaxRoot(s, d)
            Algo.ALPHABETA -> alphabetaRoot(s, d, useTT = false, quiescence = false)
            Algo.ALPHABETA_TT -> alphabetaRoot(s, d, useTT = true, quiescence = false)
            Algo.PVS -> pvsRoot(s, d, quiescence = false)
            Algo.NEGASCOUT -> pvsRoot(s, d, quiescence = false) // same family
            Algo.ITERATIVE -> iterative(s, d, aspiration = false, quiescence = true)
            Algo.ASPIRATION -> iterative(s, d, aspiration = true, quiescence = true)
            Algo.MTD_F -> mtdfRoot(s, d)
            Algo.QUIESCENCE -> alphabetaRoot(s, d, useTT = true, quiescence = true)
            Algo.EXPECTIMAX -> expectimaxRoot(s, d)
            Algo.MCTS -> mctsRoot(s, d, timeMs)
            Algo.LC0_MCTS -> lc0StyleRoot(s, d, timeMs)
        }
        val elapsed = System.currentTimeMillis() - t0
        return res.copy(nodes = nodes, algo = algo, elapsedMs = elapsed)
    }

    private fun orderedMoves(s: State, ttBest: Move? = null): MutableList<Move> {
        val ms = legalMoves(s).toMutableList()
        ms.sortByDescending { m ->
            var sc = 0
            if (ttBest != null && sameMove(m, ttBest)) sc += 1_000_000
            if (m.capture != null) {
                val victim = abs(PIECE_VAL[m.capture] ?: 0)
                val attacker = abs(PIECE_VAL[s.board[m.from]] ?: 0)
                sc += 10 * victim - attacker / 10
            }
            if (m.promo != null) sc += 9000
            if (m.isCastle) sc += 60
            if (isCenter(m.to)) sc += 15
            sc
        }
        return ms
    }

    private fun sameMove(a: Move, b: Move): Boolean =
        a.from == b.from && a.to == b.to && a.promo == b.promo

    private fun isCenter(i: Int): Boolean {
        val r = row(i); val f = col(i)
        return r in 2..5 && f in 2..5
    }

    private fun randomMove(s: State): Result {
        val moves = legalMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), 0)
        val m = moves[Random.nextInt(moves.size)]
        return Result(m, evaluateForSide(s), listOf(m), 1, depthReached = 1)
    }

    private fun greedyRoot(s: State): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), 0)
        var best = moves.first()
        var bestScore = Int.MIN_VALUE
        for (m in moves) {
            nodes++
            val ns = apply(s, m)
            val sc = -evaluateForSide(ns)
            val bonus = if (m.capture != null) 50 else 0
            val total = sc + bonus
            if (total > bestScore) { bestScore = total; best = m }
        }
        return Result(best, bestScore, listOf(best), nodes, depthReached = 1)
    }

    private fun minimaxRoot(s: State, depth: Int): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        var best: Move? = null
        var bestScore = if (s.whiteToMove) Int.MIN_VALUE + 1 else Int.MAX_VALUE - 1
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = minimax(ns, depth - 1)
            if (s.whiteToMove) {
                if (sc > bestScore) { bestScore = sc; best = m; bestLine = listOf(m) + line }
            } else {
                if (sc < bestScore) { bestScore = sc; best = m; bestLine = listOf(m) + line }
            }
        }
        return Result(best ?: moves.first(), bestScore, bestLine, nodes, depthReached = depth)
    }

    private fun minimax(s: State, depth: Int): Pair<Int, List<Move>> {
        nodes++
        if (depth == 0 || System.currentTimeMillis() > stopAt) return Pair(evaluate(s), emptyList())
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return Pair(terminalScore(s, depth), emptyList())
        var bestScore = if (s.whiteToMove) Int.MIN_VALUE + 1 else Int.MAX_VALUE - 1
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = minimax(ns, depth - 1)
            if (s.whiteToMove) {
                if (sc > bestScore) { bestScore = sc; bestLine = listOf(m) + line }
            } else {
                if (sc < bestScore) { bestScore = sc; bestLine = listOf(m) + line }
            }
        }
        return Pair(bestScore, bestLine)
    }

    private fun negamaxRoot(s: State, depth: Int): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        var best: Move? = null
        var bestScore = Int.MIN_VALUE + 1
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = negamax(ns, depth - 1)
            val score = -sc
            if (score > bestScore) { bestScore = score; best = m; bestLine = listOf(m) + line }
        }
        return Result(best ?: moves.first(), bestScore, bestLine, nodes, depthReached = depth)
    }

    private fun negamax(s: State, depth: Int): Pair<Int, List<Move>> {
        nodes++
        if (depth == 0 || System.currentTimeMillis() > stopAt) return Pair(evaluateForSide(s), emptyList())
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return Pair(terminalScoreSide(s, depth), emptyList())
        var best = Int.MIN_VALUE + 1
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = negamax(ns, depth - 1)
            val score = -sc
            if (score > best) { best = score; bestLine = listOf(m) + line }
        }
        return Pair(best, bestLine)
    }

    private fun alphabetaRoot(s: State, depth: Int, useTT: Boolean, quiescence: Boolean): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        var best: Move? = null
        var bestScore = Int.MIN_VALUE + 1
        var bestLine: List<Move> = emptyList()
        var alpha = -MATE
        val beta = MATE
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = alphabeta(ns, depth - 1, -beta, -alpha, useTT, quiescence)
            val score = -sc
            if (score > bestScore) { bestScore = score; best = m; bestLine = listOf(m) + line }
            if (score > alpha) alpha = score
        }
        return Result(best ?: moves.first(), bestScore, bestLine, nodes, depthReached = depth)
    }

    private val MATE = 100000

    private fun alphabeta(
        s: State,
        depth: Int,
        alpha0: Int,
        beta: Int,
        useTT: Boolean,
        quiescence: Boolean
    ): Pair<Int, List<Move>> {
        nodes++
        if (System.currentTimeMillis() > stopAt) return Pair(evaluateForSide(s), emptyList())
        val key = if (useTT) toFen(s) else null
        val alphaOrig = alpha0
        var alpha = alpha0
        if (useTT && key != null) {
            val hit = tt[key]
            if (hit != null && hit.depth >= depth) {
                when (hit.flag) {
                    EXACT -> return Pair(hit.score, hit.best?.let { listOf(it) } ?: emptyList())
                    LOWER -> alpha = max(alpha, hit.score)
                    UPPER -> if (hit.score <= alpha) return Pair(hit.score, emptyList())
                }
                if (alpha >= beta) return Pair(hit.score, hit.best?.let { listOf(it) } ?: emptyList())
            }
        }

        if (depth == 0) {
            return if (quiescence) quiesce(s, alpha, beta) else Pair(evaluateForSide(s), emptyList())
        }
        val moves = orderedMoves(s, if (useTT && key != null) tt[key]?.best else null)
        if (moves.isEmpty()) return Pair(terminalScoreSide(s, depth), emptyList())

        var bestScore = Int.MIN_VALUE + 1
        var bestMove: Move? = null
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = alphabeta(ns, depth - 1, -beta, -alpha, useTT, quiescence)
            val score = -sc
            if (score > bestScore) {
                bestScore = score
                bestMove = m
                bestLine = listOf(m) + line
            }
            if (score > alpha) alpha = score
            if (alpha >= beta) break
        }

        if (useTT && key != null) {
            val flag = when {
                bestScore <= alphaOrig -> UPPER
                bestScore >= beta -> LOWER
                else -> EXACT
            }
            val prev = tt[key]
            if (prev == null || depth >= prev.depth) tt[key] = TTEntry(depth, bestScore, flag, bestMove)
        }
        return Pair(bestScore, bestLine)
    }

    private fun quiesce(s: State, alpha0: Int, beta: Int): Pair<Int, List<Move>> {
        nodes++
        val stand = evaluateForSide(s)
        var alpha = alpha0
        if (stand >= beta) return Pair(beta, emptyList())
        if (stand > alpha) alpha = stand
        val caps = orderedMoves(s).filter { it.capture != null || it.promo != null }
        var bestLine: List<Move> = emptyList()
        for (m in caps) {
            val ns = apply(s, m)
            val (sc, line) = quiesce(ns, -beta, -alpha)
            val score = -sc
            if (score >= beta) return Pair(beta, listOf(m) + line)
            if (score > alpha) {
                alpha = score
                bestLine = listOf(m) + line
            }
        }
        return Pair(alpha, bestLine)
    }

    private fun pvsRoot(s: State, depth: Int, quiescence: Boolean): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        var best: Move? = moves.first()
        var bestScore = Int.MIN_VALUE + 1
        var bestLine: List<Move> = emptyList()
        var alpha = -MATE
        val beta = MATE
        var first = true
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = if (first) {
                pvs(ns, depth - 1, -beta, -alpha, quiescence)
            } else {
                var r = pvs(ns, depth - 1, -alpha - 1, -alpha, quiescence)
                var score = -r.first
                if (score > alpha && score < beta) {
                    r = pvs(ns, depth - 1, -beta, -alpha, quiescence)
                }
                r
            }
            first = false
            val score = -sc
            if (score > bestScore) { bestScore = score; best = m; bestLine = listOf(m) + line }
            if (score > alpha) alpha = score
        }
        return Result(best, bestScore, bestLine, nodes, depthReached = depth)
    }

    private fun pvs(s: State, depth: Int, alpha0: Int, beta: Int, quiescence: Boolean): Pair<Int, List<Move>> {
        nodes++
        if (System.currentTimeMillis() > stopAt) return Pair(evaluateForSide(s), emptyList())
        val key = toFen(s)
        val alphaOrig = alpha0
        var alpha = alpha0
        val hit = tt[key]
        if (hit != null && hit.depth >= depth) {
            when (hit.flag) {
                EXACT -> return Pair(hit.score, hit.best?.let { listOf(it) } ?: emptyList())
                LOWER -> alpha = max(alpha, hit.score)
                UPPER -> if (hit.score <= alpha) return Pair(hit.score, emptyList())
            }
            if (alpha >= beta) return Pair(hit.score, hit.best?.let { listOf(it) } ?: emptyList())
        }

        if (depth == 0) {
            return if (quiescence) quiesce(s, alpha, beta) else Pair(evaluateForSide(s), emptyList())
        }
        val moves = orderedMoves(s, hit?.best)
        if (moves.isEmpty()) return Pair(terminalScoreSide(s, depth), emptyList())

        var bestScore = Int.MIN_VALUE + 1
        var bestMove: Move? = null
        var bestLine: List<Move> = emptyList()
        var first = true
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = if (first) {
                pvs(ns, depth - 1, -beta, -alpha, quiescence)
            } else {
                var r = pvs(ns, depth - 1, -alpha - 1, -alpha, quiescence)
                var score = -r.first
                if (score > alpha && score < beta) {
                    r = pvs(ns, depth - 1, -beta, -alpha, quiescence)
                }
                r
            }
            first = false
            val score = -sc
            if (score > bestScore) { bestScore = score; bestMove = m; bestLine = listOf(m) + line }
            if (score > alpha) alpha = score
            if (alpha >= beta) break
        }

        val flag = when {
            bestScore <= alphaOrig -> UPPER
            bestScore >= beta -> LOWER
            else -> EXACT
        }
        val prev = tt[key]
        if (prev == null || depth >= prev.depth) tt[key] = TTEntry(depth, bestScore, flag, bestMove)
        return Pair(bestScore, bestLine)
    }

    private fun iterative(s: State, maxDepth: Int, aspiration: Boolean, quiescence: Boolean): Result {
        var best: Result = pvsRoot(s, 1, quiescence)
        var guess = best.score
        var d = 2
        while (d <= maxDepth && System.currentTimeMillis() < stopAt) {
            val r = if (aspiration) aspirationSearch(s, d, guess, quiescence) else pvsRoot(s, d, quiescence)
            if (r.best != null) {
                best = r
                guess = r.score
            }
            d++
        }
        return best.copy(depthReached = best.depthReached)
    }

    private fun aspirationSearch(s: State, depth: Int, guess: Int, quiescence: Boolean): Result {
        var window = 50
        var alpha = guess - window
        var beta = guess + window
        var tries = 0
        while (tries < 4 && System.currentTimeMillis() < stopAt) {
            val r = pvsWindowRoot(s, depth, alpha, beta, quiescence)
            val score = r.score
            if (score <= alpha) {
                alpha -= window * 2
            } else if (score >= beta) {
                beta += window * 2
            } else {
                return r
            }
            window *= 2
            tries++
        }
        return pvsRoot(s, depth, quiescence)
    }

    private fun pvsWindowRoot(s: State, depth: Int, alpha0: Int, beta0: Int, quiescence: Boolean): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        var best: Move? = moves.first()
        var bestScore = Int.MIN_VALUE + 1
        var bestLine: List<Move> = emptyList()
        var alpha = alpha0
        val beta = beta0
        var first = true
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = if (first) pvs(ns, depth - 1, -beta, -alpha, quiescence)
            else {
                var r = pvs(ns, depth - 1, -alpha - 1, -alpha, quiescence)
                val s1 = -r.first
                if (s1 > alpha && s1 < beta) r = pvs(ns, depth - 1, -beta, -alpha, quiescence)
                r
            }
            first = false
            val score = -sc
            if (score > bestScore) { bestScore = score; best = m; bestLine = listOf(m) + line }
            if (score > alpha) alpha = score
            if (alpha >= beta) break
        }
        return Result(best, bestScore, bestLine, nodes, depthReached = depth)
    }

    private fun mtdfRoot(s: State, depth: Int): Result {
        var guess = evaluateForSide(s)
        var best: Result = pvsRoot(s, 1, true)
        var upper = MATE
        var lower = -MATE
        var d = 1
        while (d <= depth && System.currentTimeMillis() < stopAt) {
            var g = guess
            var up = upper
            var lo = lower
            var localBest = best
            while (lo < up && System.currentTimeMillis() < stopAt) {
                val beta = if (g == lo) g + 1 else g
                val r = pvsWindowRoot(s, d, beta - 1, beta, true)
                localBest = r
                g = r.score
                if (g < beta) up = g else lo = g
            }
            best = localBest
            guess = g
            d++
        }
        return best
    }

    private fun expectimaxRoot(s: State, depth: Int): Result {
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        var best: Move? = moves.first()
        var bestScore = Int.MIN_VALUE + 1
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (sc, line) = expectimax(ns, depth - 1)
            val score = -sc
            if (score > bestScore) { bestScore = score; best = m; bestLine = listOf(m) + line }
        }
        return Result(best, bestScore, bestLine, nodes, depthReached = depth)
    }

    private fun expectimax(s: State, depth: Int): Pair<Int, List<Move>> {
        nodes++
        if (depth == 0 || System.currentTimeMillis() > stopAt) return Pair(evaluateForSide(s), emptyList())
        val moves = orderedMoves(s)
        if (moves.isEmpty()) return Pair(terminalScoreSide(s, depth), emptyList())
        // Model opponent as mostly-rational: 70% best reply, 30% average.
        var best = Int.MIN_VALUE + 1
        var sum = 0
        var bestLine: List<Move> = emptyList()
        for (m in moves) {
            val ns = apply(s, m)
            val (scRaw, line) = expectimax(ns, depth - 1)
            val score = -scRaw
            sum += score
            if (score > best) { best = score; bestLine = listOf(m) + line }
        }
        val avg = sum / moves.size
        val blended = (best * 7 + avg * 3) / 10
        return Pair(blended, bestLine)
    }

    private data class MNode(
        val state: State,
        val move: Move?,
        val parent: MNode?,
        var wins: Double = 0.0,
        var visits: Int = 0,
        val children: MutableList<MNode> = mutableListOf(),
        val untried: MutableList<Move> = mutableListOf()
    )

    private fun lc0StyleRoot(s: State, depth: Int, timeMs: Long): Result {
        // "LC0-style" in spirit only (no neural net): MCTS with policy priors from heuristics
        // and value from static evaluation, plus small tactical rollouts.
        val moves = legalMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        val root = MNode(s.copy(), null, null, untried = moves.toMutableList())
        val end = System.currentTimeMillis() + minOf(timeMs, 3500L)
        var iter = 0
        while (System.currentTimeMillis() < end && iter < 6000) {
            iter++
            nodes++
            var node = root
            // selection (PUCT-ish using prior from move heuristic)
            while (node.untried.isEmpty() && node.children.isNotEmpty()) {
                node = node.children.maxByOrNull { puct(it, node) } ?: break
            }
            // expansion
            if (node.untried.isNotEmpty()) {
                val ordered = node.untried.sortedByDescending { movePrior(node.state, it) }
                val m = ordered.first()
                node.untried.remove(m)
                val ns = apply(node.state, m)
                val child = MNode(ns, m, node, untried = legalMoves(ns).toMutableList())
                node.children.add(child)
                node = child
            }
            // evaluation (value head approximation) + tiny rollout
            val value = lc0Value(node.state)
            val rollout = simulate(node.state, maxPlies = 8)
            val reward = (value * 0.75 + rollout * 0.25)
            // backprop
            var cur: MNode? = node
            var r = reward
            while (cur != null) {
                cur.visits++
                cur.wins += r
                r = 1.0 - r
                cur = cur.parent
            }
        }
        val bestChild = root.children.maxByOrNull { it.visits + (it.wins / max(1, it.visits)) * 2.0 } ?: root.children.firstOrNull()
        val bestMove = bestChild?.move ?: moves.first()
        val score = ((bestChild?.let { it.wins / max(1, it.visits) } ?: 0.5) * 200 - 100).toInt()
        return Result(bestMove, score, listOf(bestMove), nodes, depthReached = depth)
    }

    private fun puct(n: MNode, parent: MNode): Double {
        val q = if (n.visits == 0) 0.0 else n.wins / n.visits
        val prior = movePrior(parent.state, n.move)
        val u = 1.6 * prior * kotlin.math.sqrt((parent.visits + 1).toDouble()) / (1 + n.visits)
        return q + u
    }

    private fun movePrior(s: State, m: Move?): Double {
        if (m == null) return 0.01
        var p = 1.0
        val moved = s.board[m.from]
        if (m.capture != null) {
            val victim = abs(PIECE_VAL[m.capture] ?: 0)
            val attacker = abs(PIECE_VAL[moved] ?: 1)
            p += 2.5 + (victim - attacker / 4.0) / 100.0
        }
        if (m.promo != null) p += 3.0
        if (m.isCastle) p += 0.8
        val toC = isCenter(m.to)
        val fromC = isCenter(m.from)
        if (toC && !fromC) p += 0.5
        // discourage hanging piece to empty square (cheap 1-ply safety)
        val ns = apply(s, m)
        if (squareAttacked(ns, m.to, byWhite = !s.whiteToMove) && !squareAttacked(ns, m.to, byWhite = s.whiteToMove)) {
            p -= 0.8
        }
        // check bonus
        val oppWhite = !s.whiteToMove
        if (inCheck(ns, oppWhite)) p += 0.7
        return p.coerceAtLeast(0.05)
    }

    private fun lc0Value(s: State): Double {
        val e = evaluate(s)
        // squash to 0..1 from side-to-move perspective
        val perspective = if (s.whiteToMove) e else -e
        val x = perspective / 500.0
        val winProb = 1.0 / (1.0 + kotlin.math.exp(-x))
        return winProb.coerceIn(0.0, 1.0)
    }

    private fun mctsRoot(s: State, depth: Int, timeMs: Long): Result {
        val moves = legalMoves(s)
        if (moves.isEmpty()) return terminal(s, emptyList(), depth)
        val root = MNode(s.copy(), null, null, untried = moves.toMutableList())
        val end = System.currentTimeMillis() + minOf(timeMs, 2500L)
        var iter = 0
        while (System.currentTimeMillis() < end && iter < 4000) {
            iter++
            nodes++
            // selection
            var node = root
            while (node.untried.isEmpty() && node.children.isNotEmpty()) {
                node = node.children.maxByOrNull { uct(it, node.visits) } ?: break
            }
            // expansion
            if (node.untried.isNotEmpty()) {
                val m = node.untried.removeAt(Random.nextInt(node.untried.size))
                val ns = apply(node.state, m)
                val child = MNode(ns, m, node, untried = legalMoves(ns).toMutableList())
                node.children.add(child)
                node = child
            }
            // simulation
            val reward = simulate(node.state, maxPlies = 20)
            // backprop
            var cur: MNode? = node
            var r = reward
            while (cur != null) {
                cur.visits++
                cur.wins += r
                r = 1.0 - r
                cur = cur.parent
            }
        }
        val bestChild = root.children.maxByOrNull { it.visits } ?: root.children.firstOrNull()
        val bestMove = bestChild?.move ?: moves.first()
        val score = ((bestChild?.let { it.wins / max(1, it.visits) } ?: 0.5) * 200 - 100).toInt()
        return Result(bestMove, score, listOf(bestMove), nodes, depthReached = depth)
    }

    private fun uct(n: MNode, parentVisits: Int): Double {
        if (n.visits == 0) return Double.MAX_VALUE
        val exploit = n.wins / n.visits
        val explore = kotlin.math.sqrt(2.0 * kotlin.math.ln((parentVisits + 1).toDouble()) / n.visits)
        return exploit + 1.4 * explore
    }

    private fun simulate(start: State, maxPlies: Int): Double {
        var s = start
        val meWhite = !start.whiteToMove // node.state is after move; reward from node perspective
        var ply = 0
        while (ply < maxPlies) {
            val moves = legalMoves(s)
            if (moves.isEmpty()) {
                val inCk = inCheck(s, s.whiteToMove)
                if (!inCk) return 0.5
                // side to move is checkmated
                val winnerWhite = !s.whiteToMove
                return if (winnerWhite == meWhite) 1.0 else 0.0
            }
            // lightweight playout policy: capture/promote preferred
            val m = moves.maxByOrNull {
                (if (it.capture != null) 10 else 0) + (if (it.promo != null) 9 else 0) + Random.nextInt(3)
            } ?: break
            s = apply(s, m)
            ply++
        }
        val eval = evaluate(s)
        val perspective = if (meWhite) eval else -eval
        return when {
            perspective > 200 -> 0.8
            perspective > 50 -> 0.6
            perspective < -200 -> 0.2
            perspective < -50 -> 0.4
            else -> 0.5
        }
    }

    private fun evaluateForSide(s: State): Int {
        val e = evaluate(s)
        return if (s.whiteToMove) e else -e
    }

    private fun terminalScore(s: State, depth: Int): Int {
        val whiteInCheck = inCheck(s, true)
        val blackInCheck = inCheck(s, false)
        return when {
            s.whiteToMove && whiteInCheck -> -MATE - depth
            s.whiteToMove && !whiteInCheck -> 0
            !s.whiteToMove && blackInCheck -> MATE + depth
            else -> 0
        }
    }

    private fun terminalScoreSide(s: State, depth: Int): Int {
        val myKingWhite = s.whiteToMove
        val inCk = inCheck(s, myKingWhite)
        return if (inCk) -MATE - depth else 0
    }

    private fun terminal(s: State, line: List<Move>, depth: Int): Result {
        val sc = terminalScore(s, 0)
        return Result(null, sc, line, nodes, depthReached = depth)
    }

    fun applyUci(s: State, uci: String): State? {
        val moves = legalMoves(s)
        val m = moves.find { it.uci().equals(uci.trim(), ignoreCase = true) } ?: return null
        return apply(s, m)
    }

    fun parseAndApplyMoves(start: State, movesText: String): State {
        var s = start
        val parts = movesText.trim().split(Regex("[\\s,]+")).filter { it.isNotBlank() }
        for (p in parts) {
            val clean = p.replace(Regex("^[0-9]+[.]+"), "").trim()
            if (clean.isEmpty()) continue
            val ns = applyUci(s, clean)
            if (ns != null) s = ns
        }
        return s
    }

    fun parseUciLine(text: String): List<String> {
        return text.trim().split(Regex("[\\s,]+"))
            .map { it.replace(Regex("^[0-9]+[.]+"), "").trim().lowercase() }
            .filter { Regex("^[a-h][1-8][a-h][1-8][qrbn]?$").matches(it) }
    }

    fun perft(s: State, depth: Int): Long {
        if (depth == 0) return 1
        val moves = legalMoves(s)
        if (depth == 1) return moves.size.toLong()
        var n = 0L
        for (m in moves) n += perft(apply(s, m), depth - 1)
        return n
    }
}
