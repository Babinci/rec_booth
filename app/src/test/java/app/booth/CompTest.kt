package app.booth

import app.booth.audio.Mixer
import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.export.DawProjectXml
import app.booth.export.Exporters
import app.booth.export.Rpp
import app.booth.export.TakeLayout
import app.booth.model.Clip
import app.booth.model.Comp
import app.booth.model.CompRange
import app.booth.model.Edits
import app.booth.model.History
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** 1.6: comping — choosing which take is heard phrase by phrase, kept through every edit, undo, save and export. */
class CompTest {
    private lateinit var audio: File
    private val s = SAMPLE_RATE.toLong()

    @Before
    fun setUp() {
        audio = File(System.getProperty("java.io.tmpdir"), "booth-comp-${System.nanoTime()}/audio").also { it.mkdirs() }
    }

    private fun tone(name: String, freq: Double, frames: Long) {
        val x = FloatArray(frames.toInt()) { (0.25 * sin(2 * PI * freq * it / SAMPLE_RATE)).toFloat() }
        WavWriter(File(audio, "$name.wav"), SAMPLE_RATE, 1, 24).use { it.write(x, 0, x.size) }
    }

    private fun clip(id: String, start: Long, len: Long, offset: Long = 0) = Clip(id, "$id.wav", "Take $id", start, offset, len, offset + len + 10 * s, 1)

    /** Vocal 1: takes A, B, C over 0–8 s, recorded in that order (C on top); A/B/C are 220/330/440 Hz. */
    private fun abc(): Project {
        for ((n, f) in listOf("A" to 220.0, "B" to 330.0, "C" to 440.0)) tone(n, f, 20 * s)
        var p = Project(id = "comp", name = "Comp", createdAt = 0)
        val (p1, v) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = p1
        for (id in listOf("A", "B", "C")) p = Edits.addClip(p, v.id, clip(id, 0, 8 * s))
        return p
    }
    private fun Project.v() = tracks.first { it.name == "Vocal 1" }
    private fun heard(p: Project, sec: Double, track: String = "Vocal 1") = p.tracks.first { it.name == track }.let { Layers.heardAt(it.clips, (sec * s).toLong(), it.comp)?.id }
    private fun heardList(p: Project) = Layers.visible(p.v().clips, p.v().comp).map { Triple(p.v().clips[it.index].id, it.start / s.toDouble(), it.end / s.toDouble()) }

    // ---- painting

    @Test
    fun paintingReplacesOnlyWhatItCovers() {
        var p = abc()
        assertEquals(listOf(Triple("C", 0.0, 8.0)), heardList(p))
        // A/B/A: line 2 from B, inside a phrase from A
        p = Edits.paintComp(p, "A", 1 * s, 6 * s)
        p = Edits.paintComp(p, "B", 5 * s, 3 * s) // swiped right to left
        assertEquals(listOf(CompRange(s, 3 * s, "A"), CompRange(3 * s, 5 * s, "B"), CompRange(5 * s, 6 * s, "A")), p.v().comp)
        assertEquals(listOf(Triple("C", 0.0, 1.0), Triple("A", 1.0, 3.0), Triple("B", 3.0, 5.0), Triple("A", 5.0, 6.0), Triple("C", 6.0, 8.0)), heardList(p))
        // nested repaint: A again over B's phrase rejoins A into one choice
        val q = Edits.paintComp(p, "A", 3 * s, 5 * s)
        assertEquals(listOf(CompRange(s, 6 * s, "A")), q.v().comp)
        // adjacent same-take phrases merge; touching different takes stay apart
        assertEquals(listOf(CompRange(s, 7 * s, "A")), Edits.paintComp(q, "A", 6 * s, 7 * s).v().comp)
        // zero width, or where the take has no audio: nothing changes (the very same project)
        assertSame(p, Edits.paintComp(p, "B", 4 * s, 4 * s))
        val short = Edits.addClip(p, p.v().id, clip("D", 10 * s, 2 * s))
        assertSame(short, Edits.paintComp(short, "D", 2 * s, 5 * s))
        // a swipe running past a take's edge stops at its audio (a gap in it is not chosen)
        assertEquals(CompRange(10 * s, 12 * s, "D"), Edits.paintComp(short, "D", 9 * s, 13 * s).v().comp.last())
        // clearing gives the stacking order back
        assertEquals(listOf(Triple("C", 0.0, 8.0)), heardList(Edits.clearComp(p, p.v().id, 0, Long.MAX_VALUE)))
        assertEquals(listOf(CompRange(s, 2 * s, "A"), CompRange(5 * s, 6 * s, "A")), Edits.clearComp(p, p.v().id, 2 * s, 5 * s).v().comp)
    }

