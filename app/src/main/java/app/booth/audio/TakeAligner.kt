package app.booth.audio

import app.booth.model.LoopRegion
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.math.min

/**
 * Runs [BleedAlign] on a finished take: reads the take, renders what the engine was playing against it (the same
 * mixer as playback), and measures the delay between the two.
 */
object TakeAligner {
    /** Longer takes are placed by the engine's estimate only (both signals are held in memory while measuring). */
    const val MAX_FRAMES = 20L * 60 * SAMPLE_RATE
    private const val BLOCK = 4800
    /** Reference rendered before and after the take: a whole number of blocks, and of decimation steps. */
    private const val PAD = 13L * BLOCK

    /**
     * @param played the project as the engine played it during the take (the armed track's older takes left out)
     * @param nominalStart timeline frame the engine gave the take's first frame; on the unwrapped clock for [loop]
     * @param loop set for a Record passes session: playback started at its start and went round it
     */
    fun align(take: File, played: Project, audioDir: File, nominalStart: Long, loop: LoopRegion?, cfg: BleedAlign.Config = BleedAlign.Config(), progress: (Float) -> Boolean = { true }): BleedAlign.Result =
        alignPart(take, played, audioDir, nominalStart, loop, 0, -1, cfg, progress)

    /**
     * A recording of any length against the audio in [played] (a session: the phone-audio track), in ten-minute pieces
     * joined by [SessionAlign]. The search is the same as for a take; only the memory is bounded.
     */
    fun alignLong(take: File, played: Project, audioDir: File, nominalStart: Long, cfg: BleedAlign.Config = BleedAlign.Config(), chunk: Long = SessionAlign.CHUNK, progress: (Float) -> Boolean = { true }): BleedAlign.Result {
        val frames = WavSource(take).use { it.frames }
        if (frames < SAMPLE_RATE) return BleedAlign.Result.NOT_HEARD
        val parts = SessionAlign.pieces(frames, chunk)
        val done = ArrayList<SessionAlign.Piece>()
        for ((i, part) in parts.withIndex()) {
            var cancelled = false
            val r = alignPart(take, played, audioDir, nominalStart, null, part.first, part.second, cfg) { f ->
                progress((i + f) / parts.size).also { if (!it) cancelled = true }
            }
            if (cancelled) return BleedAlign.Result.NOT_HEARD
            done.add(SessionAlign.Piece(part.first, part.second, r))
        }
        return SessionAlign.followDrift(SessionAlign.stitch(done), frames)
    }

    /** [align] for the take frames [from, from + count) only (count < 0: the whole take, with the take's length limit). */
    private fun alignPart(take: File, played: Project, audioDir: File, nominalStart0: Long, loop: LoopRegion?, from: Long, count: Long, cfg: BleedAlign.Config, progress: (Float) -> Boolean): BleedAlign.Result {
        val cache = SourceCache(audioDir) // our own readers: the engine may start playing while this runs
        val nominalStart = nominalStart0 + from
        try {
            WavSource(take).use { whole ->
                val frames = if (count < 0) whole.frames else count
                val src = object { fun read(f: Long, n: Int, l: FloatArray, r: FloatArray, at: Int) = whole.read(from + f, n, l, r, at) }
                if (frames > MAX_FRAMES || frames < SAMPLE_RATE) return BleedAlign.Result.NOT_HEARD
                val mic = BleedAlign.Decimator(frames)
                val ref = BleedAlign.Decimator(frames)
                val mixer = Mixer(cache)
                val l = FloatArray(BLOCK); val r = FloatArray(BLOCK)
                val out = FloatArray(BLOCK * 2); val mono = FloatArray(BLOCK)
                val looper = LoopRenderer { start, n, dst, at -> mixer.render(played, start, n, dst, dst = at) }
                // nothing is heard before playback began: timeline zero, or the loop start for a passes session
                val origin = loop?.start ?: 0L
                var cursor = -1L
                // the reference starts PAD before the take and runs PAD past its end (see BleedAlign.analyse)
                var f = -PAD
                while (f < frames + PAD) {
                    val n = if (f < 0 || f >= frames) BLOCK else min(BLOCK.toLong(), frames - f).toInt()
                    if (f >= 0 && f < frames) { src.read(f, n, l, r, 0); mic.push(l, n) }
                    val u = nominalStart + f
                    val pre = (origin - u).coerceIn(0L, n.toLong()).toInt()
                    java.util.Arrays.fill(mono, 0, pre, 0f)
                    val rest = n - pre
                    if (rest > 0) {
                        if (loop != null) {
                            if (cursor < 0) cursor = loop.start + Math.floorMod(u + pre - loop.start, loop.length)
                            cursor = looper.fill(cursor, loop, rest, out)
                        } else mixer.render(played, u + pre, rest, out)
                        for (i in 0 until rest) mono[pre + i] = (out[i * 2] + out[i * 2 + 1]) * 0.5f
                    }
                    ref.push(mono, n)
                    f += n
                    if (!progress(((f + PAD).toFloat() / (frames + 2 * PAD) * 0.4f).coerceIn(0f, 0.4f))) return BleedAlign.Result.NOT_HEARD
                }
                return BleedAlign.analyse(ref.take(), mic.take(), cfg, (PAD / BleedAlign.DECIM).toInt()) { progress(0.4f + it * 0.6f) }
            }
        } finally {
            cache.close()
        }
    }

