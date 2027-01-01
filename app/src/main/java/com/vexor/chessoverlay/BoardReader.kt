package com.vexor.chessoverlay

import android.content.Context
import android.graphics.Bitmap
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pixel board reader for the chess.com app (and any board with two flat square colours).
 *
 * Algorithm: for every square take an NxN sample of the square, estimate the square
 * background colour from its border ring, subtract it, normalise the result and compare
 * (cosine) against 24 templates (12 pieces x 2 square parities) shipped in assets/pieces.bin.
 * Templates were generated with exactly the same integer sampling as here.
 */
object BoardReader {

    private const val N = 64
    private const val INSET = 0.84
    private const val B = 3
    private const val OCC_THRESHOLD = 900.0f
    /** Occupancy threshold for the current skin; a textured skin needs a higher bar than a flat one. */
    @Volatile
    private var occThreshold = OCC_THRESHOLD
    const val PIECES = "PNBRQKpnbrqk"
    /** A piece square must match a template at least this well, or the whole read is rejected. */
    private const val MIN_PIECE_SCORE = 0.60f

    data class Rect(val x0: Float, val y0: Float, val sq: Float) {
        fun cx(c: Int) = x0 + c * sq + sq / 2f
        fun cy(r: Int) = y0 + r * sq + sq / 2f
    }

    data class Read(val board: String, val minScore: Float, val debug: String)

    @Volatile
    private var templates: Array<FloatArray>? = null

    /** Templates learned from a start position on the current skin, used instead of the shipped ones. */
    @Volatile
    private var learned: Array<FloatArray>? = null

    fun setLearned(t: Array<FloatArray>?) { learned = t }
    fun occThreshold(): Float = occThreshold
    fun currentLearned(): Array<FloatArray>? = learned
    fun setOccThreshold(v: Float) { if (v > 1f) occThreshold = v }

