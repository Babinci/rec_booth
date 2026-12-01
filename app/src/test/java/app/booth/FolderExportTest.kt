package app.booth

import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.data.ExportFolders
import app.booth.export.ExportCancelled
import app.booth.export.Exporters
import app.booth.export.dirSink
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.LoopPasses
import app.booth.model.PassSession
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.sin

/** 1.7: the REAPER project as a plain folder (.rpp + Media/), no ZIP. */
class FolderExportTest {
    @get:Rule val tmp = TemporaryFolder()
    private val s = SAMPLE_RATE.toLong()

    private fun tone(dir: File, name: String, freq: Double, frames: Long) {
        val x = FloatArray(frames.toInt()) { (0.25 * sin(2 * PI * freq * it / SAMPLE_RATE)).toFloat() }
        WavWriter(File(dir, name), SAMPLE_RATE, 1, 24).use { it.write(x, 0, x.size) }
    }

    /** A beat, then Vocal 1 with takes A and B over 0–8 s, a Record passes session (3 full laps of the 2–4 s loop) and a comp. */
    private fun session(audio: File): Project {
        tone(audio, "beat.wav", 82.0, 12 * s)
        tone(audio, "A.wav", 220.0, 9 * s); tone(audio, "B.wav", 330.0, 9 * s)
        tone(audio, "rec.wav", 440.0, 6 * s + 1000)
        var p = Project(id = "f", name = "Night: verse 2", createdAt = 0)
        val (p1, beat) = Edits.addTrack(p, "Beat", TrackKind.BEAT, false); p = p1
        p = Edits.addClip(p, beat.id, Clip("beat", "beat.wav", "beat", 0, 0, 12 * s, 12 * s))
        val (p2, v) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true); p = p2
        p = Edits.addClip(p, v.id, Clip("A", "A.wav", "Take A", 0, 0, 8 * s, 9 * s))
        p = Edits.addClip(p, v.id, Clip("B", "B.wav", "Take B", 0, 0, 8 * s, 9 * s))
        for (c in LoopPasses.split(PassSession("sess", 2 * s, 4 * s), "rec.wav", "Take 3", 2 * s - 1000, 6 * s + 1000)) p = Edits.addClip(p, v.id, c)
        p = Edits.paintComp(p, "A", 1 * s, 2 * s + s / 2)
        p = Edits.paintComp(p, "B", 5 * s, 7 * s)
        return p
    }

    private fun files(dir: File): Map<String, ByteArray> =
        dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).invariantSeparatorsPath to it.readBytes() }

    @Test
    fun theFolderHoldsTheSameProjectAsTheZipWithMediaNextToTheRpp() {
        val audio = tmp.newFolder("audio")
        val p = session(audio)
        val out = tmp.newFolder("Night_ verse 2")
        val zip = File(tmp.root, "x.zip")
        SourceCache(audio).use { sc ->
            Exporters.reaperFolder(p, sc, dirSink(out)) { true }
            Exporters.reaperZip(p, sc, zip) { true }
        }
        val got = files(out)
        val rppName = "Night_ verse 2.rpp"
        assertTrue(got.keys.toString(), rppName in got && "README.txt" in got)
        val media = got.keys.filter { it.startsWith("Media/") }.sorted()
        assertEquals(listOf("A.wav", "B.wav", "beat.wav", "rec pass 1.wav", "rec pass 2.wav", "rec pass 3.wav").map { "Media/$it" }, media)
        assertEquals(got.keys.toString(), media.size + 2, got.size) // nothing else
        // every source in the .rpp is a relative path that exists in the folder, and every take is there
        val rpp = String(got[rppName]!!)
        val refs = Regex("(?m)^\\s*FILE (.+)$").findAll(rpp).map { it.groupValues[1].trim('"', '\'', '`') }.toList()
        assertTrue(refs.isNotEmpty())
        for (r in refs) { assertTrue(r, r.startsWith("Media/")); assertTrue(r, File(out, r).isFile) }
        assertEquals(media.toSet(), refs.toSet())
        for (take in listOf("Take A", "Take B", "Take 3.1", "Take 3.2", "Take 3.3")) assertTrue(take, rpp.contains("NAME \"$take\"") || rpp.contains("NAME '$take'") || rpp.contains("NAME $take\n"))
        // same project as the ZIP: the .rpp differs only in the media folder name (and its time stamp), the audio is byte-identical
        ZipFile(zip).use { z ->
            val zr = String(z.getInputStream(z.getEntry("Night_ verse 2/$rppName")).readBytes())
            fun body(t: String) = t.lines().drop(1).joinToString("\n")
            assertEquals(body(zr).replace("\"audio/", "\"Media/"), body(rpp))
            for (m in media) assertArrayEquals(m, z.getInputStream(z.getEntry("Night_ verse 2/audio/" + m.removePrefix("Media/"))).readBytes(), got[m])
        }
        assertTrue(String(got["README.txt"]!!).contains("Media"))
    }

    @Test
    fun theRppIsWrittenLastAndCancellingStopsBeforeIt() {
        val audio = tmp.newFolder("audio")
        val p = session(audio)
        val order = ArrayList<String>()
        val out = tmp.newFolder("out")
        val sink = dirSink(out)
        SourceCache(audio).use { sc -> Exporters.reaperFolder(p, sc, { path -> order += path; sink.open(path) }) { true } }
        assertEquals("Night_ verse 2.rpp", order.last())
        // cancelled half-way: no .rpp, so a half-written folder never looks like a project
        val half = tmp.newFolder("half")
        try {
            SourceCache(audio).use { sc -> Exporters.reaperFolder(p, sc, dirSink(half)) { f -> f < 0.5f } }
            fail("should cancel")
        } catch (_: ExportCancelled) {}
        assertFalse(files(half).keys.any { it.endsWith(".rpp") })
    }

    @Test
    fun aMissingTakeFailsBeforeAnythingIsWritten() {
        val audio = tmp.newFolder("audio")
        val p = session(audio)
        File(audio, "B.wav").delete()
        val out = tmp.newFolder("out")
        try {
            SourceCache(audio).use { sc -> Exporters.reaperFolder(p, sc, dirSink(out)) { true } }
            fail("should fail")
        } catch (e: java.io.IOException) { assertTrue(e.message!!, e.message!!.contains("Take B")) }
        assertTrue(files(out).isEmpty())
    }

    @Test
    fun aNewFolderNeverReusesAName() {
        assertEquals("Song", ExportFolders.unique("Song", emptySet()))
        assertEquals("Song (2)", ExportFolders.unique("Song", setOf("song")))
        assertEquals("Song (3)", ExportFolders.unique("Song", setOf("song", "song (2)", "other")))
    }
}
