package app.booth.model

import kotlin.math.abs

/**
 * Pure editing operations. Each returns a new [Project]; undo is a stack of these snapshots.
 * Audio files are never modified by an edit — clips only reference regions of them.
 */
object Edits {
    /** Shortest clip we allow, so a clip can always still be grabbed: 20 ms. */
    const val MIN_CLIP = (SAMPLE_RATE / 50).toLong()

    private fun Project.mapTrack(trackId: String, f: (Track) -> Track): Project =
        copy(tracks = tracks.map { if (it.id == trackId) f(it) else it })

    /** Change or (null) remove one clip; that track's comp choices are then cut to what the clips still cover. */
    private fun Project.mapClip(clipId: String, f: (Clip) -> Clip?): Project =
        copy(tracks = tracks.map { t ->
            if (t.clips.none { it.id == clipId }) t
            else t.copy(clips = t.clips.mapNotNull { if (it.id == clipId) f(it) else it }).withValidComp()
        })

    /** [clipId]'s comp choices on [t], moved by [delta] frames. */
    private fun choicesOf(t: Track, clipId: String, delta: Long = 0): List<CompRange> =
        t.comp.filter { it.clipId == clipId }.map { it.copy(start = it.start + delta, endExclusive = it.endExclusive + delta) }

    // ---- tracks ----

    fun addTrack(p: Project, name: String, kind: TrackKind, arm: Boolean): Pair<Project, Track> {
        val color = when (kind) {
            TrackKind.BEAT -> 0
            TrackKind.VOCAL -> 1 + p.tracks.count { it.kind == TrackKind.VOCAL } % 5
        }
        val t = Track(id = newId(), name = name, kind = kind, color = color)
        val np = p.copy(tracks = p.tracks + t, armedTrackId = if (arm) t.id else p.armedTrackId)
        return np to t
    }

    /** "Vocal N" with the lowest N not taken (counting from the number of vocal tracks). */
    fun nextVocalName(p: Project): String {
        val names = p.tracks.map { it.name }.toSet()
        var n = p.tracks.count { it.kind == TrackKind.VOCAL } + 1
        while ("Vocal $n" in names) n++
        return "Vocal $n"
    }

    fun renameTrack(p: Project, trackId: String, name: String): Project =
        p.mapTrack(trackId) { it.copy(name = name.trim().ifEmpty { it.name }) }

    fun deleteTrack(p: Project, trackId: String): Project {
        val tracks = p.tracks.filter { it.id != trackId }
        val armed = if (p.armedTrackId == trackId) tracks.lastOrNull { it.kind == TrackKind.VOCAL }?.id else p.armedTrackId
        return p.copy(tracks = tracks, armedTrackId = armed)
    }

    fun setMuted(p: Project, trackId: String, muted: Boolean): Project = p.mapTrack(trackId) { it.copy(muted = muted) }
    fun setSolo(p: Project, trackId: String, solo: Boolean): Project = p.mapTrack(trackId) { it.copy(solo = solo) }
    fun setGain(p: Project, trackId: String, db: Float): Project =
        p.mapTrack(trackId) { it.copy(gainDb = db.coerceIn(-60f, 12f)) }

    fun arm(p: Project, trackId: String?): Project = p.copy(armedTrackId = trackId)

    fun moveTrack(p: Project, trackId: String, delta: Int): Project {
        val i = p.tracks.indexOfFirst { it.id == trackId }
        val j = i + delta
        if (i < 0 || j < 0 || j >= p.tracks.size) return p
        val l = p.tracks.toMutableList()
        val t = l.removeAt(i)
        l.add(j, t)
        return p.copy(tracks = l)
    }

    // ---- clips ----

    /**
     * Adds [clip] on top of the track's other clips (see [Layers]), heard across all of it: comp choices under it are
     * cleared, so a new take (or a copy) really is what you hear where it lies.
     */
    fun addClip(p: Project, trackId: String, clip: Clip): Project =
        p.mapTrack(trackId) { it.copy(clips = it.clips + clip, comp = Comp.clear(it.comp, clip.start, clip.end)) }

