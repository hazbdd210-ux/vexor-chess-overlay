package com.vexor.chessoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * Port of the Open Board Scanner pipeline: the finder places the board, the reader labels the
 * 64 squares at four quarter turns, and the average of those readings is the answer.
 * Reference: github.com/Dash1971/open-board-scanner (models-v4), boardscan/pipeline.py.
 */
object OnnxBoardReader {

    private const val VIEW = 256
    private const val SYMBOLS = " PNBRQKpnbrqk"

    class Scan(
        val board: String,          // 64 chars, a8 first, as seen with White at the bottom
        val minConfidence: Float,
        val whiteAtBottom: Boolean,
        val quarterTurns: Int,
        val inView: Float,
        val corners: FloatArray,    // 4 x (x,y) in image pixels
        val square: Float,          // side of one square in image pixels
        val agreement: Float        // share of squares the four quarter turns read the same way
    )

    private var env: OrtEnvironment? = null
    private var finder: OrtSession? = null
    private var reader: OrtSession? = null
    private var loadError: String? = null
    private val scratch = IntArray(VIEW * VIEW)

    fun isReady(): Boolean = finder != null && reader != null
    fun error(): String? = loadError

    @Synchronized
    fun load(ctx: Context): Boolean {
        if (finder != null && reader != null) return true
        return try {
            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions()
            opts.setIntraOpNumThreads(1)
            val f = ctx.assets.open("boardfinder-v1-int8.onnx").readBytes()
            val r = ctx.assets.open("boardnet-v7-int8.onnx").readBytes()
            finder = e.createSession(f, opts)
            reader = e.createSession(r, opts)
            env = e
            true
        } catch (t: Throwable) {
            loadError = t.message ?: t.toString()
            finder = null; reader = null
            false
        }
    }

    /** The whole thing: corners, crop, four reads, average. */
    @Synchronized
    fun scan(bmp: Bitmap): Scan? {
        val e = env ?: return null
        val fs = finder ?: return null
        val rs = reader ?: return null
        // a live online game draws the board lower than a bot game does, with player cards and
        // clocks above it, so try a few crops and keep the one the finder is surest about
        var corners: FloatArray? = null
        var present = 0f
        var bestCorners: FloatArray? = null
        var bestPresent = -1f
        for (cand in listOf(
            floatArrayOf(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()),
            floatArrayOf(0f, bmp.height * 0.15f, bmp.width.toFloat(), bmp.height.toFloat()),
            floatArrayOf(0f, bmp.height * 0.30f, bmp.width.toFloat(), bmp.height * 0.95f),
            floatArrayOf(0f, bmp.height * 0.10f, bmp.width.toFloat(), bmp.height * 0.78f)
        )) {
            val cw = (cand[2] - cand[0]).toInt().coerceAtLeast(64)
            val ch = (cand[3] - cand[1]).toInt().coerceAtLeast(64)
            val crop = Bitmap.createBitmap(bmp, cand[0].toInt(), cand[1].toInt(), cw, ch)
            val res = lookTwice(crop, e, fs)
            // createBitmap hands back the source itself when the crop is the whole image:
            // recycling that would recycle the frame we are still reading
            if (crop !== bmp) crop.recycle()
            if (res != null) {
                val cc = res.first
                for (i in 0 until 4) { cc[i * 2] += cand[0]; cc[i * 2 + 1] += cand[1] }
                if (res.second > bestPresent) { bestPresent = res.second; bestCorners = cc }
            }
        }
        corners = bestCorners
        present = bestPresent
        // a real board comes back at 1.000 and a board hidden behind a dialog at about 0.57:
        // the crop search must not turn a refusal into a guess
        if (bestPresent < 0.85f) return null
        val c = corners ?: return null
        return finishScan(e, rs, bmp, c, present)
    }

    /** Two finder looks on one image: the corners in that image's pixels, and how sure it is. */
    private fun lookTwice(bmp: Bitmap, e: OrtEnvironment, fs: OrtSession): Pair<FloatArray, Float>? {
        var centre = doubleArrayOf((bmp.width - 1) / 2.0, (bmp.height - 1) / 2.0)
        var side = maxOf(bmp.width, bmp.height) * 1.12
        var corners: FloatArray? = null
        var present = 0f
        for (look in 0 until 2) {
            val view = window(bmp, centre, side)
            val input = tensor(e, view)
            view.recycle()
            val out = fs.run(mapOf("image" to input))
            try {
                val names = fs.outputNames
                val ci = names.indexOf("corners")
                val pi = names.indexOf("present")
                val cf = (out.get(ci) as OnnxTensor).floatBuffer
                val fr = FloatArray(8)
                cf.get(fr)
                present = (out.get(pi) as OnnxTensor).floatBuffer.get(0)
                corners = fromView(fr, centre, side)
            } finally { out.close(); input.close() }
            // 2. second look: a closer window round the board we just found
            val c = corners!!
            val lowX = minOf(c[0], c[2], c[4], c[6]); val highX = maxOf(c[0], c[2], c[4], c[6])
            val lowY = minOf(c[1], c[3], c[5], c[7]); val highY = maxOf(c[1], c[3], c[5], c[7])
            centre = doubleArrayOf((lowX + highX) / 2.0, (lowY + highY) / 2.0)
            side = maxOf(highX - lowX, highY - lowY, 8f) * 1.35
        }
        val cc = corners ?: return null
        return Pair(cc, present)
    }