    @Test
    fun joinsCrossfadeCleanlyAndASplitInsideAPhraseDoesNot() {
        var p = abc().copy(crossfadeMs = 10)
        p = Edits.paintComp(p, "B", 3 * s, 5 * s)
        val xf = p.crossfadeFrames
        val pcs = Layers.pieces(p.v(), xf)
        assertEquals(listOf("C", "B", "C"), pcs.map { it.clip.id })
        // the take heard and the frame of its file at every boundary: B from 3 s, playing its own 3 s
        assertEquals(3 * s, pcs[1].start); assertEquals(3 * s, pcs[1].offset)
        assertEquals(5 * s, pcs[2].start); assertEquals(5 * s, pcs[2].offset)
        // every take has audio on both sides of a join, so each crossfade starts at the boundary and lasts the project's
        // crossfade: the outgoing take carries on under the incoming one for 10 ms, at complementary gains
        assertEquals(3 * s + xf, pcs[0].end); assertEquals(xf, pcs[0].fadeOut); assertEquals(xf, pcs[1].fadeIn)
        assertEquals(5 * s + xf, pcs[1].end); assertEquals(xf, pcs[1].fadeOut); assertEquals(xf, pcs[2].fadeIn)
        // split B inside its phrase: two choices, two pieces, no fade where the same audio continues
        val (sp, right) = Edits.split(p, "B", 4 * s)
        assertEquals(listOf(CompRange(3 * s, 4 * s, "B"), CompRange(4 * s, 5 * s, right!!)), sp.v().comp)
        val q = Layers.pieces(sp.v(), xf)
        assertEquals(4, q.size)
        assertEquals(0L, q[1].fadeOut); assertEquals(0L, q[2].fadeIn)
        assertEquals(4 * s, q[2].offset)
    }

    @Test
    fun whatYouHearIsTheChosenTakeAndNothingElse() {
        val p = Edits.paintComp(Edits.paintComp(abc(), "A", 1 * s, 6 * s), "B", 3 * s, 5 * s)
        val sc = SourceCache(audio)
        fun render(q: Project): FloatArray = FloatArray(2 * 8 * SAMPLE_RATE).also { Mixer(sc).render(q, 0, 8 * SAMPLE_RATE, it) }
        val mix = render(p)
        // each take alone, the others deleted
        val alone = listOf("A", "B", "C").associateWith { keep -> render(p.v().clips.filter { it.id != keep }.fold(p) { q, c -> Edits.deleteClip(q, c.id) }) }
        val expect = listOf(0.5 to "C", 2.0 to "A", 4.0 to "B", 5.5 to "A", 7.0 to "C", 1.02 to "A", 2.98 to "A", 3.02 to "B", 6.02 to "C")
        for ((sec, take) in expect) {
            val i = (sec * SAMPLE_RATE).toInt() * 2
            for (k in 0 until 200) assertEquals("$take at $sec s", alone.getValue(take)[i + 2 * k], mix[i + 2 * k], 1e-6f)
        }
        sc.close()
    }

    // ---- edits keep choices valid

