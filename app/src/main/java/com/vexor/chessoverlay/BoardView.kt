package com.vexor.chessoverlay

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

class BoardView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var state: ChessEngine.State = ChessEngine.startPos()
        set(value) { field = value; invalidate() }

    var flipped: Boolean = false
        set(value) { field = value; invalidate() }

    var selected: Int? = null
    var legalTargets: Set<Int> = emptySet()
    var lastMove: ChessEngine.Move? = null
    var bestMove: ChessEngine.Move? = null

    var onUserMove: ((ChessEngine.Move) -> Unit)? = null

    private val light = Paint().apply { color = Color.parseColor("#EEEED2") }
    private val dark = Paint().apply { color = Color.parseColor("#769656") }
    private val selPaint = Paint().apply { color = Color.parseColor("#88F6F669") }
    private val targetPaint = Paint().apply { color = Color.parseColor("#66444444") }
    private val lastPaint = Paint().apply { color = Color.parseColor("#66CDD26A") }
    private val bestFrom = Paint().apply { color = Color.parseColor("#5500BBD4") }
    private val bestTo = Paint().apply { color = Color.parseColor("#887CFC90"); style = Paint.Style.STROKE; strokeWidth = 8f }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#222222")
        textAlign = Paint.Align.CENTER
    }
    private val coordPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC333333")
        textSize = 22f
    }

    private var sqSize = 0f
    private var originX = 0f
    private var originY = 0f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = min(width, height).toFloat()
        sqSize = size / 8f
        originX = (width - size) / 2f
        originY = (height - size) / 2f
        textPaint.textSize = sqSize * 0.72f

        for (r in 0 until 8) {
            for (f in 0 until 8) {
                val idx = displayToIndex(r, f)
                val left = originX + f * sqSize
                val top = originY + r * sqSize
                val p = if ((r + f) % 2 == 0) light else dark
                canvas.drawRect(left, top, left + sqSize, top + sqSize, p)

                if (lastMove != null && (idx == lastMove!!.from || idx == lastMove!!.to)) {
                    canvas.drawRect(left, top, left + sqSize, top + sqSize, lastPaint)
                }
                if (selected == idx) {
                    canvas.drawRect(left, top, left + sqSize, top + sqSize, selPaint)
                }
                if (bestMove != null) {
                    if (idx == bestMove!!.from) canvas.drawRect(left, top, left + sqSize, top + sqSize, bestFrom)
                    if (idx == bestMove!!.to) canvas.drawRect(left + 4, top + 4, left + sqSize - 4, top + sqSize - 4, bestTo)
                }
                if (idx in legalTargets) {
                    canvas.drawCircle(left + sqSize / 2f, top + sqSize / 2f, sqSize * 0.15f, targetPaint)
                }

                val piece = state.board[idx]
                if (piece != '.') {
                    val glyph = pieceGlyph(piece)
                    val fm = textPaint.fontMetrics
                    val ty = top + sqSize / 2f - (fm.ascent + fm.descent) / 2f
                    textPaint.color = if (piece.isUpperCase()) Color.parseColor("#FFFFFF") else Color.parseColor("#111111")
                    // outline for white pieces
                    if (piece.isUpperCase()) {
                        val outline = Paint(textPaint).apply {
                            style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.parseColor("#333333")
                        }
                        canvas.drawText(glyph, left + sqSize / 2f, ty, outline)
                    }
                    canvas.drawText(glyph, left + sqSize / 2f, ty, textPaint)
                }
            }
        }

        // coords
        for (i in 0 until 8) {
            val file = if (flipped) ('h' - i) else ('a' + i)
            val rank = if (flipped) (1 + i) else (8 - i)
            canvas.drawText(file.toString(), originX + i * sqSize + sqSize * 0.88f, originY + 8 * sqSize - 6f, coordPaint)
            canvas.drawText(rank.toString(), originX + 4f, originY + i * sqSize + coordPaint.textSize + 2f, coordPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_DOWN) return true
        val x = event.x - originX
        val y = event.y - originY
        if (x < 0 || y < 0) return true
        val f = (x / sqSize).toInt()
        val r = (y / sqSize).toInt()
        if (r !in 0..7 || f !in 0..7) return true
        val idx = displayToIndex(r, f)
        handleTap(idx)
        return true
    }

    private fun handleTap(idx: Int) {
        val sel = selected
        val legal = ChessEngine.legalMoves(state)
        if (sel == null) {
            val p = state.board[idx]
            if (p == '.') return
            val mine = (state.whiteToMove && p.isUpperCase()) || (!state.whiteToMove && p.isLowerCase())
            if (!mine) return
            selected = idx
            legalTargets = legal.filter { it.from == idx }.map { it.to }.toSet()
            invalidate()
            return
        }
        val candidates = legal.filter { it.from == sel && it.to == idx }
        if (candidates.isNotEmpty()) {
            val move = candidates.find { it.promo?.lowercaseChar() == 'q' } ?: candidates.first()
            selected = null
            legalTargets = emptySet()
            onUserMove?.invoke(move)
            invalidate()
            return
        }
        // reselect
        val p = state.board[idx]
        val mine = p != '.' && ((state.whiteToMove && p.isUpperCase()) || (!state.whiteToMove && p.isLowerCase()))
        if (mine) {
            selected = idx
            legalTargets = legal.filter { it.from == idx }.map { it.to }.toSet()
        } else {
            selected = null
            legalTargets = emptySet()
        }
        invalidate()
    }

    private fun displayToIndex(row: Int, col: Int): Int {
        val r = if (flipped) 7 - row else row
        val f = if (flipped) 7 - col else col
        return r * 8 + f
    }

    private fun pieceGlyph(p: Char): String = when (p) {
        'K' -> "♔"; 'Q' -> "♕"; 'R' -> "♖"; 'B' -> "♗"; 'N' -> "♘"; 'P' -> "♙"
        'k' -> "♚"; 'q' -> "♛"; 'r' -> "♜"; 'b' -> "♝"; 'n' -> "♞"; 'p' -> "♟"
        else -> ""
    }
}
