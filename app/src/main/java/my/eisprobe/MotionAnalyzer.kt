package my.eisprobe

import java.nio.ByteBuffer
import kotlin.math.*

/** Anggar gerakan imej (px) antara frame guna unjuran baris/lajur luma. */
class MotionAnalyzer(private val w: Int, private val h: Int) {
    private val w2 = w / 2
    private val h2 = h / 2
    private var pc: FloatArray? = null
    private var pr: FloatArray? = null
    private var active = false
    var sumShiftPx = 0.0; private set
    var frames = 0; private set
    var contrast = 0.0; private set
    private var sumL = 0.0; private var sumL2 = 0.0; private var n = 0L

    @Synchronized fun start() { sumShiftPx = 0.0; frames = 0; sumL = 0.0; sumL2 = 0.0; n = 0; pc = null; pr = null; active = true }
    @Synchronized fun stop() {
        active = false
        if (n > 0) { val m = sumL / n; contrast = sqrt(max(0.0, sumL2 / n - m * m)) }
    }

    @Synchronized fun onFrame(buf: ByteBuffer, rowStride: Int) {
        if (!active) return
        val cols = FloatArray(w2); val rows = FloatArray(h2)
        for (r in 0 until h2) {
            val base = r * 2 * rowStride
            var rs = 0f
            for (c in 0 until w2) {
                val v = buf.get(base + c * 2).toInt() and 0xFF
                cols[c] = cols[c] + v.toFloat(); rs = rs + v.toFloat(); sumL += v; sumL2 += v * v
            }
            rows[r] = rs
        }
        n += w2.toLong() * h2
        norm(cols, h2); norm(rows, w2)
        val ac = pc; val ar = pr
        if (ac != null && ar != null) {
            sumShiftPx += hypot(shift(ac, cols), shift(ar, rows)) * 2.0
            frames++
        }
        pc = cols; pr = rows
    }

    private fun norm(a: FloatArray, cnt: Int) {
        var m = 0f
        for (i in a.indices) { a[i] = a[i] / cnt.toFloat(); m = m + a[i] }
        m = m / a.size.toFloat()
        for (i in a.indices) a[i] = a[i] - m
    }

    private fun shift(a: FloatArray, b: FloatArray): Double {
        val m = 8; val n = a.size
        val sad = DoubleArray(2 * m + 1)
        for (s in -m..m) {
            var sum = 0.0; var cnt = 0
            for (i in max(0, -s) until min(n, n - s)) { sum += abs(a[i] - b[i + s]); cnt++ }
            sad[s + m] = sum / cnt
        }
        var bi = 0
        for (k in sad.indices) if (sad[k] < sad[bi]) bi = k
        var res = (bi - m).toDouble()
        if (bi in 1 until 2 * m) {
            val l = sad[bi - 1]; val c = sad[bi]; val r = sad[bi + 1]
            val den = l - 2 * c + r
            if (den > 1e-9) res += 0.5 * (l - r) / den
        }
        return res
    }
}
