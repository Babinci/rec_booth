package app.booth

import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.export.DawProjectXml
import app.booth.export.Exporters
import app.booth.export.Rpp
import app.booth.export.TakeLayout
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import app.booth.model.newId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.PI
import kotlin.math.sin

/** 1.4: choosing between takes on one track, and keeping every take editable in REAPER and DAWproject exports. */
class TakesTest {
    private lateinit var audio: File
    private val s = SAMPLE_RATE.toLong()

    @Before
    fun setUp() {
        audio = File(System.getProperty("java.io.tmpdir"), "booth-takes-${System.nanoTime()}/audio").also { it.mkdirs() }
    }

    private fun tone(name: String, freq: Double, frames: Long) {
        val x = FloatArray(frames.toInt()) { (0.25 * sin(2 * PI * freq * it / SAMPLE_RATE)).toFloat() }
        WavWriter(File(audio, name), SAMPLE_RATE, 1, 24).use { it.write(x, 0, x.size) }
    }

    private fun clip(name: String, start: Long, len: Long, offset: Long = 0, source: Long = offset + len) =
        Clip(newId(), "$name.wav", name, start, offset, len, source, 1)

    private fun project(vararg clips: Clip, gain: Float = -3f): Project {
        var p = Project(id = "t", name = "Takes", createdAt = 0)
        val (p1, beat) = Edits.addTrack(p, "Beat", TrackKind.BEAT, false)
        val (p2, vox) = Edits.addTrack(p1, "Vocal 1", TrackKind.VOCAL, true)
        p = Edits.addClip(p2, beat.id, clip("beat", 0, 6 * s))
        for (c in clips) p = Edits.addClip(p, vox.id, c)
        return Edits.setGain(p, vox.id, gain)
    }

    // ---- which takes compete

    @Test
    fun takesAreTheClipsSharingOneMoment() {
        val a = clip("a", 0, 10 * s); val b = clip("b", 2 * s, 2 * s); val c = clip("c", 6 * s, 2 * s)
        val clips = listOf(a, b, c)
        assertEquals(listOf(a, b), Layers.takesAt(clips, 3 * s))
        assertEquals(b, Layers.heardAt(clips, 3 * s))
        assertEquals(a, Layers.heardAt(clips, 5 * s))
        assertEquals("playhead inside the overlap", 3 * s, Layers.takeAnchor(clips, b.id, 3 * s))
        assertEquals("playhead elsewhere: the first shared frame", 2 * s, Layers.takeAnchor(clips, b.id, 7 * s))
        assertEquals(6 * s, Layers.takeAnchor(clips, c.id, 0))
        // a chain X–Y–Z where X and Z never meet is not one group
        val x = clip("x", 0, 10_000); val y = clip("y", 5_000, 10_000); val z = clip("z", 12_000, 8_000)
        val chain = listOf(x, y, z)
        assertEquals(5_000L, Layers.takeAnchor(chain, y.id, 0))
        assertEquals(listOf(x, y), Layers.takesAt(chain, 5_000))
        assertEquals(listOf(y, z), Layers.takesAt(chain, 12_000))
        assertNull(Layers.takeAnchor(listOf(a), a.id, 0))
        assertEquals(2 * s to 4 * s, Layers.commonSpan(listOf(a, b)))
    }

    // ---- REAPER

    private class RppTake(val name: String, val file: String, val soffs: Double)
    private class RppItem(val pos: Double, val len: Double, val fadeIn: Double, val fadeOut: Double, val takes: List<RppTake>, val active: Int)
    private class RppTrack(val name: String, val muted: Boolean, val volume: Double, val items: List<RppItem>)

    /** A small reader for what we write: tracks, items, takes and which take is active (TAKE SEL). */
    private fun parse(rpp: String): List<RppTrack> = rpp.split("\n  <TRACK\n").drop(1).map { tb ->
        val name = Regex("\\n    NAME (.+)").find("\n" + tb)!!.groupValues[1].trim('"')
        val ms = Regex("MUTESOLO (\\d)").find(tb)!!.groupValues[1] == "1"
        val vol = Regex("\\n    VOLPAN ([0-9.]+)").find("\n" + tb)!!.groupValues[1].toDouble()
        val items = tb.split("    <ITEM\n").drop(1).map { ib ->
            fun num(k: String) = Regex("\\n\\s*$k ([0-9.]+)").find("\n" + ib)!!.groupValues[1].toDouble()
            fun fade(k: String) = Regex("\\n\\s*$k 0 ([0-9.]+)").find("\n" + ib)!!.groupValues[1].toDouble()
            val parts = ib.split(Regex("\\n      TAKE( SEL)?(?=\\n)"))
            val sel = Regex("\\n      TAKE( SEL)?(?=\\n)").findAll(ib).map { it.groupValues[1].isNotEmpty() }.toList()
            val takes = parts.map { tp ->
                RppTake(
                    Regex("NAME (.+)").find(tp)!!.groupValues[1].trim('"'),
                    Regex("FILE (.+)").find(tp)!!.groupValues[1].trim('"'),
                    Regex("SOFFS ([0-9.]+)").find(tp)!!.groupValues[1].toDouble(),
                )
            }
            RppItem(num("POSITION"), num("LENGTH"), fade("FADEIN"), fade("FADEOUT"), takes, sel.indexOfFirst { it }.let { if (it < 0) 0 else it + 1 })
        }
        RppTrack(name, ms, vol, items)
    }

