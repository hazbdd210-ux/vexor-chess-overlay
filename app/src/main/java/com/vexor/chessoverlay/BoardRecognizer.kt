package com.vexor.chessoverlay

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Heuristic board reader for Chess.com-style boards.
 * No OCR / no ML: classifies each square by background delta + piece brightness/shape.
 * Best-effort. Confidence is exposed so caller can refuse unsafe auto-moves.
 */
object BoardRecognizer {

    data class ReadResult(
        val state: ChessEngine.State?,
        val whiteBottom: Boolean?,
        val confidence: Float,
        val debug: String
    )

    fun readBoard(bitmap: Bitmap, a8: Pair<Float, Float>, h1: Pair<Float, Float>, boardFlippedHint: Boolean?): ReadResult {
        try {
            val stepX = (h1.first - a8.first) / 7f
            val stepY = (h1.second - a8.second) / 7f
            val sqW = abs(stepX)
            val sqH = abs(stepY)
            if (sqW < 10f || sqH < 10f) return ReadResult(null, null, 0f, "bad calibration")

            val samples = Array(64) { sampleSquare(bitmap, a8, h1, it) ?: return ReadResult(null, null, 0f, "sample out of bounds") }

            val state = ChessEngine.State()
            for (i in 0 until 64) state.board[i] = '.'
            state.whiteToMove = true
            state.castleWK = true; state.castleWQ = true; state.castleBK = true; state.castleBQ = true
            state.enPassant = -1

            var assigned = 0
            var unsure = 0
            var pieceCount = 0
            for (i in 0 until 64) {
                val s = samples[i]
                if (s.occupancy < 0.10f) {
                    state.board[i] = '.'
                    continue
                }
                pieceCount++
                // Chess.com pieces: white pieces are very light/creamy, black pieces dark/brown/black.
                val pieceColorWhite = when {
                    s.pieceBrightness >= 175f -> true
                    s.pieceBrightness <= 115f -> false
                    s.pieceBrightness >= 150f && s.pieceSat < 70f -> true
                    s.pieceBrightness < 150f && s.pieceSat < 70f -> false
                    else -> s.pieceBrightness >= 145f
                }

                val piece = classifyPiece(i, s, pieceColorWhite)
                if (piece == null) {
                    unsure++
                    state.board[i] = if (pieceColorWhite) 'P' else 'p'
                } else {
                    state.board[i] = piece
                    assigned++
                }
            }

            ensureKings(state)
            val whiteBottom = inferWhiteBottom(state)
            val materialOk = sanityScore(state)
            val confBase = if (pieceCount == 0) 0f else assigned.toFloat() / max(1, pieceCount).toFloat()
            val conf = (confBase * 0.75f + materialOk * 0.25f).coerceIn(0f, 1f)
            val dbg = "pieces=$pieceCount assigned=$assigned unsure=$unsure conf=${"%.2f".format(conf)} whiteBottom=$whiteBottom"
            return ReadResult(state, whiteBottom, conf, dbg)
        } catch (e: Exception) {
            return ReadResult(null, null, 0f, "err:${e.message}")
        }
    }

    private data class SqSample(
        val occupancy: Float,
        val pieceBrightness: Float,
        val pieceSat: Float,
        val edgeDensity: Float,
        val centerDensity: Float,
        val topDensity: Float
    )

