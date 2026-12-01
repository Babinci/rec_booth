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
    val TOTAL = POSITIONS[CLICKS - 1] + SAMPLE_RATE + SAMPLE_RATE / 4
    /** Largest delay (either way) the test can measure. */
    const val RANGE_MS = 900 // Bluetooth headphones can leave several hundred ms unreported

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

    /** Where the click pattern was found in a recording. */
    class Located(
        /** All of it: enough clicks, and they agree. */
        val ok: Boolean,
        /** The clicks are this many frames later than expected (mean of the clicks that agree). */
        val lagFrames: Double,
        val spreadMs: Double,
        val detected: Int,
        /** Clicks were found but at delays that do not agree with each other. */
        val uneven: Boolean,
    )

    /**
     * Finds the pattern in [recording] (mono). Click k is expected at recording frame `clickPosition(k) + base`; the
     * one delay at which all clicks line up is searched from [minLag] to [maxLag] frames after that.
     */
    fun locate(recording: FloatArray, base: Long, minLag: Int, maxLag: Int): Located {
        val t = template()
        val expected = LongArray(CLICKS) { clickPosition(it) + base }
        val none = Located(false, 0.0, 0.0, 0, false)

        // 1. Matched filter over the whole recording (rectified), so each click becomes one sharp peak.
        val n = recording.size - TEMPLATE
        if (n <= 0) return none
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
        // No single click counts for more than three times what "clearly there" takes, so one loud knock in the
        // recording (a pop, a hand on the microphone) cannot outweigh the twelve clicks.
        val cap = (floor * 24).toFloat()
        var bestLag = 0; var bestScore = -1.0
        for (lag in minLag..maxLag) {
            var score = 0.0
            for (e in expected) { val at = e + lag; if (at >= 0 && at < n) score += minOf(corr[at.toInt()], cap) }
            if (score > bestScore) { bestScore = score; bestLag = lag }
        }
        if (floor <= 0.0 || bestScore / CLICKS < floor * 6) return none

        // 3. Each click on its own, near that delay: how many are really there, and how much do they wander?
        val near = SAMPLE_RATE / 100 // 10 ms
        val at = ArrayList<Long>(); val lags = ArrayList<Int>()
        for (e in expected) {
            var best = 0f; var bestAt = -1L
            for (f in maxOf(0L, e + bestLag - near)..minOf(n - 1L, e + bestLag + near)) if (corr[f.toInt()] > best) { best = corr[f.toInt()]; bestAt = f }
            if (bestAt >= 0 && best > floor * 8) { at.add(e); lags.add((bestAt - e).toInt()) }
        }
        if (lags.size < CLICKS / 2) return Located(false, 0.0, 0.0, lags.size, false)
        // Player and recorder may run at slightly different rates, so over the 4.3 s of the pattern the delay creeps
        // (1.3 ms at 300 ppm): the clicks are judged against a line, its slope the median over all pairs and never
        // more than 1500 ppm, and the delay reported is the line's value in the middle of the pattern.
        val slopes = ArrayList<Double>()
        for (a in lags.indices) for (b in a + 1 until lags.size) slopes.add((lags[b] - lags[a]).toDouble() / (at[b] - at[a]))
        val slope = slopes.sorted()[slopes.size / 2].coerceIn(-0.0015, 0.0015)
        val mid = (expected.first() + expected.last()) / 2
        val flat = lags.indices.map { lags[it] - slope * (at[it] - mid) }.sorted()
        val median = flat[flat.size / 2]
        val core = flat.filter { abs(it - median) < SAMPLE_RATE / 500 } // within 2 ms of the median
        if (core.size < CLICKS * 2 / 3) return Located(false, 0.0, 0.0, core.size, true)
        return Located(true, core.average(), (core.last() - core.first()) * 1000.0 / SAMPLE_RATE, core.size, false)
    }

    /**
     * @param recording the recorded take (mono)
     * @param takeStart timeline frame the engine assigned to the take's first sample (no user offset applied)
     */
    fun analyse(recording: FloatArray, takeStart: Long): Result {
        val range = SAMPLE_RATE * RANGE_MS / 1000
        val l = locate(recording, -takeStart, -range, range)
        if (l.uneven) {
            return Result(false, 0.0, 0.0, l.detected,
                "The clicks arrived at uneven delays, so there is no single correction to apply. This usually means the audio route is unstable (Bluetooth, or a device that was just connected). Try again.")
        }
        if (!l.ok) return unheard(l.detected)
        return Result(true, l.lagFrames * 1000.0 / SAMPLE_RATE, l.spreadMs, l.detected, "")
    }

    /**
     * The delay of an output for phone-audio sessions (1.14): the clicks were played by rec_booth like any player
     * plays music, captured as phone audio and heard by the microphone (a headphone held against it).
     *
     * @param capture the phone-audio recording of the test (mono mix)
     * @param mic the microphone recording of the test
     * @param micStart timeline frame of the microphone recording's first sample, with the capture's first at [origin]
     * @return the microphone hears a sound this long after the phone-audio track holds it; [Located.ok] false: why
     */
    fun captureLag(capture: FloatArray, mic: FloatArray, micStart: Long, origin: Long = 0): Pair<Located, Located?> {
        // in the capture the clicks are a digital copy: found wherever they are
        val c = locate(capture, 0, -FIRST_CLICK.toInt(), capture.size)
        if (!c.ok) return c to null
        val base = origin + Math.round(c.lagFrames) - micStart
        return c to locate(mic, base, CAPTURE_MIN_MS * SAMPLE_RATE / 1000, CAPTURE_MAX_MS * SAMPLE_RATE / 1000)
    }
    /** The delays the phone-audio test can tell apart: a window of 1.5 s. */
    const val CAPTURE_MIN_MS = -100
    const val CAPTURE_MAX_MS = 1400

    private fun unheard(found: Int) = Result(false, 0.0, 0.0, found,
        "Could not hear the test clicks clearly ($found of $CLICKS). Turn the volume up and hold one headphone (or earbud) right against the microphone, in a quiet room.")
}