    /** The record kept next to the take: `<take>.bt.json`. Never needed to play the project; it is the evidence. */
    fun sidecar(take: File): File = File(take.parentFile, take.name + ".bt.json")

    /** @param extras plain facts about the take for whoever reads the file later: app version, why it was not lined up… */
    fun writeSidecar(take: File, r: BleedAlign.Result, nominalStart: Long, output: String, extras: Map<String, String> = emptyMap(), reported: ReportedDelay.Result? = null) {
        val json = buildJsonObject {
            put("v", 1); put("heard", r.heard); put("output", output); put("nominalStart", nominalStart)
            for ((k, v) in extras) put(k, v)
            put("latencyMs", round1(r.latencyMs)); put("jumps", r.jumps); put("maxJumpMs", round1(r.maxJumpMs))
            put("driftMs", round1(r.driftMs)); put("dropouts", r.dropouts); put("pnr", round1(r.pnr)); put("coverage", round1(r.coverage * 100) / 100)
            put("segments", JsonArray(r.segments.map { JsonArray(listOf(JsonPrimitive(it.fromFrame), JsonPrimitive(it.lagFrames))) }))
            put("events", JsonArray(r.events.map { JsonArray(listOf(JsonPrimitive(it.kind.name), JsonPrimitive(it.atFrame), JsonPrimitive(round1(it.ms)))) }))
            put("track", JsonArray(r.track.map { JsonArray(listOf(JsonPrimitive(round1(it.first)), JsonPrimitive(round1(it.second)))) }))
            // what the phone itself reported about the output's delay through the take: the map used for headphones,
            // and, next to a heard beat, the evidence of how well this phone's reports follow the real delay
            if (reported != null && reported.usable) {
                put("reportedJumps", reported.jumps); put("reportedMaxJumpMs", round1(reported.maxJumpMs)); put("reportedDriftMs", round1(reported.driftMs)); put("reportedNoiseMs", round1(reported.noiseMs))
                put("reportedSegments", JsonArray(reported.segments.map { JsonArray(listOf(JsonPrimitive(it.fromFrame), JsonPrimitive(it.lagFrames))) }))
                put("reportedTrack", JsonArray(reported.track.map { JsonArray(listOf(JsonPrimitive(round1(it.first)), JsonPrimitive(round1(it.second)))) }))
            }
        }
        runCatching { sidecar(take).writeText(json.toString()) }
    }

