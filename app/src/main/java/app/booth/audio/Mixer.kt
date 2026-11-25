package app.booth.audio

import app.booth.model.Clip
import app.booth.model.CompRange
import app.booth.model.Layers
import app.booth.model.Piece
import app.booth.model.Project
import app.booth.model.Track
import app.booth.model.dbToGain

/**
 * Renders the project to interleaved stereo float. The same code feeds live playback and every export,
 * so what you hear in the app is what lands in the exported files.
 *
 * Each track plays its [Layers.pieces]: where clips overlap, only the top (newest) one is heard.
 *
 * Not thread-safe: use one instance per thread.
 */
class Mixer(private val sources: SourceCache) {
    private var tmpL = FloatArray(0)
    private var tmpR = FloatArray(0)
    private class Cached(val clips: List<Clip>, val comp: List<CompRange>, val crossfade: Long, val pieces: List<Piece>)
    /** Pieces per track, recomputed only when that track's clip list or comp (both immutable) or the crossfade changes. */
    private val cache = HashMap<String, Cached>()

    private fun piecesOf(t: Track, crossfade: Long): List<Piece> {
        cache[t.id]?.let { if (it.clips === t.clips && it.comp === t.comp && it.crossfade == crossfade) return it.pieces }
        return Layers.pieces(t, crossfade).also { cache[t.id] = Cached(t.clips, t.comp, crossfade, it) }
    }

    /**
     * Fill [out] (interleaved stereo, [frames] frames from frame [dst]) with timeline frames starting at [start].
     * Only that slice of [out] is touched, so a loop can render the end and the start of its range into one block.
     * @param onlyTrack render just this track (for stems); mute/solo are then ignored.
     * @param applyGain apply track volume.
     */
    fun render(
        project: Project,
        start: Long,
        frames: Int,
        out: FloatArray,
        onlyTrack: String? = null,
        applyGain: Boolean = true,
        dst: Int = 0,
    ) {
        java.util.Arrays.fill(out, dst * 2, (dst + frames) * 2, 0f)
        if (tmpL.size < frames) { tmpL = FloatArray(frames); tmpR = FloatArray(frames) }
        val end = start + frames
        for (t in project.tracks) {
            if (onlyTrack != null) { if (t.id != onlyTrack) continue } else if (!project.isAudible(t)) continue
            val gain = if (applyGain) dbToGain(t.gainDb) else 1f
            if (gain == 0f) continue
            for (p in piecesOf(t, project.crossfadeFrames)) {
                if (p.end <= start || p.start >= end) continue
                mixPiece(p, start, frames, gain, out, dst)
            }
        }
    }

    private fun mixPiece(p: Piece, start: Long, frames: Int, gain: Float, out: FloatArray, dst: Int) {
        val src = sources.get(p.clip.file) ?: return
        val from = maxOf(start, p.start)
        val to = minOf(start + frames, p.end)
        val n = (to - from).toInt()
        if (n <= 0) return
        val outOff = (from - start).toInt() + dst
        val inPiece = from - p.start
        src.read(p.offset + inPiece, n, tmpL, tmpR, 0)
        val needsFade = inPiece < p.fadeIn || (p.length - (inPiece + n)) < p.fadeOut
        var o = outOff * 2
        if (!needsFade) {
            for (i in 0 until n) {
                out[o++] += tmpL[i] * gain
                out[o++] += tmpR[i] * gain
            }
        } else {
            for (i in 0 until n) {
                val g = gain * Layers.gainAt(p, inPiece + i)
                out[o++] += tmpL[i] * g
                out[o++] += tmpR[i] * g
            }
        }
    }
}
