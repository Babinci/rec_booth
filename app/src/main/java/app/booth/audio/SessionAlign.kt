package app.booth.audio

import app.booth.model.SAMPLE_RATE
import kotlin.math.abs

/**
 * A long recording is lined up in pieces of [CHUNK] (ten minutes), so memory does not grow with its length, and the
 * pieces' delay maps are joined into one here. Pure.
 *
 * A piece where the music was not found (a pause, a quiet song) adds nothing: the delay before it carries on. Where
 * two neighbouring pieces disagree by no more than [mergeFrames] the earlier delay carries on as well, so slow drift
 * shows as a new stretch only once it has grown past that.
 */
object SessionAlign {
    const val CHUNK = 10L * 60 * SAMPLE_RATE
    /** A last piece shorter than this is analysed together with the one before it. */
    const val MIN_TAIL = 30L * SAMPLE_RATE

    class Piece(val from: Long, val frames: Long, val result: BleedAlign.Result)

    /** [from, length) of each piece for a recording of [frames] frames. */
    fun pieces(frames: Long, chunk: Long = CHUNK, minTail: Long = MIN_TAIL): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        var f = 0L
        while (f < frames) {
            val rest = frames - f
            val n = if (rest - chunk < minTail) rest else chunk
            out.add(f to n); f += n
        }
        return out
    }

    fun stitch(pieces: List<Piece>, mergeFrames: Int = SAMPLE_RATE / 500, jumpMs: Double = 12.0): BleedAlign.Result {
        val heard = pieces.filter { it.result.heard && it.result.segments.isNotEmpty() }
        if (heard.isEmpty()) return BleedAlign.Result.NOT_HEARD
        if (pieces.size == 1) return pieces[0].result
        val segments = ArrayList<DelayMap.Segment>()
        val events = ArrayList<BleedAlign.Event>()
        val track = ArrayList<Pair<Double, Double>>()
        var drift = 0.0
        for (p in heard) {
            for ((i, s) in p.result.segments.withIndex()) {
                if (segments.isEmpty()) { segments.add(DelayMap.Segment(0, s.lagFrames)); continue }
                val last = segments.last()
                if (i == 0) {
                    // the seam between two pieces
                    val d = s.lagFrames - last.lagFrames
                    if (abs(d) <= mergeFrames) continue
                    val ms = d * 1000.0 / SAMPLE_RATE
                    val kind = if (abs(ms) >= jumpMs) BleedAlign.EventKind.JUMP else BleedAlign.EventKind.DRIFT
                    if (kind == BleedAlign.EventKind.DRIFT) drift += ms
                    events.add(BleedAlign.Event(kind, p.from, ms))
                    segments.add(DelayMap.Segment(p.from, s.lagFrames))
                } else if (s.lagFrames != last.lagFrames) segments.add(DelayMap.Segment(p.from + s.fromFrame, s.lagFrames))
            }
            for (e in p.result.events) events.add(e.copy(atFrame = e.atFrame + p.from))
            val t0 = p.from.toDouble() / SAMPLE_RATE
            for ((t, ms) in p.result.track) track.add(t0 + t to ms)
            drift += p.result.driftMs
        }
        val total = pieces.sumOf { it.frames }.coerceAtLeast(1)
        val pnrs = heard.map { it.result.pnr }.sorted()
        return BleedAlign.Result(
            heard = true,
            segments = DelayMap.normalise(segments, total),
            events = events.sortedBy { it.atFrame },
            latencyMs = heard.first().result.latencyMs,
            coverage = pieces.sumOf { it.result.coverage * it.frames } / total,
            pnr = pnrs[pnrs.size / 2],
            track = track,
            driftMs = drift,
            weak = heard.all { it.result.weak },
        )
    }

    /** Drift is followed in steps of this size (2 ms), so the voice is never more than half of it off. */
    const val DRIFT_STEP = SAMPLE_RATE / 500
    /** At most this many steps for drift in one take; a faster drift gets larger steps. */
    const val MAX_DRIFT_STEPS = 150

    /**
     * The microphone and the phone audio are two recordings on two clocks; when the clocks run at slightly different
     * rates, the delay between them grows steadily (100 ppm = 6 ms a minute). [BleedAlign] sees that as a staircase
     * of 5 ms steps found one by one in noisy measurements, and only where music plays.
     *
     * Here the rate is estimated from the whole take: between jumps, the measured delay is one straight line per
     * stretch, all with the same slope (the median slope of pairs of measurements at least 20 s apart, which a few
     * wrong windows do not move). If that describes the measurements (90 % within [fitMs]), the delay map is rebuilt
     * from the lines: the same jumps, with sizes free of drift, and between them a step of [DRIFT_STEP] each time the
     * line has moved that far, also through pauses in the music. Otherwise the result is returned as it was.
     */
    fun followDrift(r: BleedAlign.Result, frames: Long, fitMs: Double = 2.5): BleedAlign.Result {
        if (!r.heard || r.weak || r.track.size < 40 || frames <= 0) return r
        val sr = SAMPLE_RATE.toDouble()
        val jumps = r.events.filter { it.kind == BleedAlign.EventKind.JUMP && it.atFrame > 0 && it.atFrame < frames }.sortedBy { it.atFrame }
        val bounds = jumps.map { it.atFrame / sr }
        fun stretchOf(t: Double): Int { var k = 0; while (k < bounds.size && bounds[k] <= t) k++; return k }
        // measurements next to a jump belong to neither side for sure
        val pts = r.track.filter { (t, _) -> bounds.none { abs(it - t) < 2.5 } }.map { Triple(it.first, it.second, stretchOf(it.first)) }
        if (pts.size < 30) return r
        val stride = maxOf(1, pts.size / 400)
        val sub = pts.filterIndexed { i, _ -> i % stride == 0 }
        val slopes = ArrayList<Double>()
        for (i in sub.indices) for (j in i + 1 until sub.size) {
            if (sub[i].third != sub[j].third) continue
            val dt = sub[j].first - sub[i].first
            if (dt >= 20.0) slopes.add((sub[j].second - sub[i].second) / dt)
        }
        if (slopes.size < 30) return r
        slopes.sort()
        val slope = slopes[slopes.size / 2] // ms per second
        val n = bounds.size + 1
        val level = DoubleArray(n) { k ->
            val v = pts.filter { it.third == k }.map { it.second - slope * it.first }.sorted()
            if (v.isNotEmpty()) v[v.size / 2] else {
                // a stretch too short to hold a measurement of its own: what the staircase had in its middle
                val a = if (k == 0) 0.0 else bounds[k - 1]; val b = if (k < bounds.size) bounds[k] else frames / sr
                val mid = (a + b) / 2
                r.lagAt((mid * sr).toLong()) * 1000.0 / sr - slope * mid
            }
        }
        val miss = pts.map { abs(it.second - (level[it.third] + slope * it.first)) }.sorted()
        if (miss[(miss.size * 9) / 10] > fitMs) return r
        val ppm = slope * 1000.0
        val total = slope * frames / sr // ms over the take
        if (abs(total) * sr / 1000.0 < DRIFT_STEP) return r // too little to tell from measuring noise: nothing to follow
        val step = maxOf(DRIFT_STEP.toDouble(), abs(total) * sr / 1000.0 / MAX_DRIFT_STEPS)
        val perFrame = slope / 1000.0 // frames of delay per frame of take
        val segments = ArrayList<DelayMap.Segment>()
        val events = ArrayList<BleedAlign.Event>()
        for (k in 0 until n) {
            val a = if (k == 0) 0L else jumps[k - 1].atFrame
            val b = if (k < jumps.size) jumps[k].atFrame else frames
            val at0 = level[k] * sr / 1000.0 + perFrame * a // delay in frames where the stretch begins
            segments.add(DelayMap.Segment(a, Math.round(at0).toInt()))
            if (k > 0) events.add(jumps[k - 1].copy(ms = level[k] - level[k - 1]))
            var m = 1
            while (true) {
                val f = a + Math.ceil((m - 0.5) * step / abs(perFrame)).toLong()
                if (f >= b) break
                segments.add(DelayMap.Segment(f, Math.round(at0 + Math.signum(perFrame) * m * step).toInt()))
                m++
            }
        }
        events.addAll(r.events.filter { it.kind == BleedAlign.EventKind.DROPOUT })
        return r.copy(
            segments = DelayMap.normalise(segments, frames), events = events.sortedBy { it.atFrame },
            latencyMs = level[0], driftMs = total, driftPpm = ppm,
        )
    }
}
