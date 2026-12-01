package app.booth.audio

import app.booth.audio.BleedAlign.Event
import app.booth.audio.BleedAlign.EventKind
import app.booth.audio.DelayMap.Segment
import app.booth.model.SAMPLE_RATE
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * The delay map of a take from what the phone itself reports, for when the microphone cannot hear the beat
 * (Bluetooth headphones). Pure: numbers in, numbers out (docs/bluetooth-recording.md, "Headphones").
 *
 * While recording, the engine compares the playback and capture hardware clocks five times a second; each reading
 * says which timeline frame was sounding when the take's first sample was captured. If the output's delay grows
 * by Δ during the take (the link re-buffers, playback stalls), later readings come out Δ lower. So
 *
 *     lag(t) = (startFrame − reading(t)) − offset
 *
 * where `startFrame` is the engine's placement (the median of the first readings) and `offset` is the correction
 * measured once for these headphones (the click test), in the sense of the app's offset: positive = place later.
 * What the phone does not report at all stays invisible here; that is what the click test is for.
 */
object ReportedDelay {
    /** [atFrame]: how far into the take the reading was made; [estimate]: timeline frame of the take's first sample. */
    data class Sample(val atFrame: Long, val estimate: Double)

    data class Result(
        /** False: too few readings to say anything; [segments] is then the single placement by [offset]. */
        val usable: Boolean,
        val segments: List<Segment>,
        val events: List<Event>,
        /** Smoothed reported delay change: seconds into the take → ms relative to the start. */
        val track: List<Pair<Double, Double>>,
        /** How much single readings scatter around the smoothed curve (ms, 90th percentile). */
        val noiseMs: Double,
    ) {
        val jumps: Int get() = events.count { it.kind == EventKind.JUMP }
        val maxJumpMs: Double get() = events.filter { it.kind == EventKind.JUMP }.maxOfOrNull { abs(it.ms) } ?: 0.0
        /** Change of the reported delay from the first stretch to the last that jumps do not explain (ms). */
        val driftMs: Double get() = events.filter { it.kind == EventKind.DRIFT }.sumOf { it.ms }
    }

    const val MIN_SAMPLES = 10
    private const val SMOOTH = 5 // readings (1 s)
    private const val HOLD = 3 // a change has to last this many readings (0.6 s)

    /**
     * @param offsetFrames the route's correction (positive = later), as the unaligned placement adds it
     * @param routeChanges take frames at which Android moved playback to another device: always a new stretch
     * @param stepMs smallest change of the reported delay that starts a new stretch
     * @param jumpMs from this size a change is called a jump, below it drift
     */
    fun analyse(
        samples: List<Sample>, startFrame: Long, frames: Long, offsetFrames: Int,
        routeChanges: List<Long> = emptyList(), stepMs: Double = 5.0, jumpMs: Double = 12.0,
    ): Result {
        val flat = listOf(Segment(0, -offsetFrames))
        if (samples.size < MIN_SAMPLES) return Result(false, flat, emptyList(), emptyList(), 0.0)
        val n = samples.size
        val d = DoubleArray(n) { startFrame - samples[it].estimate } // frames; positive = the beat sounds later
        val m = DoubleArray(n) { k ->
            val lo = maxOf(0, k - SMOOTH / 2); val hi = minOf(n - 1, k + SMOOTH / 2)
            d.copyOfRange(lo, hi + 1).also { it.sort() }.let { it[it.size / 2] }
        }
        val noise = DoubleArray(n) { abs(d[it] - m[it]) }.also { it.sort() }[(n * 9) / 10] * 1000.0 / SAMPLE_RATE
        val step = stepMs * SAMPLE_RATE / 1000
        fun levelFrom(k: Int): Double = m.copyOfRange(k, minOf(n, k + SMOOTH)).also { it.sort() }.let { it[it.size / 2] }

        // the engine's placement is the median of the first readings: that is delay 0 by definition
        var level = 0.0
        val segs = arrayListOf(Segment(0, level.roundToInt() - offsetFrames))
        val events = ArrayList<Event>()
        val changes = routeChanges.sorted().toMutableList()
        var run = 0
        var k = 0
        while (k < n) {
            val routed = changes.isNotEmpty() && samples[k].atFrame >= changes[0]
            val off = abs(m[k] - level) >= step
            run = if (off && (run == 0 || (m[k] - level) * (m[k - 1] - level) > 0)) run + 1 else if (off) 1 else 0
            if (routed || run >= HOLD) {
                val first = if (routed) k else k - run + 1
                val at = if (routed) changes.removeAt(0).also { while (changes.isNotEmpty() && changes[0] <= samples[k].atFrame) changes.removeAt(0) } else samples[first].atFrame
                val next = levelFrom(first)
                val ms = (next - level) * 1000.0 / SAMPLE_RATE
                if (next.roundToInt() != level.roundToInt() && at > 0 && at < frames) {
                    segs.add(Segment(at, next.roundToInt() - offsetFrames))
                    events.add(Event(if (routed || abs(ms) >= jumpMs) EventKind.JUMP else EventKind.DRIFT, at, ms))
                }
                level = next
                run = 0
            }
            k++
        }
        val track = (0 until n).map { samples[it].atFrame.toDouble() / SAMPLE_RATE to (m[it] * 1000.0 / SAMPLE_RATE * 10).roundToLong() / 10.0 }
        return Result(true, DelayMap.normalise(segs, frames), events, track, noise)
    }

    /** One line for the screen: "Bluetooth delay as the phone reports it: steady" / "…: 2 jumps up to 38 ms, corrected". */
    fun summary(r: Result): String {
        val parts = ArrayList<String>()
        if (r.jumps > 0) parts += if (r.jumps == 1) "1 jump of ${r.maxJumpMs.roundToInt()} ms" else "${r.jumps} jumps up to ${r.maxJumpMs.roundToInt()} ms"
        if (abs(r.driftMs) >= 1) parts += "${abs(r.driftMs).roundToInt()} ms drift"
        return if (parts.isEmpty()) "steady" else parts.joinToString(", ") + ", corrected"
    }
}
