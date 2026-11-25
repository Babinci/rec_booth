package app.booth.model

/**
 * Clips on one track may overlap. A track's clip list is its stacking order: later clips lie on top, and where
 * clips overlap only the top one is heard. A new take is appended, so it covers whatever it was recorded over;
 * the audio underneath is kept, and is heard again as soon as the newer clip is trimmed, moved or deleted.
 *
 * Moving, trimming, splitting and nudging within the track never change the order. New clips (takes, copies) and
 * clips moved over from another track go on top; "put on top" ([Edits.bringToTop]) is the only other way to reorder.
 */

/**
 * A stretch of [clip]'s audio file that is heard: timeline frames [start, end), with linear fades of [fadeIn] / [fadeOut]
 * frames. At a crossfade it may run a few ms past the clip's own edge, into audio hidden under a newer clip.
 */
data class Piece(val clip: Clip, val start: Long, val end: Long, val fadeIn: Long, val fadeOut: Long) {
    val length: Long get() = end - start
    /** Frame of the clip's audio file that plays at [start]. */
    val offset: Long get() = clip.offset + (start - clip.start)
}

object Layers {
    /** Short fade at every edge so cuts never click, and the shortest crossfade: 3 ms. */
    const val EDGE_FADE = SAMPLE_RATE * 3L / 1000

    /** Clip number [index] (in the track's list) is the top one during timeline frames [start, end). */
    data class Span(val index: Int, val start: Long, val end: Long)

    /**
     * Which clip is heard where: the stacking order, then the [comp] choices laid over it (each inside its own clip).
     * Non-overlapping spans sorted by time; neighbouring spans of the same clip are joined.
     */
    fun visible(clips: List<Clip>, comp: List<CompRange>): List<Span> {
        val stack = visible(clips)
        if (comp.isEmpty()) return stack
        val index = HashMap<String, Int>(clips.size * 2).also { m -> clips.forEachIndexed { i, c -> m[c.id] = i } }
        val chosen = comp.mapNotNull { r ->
            val i = index[r.clipId] ?: return@mapNotNull null
            val c = clips[i]
            val s = maxOf(r.start, c.start); val e = minOf(r.endExclusive, c.end)
            if (e > s) Span(i, s, e) else null
        }
        val out = ArrayList<Span>(stack.size + 2 * chosen.size)
        for (s in stack) {
            var from = s.start
            for (r in chosen) {
                if (r.end <= from || r.start >= s.end) continue
                if (r.start > from) out.add(Span(s.index, from, r.start))
                from = maxOf(from, r.end)
            }
            if (from < s.end) out.add(Span(s.index, from, s.end))
        }
        out.addAll(chosen)
        out.sortBy { it.start }
        val merged = ArrayList<Span>(out.size)
        for (s in out) {
            val last = merged.lastOrNull()
            if (last != null && last.index == s.index && last.end == s.start) merged[merged.size - 1] = Span(s.index, last.start, s.end)
            else merged.add(s)
        }
        return merged
    }

    /** Where each clip is on top, as non-overlapping spans sorted by time. Fully covered clips have none. */
    fun visible(clips: List<Clip>): List<Span> {
        var spans = ArrayList<Span>()
        clips.forEachIndexed { k, c ->
            if (c.length <= 0) return@forEachIndexed
            val next = ArrayList<Span>(spans.size + 2)
            for (s in spans) {
                if (s.end <= c.start || s.start >= c.end) { next.add(s); continue }
                if (s.start < c.start) next.add(Span(s.index, s.start, c.start))
                if (s.end > c.end) next.add(Span(s.index, c.end, s.end))
            }
            next.add(Span(k, c.start, c.end))
            spans = next
        }
        spans.sortBy { it.start }
        return spans
    }

    /** Parts of [span] under which some other clip of the track is hidden, merged and sorted. */
    fun hiddenUnder(clips: List<Clip>, span: Span): List<Pair<Long, Long>> {
        val parts = clips.withIndex()
            .filter { (j, c) -> j != span.index && c.start < span.end && c.end > span.start }
            .map { (_, c) -> maxOf(c.start, span.start) to minOf(c.end, span.end) }
            .sortedBy { it.first }
        val merged = ArrayList<Pair<Long, Long>>()
        for (p in parts) {
            val last = merged.lastOrNull()
            if (last != null && p.first <= last.second) merged[merged.size - 1] = last.first to maxOf(last.second, p.second)
            else merged.add(p)
        }
        return merged
    }

