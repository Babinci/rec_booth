package app.booth.audio

/**
 * The delay map of a take and what it means for the timeline: integer arithmetic only, no audio, no Android, no
 * floating point. This is the part of the Bluetooth alignment that is stated as invariants in
 * docs/bluetooth-recording.md ("The time map") and checked by `DelayMapTest`; it is written to be easy to mirror in a
 * proof assistant.
 *
 * All positions are frames at the project rate. A take is a file of `frames` frames, f = 0 until frames.
 */
object DelayMap {
    /** From take frame [fromFrame] on, the microphone lags the engine's estimate by [lagFrames]. */
    data class Segment(val fromFrame: Long, val lagFrames: Int)

    /** A stretch of the take file [from, until) whose first frame belongs at timeline frame [start]. */
    data class Placement(val start: Long, val from: Long, val until: Long) {
        val length: Long get() = until - from
        val end: Long get() = start + length
    }

    /**
     * A well-formed map for a take of [frames] frames: the first segment starts at 0, starts strictly increase, all
     * lie inside the take, and neighbours differ in lag. Segments that break this are dropped or merged (a later
     * segment at or before an earlier one's start is dropped; equal neighbours merge). An empty input stays empty.
     */
    fun normalise(segments: List<Segment>, frames: Long): List<Segment> {
        val out = ArrayList<Segment>()
        for (s in segments) {
            if (out.isEmpty()) { out.add(Segment(0, s.lagFrames)); continue }
            val last = out[out.size - 1]
            if (s.fromFrame <= last.fromFrame || s.fromFrame >= frames) continue
            if (s.lagFrames == last.lagFrames) continue
            out.add(s)
        }
        return out
    }

    fun wellFormed(segments: List<Segment>, frames: Long): Boolean {
        if (segments.isEmpty()) return true
        if (segments[0].fromFrame != 0L) return false
        for (i in 1 until segments.size) {
            if (segments[i].fromFrame <= segments[i - 1].fromFrame || segments[i].fromFrame >= frames) return false
            if (segments[i].lagFrames == segments[i - 1].lagFrames) return false
        }
        return true
    }

    /** Lag in force at take frame [frame] (0 for an empty map). */
    fun lagAt(segments: List<Segment>, frame: Long): Int =
        segments.lastOrNull { it.fromFrame <= frame }?.lagFrames ?: segments.firstOrNull()?.lagFrames ?: 0

    /**
     * Where the stretches of a take go. [nominalStart] is the timeline frame the engine gave the take's first frame.
     * Take frame f belongs at `nominalStart + f − lag(f)`; every frame that is kept is put exactly there.
     *
     * Where the delay grew by d, the next stretch would begin before the previous one ends: its first frames, as many
     * as would overlap, are left out. Where it shrank there is a gap. Frames that would land before timeline 0 are
     * left out. So the kept frames keep their order on the timeline and never play on top of each other.
     */
    fun place(segments: List<Segment>, nominalStart: Long, frames: Long): List<Placement> {
        val out = ArrayList<Placement>()
        for ((i, s) in segments.withIndex()) {
            var from = s.fromFrame
            val until = if (i + 1 < segments.size) segments[i + 1].fromFrame else frames
            var start = nominalStart + from - s.lagFrames
            if (out.isNotEmpty()) {
                val prevEnd = out[out.size - 1].end
                if (start < prevEnd) { from += prevEnd - start; start = prevEnd }
            }
            if (start < 0) { from -= start; start = 0 }
            if (until - from > 0) out.add(Placement(start, from, until))
        }
        return out
    }

    /** Timeline frame of take frame [frame], or null if that frame was left out. */
    fun timelineOf(placements: List<Placement>, frame: Long): Long? =
        placements.firstOrNull { frame >= it.from && frame < it.until }?.let { it.start + (frame - it.from) }
}
