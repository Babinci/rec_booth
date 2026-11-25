package app.booth.audio

import app.booth.model.LoopRegion
import kotlin.math.PI
import kotlin.math.cos

/**
 * Loop arithmetic for playback, kept free of Android so it can be tested exactly.
 *
 * An output epoch that starts at source frame S inside the loop [A, B) plays, at output offset n, the source frame
 * `A + floorMod(S - A + n, B - A)`. Without a loop (or with S outside it) it plays `S + n`.
 */
object LoopMath {
    /** De-click fade at the seam: 2 ms each side, at most a quarter of the loop. */
    const val FADE = 96

    fun sourceAt(start: Long, n: Long, loop: LoopRegion?): Long =
        if (loop == null || start !in loop) start + n else loop.start + Math.floorMod(start - loop.start + n, loop.length)

    fun fadeFrames(loop: LoopRegion): Int = minOf(FADE.toLong(), loop.length / 4).toInt()

    /**
     * Gain of the rehearsal envelope at source frame [p] inside [loop]: a raised-cosine rise from 0 over the first
     * frames after A and a fall to 0 over the last frames before B; 1 in between. Playback only; never exported.
     */
    fun envelope(p: Long, loop: LoopRegion): Float {
        val f = fadeFrames(loop)
        if (f <= 0) return 1f
        var g = 1.0
        val fromA = p - loop.start
        val toB = loop.endExclusive - 1 - p
        if (fromA < f) g *= 0.5 - 0.5 * cos(PI * fromA / f)
        if (toB < f) g *= 0.5 - 0.5 * cos(PI * toB / f)
        return g.toFloat()
    }
}

/**
 * Fills output blocks from the timeline, wrapping at the loop end inside the same block as often as needed.
 * [render] writes `frames` stereo frames of timeline audio starting at `start` into `out` from frame `dst` on.
 */
class LoopRenderer(private val render: (start: Long, frames: Int, out: FloatArray, dst: Int) -> Unit) {
    /**
     * Render [frames] frames into [out] (interleaved stereo) starting at source frame [cursor].
     * With a [loop], a cursor outside it starts at the loop start. Returns the source frame that comes next.
     */
    fun fill(cursor: Long, loop: LoopRegion?, frames: Int, out: FloatArray): Long {
        if (loop == null) {
            render(cursor, frames, out, 0)
            return cursor + frames
        }
        var pos = if (cursor in loop) cursor else loop.start
        var done = 0
        while (done < frames) {
            val n = minOf((frames - done).toLong(), loop.endExclusive - pos).toInt()
            render(pos, n, out, done)
            applyEnvelope(pos, n, loop, out, done)
            pos += n
            done += n
            if (pos >= loop.endExclusive) pos = loop.start
        }
        return pos
    }

    private fun applyEnvelope(pos: Long, n: Int, loop: LoopRegion, out: FloatArray, dst: Int) {
        val f = LoopMath.fadeFrames(loop)
        val headEnd = loop.start + f      // frames before this fade in
        val tailStart = loop.endExclusive - f // frames from this fade out
        if (pos >= headEnd && pos + n <= tailStart) return
        for (i in 0 until n) {
            val p = pos + i
            if (p >= headEnd && p < tailStart) continue
            val g = LoopMath.envelope(p, loop)
            val o = (dst + i) * 2
            out[o] *= g; out[o + 1] *= g
        }
    }
}

/**
 * From output frame [out] on, playback plays timeline frame [start] onwards, wrapping inside [loop] when there is one.
 * [seek] marks a user jump: the playhead shows the new place at once instead of after the queued audio has drained.
 */
class PlayEpoch(val out: Long, val start: Long, val loop: LoopRegion?, val seek: Boolean, val tag: Int = 0) {
    /** Timeline frame (inside the loop while it repeats) heard at output frame [f] (f >= out). */
    fun wrapped(f: Double): Long = LoopMath.sourceAt(start, (f - out).toLong(), loop)
    /** Straight-line timeline coordinate of output frame [f]: what a take is aligned with. */
    fun unwrapped(f: Double): Double = start + (f - out)

    companion object {
        /**
         * Timeline frame heard at output frame [f], given recent epochs oldest first: the epoch that frame was
         * rendered in maps it, so queued audio from before a loop switch still shows where it really is.
         */
        fun audible(epochs: List<PlayEpoch>, f: Double): Long {
            for (i in epochs.indices.reversed()) {
                val e = epochs[i]
                if (e.out <= f) return e.wrapped(f)
                if (e.seek) return e.start
            }
            return epochs.first().start
        }
    }
}