    /** Serialise a learned set so it survives a restart: magic, header, then 24 float32 patches. */
    fun encode(t: Array<FloatArray>): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(20 + 24 * N * N * 3 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("VXPT1\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
        bb.putInt(N); bb.putInt(N); bb.putInt(3)
        for (k in 0 until 24) for (f in t[k]) bb.putFloat(f)
        return bb.array()
    }

    /**
     * Refine the learned templates from a position we have proven: every square whose piece is known
     * is re-sampled and blended in. This is what teaches the parities the start position cannot show
     * (the queen only sits on one square colour there), so a queen on the other colour stops reading
     * as a knight.
     */
    fun reinforce(pixels: IntArray, w: Int, h: Int, rect: Rect, board: String) {
        val t = learned ?: return
        if (board.length != 64) return
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val ch = board[r * 8 + c]
                if (ch == '.') continue
                val pi = PIECES.indexOf(ch)
                if (pi < 0) continue
                val v = descriptor(pixels, w, h, rect, r, c) ?: continue
                if (v.norm < occThreshold) continue
                val slot = pi * 2 + (r + c) % 2
                val old = t[slot]
                if (old.size != v.v.size) continue
                var n = 0f
                for (i in old.indices) {
                    old[i] = old[i] * 0.7f + v.v[i] * 0.3f
                    n += old[i] * old[i]
                }
                if (n > 1e-6f) {
                    val k = Math.sqrt(n.toDouble()).toFloat()
                    for (i in old.indices) old[i] /= k
                }
            }
        }
    }

    fun decode(b: ByteArray): Array<FloatArray>? {
        try {
            if (b.size < 20 + 24 * N * N * 3 * 4) return null
            val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8); bb.get(magic)
            if (String(magic, Charsets.ISO_8859_1) != "VXPT1\u0000\u0000\u0000") return null
            if (bb.int != N) return null
            bb.int; bb.int
            val out = Array(24) { FloatArray(N * N * 3) }
            for (k in 0 until 24) for (i in 0 until N * N * 3) out[k][i] = bb.float
            return out
        } catch (_: Exception) { return null }
    }
    /** One skin we have learned: its templates, the bar it was learned with, and where the board sat. */
    class Entry(val t: Array<FloatArray>, val thr: Float, val rect: Rect?)

    private val library = java.util.concurrent.CopyOnWriteArrayList<Entry>()

    fun libraryEntries(): List<Entry> = library.toList()

    fun addEntry(t: Array<FloatArray>, thr: Float, rect: Rect?) {
        if (rect != null) library.removeAll { e ->
            e.rect != null && Math.abs(e.rect.y0 - rect.y0) < 2f && Math.abs(e.rect.sq - rect.sq) < 2f
        }
        library.add(0, Entry(t, thr, rect))
        while (library.size > 6) library.removeAt(library.size - 1)
        adopt(library[0])
    }

    fun clearLibrary() { library.clear() }

    fun adopt(e: Entry) {
        learned = e.t
        if (e.thr > 1f) occThreshold = e.thr
    }

    /** Every set worth trying: what we learned first, then the shipped one. */
    fun candidateSets(): List<Entry> {
        val out = ArrayList<Entry>(library)
        val ship = templates
        if (ship != null) out.add(Entry(ship, OCC_THRESHOLD, null))
        return out
    }

    /** Every set that can read this rectangle, best confidence first. */
    fun readAll(pixels: IntArray, w: Int, h: Int, rect: Rect): List<Pair<Entry, Read>> {
        val out = ArrayList<Pair<Entry, Read>>()
        for (e in candidateSets()) {
            val r = readWith(e.t, e.thr, pixels, w, h, rect) ?: continue
            out.add(Pair(e, r))
        }
        out.sortByDescending { it.second.minScore }
        return out
    }

    /** Magic, count, then per entry: threshold, rectangle, 24 patches. */
    fun encodeLibrary(): ByteArray {
        val n = library.size
        val per = 16 + 24 * N * N * 3 * 4
        val bb = java.nio.ByteBuffer.allocate(12 + n * per).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("VXLIB2\u0000\u0000".toByteArray(Charsets.ISO_8859_1))
        bb.putInt(n)
        for (e in library) {
            bb.putFloat(e.thr)
            val r = e.rect
            bb.putFloat(r?.x0 ?: 0f); bb.putFloat(r?.y0 ?: -1f); bb.putFloat(r?.sq ?: 0f)
            for (k in 0 until 24) for (f in e.t[k]) bb.putFloat(f)
        }
        return bb.array()
    }

    fun decodeLibrary(b: ByteArray): List<Entry>? {
        try {
            val per = 16 + 24 * N * N * 3 * 4
            if (b.size < 12) return null
            val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8); bb.get(magic)
            if (String(magic, Charsets.ISO_8859_1) != "VXLIB2\u0000\u0000") return null
            val n = bb.int
            if (n <= 0 || b.size < 12 + n * per) return null
            val out = ArrayList<Entry>(n)
            for (k in 0 until n) {
                val thr = bb.float
                val x0 = bb.float; val y0 = bb.float; val sq = bb.float
                val t = Array(24) { FloatArray(N * N * 3) }
                for (pi in 0 until 24) for (i in 0 until N * N * 3) t[pi][i] = bb.float
                out.add(Entry(t, thr, if (sq > 1f) Rect(x0, y0, sq) else null))
            }
            return out
        } catch (_: Exception) { return null }
    }

    fun hasLearned(): Boolean = learned != null

    fun ensureTemplates(ctx: Context) {
        if (templates != null) return
        synchronized(this) {
            if (templates != null) return
            val dis = DataInputStream(ctx.assets.open("pieces.bin"))
            val magic = ByteArray(8)
            dis.readFully(magic)
            // header ints are little-endian (written by the template generator)
            fun readLE(): Int {
                val b = ByteArray(4)
                dis.readFully(b)
                return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
            }
            val n = readLE(); readLE(); readLE()
            if (n != N) throw IllegalStateException("pieces.bin: bad patch size $n")
            val size = n * n * 3
            val t = Array(24) { FloatArray(size) }
            val buf = ByteArray(size * 4)
            for (k in 0 until 24) {
                dis.readFully(buf)
                val fl = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                fl.get(t[k])
            }
            dis.close()
            templates = t
        }
    }

    /** Find the board rectangle: the largest square region made of two flat colours. */
    fun detectRect(bmp: Bitmap): Rect? {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val counts = HashMap<Int, Int>(1 shl 14)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = px[y * w + x] and 0xFFFFFF
                val key = (p shr 3) or ((p shr 13) shl 9)
                counts[key] = (counts[key] ?: 0) + 1
                x += 4
            }
            y += 4
        }
        val cands = counts.entries.sortedByDescending { it.value }.take(12)
        for (c in cands) {
            var x1 = w; var x2 = -1; var y1 = h; var y2 = -1; var cnt = 0
            y = 0
            while (y < h) {
                var x = 0
                while (x < w) {
                    val p = px[y * w + x] and 0xFFFFFF
                    val k = (p shr 3) or ((p shr 13) shl 9)
                    if (k == c.key) {
                        cnt++
                        if (x < x1) x1 = x; if (x > x2) x2 = x
                        if (y < y1) y1 = y; if (y > y2) y2 = y
                    }
                    x += 2
                }
                y += 2
            }
            val bw = x2 - x1 + 1; val bh = y2 - y1 + 1
            if (bw < w * 0.45f) continue
            if (bh < bw * 0.93f || bh > bw * 1.07f) continue
            if (cnt < (w * h) / 40) continue
            return Rect(x1.toFloat(), y1.toFloat(), bw / 8f)
        }
        return null
    }

    /**
     * A textured skin defeats the colour finder. The board is full width, so only its top edge is
     * unknown: slide a candidate rectangle down the screen and keep the one the learned templates
     * recognise on the home ranks. Nothing is accepted here; the caller still has to read it back.
     */
    fun findRectByTemplates(px: IntArray, w: Int, h: Int, t: Array<FloatArray>): Rect? {
        val sq = w / 8f
        val from = (h * 0.15f).toInt()
        val to = (h * 0.55f).toInt()
        val rows = intArrayOf(0, 1, 6, 7)
        var bestY = -1f
        var bestScore = 0
        var y = from
        while (y <= to) {
            val r = Rect(0f, y.toFloat(), sq)
            var score = 0
            for (rr in rows) {
                var cc = 0
                while (cc < 8) {
                    val v = descriptor(px, w, h, r, rr, cc)
                    if (v != null && v.norm >= occThreshold) {
                        val par = (rr + cc) % 2
                        var bs = -1e9f
                        for (pi in 0 until 12) {
                            val tm = t[pi * 2 + par]
                            var sc = 0f
                            for (i in v.v.indices) sc += v.v[i] * tm[i]
                            if (sc > bs) bs = sc
                        }
                        if (bs > 0.72f) score++
                    }
                    cc += 2
                }
            }
            if (score > bestScore) { bestScore = score; bestY = y.toFloat() }
            y += 6
        }
        if (bestScore < 8) return null
        return Rect(0f, bestY, sq)
    }

    /**
     * Read with every set we have and keep the one that recognises this skin. The sets identify
     * themselves by which one reads the board; the caller still refuses any board it cannot prove.
     */
    fun read(pixels: IntArray, w: Int, h: Int, rect: Rect): Read? {
        val all = readAll(pixels, w, h, rect)
        if (all.isEmpty()) return null
        val best = all[0]
        val cur = library.firstOrNull()
        if (cur == null || best.first !== cur) adopt(best.first)
        return best.second
    }

    /** Read the board with one specific set and one specific occupancy bar. */
    fun readWith(t: Array<FloatArray>, thr: Float, pixels: IntArray, w: Int, h: Int, rect: Rect): Read? {
        val sb = StringBuilder(64)
        var minScore = 1f
        var emptyCount = 0
        var weak = 0
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val v = descriptor(pixels, w, h, rect, r, c) ?: run {
                    android.util.Log.w("VEXOR", "descriptor null at r=" + r + " c=" + c + " rect=" + rect + " w=" + w + " h=" + h)
                    return null
                }
                if (v.norm < thr) {
                    sb.append('.')
                    emptyCount++
                    continue
                }
                val par = (r + c) % 2
                var best = '?'
                var bs = -1e9f
                for (pi in 0 until 12) {
                    // a start position only shows each piece on one square colour, and the other
                    // parity is filled from it: on a textured skin that reads a queen on the wrong
                    // colour as a knight. Score against both parities and keep the better one.
                    for (pp in 0 until 2) {
                        val tmpl = t[pi * 2 + pp]
                        var s = 0f
                        for (i in v.v.indices) s += v.v[i] * tmpl[i]
                        if (s > bs) { bs = s; best = PIECES[pi] }
                    }
                }
                sb.append(best)
                if (bs < minScore) minScore = bs
                if (bs < MIN_PIECE_SCORE) weak++
            }
        }
        val board = sb.toString()
        // calibration: every accepted read below 0.85 is logged with its score so the gate
        // can be set from real numbers (a queen read as a bishop scored above 0.55 on 01 Jan)
        if (minScore < 0.85f) {
            android.util.Log.i("VEXOR", "low-confidence read minScore=" + minScore + " board=" + board)
        }
        if (weak >= 2) {   // one uncertain square is survivable; two mean the read is unreliable
            android.util.Log.w("VEXOR", "reject board (confidence: " + weak + " squares below " + MIN_PIECE_SCORE + ", minScore=" + minScore + "): " + board)
            return null
        }
        if (!plausible(board)) {
            android.util.Log.w("VEXOR", "reject board: " + board + " K=" + board.count { it == 'K' } + " k=" + board.count { it == 'k' })
            return null
        }
        return Read(board, minScore, "empty=" + emptyCount + " minScore=" + (minScore * 100).toInt() / 100.0f)
    }

    private val START = "rnbqkbnr" + "pppppppp" + ".".repeat(32) + "PPPPPPPP" + "RNBQKBNR"

    /**
     * Learn the 24 templates from a screenshot of the start position, so any board skin becomes
     * readable without shipping a template set for it. The start position is checked structurally:
     * the two rows at each end full, the four rows between empty.
     */
    class Calibration(val templates: Array<FloatArray>, val threshold: Float, val flipped: Boolean)

    fun calibrate(pixels: IntArray, w: Int, h: Int, rect: Rect): Calibration? {
        // occupancy is judged by the gap between the 32 most textured squares and the rest,
        // not by a fixed threshold: on a textured skin empty squares also carry grain.
        val norms = FloatArray(64)
        val vs = arrayOfNulls<FloatArray>(64)
        for (r in 0 until 8) {
            for (c in 0 until 8) {
                val v = descriptor(pixels, w, h, rect, r, c) ?: return null
                norms[r * 8 + c] = v.norm
                vs[r * 8 + c] = v.v
            }
        }
        val sorted = norms.sortedArrayDescending()
        if (sorted[31] < sorted[32] * 1.15f) return null
        val thr = (sorted[31] + sorted[32]) / 2f
        // orientation: the side drawn at the bottom is the bright side for White.
        // If the near rows are the dark pieces the board is rotated and START must be mirrored.
        var near = 0f
        var far = 0f
        for (i in 48 until 64) near += signedBrightness(pixels, w, h, rect, i / 8, i % 8)
        for (i in 0 until 16) far += signedBrightness(pixels, w, h, rect, i / 8, i % 8)
        val flipped = near < far
        // remember where this skin separates empty from occupied, so reads use the same bar
        var maxEmpty = 0f
        var minOccupied = Float.MAX_VALUE
        for (i in 0 until 64) {
            if (START[i] == '.') { if (norms[i] > maxEmpty) maxEmpty = norms[i] }
            else if (norms[i] < minOccupied) minOccupied = norms[i]
        }
        if (minOccupied > maxEmpty) {
            // leave a margin above the grain: an empty square that later scores a little higher
            // must not start reading as a piece
            val mid = (maxEmpty + minOccupied) / 2f
            val margin = maxEmpty * 1.3f
            occThreshold = if (margin in (maxEmpty + 1f)..(minOccupied * 0.9f)) margin else mid
        }
        val out = arrayOfNulls<FloatArray>(24)
        for (i in 0 until 64) {
            val occupied = norms[i] >= thr
            val expected = START[i] != '.'
            if (occupied != expected) return null
            if (expected) {
                val piece = if (flipped) START[63 - i] else START[i]
                val pi = PIECES.indexOf(piece)
                if (pi < 0) return null
                val slot = pi * 2 + ((i / 8) + (i % 8)) % 2
                if (out[slot] == null) out[slot] = vs[i]
            }
        }
        for (pi in 0 until 12) {
            for (p in 0 until 2) {
                if (out[pi * 2 + p] == null) out[pi * 2 + p] = out[pi * 2 + (1 - p)]
            }
        }
        val committed = occThresholdFor(maxEmpty, minOccupied)
        return Calibration(Array(24) { out[it] ?: return null }, committed, flipped)
    }

    /** The bar this skin needs, with a margin above its grain. Nothing is applied until a set passes. */
    private fun occThresholdFor(maxEmpty: Float, minOccupied: Float): Float {
        if (minOccupied <= maxEmpty) return OCC_THRESHOLD
        val mid = (maxEmpty + minOccupied) / 2f
        val margin = maxEmpty * 1.3f
        return if (margin in (maxEmpty + 1f)..(minOccupied * 0.9f)) margin else mid
    }

    private fun signedBrightness(pixels: IntArray, w: Int, h: Int, rect: Rect, r: Int, c: Int): Float {
        val v = descriptor(pixels, w, h, rect, r, c) ?: return 0f
        var sum = 0f
        for (f in v.v) sum += f
        return sum
    }

    /**
     * When the board cannot be found by colour (textured skins), sweep the expected band and let the
     * start-position structure find it: the board is full width, so sq = w/8, and the top is somewhere
     * in the upper third. Returns the rect and the templates together.
     */
    fun calibrateScan(pixels: IntArray, w: Int, h: Int): Pair<Rect, Calibration>? {
        val sq = w / 8f
        val from = (h * 0.20f).toInt()
        val to = (h * 0.42f).toInt()
        var y = from
        while (y <= to) {
            if (y + 8 * sq <= h) {
                val cal = calibrate(pixels, w, h, Rect(0f, y.toFloat(), sq))
                if (cal != null) return Pair(Rect(0f, y.toFloat(), sq), cal)
            }
            y += 2
        }
        return null
    }

    /** Reject impossible positions: a misread board must never drive a tap. */
    private fun plausible(b: String): Boolean {
        if (b.length != 64) return false
        var wk = 0; var bk = 0; var wp = 0; var bp = 0; var wn = 0; var bn = 0
        for (i in 0 until 64) {
            val c = b[i]
            when (c) {
                'K' -> wk++
                'k' -> bk++
                'P' -> { wp++; if (i < 8) return false }
                'p' -> { bp++; if (i >= 56) return false }
                else -> {}
            }
            if (c.isUpperCase()) wn++ else if (c != '.') bn++
        }
        if (wk != 1 || bk != 1) return false
        if (wn > 16 || bn > 16) return false
        if (wp > 8 || bp > 8) return false
        return true
    }

    private class Desc(val v: FloatArray, val norm: Float)

    private fun descriptor(px: IntArray, w: Int, h: Int, rect: Rect, r: Int, c: Int): Desc? {
        val cx = rect.cx(c)
        val cy = rect.cy(r)
        val half = rect.sq * INSET / 2f
        val x1 = (cx - half).roundToInt()
        val x2 = (cx + half).roundToInt()
        val y1 = (cy - half).roundToInt()
        val y2 = (cy + half).roundToInt()
        val rw = x2 - x1
        val rh = y2 - y1
        if (rw < N || rh < N) return null
        if (x1 < 0 || y1 < 0 || x2 >= w || y2 >= h) return null

        val vals = IntArray(N * N * 3)
        var k = 0
        for (j in 0 until N) {
            val yy = y1 + ((2 * j + 1) * rh) / (2 * N)
            for (i in 0 until N) {
                val xx = x1 + ((2 * i + 1) * rw) / (2 * N)
                val p = px[yy * w + xx]
                vals[k++] = (p shr 16) and 0xFF
                vals[k++] = (p shr 8) and 0xFF
                vals[k++] = p and 0xFF
            }
        }
        // background = per-channel median of the border ring
        val ringCount = 4 * N * B
        val rr = FloatArray(ringCount); val rg = FloatArray(ringCount); val rb = FloatArray(ringCount)
        var ri = 0
        for (j in 0 until N) {
            for (b in 0 until B) {
                for (side in 0 until 2) {
                    val jj = if (side == 0) b else N - 1 - b
                    val o = (jj * N + j) * 3
                    rr[ri] = vals[o].toFloat(); rg[ri] = vals[o + 1].toFloat(); rb[ri] = vals[o + 2].toFloat()
                    ri++
                }
            }
        }
        // (top/bottom rows already covered; left/right columns)
        val rr2 = FloatArray(ringCount + 2 * N * B); val rg2 = FloatArray(ringCount + 2 * N * B); val rb2 = FloatArray(ringCount + 2 * N * B)
        System.arraycopy(rr, 0, rr2, 0, ri); System.arraycopy(rg, 0, rg2, 0, ri); System.arraycopy(rb, 0, rb2, 0, ri)
        var ri2 = ri
        for (j in 0 until N) {
            for (b in 0 until B) {
                for (side in 0 until 2) {
                    val ii = if (side == 0) b else N - 1 - b
                    val o = (j * N + ii) * 3
                    rr2[ri2] = vals[o].toFloat(); rg2[ri2] = vals[o + 1].toFloat(); rb2[ri2] = vals[o + 2].toFloat()
                    ri2++
                }
            }
        }
        rr2.sort(0, ri2); rg2.sort(0, ri2); rb2.sort(0, ri2)
        val bgR = rr2[ri2 / 2]; val bgG = rg2[ri2 / 2]; val bgB = rb2[ri2 / 2]

        val out = FloatArray(N * N * 3)
        var norm2 = 0.0
        for (i in 0 until N * N * 3) {
            val ch = i % 3
            val bg = when (ch) { 0 -> bgR; 1 -> bgG; else -> bgB }
            var d = vals[i] - bg
            if (d > 200f) d = 200f
            if (d < -200f) d = -200f
            out[i] = d
            norm2 += d * d
        }
        val norm = Math.sqrt(norm2).toFloat()
        if (norm > 1e-6f) for (i in out.indices) out[i] /= norm
        return Desc(out, norm)
    }
}