    /** Along its own track; the clip's comp choices move with it and win over others where they land. */
    fun moveClip(p: Project, clipId: String, newStart: Long): Project {
        val (t, c) = p.findClip(clipId) ?: return p
        val s = newStart.coerceAtLeast(0)
        val mine = choicesOf(t, clipId, s - c.start)
        return p.mapTrack(t.id) { tr ->
            val others = tr.comp.filter { it.clipId != clipId }
            tr.copy(clips = tr.clips.map { if (it.id == clipId) it.copy(start = s) else it }, comp = mine.fold(others, Comp::paint)).withValidComp()
        }
    }

    fun deleteClip(p: Project, clipId: String): Project = p.mapClip(clipId) { null }

    /** Move the left edge to timeline frame [newStart], keeping the audio where it is on the timeline. */
    fun trimStart(p: Project, clipId: String, newStart: Long): Project = p.mapClip(clipId) { c ->
        val earliest = maxOf(0L, c.start - (c.offset - c.sourceFrom))
        val latest = c.end - MIN_CLIP
        val s = newStart.coerceIn(earliest, maxOf(earliest, latest))
        val d = s - c.start
        c.copy(start = s, offset = c.offset + d, length = c.length - d)
    }

    /** Move the right edge to timeline frame [newEnd]. */
    fun trimEnd(p: Project, clipId: String, newEnd: Long): Project = p.mapClip(clipId) { c ->
        val maxEnd = c.start + (c.sourceUntil - c.offset)
        val minEnd = c.start + MIN_CLIP
        val e = newEnd.coerceIn(minOf(minEnd, maxEnd), maxEnd)
        c.copy(length = e - c.start)
    }

    /** Split at timeline frame [at]. Returns the project unchanged if [at] is not safely inside the clip. */
    fun split(p: Project, clipId: String, at: Long): Pair<Project, String?> {
        val (track, c) = p.findClip(clipId) ?: return p to null
        if (at < c.start + MIN_CLIP || at > c.end - MIN_CLIP) return p to null
        val leftLen = at - c.start
        val left = c.copy(length = leftLen)
        val right = c.copy(id = newId(), start = at, offset = c.offset + leftLen, length = c.length - leftLen)
        val np = p.mapTrack(track.id) { t ->
            // a choice of the clip is cut at the split; its right part now names the right half
            val comp = t.comp.flatMap { r ->
                when {
                    r.clipId != clipId || r.endExclusive <= at -> listOf(r)
                    r.start >= at -> listOf(r.copy(clipId = right.id))
                    else -> listOf(r.copy(endExclusive = at), CompRange(at, r.endExclusive, right.id))
                }
            }
            t.copy(clips = t.clips.flatMap { if (it.id == clipId) listOf(left, right) else listOf(it) }, comp = comp).withValidComp()
        }
        return np to right.id
    }

    fun duplicate(p: Project, clipId: String): Pair<Project, String?> {
        val (track, c) = p.findClip(clipId) ?: return p to null
        val copy = c.copy(id = newId(), start = c.end)
        return addClip(p, track.id, copy) to copy.id
    }

    // ---- between tracks ----

    /**
     * Put [clipId] on track [trackId], starting at [newStart]. Moved to another track it goes on top there (it is
     * what you hear where it overlaps that track's clips); moved along its own track it keeps its place in the stack.
     */
    fun moveClipToTrack(p: Project, clipId: String, trackId: String, newStart: Long): Project {
        val (from, c) = p.findClip(clipId) ?: return p
        if (from.id == trackId) return moveClip(p, clipId, newStart)
        if (p.track(trackId) == null) return p
        val moved = c.copy(start = newStart.coerceAtLeast(0))
        // its comp choices travel with it, replacing the destination's choices only over their own bounds
        val carried = choicesOf(from, clipId, moved.start - c.start)
        return p.copy(tracks = p.tracks.map { t ->
            when (t.id) {
                from.id -> t.copy(clips = t.clips.filter { it.id != clipId }).withValidComp()
                trackId -> t.copy(clips = t.clips + moved, comp = carried.fold(t.comp, Comp::paint)).withValidComp()
                else -> t
            }
        })
    }

