package app.booth

import app.booth.audio.BleedAlign
import app.booth.audio.DelayMap
import app.booth.audio.SourceCache
import app.booth.audio.TakeAligner
import app.booth.audio.Wav
import app.booth.data.ProjectStore
import app.booth.export.Exporters
import app.booth.export.Rpp
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import app.booth.model.newId
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.log10
import kotlin.math.roundToLong

/**
 * Repairs a REAPER folder exported by rec_booth (`<name>.rpp` + `Media/`): measures where the beat really sits in
 * each vocal recording, with the app's own aligner, and writes a NEW folder with a corrected `.rpp`, the same media,
 * a check mix and the delay curve. `tools/bt_fix_export.sh`. Prints numbers only. Nothing is changed in the source
 * folder. Skipped without `-Dbooth.btfix=EXPORT_DIR -Dbooth.btfix.out=NEW_DIR`.
 */
class BtFixExport {
    private class Item(var pos: Double = 0.0, var len: Double = 0.0, var soffs: Double = 0.0, var name: String = "", var file: String? = null)
    private class Trk(var name: String = "", var gain: Double = 1.0, val items: ArrayList<Item> = ArrayList())

    private fun parse(rpp: String): List<Trk> {
        val tracks = ArrayList<Trk>()
        var item: Item? = null
        var depth = 0; var trackDepth = -1; var itemDepth = -1
        fun unq(s: String) = s.trim().let { if (it.length >= 2 && it[0] in "\"'`" && it.last() == it[0]) it.substring(1, it.length - 1) else it }
        for (raw in rpp.lines()) {
            val l = raw.trim()
            if (l.startsWith("<")) {
                depth++
                if (l.startsWith("<TRACK")) { tracks.add(Trk()); trackDepth = depth }
                if (l.startsWith("<ITEM") && tracks.isNotEmpty()) { item = Item().also { tracks.last().items.add(it) }; itemDepth = depth }
                continue
            }
            if (l == ">") { if (depth == itemDepth) { item = null; itemDepth = -1 }; depth--; continue }
            val key = l.substringBefore(' '); val rest = l.substringAfter(' ', "")
            val it = item
            if (it != null) when (key) {
                "POSITION" -> if (depth == itemDepth) it.pos = rest.toDouble()
                "LENGTH" -> if (depth == itemDepth) it.len = rest.toDouble()
                "SOFFS" -> if (it.file == null && it.soffs == 0.0) it.soffs = rest.substringBefore(' ').toDouble()
                "NAME" -> if (it.name.isEmpty()) it.name = unq(rest)
                "FILE" -> if (it.file == null) it.file = unq(rest)
            } else if (tracks.isNotEmpty() && depth == trackDepth) when (key) {
                "NAME" -> tracks.last().name = unq(rest)
                "VOLPAN" -> tracks.last().gain = rest.substringBefore(' ').toDouble()
            }
        }
        return tracks
    }

    /**
     * `-Dbooth.btfix.demo=DIR`: writes a synthetic exported folder shaped like the real one that was reported (beat at
     * 0, one vocal item at POSITION 0 with a constant SOFFS of 0.7725 s), in which the truth is known: the beat is
     * really 610 ms into the recording, 45 ms later still from 31 s on. For rehearsing the repair.
     */
    @Test
    fun writeASyntheticExportToRehearseOn() {
        val dir = System.getProperty("booth.btfix.demo")?.takeIf { it.isNotBlank() }?.let { File(it) }
        assumeTrue("set -Dbooth.btfix.demo=DIR", dir != null)
        val audio = File(dir, "work-audio").also { it.mkdirs() }
        val beat = BtSim.beat(70.0, bpm = 120.0)
        app.booth.audio.WavWriter(File(audio, "beat.wav"), SAMPLE_RATE, 1, 24).use { it.write(beat, 0, beat.size) }
        val frames = 60 * SAMPLE_RATE
        val link = BtSim.Link(baseMs = 610.0, jumps = listOf(BtSim.Jump(31.0, 45.0)))
        val mic = BtSim.record(frames, { f -> if (f in beat.indices) beat[f.toInt()] else 0f }, BtSim.voice(60.0), link)
        app.booth.audio.WavWriter(File(audio, "Vocal 1 take 1.wav"), SAMPLE_RATE, 1, 24).use { it.write(mic, 0, frames) }
        var p = ProjectStore(File(dir, "work-store")).create("Synthetic bluetooth")
        val (a, bt) = Edits.addTrack(p, "Beat", TrackKind.BEAT, arm = false)
        val (b, v) = Edits.addTrack(a, "Vocal 1", TrackKind.VOCAL, arm = true)
        p = Edits.addClip(b, bt.id, Clip("beat", "beat.wav", "beat", 0, 0, beat.size.toLong(), beat.size.toLong(), 1))
        val off = 37_079L
        p = Edits.addClip(p, v.id, Clip("t1", "Vocal 1 take 1.wav", "Take 1", 0, off, frames - off, frames.toLong(), 1))
        val out = File(dir, "Synthetic bluetooth").also { it.mkdirs() }
        SourceCache(audio).use { sc -> Exporters.reaperFolder(p, sc, app.booth.export.dirSink(out)) { true } }
        println("BT-FIX demo export written to $out (truth: 610 ms, +45 ms at 31.0 s)")
    }

