package app.booth

import app.booth.audio.Mixer
import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.data.ProjectStore
import app.booth.export.Rpp
import app.booth.model.Clip
import app.booth.model.DEFAULT_CROSSFADE_MS
import app.booth.model.Edits
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import app.booth.model.newId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Moving takes between tracks, merging tracks, choosing the top take, crossfade length, and old projects. */
class TracksTest {
    private lateinit var audio: File

    @Before
    fun setUp() {
        audio = File(System.getProperty("java.io.tmpdir"), "booth-tracks-${System.nanoTime()}/audio").also { it.mkdirs() }
    }

    private fun wav(name: String, x: FloatArray) = WavWriter(File(audio, name), SAMPLE_RATE, 1, 24).use { it.write(x, 0, x.size) }
    private fun dc(level: Float, frames: Int) = FloatArray(frames) { level }
    private fun clip(file: String, start: Long, len: Long) = Clip(newId(), file, file.removeSuffix(".wav"), start, 0, len, len, 1)
    private fun render(p: Project, frames: Int = 48000): FloatArray = SourceCache(audio).use { sc ->
        FloatArray(frames * 2).also { Mixer(sc).render(p, 0, frames, it) }
    }

    /** Like the old app left things: Vocal 1 with take A, and the take recorded over it on its own track, Vocal 2. */
    private fun twoTracks(): Pair<Project, List<String>> {
        wav("a.wav", dc(0.5f, 48000))
        wav("b.wav", dc(0.25f, 12000))
        var p = Project(id = "t", name = "T", createdAt = 0)
        val (p1, v1) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, false)
        val (p2, v2) = Edits.addTrack(p1, "Vocal 2", TrackKind.VOCAL, true)
        val a = clip("a.wav", 0, 48000)
        val b = clip("b.wav", 12000, 12000)
        p = Edits.addClip(Edits.addClip(p2, v1.id, a), v2.id, b)
        return p to listOf(v1.id, v2.id, a.id, b.id)
    }

    @Test
    fun takeMovedToAnotherTrackGoesOnTop() {
        val (p, ids) = twoTracks()
        val (v1, v2, a, b) = ids
        // separate tracks: both takes play at once
        assertEquals(0.75f, render(p)[18000 * 2], 1e-6f)
        val moved = Edits.moveClipToTrack(p, b, v1, 12000)
        assertEquals(listOf(a, b), moved.track(v1)!!.clips.map { it.id })
        assertTrue(moved.track(v2)!!.clips.isEmpty())
        // one track: the moved take is heard over the older one
        val r = render(moved)
        assertEquals(0.25f, r[18000 * 2], 1e-6f)
        assertEquals(0.5f, r[6000 * 2], 1e-6f)
        // it keeps its length and audio, at the new time
        val there = Edits.moveClipToTrack(p, b, v1, 30000).findClip(b)!!.second
        assertEquals(30000L, there.start); assertEquals(12000L, there.length)
        // moving the older take onto the other track puts IT on top instead
        val other = Edits.moveClipToTrack(p, a, v2, 0)
        assertEquals(listOf(b, a), other.track(v2)!!.clips.map { it.id })
        assertEquals(0.5f, render(other)[18000 * 2], 1e-6f)
    }

    @Test
    fun movingAlongItsOwnTrackKeepsTheStack() {
        val (p, ids) = twoTracks()
        val (v1, _, a, b) = ids
        val one = Edits.moveClipToTrack(p, b, v1, 12000)
        val again = Edits.moveClipToTrack(one, a, v1, 1000) // same track: just a move in time
        assertEquals(listOf(a, b), again.track(v1)!!.clips.map { it.id })
        assertEquals(1000L, again.findClip(a)!!.second.start)
        // unknown track or clip: nothing happens
        assertEquals(one, Edits.moveClipToTrack(one, b, "nope", 0))
        assertEquals(one, Edits.moveClipToTrack(one, "nope", v1, 0))
    }

    @Test
    fun moveToNewTrackRightBelow() {
        val (p0, ids) = twoTracks()
        val (v1, v2, a, _) = ids
        val (p, newTrack) = Edits.moveClipToNewTrack(p0, a)
        assertNotNull(newTrack)
        assertEquals(listOf(v1, newTrack, v2), p.tracks.map { it.id })
        val t = p.track(newTrack)!!
        assertEquals("Vocal 3", t.name); assertEquals(TrackKind.VOCAL, t.kind)
        assertEquals(listOf(a), t.clips.map { it.id })
        assertEquals(0L, t.clips[0].start)
        assertTrue(p.track(v1)!!.clips.isEmpty())
        assertEquals("the armed track stays armed", v2, p.armedTrackId)
    }

    @Test
    fun mergeTrackFoldsTakesOnTopAndRemovesIt() {
        val (p, ids) = twoTracks()
        val (v1, v2, a, b) = ids
        val merged = Edits.mergeTrack(p, v2, v1)
        assertEquals(listOf(v1), merged.tracks.map { it.id })
        assertEquals(listOf(a, b), merged.track(v1)!!.clips.map { it.id })
        assertEquals("the armed track was merged away, so its target is armed", v1, merged.armedTrackId)
        // the same as having recorded B over A on one track
        val oneTrack = Edits.moveClipToTrack(p, b, v1, 12000).let { Edits.deleteTrack(it, v2) }
        val x = render(merged); val y = render(oneTrack)
        for (i in x.indices) assertEquals(x[i], y[i], 0f)
        // the other way round: A lands on top of B
        val up = Edits.mergeTrack(p, v1, v2)
        assertEquals(listOf(b, a), up.track(v2)!!.clips.map { it.id })
        assertEquals(v2, up.armedTrackId)
        // nonsense requests change nothing
        assertEquals(p, Edits.mergeTrack(p, v1, v1))
        assertEquals(p, Edits.mergeTrack(p, v1, "nope"))
    }

    @Test
    fun mergingIntoTheBeatTrackDisarms() {
        val (p0, ids) = twoTracks()
        val (_, v2, _, _) = ids
        val (p, beat) = Edits.addTrack(p0, "Beat", TrackKind.BEAT, false)
        val merged = Edits.mergeTrack(p, v2, beat.id)
        assertNull(merged.armedTrackId)
    }

    @Test
    fun bringToTopChoosesWhichTakeIsHeard() {
        val (p, ids) = twoTracks()
        val (v1, _, a, b) = ids
        val one = Edits.moveClipToTrack(p, b, v1, 12000)
        val clips = one.track(v1)!!.clips
        assertTrue(Layers.isCovered(clips, a)); assertFalse(Layers.isCovered(clips, b))
        val swapped = Edits.bringToTop(one, a)
        assertEquals(listOf(b, a), swapped.track(v1)!!.clips.map { it.id })
        assertEquals(0.5f, render(swapped)[18000 * 2], 1e-6f)
        assertEquals("already on top: unchanged", swapped, Edits.bringToTop(swapped, a))
        // a clip nothing overlaps is not covered, wherever it is in the list
        val apart = Edits.moveClip(one, b, 60000)
        assertFalse(Layers.isCovered(apart.track(v1)!!.clips, a))
    }

    @Test
    fun crossfadeLengthIsAProjectSetting() {
        val (p0, ids) = twoTracks()
        val (v1, _, _, b) = ids
        val p = Edits.moveClipToTrack(p0, b, v1, 12000)
        assertEquals(10, DEFAULT_CROSSFADE_MS)
        assertEquals(480L, p.crossfadeFrames)
        assertEquals("3 ms is the shortest", Layers.EDGE_FADE, p.copy(crossfadeMs = 0).crossfadeFrames)
        for (ms in listOf(3, 10, 25, 50, 100)) {
            val q = p.copy(crossfadeMs = ms)
            val xf = q.crossfadeFrames
            val pieces = Layers.pieces(q.track(v1)!!.clips, xf)
            assertEquals(3, pieces.size)
            assertEquals("$ms ms: older take runs on under the new one", 12000 + xf, pieces[0].end)
            assertEquals(xf, pieces[0].fadeOut); assertEquals(xf, pieces[1].fadeIn)
            assertEquals(xf, pieces[1].fadeOut); assertEquals(24000 - xf, pieces[2].start)
            assertEquals("outer edges keep the short declick", Layers.EDGE_FADE, pieces[0].fadeIn)
            val r = render(q)
            // the crossfade happens inside the new take: it starts exactly at its edge and is complete after xf
            assertEquals(0.5f, r[11990 * 2], 1e-6f)
            assertEquals(0.25f, r[(12000 + xf.toInt() + 5) * 2], 1e-6f)
            val mid = r[(12000 + xf.toInt() / 2) * 2]
            assertTrue("$ms ms: halfway $mid", mid in 0.37f..0.38f)
            // REAPER gets the same fades
            val rpp = Rpp.build(q)
            val sec = mapOf(3 to "0.003", 10 to "0.01", 25 to "0.025", 50 to "0.05", 100 to "0.1")[ms]
            assertTrue(rpp.contains("FADEOUT 0 $sec ")); assertTrue(rpp.contains("FADEIN 0 $sec "))
        }
        // two takes of the same level stay perfectly level through a long crossfade
        wav("c.wav", dc(0.5f, 12000))
        val same = Edits.addClip(Edits.deleteTrack(p0, ids[1]).copy(crossfadeMs = 100), v1, clip("c.wav", 12000, 12000))
        val r = render(same)
        for (i in 200 until 47800) assertEquals("frame $i", 0.5f, r[i * 2], 1e-6f)
    }

    @Test
    fun shortTakesGetShorterCrossfades() {
        wav("a.wav", dc(0.5f, 48000))
        wav("s.wav", dc(0.25f, 1000))
        var p = Project(id = "s", name = "S", createdAt = 0, crossfadeMs = 100)
        val (p1, v) = Edits.addTrack(p, "Vocal 1", TrackKind.VOCAL, true)
        p = Edits.addClip(Edits.addClip(p1, v.id, clip("a.wav", 0, 48000)), v.id, clip("s.wav", 20000, 1000))
        val pieces = Layers.pieces(p.tracks[0].clips, p.crossfadeFrames)
        assertEquals(500L, pieces[1].fadeIn); assertEquals(500L, pieces[1].fadeOut)
        val r = render(p)
        for (i in 200 until 47800) assertTrue("frame $i", r[i * 2] in 0.25f..0.5f)
    }

    /** A project saved by rec_booth 1.0 (from the emulator run) opens unchanged, and can be tidied up. */
    @Test
    fun projectFromVersion10Opens() {
        val root = File(audio.parentFile, "store")
        val json = javaClass.classLoader!!.getResource("v1_project.json")!!.readText()
        assertFalse(json.contains("crossfadeMs"))
        val store = ProjectStore(root)
        File(root, "9c77bad4").mkdirs()
        File(root, "9c77bad4/project.json").writeText(json)
        val p = store.load("9c77bad4")!!
        assertEquals("Session Nov 20, 2026", p.name)
        assertEquals(listOf("Beat", "Vocal 1", "Vocal 2"), p.tracks.map { it.name })
        assertEquals(listOf("Take 1"), p.tracks[1].clips.map { it.name })
        assertEquals(listOf("Take 2"), p.tracks[2].clips.map { it.name })
        assertEquals(DEFAULT_CROSSFADE_MS, p.crossfadeMs)
        // the two vocal tracks the old version made fold into one
        val merged = Edits.mergeTrack(p, p.tracks[2].id, p.tracks[1].id)
        assertEquals(listOf("Take 1", "Take 2"), merged.tracks[1].clips.map { it.name })
        store.save(merged)
        assertEquals(merged.copy(modifiedAt = 0, formatVersion = app.booth.data.ProjectStore.FORMAT), store.load("9c77bad4")!!.copy(modifiedAt = 0))
    }
}
