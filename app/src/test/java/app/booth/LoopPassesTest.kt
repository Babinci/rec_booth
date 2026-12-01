package app.booth

import app.booth.audio.Mixer
import app.booth.audio.SourceCache
import app.booth.audio.Wav
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.export.Exporters
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.Layers
import app.booth.model.LoopPasses
import app.booth.model.LoopRegion
import app.booth.model.PassSession
import app.booth.model.PendingTake
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/** 1.5: one recording over the loop, cut into one take per lap. */
class LoopPassesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val a = 96_000L
    private val b = 144_000L
    private val l = b - a
    private val s = PassSession("sess", a, b)

    private fun split(u: Long, n: Long) = LoopPasses.split(s, "rec.wav", "Take 5", u, n)
    private fun byIndex(c: List<Clip>) = c.sortedBy { it.passIndex }

    @Test
    fun aSessionWhoseTimingChangedIsCutPerStretch() {
        // one stretch: exactly the plain split
        assertEquals(split(95_880, 108_120), LoopPasses.splitMapped(s, "rec.wav", "Take 5", 108_120, listOf(0L to 95_880L)))
        // the delay grew by 2,400 frames (50 ms) at file frame 60,000, during lap 2: u drops from 86,400 to 84,000
        val n = 160_000L
        val clips = LoopPasses.splitMapped(s, "rec.wav", "Take 5", n, listOf(0L to 86_400L, 60_000L to 84_000L))
        val laps = byIndex(clips)
        assertEquals(listOf(1, 2, 3, 4), laps.map { it.passIndex })
        // lap 1 lies wholly in the first stretch: it starts at file frame A − u1 = 9,600
        assertEquals(9_600L, laps[0].offset); assertEquals(l, laps[0].length); assertEquals(a, laps[0].start)
        // lap 2: 2,400 frames of it are before the change, 45,600 after: it is cut by the second stretch (A + L − u2)
        assertEquals(60_000L, laps[1].offset); assertEquals(l, laps[1].length); assertEquals(a, laps[1].start)
        // laps 3 and 4 follow on in the second stretch; the last, partial one runs to the end of the file
        assertEquals(108_000L, laps[2].offset); assertEquals(l, laps[2].length); assertEquals(a, laps[2].start)
        assertEquals(156_000L, laps[3].offset); assertEquals(4_000L, laps[3].length); assertEquals(n, laps[3].windowUntil)
        // the 2,400 frames at the change (57,600–60,000) belong to no lap; the windows stay in order
        assertEquals(57_600L, laps[0].windowUntil); assertEquals(60_000L, laps[1].windowFrom)
        assertEquals(laps[1].windowUntil, laps[2].windowFrom)
        // stacking as ever: newest complete lap on top, the partial just below
        assertEquals(listOf("Take 5.1", "Take 5.2", "Take 5.4 partial", "Take 5.3"), clips.map { it.name })
        assertEquals(setOf("sess-p1", "sess-p2", "sess-p3", "sess-p4"), clips.map { it.id }.toSet())
        assertEquals(3 to 1, LoopPasses.counts(clips, s))
    }

    @Test
    fun thePlanExample() {
        // U = 95,880 (120 frames before A), N = 108,120: two complete laps and a quarter
        val clips = split(95_880, 108_120)
        val (p1, p2, p3) = byIndex(clips)
        assertEquals(listOf(a, a, a), listOf(p1.start, p2.start, p3.start))
        assertEquals(listOf(120L, 48_120L, 96_120L), listOf(p1.offset, p2.offset, p3.offset))
        assertEquals(listOf(l, l, 12_000L), listOf(p1.length, p2.length, p3.length))
        assertEquals(listOf("Take 5.1", "Take 5.2", "Take 5.3 partial"), listOf(p1.name, p2.name, p3.name))
        // windows: the first owns the 120 frames before A as trim handle; laps never overlap
        assertEquals(0L to 48_120L, p1.windowFrom to p1.windowUntil)
        assertEquals(48_120L to 96_120L, p2.windowFrom to p2.windowUntil)
        assertEquals(96_120L to 108_120L, p3.windowFrom to p3.windowUntil)
        // one file, unique ids from the session, the whole file length as source
        assertEquals(setOf("rec.wav"), clips.map { it.file }.toSet())
        assertEquals(listOf("sess-p1", "sess-p3", "sess-p2"), clips.map { it.id })
        assertTrue(clips.all { it.sourceFrames == 108_120L && it.passSession == "sess" })
        // stacking: the newest complete lap on top, the partial just below it
        assertEquals("Take 5.2", clips.last().name)
        assertEquals("Take 5.3 partial", clips[clips.size - 2].name)
        assertEquals(2 to 1, LoopPasses.counts(clips, s))
    }

    @Test
    fun edgesOfASession() {
        // stopped exactly at B: one complete lap, nothing partial
        assertEquals(listOf(l), split(a - 120, l + 120).map { it.length })
        // one frame into the next lap: a one-frame partial, kept
        val one = split(a - 120, l + 121)
        assertEquals(listOf(l, 1L), byIndex(one).map { it.length })
        assertEquals("Take 5.1", one.last().name)
        // capture started late, 4,000 frames into the first lap: that lap is partial and starts where it was sung
        val late = byIndex(split(a + 4_000, 2 * l))
        assertEquals(a + 4_000, late[0].start); assertEquals(0L, late[0].offset); assertEquals(l - 4_000, late[0].length)
        assertEquals(0L to l - 4_000, late[0].windowFrom to late[0].windowUntil)
        assertEquals(a, late[1].start); assertEquals(l, late[1].length)
        assertEquals("the complete lap is heard", "Take 5.2", split(a + 4_000, 2 * l).last().name)
        // no complete lap: the latest partial is on top
        assertEquals("Take 5.1 partial", split(a - 50, 1_000).last().name)
        // all of it before A: kept on the straight timeline, not thrown away
        val pre = split(a - 10_000, 5_000)
        assertEquals(1, pre.size); assertEquals(a - 10_000, pre[0].start); assertNull(pre[0].passIndex)
        // nothing recorded: nothing
        assertTrue(split(a, 0).isEmpty())
        // incommensurate sizes: laps tile the file exactly, in capture order, with no gap or overlap
        val u = a - 333; val n = 7 * l + 4_321
        val laps = byIndex(split(u, n))
        assertEquals(8, laps.size)
        var next = 0L
        for (c in laps) { assertEquals(next, maxOf(c.sourceFrom, if (c.passIndex == 1) 0 else c.offset)); next = c.windowUntil!! }
        assertEquals(n, next)
        assertEquals(n - 333, laps.sumOf { it.length })
    }

    @Test
    fun aLapCanNotBeTrimmedIntoTheNext() {
        var p = Project(id = "x", name = "x", createdAt = 0)
        val (p1, t) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = p1
        for (c in split(95_880, 108_120)) p = Edits.addClip(p, t.id, c)
        fun clip(id: String) = p.findClip(id)!!.second
        // pass 2 can't grow to the left past its lap, nor to the right past it
        p = Edits.trimStart(p, "sess-p2", 0); assertEquals(a, clip("sess-p2").start); assertEquals(48_120L, clip("sess-p2").offset)
        p = Edits.trimEnd(p, "sess-p2", 10 * b); assertEquals(b, clip("sess-p2").end)
        // pass 1 owns the 120 frames sung before A
        p = Edits.trimStart(p, "sess-p1", 0); assertEquals(a - 120, clip("sess-p1").start); assertEquals(0L, clip("sess-p1").offset)
        p = Edits.trimEnd(p, "sess-p1", 10 * b); assertEquals(b, clip("sess-p1").end)
        // the partial can't grow past what was recorded
        p = Edits.trimEnd(p, "sess-p3", 10 * b); assertEquals(a + 12_000, clip("sess-p3").end)
        // split and copy keep the lap's window
        val (sp, right) = Edits.split(p, "sess-p2", a + 10_000)
        p = sp
        val r = clip(right!!)
        assertEquals(48_120L to 96_120L, r.windowFrom to r.windowUntil)
        p = Edits.trimStart(p, r.id, 0); assertEquals("the right half grows back only to its lap's start", a, clip(r.id).start)
        val (dp, copy) = Edits.duplicate(p, "sess-p3")
        assertEquals(96_120L to 108_120L, dp.findClip(copy)!!.second.let { it.windowFrom to it.windowUntil })
        // whatever is heard comes from inside each clip's own window, crossfades included
        for (pc in Layers.pieces(p.tracks[0].clips, p.crossfadeFrames)) {
            assertTrue("${pc.clip.name}: ${pc.offset} in window", pc.offset >= pc.clip.sourceFrom && pc.offset + pc.length <= pc.clip.sourceUntil)
        }
    }

    /** A take file whose 24-bit samples count up, so every byte says where it came from. */
    private fun ramp(f: File, n: Int) {
        val x = FloatArray(n) { ((it % 4_000_000) - 2_000_000) / 8_388_608f }
        WavWriter(f, SAMPLE_RATE, 1, 24).use { it.write(x, 0, n) }
    }
    private fun pcm(f: File): ByteArray { val i = Wav.readInfo(f); return f.readBytes().copyOfRange(i.dataOffset.toInt(), (i.dataOffset + i.frames * i.frameBytes).toInt()) }

    @Test
    fun exportsGiveEachLapItsOwnExactFile() {
        val audio = tmp.newFolder("audio")
        val n = 108_120
        ramp(File(audio, "rec.wav"), n)
        var p = Project(id = "x", name = "Passes", createdAt = 0)
        val (p1, t) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = p1
        val clips = split(95_880, n.toLong())
        for (c in clips) p = Edits.addClip(p, t.id, c)
        val zip = File(tmp.root, "x.zip"); val daw = File(tmp.root, "x.dawproject")
        SourceCache(audio).use { sc -> Exporters.reaperZip(p, sc, zip) { true }; Exporters.dawProject(p, sc, daw) { true } }
        val original = pcm(File(audio, "rec.wav"))
        for ((z, prefix) in listOf(zip to "Passes/audio/", daw to "audio/")) ZipFile(z).use { f ->
            val names = f.entries().toList().map { it.name }.filter { it.endsWith(".wav") }.sorted()
            assertEquals(listOf("${prefix}rec pass 1.wav", "${prefix}rec pass 2.wav", "${prefix}rec pass 3.wav"), names)
            // the laps put back together in capture order are the recording, byte for byte
            val parts = names.map { name -> File(tmp.root, "part.wav").also { o -> f.getInputStream(f.getEntry(name)).use { o.outputStream().use { w -> it.copyTo(w) } } }.let(::pcm) }
            assertArrayEquals(original, parts.reduce { x, y -> x + y })
        }
        // the REAPER items point into those files: pass 2 plays its file from 0, pass 1 from frame 120
        val (view, _) = Exporters.passFiles(p)
        val v = view.tracks[0].clips.associateBy { it.id }
        assertEquals("rec pass 2.wav", v["sess-p2"]!!.file); assertEquals(0L, v["sess-p2"]!!.offset); assertEquals(l, v["sess-p2"]!!.sourceFrames)
        assertEquals(120L, v["sess-p1"]!!.offset)
        // and they sound exactly the same as the phone
        fun render(q: Project, dir: File) = FloatArray(2 * 60_000).also { o -> SourceCache(dir).use { Mixer(it).render(q, a - 1000, 60_000, o) } }
        val cut = tmp.newFolder("cut")
        for ((name, sl) in Exporters.passFiles(p).second) {
            ZipFile(zip).use { f -> f.getInputStream(f.getEntry("Passes/audio/$name")).use { File(cut, name).outputStream().use { w -> it.copyTo(w) } } }
            assertEquals("rec.wav", sl.source)
        }
        assertArrayEquals(render(p, audio), render(view, cut), 0f)
    }

    @Test
    fun anInterruptedSessionIsRecoveredAsPasses() {
        val root = tmp.newFolder("projects")
        val store = ProjectStore(root)
        var p = store.create("Crash")
        val (p1, t) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = p1.copy(loopRegion = LoopRegion(a, b), loopEnabled = true)
        val file = "Vocal 1 take 1.wav"
        p = p.copy(pendingTake = PendingTake(file, t.id, "Take 1", a - 120, PassSession("s9", a, b)))
        store.save(p)
        // the writer died between checkpoints: the header says less than the file holds
        val f = File(store.audioDir(p.id), file)
        ramp(f, 2 * 48_000 + 5_000)
        RandomAccessFile(f, "rw").use { r -> r.seek(40); r.write(byteArrayOf(0, 0, 0, 0)) }
        val (rec, msg) = store.recoverPendingTake(store.load(p.id)!!)!!
        assertNull(rec.pendingTake)
        assertTrue(msg, msg.contains("2 full passes") && msg.contains("1 partial"))
        assertEquals(listOf("s9-p1", "s9-p3", "s9-p2"), rec.tracks[0].clips.map { it.id })
        assertEquals("laps of 48,000, then 101,000 − 120 − 96,000", listOf(4_880L, l, l), rec.tracks[0].clips.map { it.length }.sorted())
        // reopening twice gives the same project, and the audio file is untouched by it
        val bytes = f.readBytes()
        val again = store.load(p.id)!!
        assertEquals(rec.tracks, again.tracks)
        assertNull(store.recoverPendingTake(again))
        assertEquals(rec.tracks, store.load(p.id)!!.tracks)
        assertArrayEquals(bytes, f.readBytes())
    }

    @Test
    fun anUnreadableRecordingIsKeptNotDeleted() {
        val root = tmp.newFolder("projects")
        val store = ProjectStore(root)
        var p = store.create("Broken")
        val (p1, t) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = p1.copy(pendingTake = PendingTake("x.wav", t.id, "Take 1", a, PassSession("s1", a, b)))
        store.save(p)
        val f = File(store.audioDir(p.id), "x.wav")
        f.writeBytes(ByteArray(4096) { 0x55 }) // not a WAV at all
        val (rec, msg) = store.recoverPendingTake(store.load(p.id)!!)!!
        assertTrue("kept: $msg", f.exists() && msg.contains("kept"))
        assertTrue(rec.tracks[0].clips.isEmpty())
    }

    @Test
    fun loopsTooShortForPasses() {
        val base = Project(id = "x", name = "x", createdAt = 0)
        val (p1, t) = Edits.addTrack(base, "Beat", TrackKind.BEAT, false)
        val p = Edits.addClip(p1, t.id, Clip("c", "b.wav", "b", 0, 0, 10 * 48_000L, 10 * 48_000L))
        assertEquals("Mark a loop first", LoopPasses.problem(p))
        assertTrue(LoopPasses.problem(p.copy(loopRegion = LoopRegion(0, 11_999)))!!.contains("too short"))
        assertNull(LoopPasses.problem(p.copy(loopRegion = LoopRegion(0, 12_000))))
        // a session stops itself after 1,000 laps, or before its WAV outgrows 4 GiB with a long loop
        assertEquals(1_000 * 12_000L, LoopPasses.frameLimit(LoopRegion(0, 12_000)))
        val long = LoopPasses.frameLimit(LoopRegion(0, 60 * 48_000L))
        assertTrue(long < 1_000 * 60 * 48_000L && 44 + 3 * long <= 0xFFFFFFFFL)
    }
}
