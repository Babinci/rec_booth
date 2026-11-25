package app.booth.audio

import app.booth.model.SAMPLE_RATE
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Loop-back timing test: a train of short noise bursts is played as if it were a beat and recorded as if it
 * were a take, through the real playback/record path. Where the bursts land in the recording, relative to where
 * the engine *thinks* they are, is the residual error that the recording offset has to cancel.
 */
object Calibration {
    const val CLICKS = 12
    val FIRST_CLICK = (SAMPLE_RATE * 0.8).toLong()
    /** Uneven gaps (ms): no shifted copy of the pattern lines up with itself, so the delay cannot be mistaken for a neighbouring click. */
    private val GAPS_MS = intArrayOf(370, 410, 330, 450, 390, 350, 430, 310, 470, 360, 400)
    private val POSITIONS = LongArray(CLICKS).also { p ->
        p[0] = FIRST_CLICK
        for (k in 1 until CLICKS) p[k] = p[k - 1] + GAPS_MS[k - 1] * SAMPLE_RATE / 1000L
    }
    const val TEMPLATE = 384 // 8 ms burst
    val TOTAL = POSITIONS[CLICKS - 1] + SAMPLE_RATE / 2
    /** Largest delay (either way) the test can measure. */
    const val RANGE_MS = 400

    fun template(): FloatArray {
        val rnd = Random(7)
        return FloatArray(TEMPLATE) { i ->
            val w = 0.5 - 0.5 * cos(2 * PI * i / (TEMPLATE - 1))
            ((rnd.nextFloat() * 2f - 1f) * w * 0.8).toFloat()
        }
    }

    fun clickPosition(k: Int): Long = POSITIONS[k]

    fun writeSignal(file: File) {
        val t = template()
        val x = FloatArray(TOTAL.toInt())
        for (k in 0 until CLICKS) System.arraycopy(t, 0, x, clickPosition(k).toInt(), TEMPLATE)
        WavWriter(file, SAMPLE_RATE, 1, 24).use { it.write(x, 0, x.size) }
    }

    data class Result(
        val ok: Boolean,
        /** Bursts arrived this many ms later (+) or earlier (−) than the engine placed them, with no offset applied. */
        val residualMs: Double,
        val spreadMs: Double,
        val detected: Int,
        val message: String,
    )

    /**
     * @param recording the recorded take (mono)
     * @param takeStart timeline frame the engine assigned to the take's first sample (no user offset applied)
     */
    fun analyse(recording: FloatArray, takeStart: Long): Result {
        val t = template()
        val range = SAMPLE_RATE * RANGE_MS / 1000
        val expected = IntArray(CLICKS) { (clickPosition(it) - takeStart).toInt() }

        // 1. Matched filter over the whole take (rectified), so each click becomes one sharp peak.
        val n = recording.size - TEMPLATE
        if (n <= 0) return unheard(0)
        val corr = FloatArray(n)
        for (s in 0 until n) {
            var c = 0f
            for (i in 0 until TEMPLATE) c += recording[s + i] * t[i]
            corr[s] = abs(c)
        }
        var floor = 0.0
        for (v in corr) floor += v
        floor /= n

        // 2. One delay for the whole pattern: the lag at which all clicks line up at once.
        var bestLag = 0; var bestScore = -1.0
        for (lag in -range..range) {
            var score = 0.0
            for (e in expected) { val at = e + lag; if (at in 0 until n) score += corr[at] }
            if (score > bestScore) { bestScore = score; bestLag = lag }
        }
        if (floor <= 0.0 || bestScore / CLICKS < floor * 6) return unheard(0)

        // 3. Each click on its own, near that delay: how many are really there, and how much do they wander?
        val near = SAMPLE_RATE / 100 // 10 ms
        val lags = ArrayList<Int>()
        for (e in expected) {
            var best = 0f; var bestAt = -1
            for (at in maxOf(0, e + bestLag - near)..minOf(n - 1, e + bestLag + near)) if (corr[at] > best) { best = corr[at]; bestAt = at }
            if (bestAt >= 0 && best > floor * 8) lags.add(bestAt - e)
        }
        if (lags.size < CLICKS / 2) return unheard(lags.size)
        val sorted = lags.sorted()
        val median = sorted[sorted.size / 2]
        val core = sorted.filter { abs(it - median) < SAMPLE_RATE / 500 } // within 2 ms of the median
        if (core.size < CLICKS * 2 / 3) {
            return Result(false, 0.0, 0.0, core.size,
                "The clicks arrived at uneven delays, so there is no single correction to apply. This usually means the audio route is unstable (Bluetooth, or a device that was just connected). Try again.")
        }
        val mean = core.average()
        val spread = (core.last() - core.first()) * 1000.0 / SAMPLE_RATE
        return Result(true, mean * 1000.0 / SAMPLE_RATE, spread, core.size, "")
    }

    private fun unheard(found: Int) = Result(false, 0.0, 0.0, found,
        "Could not hear the test clicks clearly ($found of $CLICKS). Turn the volume up and hold one headphone right against the microphone, in a quiet room.")
}