    @Test
    fun editsCarryTheChoices() {
        var p = Edits.paintComp(abc(), "A", 2 * s, 4 * s)
        val h = History()
        fun edit(f: (Project) -> Project) { val n = f(p); h.push(p); p = n }
        val before = p

        // trim A's start past the phrase's start: the choice keeps only what A still has
        edit { Edits.trimStart(it, "A", 3 * s) }
        assertEquals(listOf(CompRange(3 * s, 4 * s, "A")), p.v().comp)
        assertEquals("C", heard(p, 2.5)); assertEquals("A", heard(p, 3.5))
        // delete A: back to the stack there
        edit { Edits.deleteClip(it, "A") }
        assertTrue(p.v().comp.isEmpty()); assertEquals("C", heard(p, 3.5))
        // undo twice: exactly as before, choices included
        p = h.undo(p)!!; p = h.undo(p)!!
        assertEquals(before, p)

        // move B (with a phrase chosen from it) along the track: its phrase moves with it and wins where it lands
        p = Edits.paintComp(p, "B", 5 * s, 6 * s)
        edit { Edits.moveClip(it, "B", 1 * s) } // B now 1–9 s; its phrase 6–7 s
        assertEquals(listOf(CompRange(2 * s, 4 * s, "A"), CompRange(6 * s, 7 * s, "B")), p.v().comp)
        edit { Edits.moveClip(it, "B", 0) } // back to 0 s: phrase 5–6 s
        assertEquals(CompRange(5 * s, 6 * s, "B"), p.v().comp.last())
        // moving a take over another take's phrase: the moved take's own phrase replaces only its own bounds
        edit { Edits.paintComp(it, "C", 6 * s, 8 * s) }
        edit { Edits.moveClip(it, "B", 2 * s) } // B's phrase now 7–8 s, inside C's 6–8 s
        assertEquals(listOf(CompRange(2 * s, 4 * s, "A"), CompRange(6 * s, 7 * s, "C"), CompRange(7 * s, 8 * s, "B")), p.v().comp)

        // duplicate: a regular new clip, heard across all of itself, no choices copied
        val (dp, copy) = Edits.duplicate(p, "A")
        assertEquals(copy, heard(dp, 9.0)); assertTrue(dp.v().comp.none { it.clipId == copy })
        // a new take over a comp is heard where it was recorded
        val rec = Edits.addClip(p, p.v().id, clip("R", 3 * s, 4 * s))
        assertEquals(listOf(CompRange(2 * s, 3 * s, "A"), CompRange(7 * s, 8 * s, "B")), rec.v().comp)
        assertEquals("R", heard(rec, 3.5)); assertEquals("R", heard(rec, 6.5))
        // "use whole take" clears the choices across it
        val whole = Edits.bringToTop(p, "A")
        assertTrue(whole.v().comp.none { it.start < 8 * s && it.endExclusive > 0 })
        assertEquals("A", heard(whole, 7.5))
        assertEquals(p, h.undo(whole.also { h.push(p) }))
    }

    @Test
    fun choicesTravelBetweenTracks() {
        var p = Edits.paintComp(abc(), "A", 2 * s, 4 * s)
        val (p1, v2) = Edits.addTrack(p, "Vocal 2", TrackKind.VOCAL, false)
        p = Edits.addClip(p1, v2.id, Clip("X", "C.wav", "Take X", 0, 0, 8 * s, 28 * s, 1))
        p = Edits.addClip(p, v2.id, Clip("Y", "B.wav", "Take Y", 0, 0, 8 * s, 28 * s, 1))
        p = Edits.paintComp(p, "X", 1 * s, 3 * s)
        // A moves to Vocal 2 (shifted 1 s): its phrase goes too and replaces X's choice only over its own bounds
        val moved = Edits.moveClipToTrack(p, "A", v2.id, 1 * s)
        assertTrue(moved.v().comp.isEmpty())
        assertEquals(listOf(CompRange(s, 3 * s, "X"), CompRange(3 * s, 5 * s, "A")), moved.track(v2.id)!!.comp)
        assertEquals("X", heard(moved, 2.0, "Vocal 2")); assertEquals("A", heard(moved, 4.0, "Vocal 2")); assertEquals("A", heard(moved, 7.0, "Vocal 2"))
        // a whole track merged into another: the incoming takes win over their extent, their own phrases included
        val merged = Edits.mergeTrack(p, v2.id, p.v().id)
        assertEquals(listOf(CompRange(1 * s, 3 * s, "X")), merged.v().comp)
        assertEquals("Y", heard(merged, 0.5)); assertEquals("X", heard(merged, 2.0)); assertEquals("Y", heard(merged, 3.5))
        // to a new track of its own
        val (np, nt) = Edits.moveClipToNewTrack(p, "A")
        assertEquals(listOf(CompRange(2 * s, 4 * s, "A")), np.track(nt!!)!!.comp)
    }