    private fun sec(f: Long) = f.toDouble() / SAMPLE_RATE

    @Test
    fun loopPassesBecomeOneItemWithTakes() {
        // a verse, then three passes over 2–4 s (the newest heard): the middle item has four takes, the last one active
        val v = clip("verse", 0, 6 * s)
        val passes = (1..3).map { clip("pass $it", 2 * s, 2 * s, offset = it * 1000L, source = it * 1000L + 3 * s) }
        val p = project(v, *passes.toTypedArray())
        val vocal = parse(Rpp.build(p))[1]
        assertEquals("no fallback tracks", 0, parse(Rpp.build(p)).count { it.name.contains("originals") })
        assertEquals(3, vocal.items.size)
        val mid = vocal.items[1]
        assertEquals(listOf("verse", "pass 1", "pass 2", "pass 3"), mid.takes.map { it.name })
        assertEquals("the heard take is active", 3, mid.active)
        // every take lines up with its real time: offset + (item start − clip start)
        assertEquals(sec(2 * s), mid.takes[0].soffs, 1e-9)
        for (k in 1..3) assertEquals(sec(k * 1000L), mid.takes[k].soffs, 1e-9)
        // the heard layout (position, length, fades, active source) is exactly the phone's
        val pieces = Layers.pieces(p.tracks[1].clips, p.crossfadeFrames)
        assertEquals(pieces.size, vocal.items.size)
        for ((pc, it) in pieces.zip(vocal.items)) {
            assertEquals(sec(pc.start), it.pos, 1e-9); assertEquals(sec(pc.length), it.len, 1e-9)
            assertEquals(sec(pc.fadeIn), it.fadeIn, 1e-9); assertEquals(sec(pc.fadeOut), it.fadeOut, 1e-9)
            assertEquals(pc.clip.name, it.takes[it.active].name)
            assertEquals(sec(pc.offset), it.takes[it.active].soffs, 1e-9)
        }
        // the outer verse pieces don't count the passes as takes: they meet them only inside the crossfades
        assertEquals(1, vocal.items[0].takes.size); assertEquals(1, vocal.items[2].takes.size)
        // every take has audio for the whole item
        for (it in vocal.items) for (t in it.takes) {
            val c = p.tracks[1].clips.first { c -> c.name == t.name }
            assertTrue(t.soffs >= sec(c.offset) - 1e-9 && t.soffs + it.len <= sec(c.offset + c.length) + 1e-9)
        }
        // choosing an older pass on the phone moves only the active marker
        val older = Edits.bringToTop(p, passes[0].id)
        assertEquals("pass 1", parse(Rpp.build(older))[1].items[1].let { it.takes[it.active].name })
    }

    @Test
    fun aPartialTakeFallsBackToMutedOriginals() {
        // verse 0–6, a short punch 1.5–2 s, then a take 1–3 s over both: the punch covers only part of the heard piece
        val v = clip("verse", 0, 6 * s); val q = clip("punch", 3 * s / 2, s / 2); val t = clip("take", s, 2 * s)
        val p = project(v, q, t)
        assertNull(TakeLayout.native(p.tracks[1].clips, p.crossfadeFrames))
        val tracks = parse(Rpp.build(p))
        val vocal = tracks[1]
        assertTrue("heard items are plain", vocal.items.all { it.takes.size == 1 })
        assertEquals(listOf("verse", "take", "verse"), vocal.items.map { it.takes[0].name })
        val originals = tracks.filter { it.name.startsWith("Vocal 1 — originals") }
        assertEquals("verse, punch and take overlap each other: three rows", 3, originals.size)
        assertTrue("muted, so nothing plays twice", originals.all { it.muted })
        assertTrue(originals.all { it.volume == vocal.volume })
        val whole = originals.flatMap { it.items }.associateBy { it.takes[0].name }
        assertEquals(setOf("verse", "punch", "take"), whole.keys)
        for (c in listOf(v, q, t)) {
            val it = whole[c.name]!!
            assertEquals(sec(c.start), it.pos, 1e-9); assertEquals(sec(c.length), it.len, 1e-9); assertEquals(sec(c.offset), it.takes[0].soffs, 1e-9)
        }
        // tracks without overlaps stay as they were
        assertEquals(1, tracks[0].items.size); assertEquals(1, tracks[0].items[0].takes.size)
    }

