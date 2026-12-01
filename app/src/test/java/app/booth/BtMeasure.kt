package app.booth

import app.booth.audio.BleedAlign
import app.booth.audio.TakeAligner
import app.booth.data.ProjectStore
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Measures real takes of a project folder copied from the phone (`<id>/project.json` + `<id>/audio/`), with the same
 * code the app runs: `tools/bt_measure.sh`. Prints numbers only (delays, jumps, confidence); no audio leaves the
 * machine and nothing about its content is printed. Skipped without `-Dbooth.btmeasure=PROJECT_DIR`.
 * `-Dbooth.btmeasure.take=67` limits it to takes whose name ends in that number.
 */
class BtMeasure {
    @Test
    fun measureTakesOfAProjectFolder() {
        val dir = System.getProperty("booth.btmeasure")?.let { File(it) }
        assumeTrue("set -Dbooth.btmeasure=PROJECT_DIR", dir != null)
        val only = System.getProperty("booth.btmeasure.take")?.takeIf { it.isNotBlank() }
        val p = ProjectStore(dir!!.absoluteFile.parentFile).load(dir.name) ?: error("no readable project.json in $dir")
        // what the take was sung to: the beat tracks, as they are now, at unity
        val played = p.copy(tracks = p.tracks.filter { it.kind == TrackKind.BEAT }.map { it.copy(muted = false, solo = false, gainDb = 0f) })
        val audio = File(dir, "audio")
        println("BT-MEASURE project bpm=${p.bpm} beat tracks=${played.tracks.size} beat length=${"%.1f".format((played.tracks.maxOfOrNull { it.end } ?: 0L).toDouble() / SAMPLE_RATE)} s")
        val seen = HashSet<String>()
        for (t in p.tracks.filter { it.kind == TrackKind.VOCAL }) for (c in t.clips.sortedBy { it.start }) {
            if (!seen.add(c.file)) continue
            val number = Regex("(\\d+)\\D*$").find(c.name.substringBefore('.'))?.groupValues?.get(1)
            if (only != null && number != only) continue
            if (c.passIndex != null) { println("BT-MEASURE take $number: a Record passes session, skipped"); continue }
            val file = File(audio, c.file)
            if (!file.exists()) { println("BT-MEASURE take $number: file missing"); continue }
            val nominal = c.start - c.offset
            val t0 = System.nanoTime()
            val r = TakeAligner.align(file, played, audio, nominal, null)
            val ms = (System.nanoTime() - t0) / 1_000_000
            val secs = c.sourceFrames.toDouble() / SAMPLE_RATE
            if (!r.heard) { println("BT-MEASURE take $number: ${"%.1f".format(secs)} s, beat NOT heard ($ms ms cpu)"); continue }
            val d = r.track.map { it.second }.sorted()
            fun q(x: Double) = d[((d.size - 1) * x).toInt()]
            println(
                "BT-MEASURE take $number: ${"%.1f".format(secs)} s heard, delay vs where the clip sits now: start %.1f ms, min %.1f, median %.1f, max %.1f | jumps %d (max %.1f ms) drift %.1f ms dropouts %d | stretches %d | pnr %.1f coverage %.2f | %d ms cpu"
                    .format(r.latencyMs, d.first(), q(0.5), d.last(), r.jumps, r.maxJumpMs, r.driftMs, r.dropouts, r.segments.size, r.pnr, r.coverage, ms),
            )
            for (e in r.events) println("BT-MEASURE   ${e.kind} at %.2f s: %.1f ms".format(e.atFrame.toDouble() / SAMPLE_RATE, e.ms))
            println("BT-MEASURE   summary: " + BleedAlign.summary(r))
        }
    }
}
