package app.booth.model

import kotlinx.serialization.Serializable
import java.util.UUID

/** Every project runs at one fixed rate. All positions and lengths are frames at this rate. */
const val SAMPLE_RATE = 48_000

fun newId(): String = UUID.randomUUID().toString().substring(0, 8)

@Serializable
enum class TrackKind { BEAT, VOCAL }

/**
 * A region of an audio file placed on the timeline.
 * [start] timeline frame, [offset] frames skipped at the head of the source, [length] frames played.
 */
@Serializable
data class Clip(
    val id: String,
    val file: String,
    val name: String,
    val start: Long,
    val offset: Long,
    val length: Long,
    val sourceFrames: Long,
    val channels: Int = 1,
    /** Set on the takes of one Record passes session (1.5): which session, and which lap (1-based). */
    val passSession: String? = null,
    val passIndex: Int? = null,
    /**
     * The frames of [file] this clip may ever show, [windowFrom, windowUntil): one lap of a passes recording, so
     * trimming a pass can never reveal the next lap. Null means the whole file, as for every other clip.
     */
    val windowFrom: Long? = null,
    val windowUntil: Long? = null,
) {
    val end: Long get() = start + length
    val sourceFrom: Long get() = windowFrom ?: 0L
    val sourceUntil: Long get() = windowUntil ?: sourceFrames
}

@Serializable
data class Track(
    val id: String,
    val name: String,
    val kind: TrackKind,
    val gainDb: Float = 0f,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val clips: List<Clip> = emptyList(),
    val color: Int = 0,
    /** Comp choices (1.6): which take is heard where, painted over the stacking order. Empty: the top clip is heard. */
    val comp: List<CompRange> = emptyList(),
) {
    val end: Long get() = clips.maxOfOrNull { it.end } ?: 0L
}

/** A take that is being written right now. Persisted before recording starts so a crash can be recovered. */
@Serializable
data class PendingTake(
    val file: String,
    val trackId: String,
    val name: String,
    val approxStart: Long,
    /** Set when the take is a Record passes session: it is cut into one take per lap when it ends (or is recovered). */
    val passes: PassSession? = null,
    /**
     * A session (1.13): what the phone played is recorded next to the microphone, into this file for this track.
     * Both start at [approxStart].
     */
    val playbackFile: String? = null,
    val playbackTrackId: String? = null,
)

/** One Record passes session: a single recording over the loop [loopStart, loopEnd), cut into one take per lap. */
@Serializable
data class PassSession(val id: String, val loopStart: Long, val loopEnd: Long)

/** The range Play repeats: timeline frames [start, endExclusive). The end frame belongs to the next pass. */
@Serializable
data class LoopRegion(val start: Long, val endExclusive: Long) {
    val length: Long get() = endExclusive - start
    operator fun contains(frame: Long): Boolean = frame >= start && frame < endExclusive
}

/** What drawing or dragging a loop edge snaps to. Typed times and clip bounds are always exact. */
@Serializable
enum class LoopSnap { FREE, BEAT, BAR }

/** Shortest loop Play accepts (20 ms). */
const val MIN_LOOP = 960L

@Serializable
data class Project(
    val id: String,
    val name: String,
    val createdAt: Long,
    val modifiedAt: Long = createdAt,
    val bpm: Double = 120.0,
    val tracks: List<Track> = emptyList(),
    val armedTrackId: String? = null,
    val takeCounter: Int = 0,
    val pendingTake: PendingTake? = null,
    /** Crossfade where a newer take starts or ends on top of older audio on its track (see [Layers]). */
    val crossfadeMs: Int = DEFAULT_CROSSFADE_MS,
    val formatVersion: Int = 1,
    // ---- format 2 (1.3): loop playback
    val loopRegion: LoopRegion? = null,
    /** Repeat [loopRegion] while playing. A saved transport preference, not an undo step. */
    val loopEnabled: Boolean = false,
    val loopSnap: LoopSnap = LoopSnap.FREE,
) {
    /** The loop Play should repeat right now, or null. */
    val activeLoop: LoopRegion? get() = loopRegion?.takeIf { loopEnabled && Edits.loopProblem(this, it.start, it.endExclusive) == null }
    val length: Long get() = tracks.maxOfOrNull { it.end } ?: 0L
    val crossfadeFrames: Long get() = maxOf(Layers.EDGE_FADE, crossfadeMs.coerceIn(0, 1000) * SAMPLE_RATE / 1000L)
    val anySolo: Boolean get() = tracks.any { it.solo }

    fun track(id: String?): Track? = tracks.firstOrNull { it.id == id }
    fun findClip(clipId: String?): Pair<Track, Clip>? {
        if (clipId == null) return null
        for (t in tracks) for (c in t.clips) if (c.id == clipId) return t to c
        return null
    }

    fun isAudible(t: Track): Boolean = !t.muted && (!anySolo || t.solo)

    fun referencedFiles(): Set<String> =
        tracks.flatMap { t -> t.clips.map { it.file } }.toSet() + listOfNotNull(pendingTake?.file, pendingTake?.playbackFile)
}

/** 10 ms, as in REAPER: long enough to blend two takes, short enough not to smear the first syllable. */
const val DEFAULT_CROSSFADE_MS = 10
val CROSSFADE_CHOICES_MS = listOf(3, 10, 25, 50)

fun dbToGain(db: Float): Float = if (db <= -60f) 0f else Math.pow(10.0, db / 20.0).toFloat()

fun framesToSeconds(frames: Long): Double = frames.toDouble() / SAMPLE_RATE
fun secondsToFrames(seconds: Double): Long = Math.round(seconds * SAMPLE_RATE)

fun formatTime(frames: Long, tenths: Boolean = true): String {
    val f = if (frames < 0) 0 else frames
    val totalTenths = f * 10 / SAMPLE_RATE
    val m = totalTenths / 600
    val s = (totalTenths / 10) % 60
    val t = totalTenths % 10
    return if (tenths) "%d:%02d.%d".format(m, s, t) else "%d:%02d".format(m, s)
}

/** m:ss.mmm (rounded to the nearest millisecond), for loop edges and typed times. */
fun formatTimeMs(frames: Long): String {
    val ms = Math.round(frames.coerceAtLeast(0) * 1000.0 / SAMPLE_RATE)
    return "%d:%02d.%03d".format(ms / 60_000, (ms / 1000) % 60, ms % 1000)
}

/**
 * Parse a typed time: "m:ss.mmm", "m:ss", "ss.mmm" or "ss" (a comma works as the decimal point too).
 * Returns the nearest frame, or null when it is not a time.
 */
fun parseTime(text: String): Long? {
    val t = text.trim().replace(',', '.')
    if (t.isEmpty()) return null
    val parts = t.split(':')
    if (parts.size > 2) return null
    val minutes = if (parts.size == 2) parts[0].toLongOrNull()?.takeIf { it >= 0 } ?: return null else 0L
    val secText = parts.last()
    if (!Regex("""\d+(\.\d*)?|\.\d+""").matches(secText)) return null
    val seconds = java.math.BigDecimal(if (secText.endsWith('.')) secText + "0" else secText)
    if (parts.size == 2 && seconds >= java.math.BigDecimal(60)) return null
    val total = seconds.add(java.math.BigDecimal(minutes * 60))
    return total.multiply(java.math.BigDecimal(SAMPLE_RATE)).setScale(0, java.math.RoundingMode.HALF_UP).toLong()
}