    private fun finishScan(e: OrtEnvironment, rs: OrtSession, bmp: Bitmap, c: FloatArray, present: Float): Scan? {
        // 3. cut the board out
        val crop = rectify(bmp, c)
        // 4. read it four ways
        val batch = FloatArray(4 * 3 * VIEW * VIEW)
        for (k in 0 until 4) {
            val turned = if (k == 0) crop else rotate90(crop, k)
            fillTensor(turned, batch, k)
            if (turned !== crop) turned.recycle()
        }
        crop.recycle()
        val input = OnnxTensor.createTensor(e, FloatBuffer.wrap(batch), longArrayOf(4, 3, VIEW.toLong(), VIEW.toLong()))
        val out = rs.run(mapOf("image" to input))
        val probs = FloatArray(4 * 13 * 64)
        val rot = FloatArray(4 * 4)
        var whiteSum = 0.0
        try {
            val names = rs.outputNames
            val si = names.indexOf("squares")
            val ri = names.indexOf("rotation")
            val wi = names.indexOf("white_at_bottom")
            val sq = (out.get(si) as OnnxTensor).floatBuffer
            val ro = (out.get(ri) as OnnxTensor).floatBuffer
            val wh = (out.get(wi) as OnnxTensor).floatBuffer
            val raw = FloatArray(13 * 64)
            for (n in 0 until 4) {
                sq.position(n * 13 * 64); sq.get(raw)
                for (s in 0 until 64) {
                    var mx = -1e9f
                    for (cl in 0 until 13) mx = maxOf(mx, raw[cl * 64 + s])
                    var sum = 0f
                    for (cl in 0 until 13) sum += Math.exp((raw[cl * 64 + s] - mx).toDouble()).toFloat()
                    for (cl in 0 until 13) probs[(n * 13 + cl) * 64 + s] = Math.exp((raw[cl * 64 + s] - mx).toDouble()).toFloat() / sum
                }
                ro.position(n * 4); ro.get(rot, n * 4, 4)
                whiteSum += sigmoid(wh.get(n)).toDouble()
            }
        } finally { out.close(); input.close() }
        // average the four readings, each turned back first
        val avg = FloatArray(13 * 64)
        val backGrid = Array(4) { FloatArray(13 * 64) }
        for (n in 0 until 4) {
            val back = backGrid[n]
            for (cl in 0 until 13) {
                val plane = FloatArray(64) { probs[(n * 13 + cl) * 64 + it] }
                val un = rot90cw(plane, n)
                System.arraycopy(un, 0, back, cl * 64, 64)
            }
            for (i in back.indices) avg[i] += back[i] / 4f
        }
        // a dialog or a finger over part of the board does not survive being read four ways:
        // count the squares where every quarter turn agrees, and refuse the read when few do
        var agreeSquares = 0
        for (sq0 in 0 until 64) {
            var best0 = 0; var bv0 = -1f
            for (cl in 0 until 13) { val v = backGrid[0][cl * 64 + sq0]; if (v > bv0) { bv0 = v; best0 = cl } }
            var same = true
            for (n in 1 until 4) {
                var bestN = 0; var bvN = -1f
                for (cl in 0 until 13) { val v = backGrid[n][cl * 64 + sq0]; if (v > bvN) { bvN = v; bestN = cl } }
                if (bestN != best0) { same = false; break }
            }
            if (same) agreeSquares++
        }
        val agreement = agreeSquares / 64f
        // which way is up
        val rotAvg = FloatArray(4)
        for (n in 0 until 4) {
            var mx = -1e9f
            for (i in 0 until 4) mx = maxOf(mx, rot[n * 4 + i])
            var sum = 0f
            for (i in 0 until 4) sum += Math.exp((rot[n * 4 + i] - mx).toDouble()).toFloat()
            for (i in 0 until 4) rotAvg[(i + n) % 4] += (Math.exp((rot[n * 4 + i] - mx).toDouble()).toFloat() / sum) / 4f
        }
        var quarterTurns = 0
        for (i in 1 until 4) if (rotAvg[i] > rotAvg[quarterTurns]) quarterTurns = i
        val whiteAtBottom = (whiteSum / 4.0) >= 0.5
        // turn the averaged grid upright, then put the bottom side at the bottom
        val grid = FloatArray(13 * 64)
        for (cl in 0 until 13) {
            val plane = FloatArray(64) { avg[cl * 64 + it] }
            System.arraycopy(rot90ccw(plane, quarterTurns), 0, grid, cl * 64, 64)
        }
        val classes = IntArray(64)
        val conf = FloatArray(64)
        for (s in 0 until 64) {
            var best = 0; var bv = -1f
            for (cl in 0 until 13) { val v = grid[cl * 64 + s]; if (v > bv) { bv = v; best = cl } }
            classes[s] = best; conf[s] = bv
        }
        val ordered = if (whiteAtBottom) classes.copyOf() else IntArray(64) { classes[63 - it] }
        val orderedConf = if (whiteAtBottom) conf.copyOf() else FloatArray(64) { conf[63 - it] }
        val sb = StringBuilder(64)
        for (s in 0 until 64) sb.append(if (ordered[s] == 0) '.' else SYMBOLS[ordered[s]])
        var minConf = 1f
        for (v in orderedConf) if (v < minConf) minConf = v
        val squareSide = Math.hypot((c[2] - c[0]).toDouble(), (c[3] - c[1]).toDouble()).toFloat() / 8f
        return Scan(sb.toString(), minConf, whiteAtBottom, quarterTurns, sigmoid(present), c, squareSide, agreement)
    }

