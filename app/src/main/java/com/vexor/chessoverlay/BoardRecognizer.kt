package com.vexor.chessoverlay

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Simple vision-based board reader for Chess.com-style boards.
 * No OCR / no ML: classifies each square by average color + occupancy mask.
 * Assumes standard piece colors (white/light pieces, black/dark pieces) on green/cream board.
 * This is heuristic and will not be perfect on all themes, but works for default chess.com theme.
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
            val occupancies = samples.map { it.occupancy }
            val brightnesses = samples.map { it.pieceBrightness }
            val sat = samples.map { it.pieceSat }
            val empties = samples.filter { it.occupancy < 0.10f }

            // Determine orientation by checking typical starting position hints if present
            val orientation = detectOrientation(samples) ?: boardFlippedHint?.let { !it } ?: true
            // orientation=true means white-bottom (a1 at bottom). In our index mapping we used a8/h1 in screen coords.
            // The caller passes a8/h1 as calibrated on screen; we infer mapping from that.

            val state = ChessEngine.State()
            for (i in 0 until 64) state.board[i] = '.'
            state.whiteToMove = true
            state.castleWK = true; state.castleWQ = true; state.castleBK = true; state.castleBQ = true
            state.enPassant = -1

            var assigned = 0
            var unsure = 0
            for (i in 0 until 64) {
                val s = samples[i]
                if (s.occupancy < 0.11f) {
                    state.board[i] = '.'
                    continue
                }
                val isWhitePiece = s.pieceBrightness > 165f && s.pieceSat < 90f || s.pieceBrightness > 185f
                val isDarkPiece = s.pieceBrightness < 120f
                val pieceColorWhite = when {
                    isWhitePiece && !isDarkPiece -> true
                    isDarkPiece && !isWhitePiece -> false
                    else -> s.pieceBrightness >= 150f
                }

                val piece = classifyPiece(i, s, pieceColorWhite)
                if (piece == null) {
                    unsure++
                    state.board[i] = if (pieceColorWhite) 'P' else 'p' // fallback guess
                } else {
                    state.board[i] = piece
                    assigned++
                }
            }

            // Fix kings if missing by best guess
            ensureKings(state)

            // detect side to move roughly: compare center masses / last move unknown => keep as-is (UI/user sets)
            // detect orientation: if white pieces mostly on top rows in our indexing, board is flipped
            val whiteBottom = inferWhiteBottom(state)
            val conf = (assigned.toFloat() / 64f).coerceIn(0f, 1f)
            val dbg = "assigned=$assigned unsure=$unsure whiteBottom=$whiteBottom empties=${empties.size}"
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
        val r = (min(abs(xStep), abs(yStep)) * 0.38f).roundToInt().coerceAtLeast(6)
        val x0 = (cx - r).roundToInt().coerceIn(0, bmp.width - 1)
        val x1 = (cx + r).roundToInt().coerceIn(0, bmp.width - 1)
        val y0 = (cy - r).roundToInt().coerceIn(0, bmp.height - 1)
        val y1 = (cy + r).roundToInt().coerceIn(0, bmp.height - 1)
        if (x1 <= x0 || y1 <= y0) return null

        var bgR = 0L; var bgG = 0L; var bgB = 0L; var bgN = 0
        // sample border ring as background reference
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
        val br = (bgR / max(1, bgN)).toFloat()
        val bgc = floatArrayOf(br, (bgG / max(1, bgN)).toFloat(), (bgB / max(1, bgN)).toFloat())

        var total = 0
        var occ = 0
        var occR = 0f; var occG = 0f; var occB = 0f
        var topOcc = 0; var topTotal = 0
        var centerOcc = 0; var centerTotal = 0
        var edgeOcc = 0

        val mx = (x0 + x1) / 2
        val my = (y0 + y1) / 2
        val innerR = r * 0.70f
        for (y in y0..y1) {
            for (x in x0..x1) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > innerR * innerR) continue
                val p = bmp.getPixel(x, y)
                val rr = ((p shr 16) and 0xff).toFloat()
                val gg = ((p shr 8) and 0xff).toFloat()
                val bb = (p and 0xff).toFloat()
                val d = abs(rr - bgc[0]) + abs(gg - bgc[1]) + abs(bb - bgc[2])
                total++
                val isOcc = d > 55f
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
        // Heuristic by occupancy profile. Not perfect; tuned for common chess.com piece silhouettes.
        val o = s.occupancy
        val t = s.topDensity
        val c = s.centerDensity
        val p = when {
            o < 0.11f -> null
            o > 0.42f && t > 0.45f -> 'q'
            o > 0.38f && c > 0.45f && t > 0.38f -> 'k'
            o > 0.34f && t < 0.30f -> 'r'
            o > 0.30f && t > 0.34f && c < 0.42f -> 'b'
            o > 0.26f && t > 0.30f -> 'n'
            o > 0.16f -> 'p'
            else -> 'p'
        } ?: return null
        var piece = if (white) p.uppercaseChar() else p
        // rank-based pawn sanity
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
            if (p.isUpperCase()) whiteScore += (7 - row) // bottom rows are higher index
            if (p.isLowerCase()) blackScore += row
        }
        // in our indexing row 7 is bottom (rank 1). white-bottom => white pieces should have larger (7-row) sum
        return whiteScore >= blackScore
    }

    private fun detectOrientation(samples: Array<SqSample>): Boolean? {
        // If bottom row looks more occupied than top, likely white-bottom in normal start; weak hint only.
        val top = (0..7).sumOf { samples[it].occupancy.toDouble() }
        val bottom = (56..63).sumOf { samples[it].occupancy.toDouble() }
        return when {
            bottom - top > 0.5 -> true
            top - bottom > 0.5 -> false
            else -> null
        }
    }
}
