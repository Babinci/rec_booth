package app.booth.model

import kotlinx.serialization.Serializable

/**
 * A comp choice (1.6): during timeline frames [start, endExclusive) of its track, clip [clipId] is heard, whatever lies
 * on top of it. Outside every choice the track's stacking order decides, as before. Choices never change audio files.
 */
@Serializable
data class CompRange(val start: Long, val endExclusive: Long, val clipId: String) {
    val length: Long get() = endExclusive - start
}

/**
 * The comp of one track: a list of [CompRange]s, kept in one valid form by every edit — sorted, not overlapping,
 * each inside its own clip's audio, neighbours with the same clip merged, and only clips of that track.
 */
object Comp {
    /** [ranges] in valid form for a track with [clips]. A later range wins where two overlap (as painting does). */
    fun normalize(clips: List<Clip>, ranges: List<CompRange>): List<CompRange> {
        if (ranges.isEmpty()) return ranges
        val byId = clips.associateBy { it.id }
        var out: List<CompRange> = emptyList()
        for (r in ranges) {
            val c = byId[r.clipId] ?: continue
            val s = maxOf(r.start, c.start); val e = minOf(r.endExclusive, c.end)
            if (e > s) out = paint(out, CompRange(s, e, r.clipId))
        }
        return out
    }

    /** [ranges] with [r] laid over them: it replaces only what it intersects; neighbours with the same clip merge. */
    fun paint(ranges: List<CompRange>, r: CompRange): List<CompRange> {
        if (r.endExclusive <= r.start) return ranges
        return merge((clear(ranges, r.start, r.endExclusive) + r).sortedBy { it.start })
    }

    /** [ranges] with nothing chosen in [a, b); a choice across an edge is shortened or split in two. */
    fun clear(ranges: List<CompRange>, a: Long, b: Long): List<CompRange> {
        if (b <= a || ranges.none { it.start < b && it.endExclusive > a }) return ranges
        val out = ArrayList<CompRange>(ranges.size + 1)
        for (x in ranges) {
            if (x.endExclusive <= a || x.start >= b) { out.add(x); continue }
            if (x.start < a) out.add(x.copy(endExclusive = a))
            if (x.endExclusive > b) out.add(x.copy(start = b))
        }
        return out
    }

    private fun merge(sorted: List<CompRange>): List<CompRange> {
        val out = ArrayList<CompRange>(sorted.size)
        for (x in sorted) {
            val last = out.lastOrNull()
            if (last != null && last.clipId == x.clipId && last.endExclusive == x.start) out[out.size - 1] = last.copy(endExclusive = x.endExclusive)
            else out.add(x)
        }
        return out
    }

    /** The clip chosen at [frame], if a choice covers it. */
    fun at(ranges: List<CompRange>, frame: Long): String? = ranges.firstOrNull { frame >= it.start && frame < it.endExclusive }?.clipId
}

/** The track with its comp put back in valid form (after its clips changed). */
fun Track.withValidComp(): Track = if (comp.isEmpty()) this else Comp.normalize(clips, comp).let { if (it == comp) this else copy(comp = it) }