    // ---- geometry and bitmaps -------------------------------------------------------------

    /** A square window of the image, resampled to 256 x 256 with black outside the image. */
    private fun window(bmp: Bitmap, centre: DoubleArray, side: Double): Bitmap {
        val out = Bitmap.createBitmap(VIEW, VIEW, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val scale = VIEW / side
        val m = Matrix()
        m.setValues(floatArrayOf(
            scale.toFloat(), 0f, (127.5 - scale * centre[0]).toFloat(),
            0f, scale.toFloat(), (127.5 - scale * centre[1]).toFloat(),
            0f, 0f, 1f
        ))
        canvas.drawBitmap(bmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** Fractions of the view back to image pixels. */
    private fun fromView(fr: FloatArray, centre: DoubleArray, side: Double): FloatArray {
        val scale = VIEW / side
        val out = FloatArray(8)
        for (i in 0 until 4) {
            out[i * 2] = (centre[0] + (fr[i * 2] * VIEW - 0.5 - 127.5) / scale).toFloat()
            out[i * 2 + 1] = (centre[1] + (fr[i * 2 + 1] * VIEW - 0.5 - 127.5) / scale).toFloat()
        }
        return out
    }

    /** Warp the four corners onto a 256 x 256 square. */
    private fun rectify(bmp: Bitmap, c: FloatArray): Bitmap {
        val out = Bitmap.createBitmap(VIEW, VIEW, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val src = floatArrayOf(c[0], c[1], c[2], c[3], c[4], c[5], c[6], c[7])
        val dst = floatArrayOf(-0.5f, -0.5f, VIEW - 0.5f, -0.5f, VIEW - 0.5f, VIEW - 0.5f, -0.5f, VIEW - 0.5f)
        val m = Matrix()
        m.setPolyToPoly(src, 0, dst, 0, 4)
        canvas.drawBitmap(bmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun rotate90(bmp: Bitmap, k: Int): Bitmap {
        if (k == 0) return bmp
        val m = Matrix()
        m.postRotate(-90f * k)
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    // ---- grid rotations -------------------------------------------------------------------

    /** Anticlockwise quarter turns of an 8 x 8 plane stored row-major from the top. */
    private fun rot90ccw(p: FloatArray, times: Int): FloatArray {
        var cur = p
        repeat(((times % 4) + 4) % 4) {
            val n = FloatArray(64)
            for (r in 0 until 8) for (c in 0 until 8) n[r * 8 + c] = cur[c * 8 + (7 - r)]
            cur = n
        }
        return cur
    }

    private fun rot90cw(p: FloatArray, times: Int): FloatArray {
        var cur = p
        repeat(((times % 4) + 4) % 4) {
            val n = FloatArray(64)
            for (r in 0 until 8) for (c in 0 until 8) n[r * 8 + c] = cur[(7 - c) * 8 + r]
            cur = n
        }
        return cur
    }

    // ---- tensors --------------------------------------------------------------------------

    private fun tensor(e: OrtEnvironment, bmp: Bitmap): OnnxTensor {
        val data = FloatArray(3 * VIEW * VIEW)
        fillTensor(bmp, data, 0)
        return OnnxTensor.createTensor(e, FloatBuffer.wrap(data), longArrayOf(1, 3, VIEW.toLong(), VIEW.toLong()))
    }

    /** Writes one 256 x 256 image into `dst` at slot `slot` as 3 x 256 x 256, values 0..255. */
    private fun fillTensor(bmp: Bitmap, dst: FloatArray, slot: Int) {
        val px = scratch
        bmp.getPixels(px, 0, VIEW, 0, 0, VIEW, VIEW)
        val base = slot * 3 * VIEW * VIEW
        for (i in 0 until VIEW * VIEW) {
            val p = px[i]
            dst[base + i] = ((p shr 16) and 0xFF).toFloat()
            dst[base + VIEW * VIEW + i] = ((p shr 8) and 0xFF).toFloat()
            dst[base + 2 * VIEW * VIEW + i] = (p and 0xFF).toFloat()
        }
    }

    private fun sigmoid(x: Float): Float = (1.0 / (1.0 + Math.exp(-x.toDouble()))).toFloat()
}