    /** Move [clipId] onto a new track right below its own; returns the new track's id. */
    fun moveClipToNewTrack(p: Project, clipId: String): Pair<Project, String?> {
        val (from, c) = p.findClip(clipId) ?: return p to null
        val name = if (from.kind == TrackKind.VOCAL) nextVocalName(p) else uniqueName(p, from.name)
        val (withTrack, t) = addTrack(p, name, from.kind, arm = false)
        val tracks = withTrack.tracks.filter { it.id != t.id }.toMutableList()
        tracks.add(tracks.indexOfFirst { it.id == from.id } + 1, t)
        return moveClipToTrack(withTrack.copy(tracks = tracks), clipId, t.id, c.start) to t.id
    }

    /**
     * Move every clip of track [fromId] onto track [intoId], at the same times, and remove [fromId]. The moved clips
     * keep their own order and go on top of the clips already there. If [fromId] was armed, [intoId] is armed instead.
     */
    fun mergeTrack(p: Project, fromId: String, intoId: String): Project {
        val from = p.track(fromId) ?: return p
        val into = p.track(intoId) ?: return p
        if (fromId == intoId) return p
        // the incoming clips win over their own extent, and inside it the incoming track's own choices still apply
        val tracks = p.tracks.filter { it.id != fromId }.map { t ->
            if (t.id != intoId) t
            else {
                val cleared = from.clips.fold(t.comp) { acc, c -> Comp.clear(acc, c.start, c.end) }
                t.copy(clips = t.clips + from.clips, comp = from.comp.fold(cleared, Comp::paint)).withValidComp()
            }
        }
        val armed = when {
            p.armedTrackId != fromId -> p.armedTrackId
            into.kind == TrackKind.VOCAL -> intoId
            else -> null
        }
        return p.copy(tracks = tracks, armedTrackId = armed)
    }

    /**
     * Make [clipId] the top clip of its track, so it is heard wherever it overlaps the others ("use whole take"):
     * comp choices across it are cleared too.
     */
    fun bringToTop(p: Project, clipId: String): Project {
        val (track, c) = p.findClip(clipId) ?: return p
        val comp = Comp.clear(track.comp, c.start, c.end)
        if (track.clips.last().id == clipId && comp == track.comp) return p
        return p.mapTrack(track.id) { t -> t.copy(clips = t.clips.filter { it.id != clipId } + c, comp = comp) }
    }

    // ---- comp ----

    /**
     * Hear [clipId] during timeline frames [a, b) (either order) of its track: a phrase swiped in its lane. Cut to
     * the clip's own audio; returns the project unchanged when nothing of the clip is in the range.
     */
    fun paintComp(p: Project, clipId: String, a: Long, b: Long): Project {
        val (t, c) = p.findClip(clipId) ?: return p
        val s = maxOf(minOf(a, b), c.start); val e = minOf(maxOf(a, b), c.end)
        if (e <= s) return p
        val comp = Comp.paint(t.comp, CompRange(s, e, clipId))
        return if (comp == t.comp) p else p.mapTrack(t.id) { it.copy(comp = comp) }
    }

    /** Forget every comp choice of track [trackId] in [a, b): the stacking order decides there again. */
    fun clearComp(p: Project, trackId: String, a: Long, b: Long): Project =
        p.mapTrack(trackId) { it.copy(comp = Comp.clear(it.comp, minOf(a, b), maxOf(a, b))) }

    // ---- loop ----

    /** Why [a, b) cannot be the loop of [p], in words for the editor; null when it can. */
    fun loopProblem(p: Project, a: Long, b: Long): String? = when {
        p.length <= 0 -> "Add audio to mark a loop"
        a < 0 -> "The start can't be before 0:00"
        b <= a -> "The end must be after the start"
        b - a < MIN_LOOP -> "A loop must be at least 20 ms long"
        b > p.length -> "The end is after the song ends (${formatTimeMs(p.length)})"
        else -> null
    }

    /** Set the loop to [a, b) (either order). Returns the project unchanged if the range is not valid. */
    fun setLoop(p: Project, a: Long, b: Long, enable: Boolean = false): Project {
        val s = minOf(a, b); val e = maxOf(a, b)
        if (loopProblem(p, s, e) != null) return p
        return p.copy(loopRegion = LoopRegion(s, e), loopEnabled = p.loopEnabled || enable)
    }