    @Test
    fun writeACorrectedCopyOfAnExportedFolder() {
        val src = System.getProperty("booth.btfix")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val out = System.getProperty("booth.btfix.out")?.takeIf { it.isNotBlank() }?.let { File(it) }
        assumeTrue("set -Dbooth.btfix=EXPORT_DIR -Dbooth.btfix.out=NEW_DIR", src != null && out != null)
        val rppFile = src!!.listFiles { f -> f.name.endsWith(".rpp") }!!.single()
        require(!out!!.exists() || out.list()!!.isEmpty()) { "$out exists and is not empty: nothing is ever overwritten" }
        val media = File(src, "Media").takeIf { it.isDirectory } ?: File(src, "audio")
        val tracks = parse(rppFile.readText())

        var p = ProjectStore(File(System.getProperty("java.io.tmpdir"), "btfix-" + newId())).create(rppFile.nameWithoutExtension)
        val vocalFiles = LinkedHashMap<String, Pair<String, Long>>() // file -> (track id, nominal start)
        for (t in tracks) {
            val vocal = t.name.startsWith("Vocal")
            val (np, tr) = Edits.addTrack(p, t.name, if (vocal) TrackKind.VOCAL else TrackKind.BEAT, arm = false)
            p = np.copy(tracks = np.tracks.map { if (it.id == tr.id) it.copy(gainDb = (20 * log10(t.gain.coerceAtLeast(1e-6))).toFloat()) else it })
            for (i in t.items) {
                val file = i.file?.substringAfterLast('/') ?: continue
                val info = Wav.readInfo(File(media, file))
                val start = (i.pos * SAMPLE_RATE).roundToLong(); val off = (i.soffs * SAMPLE_RATE).roundToLong()
                if (vocal) { if (file !in vocalFiles) vocalFiles[file] = tr.id to (start - off) }
                else p = Edits.addClip(p, tr.id, Clip(newId(), file, i.name, start, off, (i.len * SAMPLE_RATE).roundToLong(), info.frames, info.channels))
            }
        }
        val played = p.copy(tracks = p.tracks.filter { it.kind == TrackKind.BEAT })
        println("BT-FIX source: ${tracks.size} tracks, ${vocalFiles.size} vocal recording(s), tempo and names not printed")
        val csv = StringBuilder("file,seconds_into_take,delay_ms_vs_export\n")
        var fixed = 0
        for ((file, where) in vocalFiles) {
            val (trackId, nominal) = where
            val f = File(media, file)
            val frames = Wav.readInfo(f).frames
            val t0 = System.nanoTime()
            val r = TakeAligner.align(f, played, media, nominal, null)
            val cpu = (System.nanoTime() - t0) / 1_000_000
            val n = vocalFiles.keys.indexOf(file) + 1
            println("BT-FIX recording $n: %.1f s; the export placed its first sample at %.1f ms on the timeline".format(frames.toDouble() / SAMPLE_RATE, nominal * 1000.0 / SAMPLE_RATE))
            if (!r.heard) {
                println("BT-FIX recording $n: beat NOT found in it ($cpu ms cpu); left as exported")
                p = Edits.addClip(p, trackId, Clip(newId(), file, "Take", maxOf(0, nominal), maxOf(0, -nominal), frames - maxOf(0, -nominal), frames, 1))
                continue
            }
            if (r.weak) println("BT-FIX recording $n: the beat is FAINT in it: found only by adding up the whole take; one steady delay, parts agreeing: %.0f %%".format(r.coverage * 100))
            val d = r.track.map { it.second }.sorted()
            println("BT-FIX recording $n: the beat in it is late against the export by: start %.1f ms, min %.1f, median %.1f, max %.1f | jumps %d (max %.1f ms), drift %.1f ms, dropouts %d | confidence %.1f, found in %.0f %% | $cpu ms cpu"
                .format(r.latencyMs, d.first(), d[d.size / 2], d.last(), r.jumps, r.maxJumpMs, r.driftMs, r.dropouts, r.pnr, r.coverage * 100))
            println("BT-FIX recording $n: so the beat starts %.1f ms into the recording (the export assumed %.1f ms)".format((r.segments.first().lagFrames - nominal) * 1000.0 / SAMPLE_RATE, -nominal * 1000.0 / SAMPLE_RATE))
            for (e in r.events) println("BT-FIX   ${e.kind} at %.2f s into the take: %.1f ms".format(e.atFrame.toDouble() / SAMPLE_RATE, e.ms))
            var last = -10.0
            for ((t, ms) in r.track) { csv.append("$n,%.1f,%.1f\n".format(t, ms)); if (t - last >= 5.0) { println("BT-FIX   curve %5.1f s: %7.1f ms".format(t, ms)); last = t } }
            for ((k, pl) in DelayMap.place(r.segments, nominal, frames).withIndex())
                p = Edits.addClip(p, trackId, Clip(newId(), file, "Take (lined up ${k + 1})", pl.start, pl.from, pl.length, frames, 1))
            fixed++
        }
        out.mkdirs(); File(out, "Media").mkdirs()
        for (m in media.listFiles()!!) if (m.isFile) m.copyTo(File(out, "Media/${m.name}"))
        val name = rppFile.nameWithoutExtension + " (lined up)"
        File(out, "$name.rpp").writeText(Rpp.build(p, "Media"))
        File(out, "delay-curve.csv").writeText(csv.toString())
        SourceCache(File(out, "Media")).use { sc -> Exporters.mixWav(p, sc, File(out, "check mix (beat + lined-up vocal).wav"), 16) { true } }
        println("BT-FIX wrote $out: \"$name.rpp\", Media/, delay-curve.csv, check mix; $fixed of ${vocalFiles.size} recording(s) lined up")
    }
}