    /**
     * What the track actually plays: the visible spans, with fades chosen so that every join is clean.
     *
     *  - Two pieces that continue the same audio (the halves of an unmoved split) join without any fade.
     *  - Where a newer clip starts or ends on top of an older one, the older clip carries on under the newer one
     *    for [crossfade] frames and the two crossfade (linear, complementary: the sum stays at full level). The
     *    crossfade lies inside the newer clip's edges, so the newer clip begins and ends exactly where it is drawn;
     *    it is shortened if the newer clip or the older audio is too short for it.
     *  - Every other edge gets a short fade ([EDGE_FADE]) inside the piece.
     *
     * Playback, the mix, the stems and the REAPER / DAWproject item layout are all built from this list,
     * so what you hear in the app is what every export contains.
     */
    fun pieces(clips: List<Clip>, crossfade: Long = EDGE_FADE, comp: List<CompRange> = emptyList()): List<Piece> {
        val spans = visible(clips, comp)
        val n = spans.size
        if (n == 0) return emptyList()
        val start = LongArray(n) { spans[it].start }
        val end = LongArray(n) { spans[it].end }
        val fin = LongArray(n)
        val fout = LongArray(n)
        fun clip(i: Int) = clips[spans[i].index]
        fun len(i: Int) = spans[i].end - spans[i].start
        fun inner(i: Int) = minOf(EDGE_FADE, len(i) / 2).coerceAtLeast(1)

        for (i in 0 until n) {
            if (i == 0 || spans[i - 1].end != spans[i].start) fin[i] = inner(i)
            if (i == n - 1 || spans[i + 1].start != spans[i].end) fout[i] = inner(i)
        }
        for (b in 1 until n) {
            val a = b - 1
            if (spans[a].end != spans[b].start) continue
            val ca = clip(a)
            val cb = clip(b)
            val at = spans[b].start
            val srcA = ca.offset + (at - ca.start)
            val srcB = cb.offset + (at - cb.start)
            // how much of the same audio carries on past the join (on A's side) or leads up to it (on B's side),
            // in any clip of the track: the clip itself, or e.g. the other half of a split hidden underneath
            // (only clips with the same window of the file count: one lap of a passes recording never lends another its audio)
            val ahead = clips.maxOf { k -> if (k.file == ca.file && k.sourceFrom == ca.sourceFrom && k.start <= at && at < k.end && k.offset + (at - k.start) == srcA) k.end - at else 0L }
            val behind = clips.maxOf { k -> if (k.file == cb.file && k.sourceFrom == cb.sourceFrom && k.start < at && at <= k.end && k.offset + (at - k.start) == srcB) at - k.start else 0L }
            when {
                ca.file == cb.file && srcA == srcB -> { fout[a] = 0; fin[b] = 0 }
                ahead > 0 -> { // the older audio on the left continues under the newer one: crossfade into it
                    val l = minOf(crossfade, ahead, len(b) / 2).coerceAtLeast(1)
                    end[a] = at + l; fout[a] = l; fin[b] = l
                }
                behind > 0 -> { // the older audio on the right already runs under the newer one: crossfade out of it
                    val l = minOf(crossfade, behind, len(a) / 2).coerceAtLeast(1)
                    start[b] = at - l; fin[b] = l; fout[a] = l
                }
                else -> { fout[a] = inner(a); fin[b] = inner(b) }
            }
        }
        return List(n) { Piece(clip(it), start[it], end[it], fin[it], fout[it]) }
    }

    // ---- takes: the clips of one track that compete for the same moment ----

    /** Clips of the track that have audio at timeline frame [frame], in stacking order (the last one is heard). */
    fun takesAt(clips: List<Clip>, frame: Long): List<Clip> = clips.filter { it.length > 0 && frame >= it.start && frame < it.end }

    /** The clip heard at [frame], if any: the one chosen in the [comp] there, otherwise the top one. */
    fun heardAt(clips: List<Clip>, frame: Long, comp: List<CompRange> = emptyList()): Clip? =
        Comp.at(comp, frame)?.let { id -> clips.firstOrNull { it.id == id && frame >= it.start && frame < it.end } } ?: takesAt(clips, frame).lastOrNull()

    /** What track [t] plays (see [pieces]), its comp included. */
    fun pieces(t: Track, crossfade: Long): List<Piece> = pieces(t.clips, crossfade, t.comp)

    /**
     * The moment a take list for clip [clipId] is about: [playhead] when it lies where the clip overlaps another clip,
     * otherwise the first frame of the clip that another clip also covers. Null when nothing overlaps the clip.
     * Only clips that really share this one frame are offered together: A over B over C is not one group unless all
     * three cover the same moment.
     */
    fun takeAnchor(clips: List<Clip>, clipId: String, playhead: Long): Long? {
        val c = clips.firstOrNull { it.id == clipId } ?: return null
        val others = clips.filter { it.id != clipId && it.length > 0 && it.start < c.end && it.end > c.start }
        if (others.isEmpty()) return null
        if (playhead >= c.start && playhead < c.end && others.any { playhead >= it.start && playhead < it.end }) return playhead
        return others.minOf { maxOf(it.start, c.start) }
    }

    /** Timeline frames [start, end) that every one of [takes] covers (they all cover one shared frame, so it is not empty). */
    fun commonSpan(takes: List<Clip>): Pair<Long, Long> = takes.maxOf { it.start } to takes.minOf { it.end }

    /** True if some clip added after [clipId] on the same track overlaps it, so part of it is not heard. */
    fun isCovered(clips: List<Clip>, clipId: String): Boolean {
        val i = clips.indexOfFirst { it.id == clipId }
        if (i < 0) return false
        val c = clips[i]
        return (i + 1 until clips.size).any { clips[it].start < c.end && clips[it].end > c.start }
    }

    /** Gain of [piece] at frame [i] of the piece (0-based). Fade-ins and fade-outs of equal length sum to exactly 1. */
    fun gainAt(piece: Piece, i: Long): Float {
        var g = 1f
        if (piece.fadeIn > 0 && i < piece.fadeIn) g *= (i + 0.5f) / piece.fadeIn
        val fromEnd = piece.length - 1 - i
        if (piece.fadeOut > 0 && fromEnd < piece.fadeOut) g *= (fromEnd + 0.5f) / piece.fadeOut
        return g
    }
}
