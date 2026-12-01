package app.booth.model

/**
 * Record passes (1.5): one continuous recording over the loop [A, B) is cut into one take per lap. Every take points
 * at the same, unmodified WAV file, each with its own window of that file, so trimming one lap never reveals another.
 */
object LoopPasses {
    /** Shorter loops are refused for passes (a 20 ms loop would make 50 takes a second). Rehearsal allows 20 ms. */
    const val MIN_LOOP = SAMPLE_RATE / 4L
    /** Most laps one session keeps; recording stops at this many. */
    const val MAX_PASSES = 1000
    /** A WAV's sizes are 32-bit: a mono 24-bit file holds at most this many frames (about 8 hours at 48 kHz). */
    const val WAV_MAX_FRAMES = (0xFFFFFFFFL - 1024) / 3

    /** Where a session stops by itself: after [MAX_PASSES] laps, or before the file outgrows a WAV. */
    fun frameLimit(loop: LoopRegion): Long = minOf(MAX_PASSES * loop.length, WAV_MAX_FRAMES)

    /** Why the loop of [p] can't be recorded over in passes, or null. */
    fun problem(p: Project): String? {
        val r = p.loopRegion ?: return "Mark a loop first"
        Edits.loopProblem(p, r.start, r.endExclusive)?.let { return it }
        if (r.length < MIN_LOOP) return "The loop is too short to record passes (at least 0.25 s)"
        return null
    }

    /**
     * The takes of a session. [u] is the timeline frame (unwrapped: A + time since the session started at A) of the
     * file's first frame, with every timing correction applied; [n] the file's frames. For each lap k, the captured
     * frames [u, u+n) that fall inside [A + kL, A + (k+1)L) become a clip at A + (x − A − kL), offset x − u.
     * The first take that has audio from before A owns it as trim handle (its window starts at file frame 0).
     *
     * Returned in stacking order (last = heard): laps in order, except that the newest complete lap goes on top,
     * so a partial last lap lies just below it, one tap away. With no complete lap, the latest partial is on top.
     */
    fun split(s: PassSession, file: String, takeName: String, u: Long, n: Long, channels: Int = 1): List<Clip> {
        val a = s.loopStart; val l = s.loopEnd - s.loopStart
        if (n <= 0 || l <= 0) return emptyList()
        if (u + n <= a) { // everything was sung before the loop started: keep it, on the straight timeline
            val off = maxOf(0L, -u)
            return listOf(Clip("${s.id}-pre", file, "$takeName (before the loop)", u + off, off, n - off, n, channels, passSession = s.id))
        }
        val clips = ArrayList<Clip>()
        val kFirst = maxOf(0L, Math.floorDiv(u - a, l))
        val kLast = Math.floorDiv(u + n - 1 - a, l)
        var full = -1
        for (k in kFirst..kLast) {
            val x = maxOf(u, a + k * l); val y = minOf(u + n, a + (k + 1) * l)
            if (y <= x) continue
            val idx = (k + 1).toInt()
            val complete = y - x == l
            val from = if (clips.isEmpty() && u < a) 0L else x - u
            clips.add(
                Clip(
                    "${s.id}-p$idx", file, if (complete) "$takeName.$idx" else "$takeName.$idx partial",
                    start = a + (x - a - k * l), offset = x - u, length = y - x, sourceFrames = n, channels = channels,
                    passSession = s.id, passIndex = idx, windowFrom = from, windowUntil = y - u,
                ),
            )
            if (complete) full = clips.size - 1
        }
        if (full >= 0 && full != clips.size - 1) clips.add(clips.removeAt(full))
        return clips
    }

    /**
     * [split] for a session whose timing changed on the way (Bluetooth, 1.8): [map] lists, in file order, from which
     * file frame which [u] holds (see [split]). Every lap is cut and placed as the stretch that holds most of it says,
     * so a lap stays one take; where the timing changed between two laps, their windows overlap or leave out the few
     * frames of the change. With one stretch this is exactly [split].
     */
    fun splitMapped(s: PassSession, file: String, takeName: String, n: Long, map: List<Pair<Long, Long>>, channels: Int = 1): List<Clip> {
        if (map.isEmpty()) return emptyList()
        if (map.size == 1) return split(s, file, takeName, map[0].second, n, channels)
        val l = s.loopEnd - s.loopStart
        val best = java.util.TreeMap<Int, Pair<Clip, Long>>()
        for ((i, m) in map.withIndex()) {
            val from = m.first
            val until = if (i + 1 < map.size) map[i + 1].first else n
            for (c in split(s, file, takeName, m.second, n, channels)) {
                val idx = c.passIndex ?: continue
                val share = minOf(c.offset + c.length, until) - maxOf(c.offset, from)
                if (share > 0 && share > (best[idx]?.second ?: 0L)) best[idx] = c to share
            }
        }
        if (best.isEmpty()) return split(s, file, takeName, map[0].second, n, channels)
        val clips = ArrayList(best.values.map { it.first })
        val full = clips.indexOfLast { it.length == l }
        if (full >= 0 && full != clips.size - 1) clips.add(clips.removeAt(full))
        return clips
    }

    /** Laps of a split, for the message after Stop: complete ones and partial ones. */
    fun counts(clips: List<Clip>, s: PassSession): Pair<Int, Int> {
        val l = s.loopEnd - s.loopStart
        val laps = clips.filter { it.passIndex != null }
        return laps.count { it.length == l } to laps.count { it.length != l }
    }
}