    // ---- DAWproject and the ZIP

    @Test
    fun dawProjectCarriesEveryTakeOnMutedTracks() {
        val v = clip("verse", 0, 6 * s); val q = clip("punch", 3 * s / 2, s / 2); val t = clip("take", s, 2 * s, offset = 4800, source = 4800 + 3 * s)
        val p = project(v, q, t)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(DawProjectXml.project(p).byteInputStream())
        val all = doc.getElementsByTagName("*")
        val ids = (0 until all.length).mapNotNull { (all.item(it) as Element).getAttribute("id").ifEmpty { null } }
        assertEquals("ids are unique", ids.size, ids.toSet().size)
        val tracks = doc.getElementsByTagName("Track").let { l -> (0 until l.length).map { l.item(it) as Element } }
        assertEquals(listOf("Beat", "Vocal 1", "Vocal 1 — verse", "Vocal 1 — punch", "Vocal 1 — take", "Master"), tracks.map { it.getAttribute("name") })
        fun muted(tr: Element) = (tr.getElementsByTagName("Mute").item(0) as Element).getAttribute("value")
        fun solo(tr: Element) = (tr.getElementsByTagName("Channel").item(0) as Element).getAttribute("solo")
        assertEquals(listOf("false", "false", "true", "true", "true"), tracks.take(5).map(::muted))
        assertTrue(tracks.all { solo(it) == "false" })
        // each alternate lane holds its whole clip at its real time and source offset
        val lanes = doc.getElementsByTagName("Lanes").let { l -> (0 until l.length).map { l.item(it) as Element } }.filter { it.hasAttribute("track") }
        val byTrack = lanes.associateBy { it.getAttribute("track") }
        for ((name, c) in listOf("Vocal 1 — verse" to v, "Vocal 1 — punch" to q, "Vocal 1 — take" to t)) {
            val tr = tracks.first { it.getAttribute("name") == name }
            val clips = byTrack[tr.getAttribute("id")]!!.getElementsByTagName("Clip")
            assertEquals(1, clips.length)
            val e = clips.item(0) as Element
            assertEquals(sec(c.start), e.getAttribute("time").toDouble(), 1e-9)
            assertEquals(sec(c.length), e.getAttribute("duration").toDouble(), 1e-9)
            assertEquals(sec(c.offset), e.getAttribute("playStart").toDouble(), 1e-9)
        }
        // the comp lane is still exactly the heard pieces
        val vocalId = tracks[1].getAttribute("id")
        assertEquals(Layers.pieces(p.tracks[1].clips, p.crossfadeFrames).size, byTrack[vocalId]!!.getElementsByTagName("Clip").length)
    }

    @Test
    fun zipsHoldEachSourceOnceAndRefuseAMissingHiddenTake() {
        tone("beat.wav", 82.0, 6 * s); tone("verse.wav", 220.0, 6 * s); tone("pass 1.wav", 330.0, 3 * s); tone("pass 2.wav", 440.0, 3 * s)
        val v = clip("verse", 0, 6 * s)
        val p1 = clip("pass 1", 2 * s, 2 * s); val p2 = clip("pass 2", 2 * s, 2 * s)
        val split = Edits.split(project(v, p1, p2), v.id, 5 * s).first // two clips, one file
        val zip = File(audio.parentFile, "t.zip"); val daw = File(audio.parentFile, "t.dawproject")
        SourceCache(audio).use { sc ->
            Exporters.reaperZip(split, sc, zip) { true }
            Exporters.dawProject(split, sc, daw) { true }
        }
        for (z in listOf(zip, daw)) ZipFile(z).use { f ->
            val wavs = f.entries().toList().map { it.name }.filter { it.endsWith(".wav") }
            assertEquals(4, wavs.size); assertEquals(wavs.size, wavs.toSet().size)
        }
        System.getProperty("booth.keep")?.let { dir -> zip.copyTo(File(dir, "takes.zip"), true); daw.copyTo(File(dir, "takes.dawproject"), true) }
        // a hidden take whose audio is gone: the export names it instead of leaving a hole in the DAW
        File(audio, "pass 1.wav").delete()
        SourceCache(audio).use { sc ->
            try { Exporters.reaperZip(split, sc, zip) { true }; fail("export should fail") } catch (e: java.io.IOException) {
                assertTrue(e.message!!, e.message!!.contains("pass 1") && e.message!!.contains("Vocal 1"))
            }
        }
    }
}