    private fun sampleSquare(bmp: Bitmap, a8: Pair<Float, Float>, h1: Pair<Float, Float>, index: Int): SqSample? {
        val row = index / 8
        val col = index % 8
        val xStep = (h1.first - a8.first) / 7f
        val yStep = (h1.second - a8.second) / 7f
        val cx = a8.first + col * xStep
        val cy = a8.second + row * yStep
        val r = (min(abs(xStep), abs(yStep)) * 0.40f).roundToInt().coerceAtLeast(6)
        val x0 = (cx - r).roundToInt().coerceIn(0, bmp.width - 1)
        val x1 = (cx + r).roundToInt().coerceIn(0, bmp.width - 1)
        val y0 = (cy - r).roundToInt().coerceIn(0, bmp.height - 1)
        val y1 = (cy + r).roundToInt().coerceIn(0, bmp.height - 1)
        if (x1 <= x0 || y1 <= y0) return null

        var bgR = 0L; var bgG = 0L; var bgB = 0L; var bgN = 0
        for (x in x0..x1 step 2) {
            val p1 = bmp.getPixel(x, y0); val p2 = bmp.getPixel(x, y1)
            bgR += (p1 shr 16) and 0xff; bgG += (p1 shr 8) and 0xff; bgB += p1 and 0xff; bgN++
            bgR += (p2 shr 16) and 0xff; bgG += (p2 shr 8) and 0xff; bgB += p2 and 0xff; bgN++
        }
        for (y in y0..y1 step 2) {
            val p1 = bmp.getPixel(x0, y); val p2 = bmp.getPixel(x1, y)
            bgR += (p1 shr 16) and 0xff; bgG += (p1 shr 8) and 0xff; bgB += p1 and 0xff; bgN++
            bgR += (p2 shr 16) and 0xff; bgG += (p2 shr 8) and 0xff; bgB += p2 and 0xff; bgN++
        }
        val bg = floatArrayOf((bgR / max(1, bgN)).toFloat(), (bgG / max(1, bgN)).toFloat(), (bgB / max(1, bgN)).toFloat())

        var total = 0
        var occ = 0
        var occR = 0f; var occG = 0f; var occB = 0f
        var topOcc = 0; var topTotal = 0
        var centerOcc = 0; var centerTotal = 0
        var edgeOcc = 0

        val mx = (x0 + x1) / 2
        val my = (y0 + y1) / 2
        val innerR = r * 0.72f
        for (y in y0..y1) {
            for (x in x0..x1) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > innerR * innerR) continue
                val p = bmp.getPixel(x, y)
                val rr = ((p shr 16) and 0xff).toFloat()
                val gg = ((p shr 8) and 0xff).toFloat()
                val bb = (p and 0xff).toFloat()
                val d = abs(rr - bg[0]) + abs(gg - bg[1]) + abs(bb - bg[2])
                val lum = (rr + gg + bb) / 3f
                val bgLum = (bg[0] + bg[1] + bg[2]) / 3f
                val lumDelta = abs(lum - bgLum)
                total++
                val isOcc = d > 52f || lumDelta > 35f
                if (isOcc) {
                    occ++; occR += rr; occG += gg; occB += bb
                    if (y < my) topOcc++
                    if (abs(x - mx) < r * 0.35f && abs(y - my) < r * 0.35f) centerOcc++
                    if (kotlin.math.hypot(dx.toDouble(), dy.toDouble()) > r * 0.45) edgeOcc++
                }
                if (y < my) topTotal++
                if (abs(x - mx) < r * 0.35f && abs(y - my) < r * 0.35f) centerTotal++
            }
        }
        val occRatio = occ.toFloat() / max(1, total)
        val pr = occR / max(1, occ)
        val pg = occG / max(1, occ)
        val pb = occB / max(1, occ)
        val brightness = (pr + pg + pb) / 3f
        val maxc = max(pr, max(pg, pb))
        val minc = min(pr, min(pg, pb))
        val sat = if (maxc <= 0f) 0f else (maxc - minc) * 255f / maxc
        return SqSample(
            occupancy = occRatio,
            pieceBrightness = brightness,
            pieceSat = sat,
            edgeDensity = edgeOcc.toFloat() / max(1, occ),
            centerDensity = centerOcc.toFloat() / max(1, centerTotal),
            topDensity = topOcc.toFloat() / max(1, topTotal)
        )
    }

    private fun classifyPiece(index: Int, s: SqSample, white: Boolean): Char? {
        val o = s.occupancy
        val t = s.topDensity
        val c = s.centerDensity
        val p = when {
            o < 0.10f -> null
            o > 0.44f && t > 0.46f -> 'q'
            o > 0.39f && c > 0.44f && t > 0.36f -> 'k'
            o > 0.35f && t < 0.30f -> 'r'
            o > 0.31f && t > 0.34f && c < 0.44f -> 'b'
            o > 0.27f && t > 0.30f && c < 0.50f -> 'n'
            o > 0.14f -> 'p'
            else -> 'p'
        } ?: return null
        var piece = if (white) p.uppercaseChar() else p
        val row = index / 8
        if (piece.lowercaseChar() == 'p') {
            if ((white && row == 0) || (!white && row == 7)) piece = if (white) 'Q' else 'q'
        }
        return piece
    }

    private fun ensureKings(state: ChessEngine.State) {
        fun has(c: Char) = state.board.any { it == c }
        if (!has('K')) {
            val idx = state.board.indexOfFirst { it == 'Q' }.takeIf { it >= 0 } ?: 60
            state.board[idx] = 'K'
        }
        if (!has('k')) {
            val idx = state.board.indexOfFirst { it == 'q' }.takeIf { it >= 0 } ?: 4
            state.board[idx] = 'k'
        }
    }

    private fun inferWhiteBottom(state: ChessEngine.State): Boolean {
        var whiteScore = 0
        var blackScore = 0
        for (i in 0 until 64) {
            val p = state.board[i]
            val row = i / 8
            if (p.isUpperCase()) whiteScore += (7 - row)
            if (p.isLowerCase()) blackScore += row
        }
        return whiteScore >= blackScore
    }

    private fun sanityScore(state: ChessEngine.State): Float {
        var score = 0f
        var whiteKings = 0
        var blackKings = 0
        var whitePawns = 0
        var blackPawns = 0
        var whiteTotal = 0
        var blackTotal = 0
        for (i in 0 until 64) {
            val p = state.board[i]
            if (p == '.') continue
            if (p.isUpperCase()) {
                whiteTotal++
                if (p == 'K') whiteKings++
                if (p == 'P') whitePawns++
            } else {
                blackTotal++
                if (p == 'k') blackKings++
                if (p == 'p') blackPawns++
            }
        }
        if (whiteKings == 1) score += 0.35f
        if (blackKings == 1) score += 0.35f
        if (whiteTotal in 1..16) score += 0.1f
        if (blackTotal in 1..16) score += 0.1f
        if (whitePawns <= 8) score += 0.05f
        if (blackPawns <= 8) score += 0.05f
        return score.coerceIn(0f, 1f)
    }
}