    fun clearLoop(p: Project): Project = p.copy(loopRegion = null, loopEnabled = false)

    /**
     * After an edit that may have shortened the song: pull the loop end back to the song's end, or remove a loop that
     * no longer fits. Applied inside the same edit, so one undo restores both.
     */
    fun normalizeLoop(p: Project): Project {
        val r = p.loopRegion ?: return if (p.loopEnabled) p.copy(loopEnabled = false) else p
        val end = minOf(r.endExclusive, p.length)
        if (loopProblem(p, r.start, end) != null) return clearLoop(p)
        return if (end != r.endExclusive) p.copy(loopRegion = LoopRegion(r.start, end)) else p
    }

    /** True when the tempo can drive a beat grid. */
    fun gridUsable(bpm: Double): Boolean = bpm.isFinite() && bpm > 0

    /**
     * Grid line [index] for one line every [beats] beats at [bpm] in 4/4 from frame zero. Each line is computed on its
     * own from zero, so rounding never accumulates; halves round to the earlier frame.
     */
    fun gridLine(index: Long, bpm: Double, beats: Int): Long {
        val x = java.math.BigDecimal(index).multiply(java.math.BigDecimal(SAMPLE_RATE * 60L * beats))
            .divide(java.math.BigDecimal(bpm), 12, java.math.RoundingMode.HALF_EVEN)
        return x.setScale(0, java.math.RoundingMode.HALF_DOWN).toLong()
    }

    /** [frame] moved to the nearest beat or bar line (ties: the earlier line); unchanged for Free or no usable tempo. */
    fun snapToGrid(frame: Long, bpm: Double, snap: LoopSnap): Long {
        if (snap == LoopSnap.FREE || !gridUsable(bpm)) return frame
        val beats = if (snap == LoopSnap.BAR) 4 else 1
        val step = SAMPLE_RATE * 60.0 * beats / bpm
        val guess = Math.round(frame / step)
        var best = frame
        var bestD = Long.MAX_VALUE
        for (i in maxOf(0L, guess - 1)..(guess + 1)) {
            val g = gridLine(i, bpm, beats)
            val d = abs(g - frame)
            if (d < bestD || (d == bestD && g < best)) { best = g; bestD = d }
        }
        return best
    }

    /** One imported file of a playlist. */
    class PlaylistItem(val file: String, val name: String, val frames: Long, val channels: Int)

    /**
     * A playlist as one new beat track: the files one after another, [gap] frames of silence between them, the first
     * at timeline 0. Beat tracks stay above the vocal tracks.
     */
    fun addPlaylist(p: Project, items: List<PlaylistItem>, gap: Long): Project {
        if (items.isEmpty()) return p
        val (np, t) = addTrack(p, if (p.tracks.none { it.name == "Playlist" }) "Playlist" else uniqueName(p, "Playlist"), TrackKind.BEAT, arm = false)
        var q = np.copy(tracks = np.tracks.filter { it.kind == TrackKind.BEAT } + np.tracks.filter { it.kind != TrackKind.BEAT })
        var at = 0L
        for (i in items) {
            q = addClip(q, t.id, Clip(newId(), i.file, i.name, at, 0, i.frames, i.frames, i.channels))
            at += i.frames + gap
        }
        return q
    }

    fun uniqueName(p: Project, base: String): String {
        val names = p.tracks.map { it.name }.toSet()
        var n = 2
        while ("$base $n" in names) n++
        return "$base $n"
    }
}

/** Bounded undo/redo history of whole-project snapshots (cheap: snapshots share structure). */
class History(private val limit: Int = 100) {
    private val undo = ArrayDeque<Project>()
    private val redo = ArrayDeque<Project>()

    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    fun push(before: Project) {
        undo.addLast(before)
        if (undo.size > limit) undo.removeFirst()
        redo.clear()
    }

    fun undo(current: Project): Project? {
        val p = undo.removeLastOrNull() ?: return null
        redo.addLast(current)
        return p
    }

    fun redo(current: Project): Project? {
        val p = redo.removeLastOrNull() ?: return null
        undo.addLast(current)
        return p
    }

    fun clear() { undo.clear(); redo.clear() }
}