    /**
     * What an export says about timing: one README line per recording that has a sidecar, and the sidecars themselves
     * to put next to the audio. So an exported folder shows by itself whether and how a take was lined up.
     */
    fun exportEvidence(p: Project, audioDir: File, appVersion: String): app.booth.export.Exporters.Extra {
        val lines = ArrayList<String>()
        val files = LinkedHashMap<String, ByteArray>()
        lines += "rec_booth $appVersion"
        val seen = HashSet<String>()
        for (t in p.tracks) for (c in t.clips.sortedBy { it.start }) {
            if (!seen.add(c.file)) continue
            val f = sidecar(File(audioDir, c.file))
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            val o = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject }.getOrNull() ?: continue
            fun s(k: String) = (o[k] as? JsonPrimitive)?.content
            fun d(k: String) = s(k)?.toDoubleOrNull() ?: 0.0
            val pieces = t.clips.count { it.file == c.file }
            val what = when {
                s("method") == "phone-only" -> "what the phone played (${s("phoneChannels")} ch, 16-bit, a digital copy taken before the loudspeaker); no microphone in this session"
                s("method") == "session-bleed" -> buildString {
                    append("recorded together with ${s("phoneFile")} (what the phone played). Lined up with it by the music the microphone heard: the music reached the microphone ${Math.round(d("latencyMs"))} ms after the phone played it")
                    if (d("jumps") > 0) append(", ${d("jumps").toInt()} jump(s) up to ${Math.round(d("maxJumpMs"))} ms")
                    if (kotlin.math.abs(d("driftMs")) >= 1) append(", ${Math.round(kotlin.math.abs(d("driftMs")))} ms drift")
                    if (kotlin.math.abs(d("driftPpm")) >= 5) append(" (the two recordings run apart at ${Math.round(kotlin.math.abs(d("driftPpm")))} ppm, followed in steps)")
                    append("; confidence ${s("pnr")} (7 is the minimum), music found in ${Math.round(d("coverage") * 100)} % of the session; $pieces item(s); expected accuracy about ±3 ms")
                    if (d("blockedMs") >= 3000) append(". For ${Math.round(d("blockedMs") / 1000)} s a player was playing but nothing of it arrived")
                }
                s("method") == "session-clocks" || s("method") == "session-estimate" -> buildString {
                    append("recorded together with ${s("phoneFile")} (what the phone played). The music could NOT be heard in the microphone (headphones): placed by the two recordings' clocks")
                    val age = d("lagAgeDays").toInt().let { if (it == 0) "the same day" else if (it == 1) "1 day before" else "$it days before" }
                    append(when (s("lagSource")) {
                        "click" -> " and the delay of this output MEASURED by the click test $age: ${s("lagMs")} ms"
                        "take" -> " and the delay of this output MEASURED in a session $age where the music was heard: ${s("lagMs")} ms"
                        else -> " and an ASSUMED output delay of ${s("lagMs") ?: s("assumedLagMs")} ms that was not measured on this device; expect a constant error (tens of ms; more over Bluetooth)"
                    })
                    append(". Clock drift over the session ${s("clockDriftMs")} ms; $pieces item(s)")
                    if (d("blockedMs") >= 3000) append(". For ${Math.round(d("blockedMs") / 1000)} s a player was playing but nothing of it arrived")
                }
                s("method") == "session-no-phone" -> "session with phone audio, but NO phone audio was recorded (" +
                    (if (d("blockedMs") > 0) "a player was playing for ${Math.round(d("blockedMs") / 1000)} s and nothing of it arrived: it does not allow recording" else "nothing was playing") +
                    "); this is the microphone alone"
                s("heard") == "true" -> buildString {
                    append("lined up by the beat heard in it: delay ${Math.round(d("latencyMs"))} ms beyond the phone's own estimate")
                    if (d("jumps") > 0) append(", ${d("jumps").toInt()} jump(s) up to ${Math.round(d("maxJumpMs"))} ms")
                    if (kotlin.math.abs(d("driftMs")) >= 1) append(", ${Math.round(kotlin.math.abs(d("driftMs")))} ms drift")
                    if (d("dropouts") > 0) append(", ${d("dropouts").toInt()} dropout(s)")
                    append("; confidence ${s("pnr")} (7 is the minimum), beat found in ${Math.round(d("coverage") * 100)} % of the take; $pieces item(s)")
                }
                s("method") == "reported" -> buildString {
                    append("beat not heard in it (headphones): placed by the Bluetooth delay the phone reported")
                    if (d("reportedJumps") > 0) append(", ${d("reportedJumps").toInt()} jump(s) up to ${Math.round(d("reportedMaxJumpMs"))} ms followed")
                    append(if (s("calMs") != null) ", plus the headphone test of ${s("calMs")} ms (${s("calAgeDays")} day(s) old)" else "; these headphones were NOT measured with the headphone test, expect a constant error")
                    append("; $pieces item(s)")
                }
                s("reason") != null -> "NOT lined up (${s("reason")}); placed by the phone's estimate"
                else -> "NOT lined up: the beat could not be found in the recording; placed by the phone's estimate"
            }
            lines += "${t.name} / ${c.file}: output ${s("output") ?: "?"}; $what"
            files[f.name] = text.toByteArray(Charsets.UTF_8)
        }
        return app.booth.export.Exporters.Extra(lines, files)
    }

    private fun round1(v: Double): Double = if (v.isNaN() || v.isInfinite()) 0.0 else Math.round(v * 10) / 10.0
}
