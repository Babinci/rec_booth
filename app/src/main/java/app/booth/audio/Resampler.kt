package app.booth.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Streaming band-limited (windowed-sinc) sample-rate converter for one channel.
 * Used once at import to bring a beat to the project rate; quality matters more than speed here.
 */
class Resampler(private val inRate: Int, private val outRate: Int) {
    private val zeroCrossings = 16
    private val phases = 512
    private val scale = min(1.0, outRate.toDouble() / inRate) * 0.96 // cutoff relative to input Nyquist
    private val half = Math.ceil(zeroCrossings / scale).toInt()
    private val table: FloatArray // (phases + 1) rows x (2 * half) taps
    private val taps = 2 * half

    // history: we need input samples [center - half + 1, center + half]
    private var hist = FloatArray(8192 + taps)
    private var histLen = 0
    private var histStart = 0L // absolute input index of hist[0]
    private var outIndex = 0L
    private val step = inRate.toDouble() / outRate
    private var primed = false

    init {
        table = FloatArray((phases + 1) * taps)
        for (p in 0..phases) {
            val frac = p.toDouble() / phases
            var sum = 0.0
            for (k in 0 until taps) {
                // tap k corresponds to input index floor(x) - half + 1 + k; distance from x:
                val d = (k - half + 1) - frac
                val x = d * scale
                val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
                val w = d / half
                val window = if (abs(w) >= 1.0) 0.0 else 0.42 + 0.5 * cos(PI * w) + 0.08 * cos(2 * PI * w) // Blackman
                val v = sinc * window * scale
                table[p * taps + k] = v.toFloat()
                sum += v
            }
            // normalise DC gain to exactly 1 for every phase
            if (sum != 0.0) for (k in 0 until taps) table[p * taps + k] = (table[p * taps + k] / sum).toFloat()
        }
    }

    private fun ensure(extra: Int) {
        if (histLen + extra > hist.size) {
            val n = FloatArray(maxOf(hist.size * 2, histLen + extra))
            System.arraycopy(hist, 0, n, 0, histLen)
            hist = n
        }
    }

    /** Feed [count] input samples; appends produced output to [out] via [emit]. */
    fun process(input: FloatArray, offset: Int, count: Int, emit: (Float) -> Unit) {
        if (!primed) {
            // pretend there were `half` zero samples before the start so output index 0 lines up with input index 0
            primed = true
            histStart = -half.toLong()
            histLen = half
        }
        ensure(count)
        System.arraycopy(input, offset, hist, histLen, count)
        histLen += count
        drain(emit, false)
    }

    /** Flush the tail (pads with silence) so the output length is round(inFrames * outRate / inRate). */
    fun finish(totalIn: Long, emit: (Float) -> Unit) {
        if (!primed) return
        ensure(taps + 2)
        java.util.Arrays.fill(hist, histLen, histLen + taps + 2, 0f)
        histLen += taps + 2
        val wanted = Math.round(totalIn * outRate.toDouble() / inRate)
        while (outIndex < wanted) {
            if (!produceOne(emit)) break
        }
    }

    private fun drain(emit: (Float) -> Unit, @Suppress("UNUSED_PARAMETER") flush: Boolean) {
        while (produceOne(emit)) { /* keep going */ }
        // drop consumed history
        val x = outIndex * step
        val firstNeeded = floor(x).toLong() - half + 1
        val drop = (firstNeeded - histStart).toInt()
        if (drop > 4096) {
            System.arraycopy(hist, drop, hist, 0, histLen - drop)
            histLen -= drop
            histStart += drop
        }
    }

    private fun produceOne(emit: (Float) -> Unit): Boolean {
        val x = outIndex * step
        val ix = floor(x).toLong()
        val first = ix - half + 1
        val h0 = (first - histStart).toInt()
        if (h0 + taps > histLen) return false
        val fp = (x - ix) * phases
        val p = fp.toInt()
        val a = (fp - p).toFloat()
        val r0 = p * taps
        val r1 = r0 + taps
        var acc = 0f
        for (k in 0 until taps) {
            val c = table[r0 + k] + (table[r1 + k] - table[r0 + k]) * a
            acc += hist[h0 + k] * c
        }
        emit(acc)
        outIndex++
        return true
    }
}
