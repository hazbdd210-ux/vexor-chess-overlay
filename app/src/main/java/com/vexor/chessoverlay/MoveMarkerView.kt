package com.vexor.chessoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class MoveMarkerView(context: Context) : View(context) {
    private var from: Pair<Float, Float>? = null
    private var to: Pair<Float, Float>? = null

    private val fromPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA00E5FF")
        style = Paint.Style.FILL
    }
    private val toPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AA7CFC90")
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF7CFC90")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC7CFC90")
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
    }

    fun setPoints(from: Pair<Float, Float>?, to: Pair<Float, Float>?) {
        this.from = from
        this.to = to
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // the auto pilot screenshots the board: never draw over it
        if (AutoPilotService.running) return
        val f = from
        val t = to
        if (f == null || t == null) return

        canvas.drawLine(f.first, f.second, t.first, t.second, linePaint)
        canvas.drawCircle(f.first, f.second, 28f, fromPaint)
        canvas.drawCircle(t.first, t.second, 36f, toPaint)
        canvas.drawCircle(t.first, t.second, 44f, ringPaint)

        canvas.drawText("FROM", f.first - 40f, f.second - 40f, textPaint)
        canvas.drawText("TO", t.first - 20f, t.second - 50f, textPaint)
    }
}