    @Test
    fun normalizeDropsWhatCannotBeRight() {
        val p = abc()
        val clips = p.v().clips
        val messy = listOf(CompRange(5 * s, 9 * s, "A"), CompRange(2 * s, 1 * s, "B"), CompRange(1 * s, 3 * s, "gone"), CompRange(0, 6 * s, "B"))
        // past A's end cut, reversed and dangling dropped, the later overlapping choice wins
        assertEquals(listOf(CompRange(0, 6 * s, "B"), CompRange(6 * s, 8 * s, "A")), Comp.normalize(clips, messy))
    }

    // ---- exports

    @Test
    fun exportsPlayTheCompAndKeepEveryTake() {
        val p = Edits.paintComp(Edits.paintComp(abc().copy(crossfadeMs = 10), "A", 1 * s, 6 * s), "B", 3 * s, 5 * s)
        // REAPER: one item per phrase, each holding all three takes with the chosen one active
        val items = TakeLayout.native(p.v().clips, p.crossfadeFrames, p.v().comp)
        assertNotNull(items)
        assertEquals(listOf("C", "A", "B", "A", "C"), items!!.map { it.takes[it.active].id })
        assertTrue(items.all { it.takes.map(Clip::id).toSet() == setOf("A", "B", "C") })
        val rpp = Rpp.build(p)
        assertEquals(5, Regex("<ITEM").findAll(rpp).count())
        // the item for B's phrase starts at 3 s with B active; switching takes in REAPER plays the same moment of another
        val b = items[2]
        assertEquals(3 * s, b.piece.start); assertEquals("B", b.takes[b.active].id)
        assertEquals(15, Regex("(?m)^\\s*<SOURCE WAVE").findAll(rpp).count()) // 5 items × 3 takes
        // DAWproject: the audible track plays the phrases; every take is on its own muted track, whole
        val xml = DawProjectXml.project(p)
        for (t in listOf("Take A", "Take B", "Take C")) assertTrue(t, xml.contains("Vocal 1 — $t"))
        // the export files hold each take's file once
        val zip = File(audio.parentFile, "x.zip")
        SourceCache(audio).use { Exporters.reaperZip(p, it, zip) { true } }
        ZipFile(zip).use { z -> assertEquals(3, z.entries().toList().count { it.name.endsWith(".wav") }) }
    }

    // ---- saving

    @Test
    fun savedChoicesReopenAndBadOnesAreRepairedNotLost() {
        val root = File(audio.parentFile, "projects")
        val store = ProjectStore(root)
        var p = store.create("Comp")
        val (p1, v) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = p1
        for (id in listOf("A", "B")) p = Edits.addClip(p, v.id, clip(id, 0, 8 * s))
        p = Edits.paintComp(p, "A", 2 * s, 3 * s)
        store.save(p)
        val back = store.load(p.id)!!
        assertEquals(p.tracks, back.tracks)
        assertNull(store.repairComp(back))
        // a damaged file: a choice naming a take that isn't there, and one past its take's end
        val pj = File(root, "${p.id}/project.json")
        val damaged = pj.readText().replace("\"clipId\": \"A\"", "\"clipId\": \"nope\"")
            .replace("\"comp\": [\n", "\"comp\": [\n                {\"start\": 0, \"endExclusive\": 999999999, \"clipId\": \"B\"},\n")
        pj.writeText(damaged)
        val loaded = store.load(p.id)!!
        val (fixed, msg) = store.repairComp(loaded)!!
        assertEquals(listOf(CompRange(0, 8 * s, "B")), fixed.track(v.id)!!.comp)
        assertTrue(msg, msg.contains("Vocal 1") && msg.contains(store.compRepairCopy(p.id).name))
        assertEquals("the file as it was is kept", damaged, store.compRepairCopy(p.id).readText())
        // and a save never writes a dangling choice
        store.save(loaded)
        assertEquals(listOf(CompRange(0, 8 * s, "B")), store.load(p.id)!!.track(v.id)!!.comp)
    }
}
