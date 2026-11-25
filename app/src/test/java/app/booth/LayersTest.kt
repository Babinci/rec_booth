package app.booth

import app.booth.audio.Mixer
import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.export.Exporters
import app.booth.export.Rpp
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.Layers
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.TrackKind
import app.booth.model.newId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Overlapping clips on one track: the newest is heard, the older audio stays underneath. */
class LayersTest {
    private lateinit var audio: File
    private val f = Layers.EDGE_FADE // 144 frames: the declick at free edges
    private val x = Project(id = "", name = "", createdAt = 0).crossfadeFrames // 480 frames: the default crossfade

    @Before
    fun setUp() {
        audio = File(System.getProperty("java.io.tmpdir"), "booth-layers-${System.nanoTime()}/audio").also { it.mkdirs() }
    }

    private fun wav(name: String, x: FloatArray) = WavWriter(File(audio, name), SAMPLE_RATE, 1, 24).use { it.write(x, 0, x.size) }
    private fun dc(level: Float, frames: Int) = FloatArray(frames) { level }
    private fun clip(file: String, start: Long, len: Long, offset: Long = 0, source: Long = offset + len) =
        Clip(newId(), file, file.removeSuffix(".wav"), start, offset, len, source, 1)

    /** A vocal track: take A over the whole second, then take B recorded over 0.25–0.5 s. */
    private fun punchIn(bLevel: Float = 0.25f): Triple<Project, Clip, Clip> {
        wav("a.wav", dc(0.5f, 48000))
        wav("b.wav", dc(bLevel, 12000))
        val (p0, t) = Edits.addTrack(Project(id = "l", name = "L", createdAt = 0), "Vocal 1", TrackKind.VOCAL, true)
        val a = clip("a.wav", 0, 48000)
        val b = clip("b.wav", 12000, 12000)
        return Triple(Edits.addClip(Edits.addClip(p0, t.id, a), t.id, b), a, b)
    }

    private fun render(p: Project, frames: Int = 48000): FloatArray = SourceCache(audio).use { sc ->
        FloatArray(frames * 2).also { Mixer(sc).render(p, 0, frames, it) }
    }

    @Test
    fun newestClipIsHeardAndJoinsCrossfade() {
        val (p, a, b) = punchIn()
        val pieces = Layers.pieces(p.tracks[0].clips)
        assertEquals(3, pieces.size)
        val (a1, pb, a2) = pieces
        // A plays until B starts, and carries on 3 ms under B's fade-in
        assertEquals(a.id, a1.clip.id); assertEquals(0L, a1.start); assertEquals(12000 + f, a1.end); assertEquals(f, a1.fadeOut)
        assertEquals(b.id, pb.clip.id); assertEquals(12000L, pb.start); assertEquals(24000L, pb.end); assertEquals(f, pb.fadeIn); assertEquals(f, pb.fadeOut)
        // A comes back 3 ms before B ends, playing the audio that was under B
        assertEquals(a.id, a2.clip.id); assertEquals(24000 - f, a2.start); assertEquals(48000L, a2.end); assertEquals(24000 - f, a2.offset); assertEquals(f, a2.fadeIn)

        val out = render(p)
        assertEquals(0.5f, out[6000 * 2], 1e-6f)
        assertEquals("only the newest take is heard, not the sum", 0.25f, out[18000 * 2], 1e-6f)
        assertEquals(0.5f, out[36000 * 2], 1e-6f)
        // the crossfade moves smoothly between the two levels
        for (i in 12000 until 12000 + f.toInt()) { val v = out[i * 2]; assertTrue("$i: $v", v in 0.25f..0.5f) }
    }

    @Test
    fun crossfadesKeepFullLevel() {
        // the same level on both takes: if the fades are complementary the join is perfectly flat
        val (p, _, _) = punchIn(bLevel = 0.5f)
        val out = render(p)
        for (i in f.toInt() until 48000 - f.toInt()) assertEquals("frame $i", 0.5f, out[i * 2], 1e-6f)
    }

    @Test
    fun audioUnderneathComesBackAndOrderNeverChanges() {
        val (p, a, b) = punchIn()
        val track = p.tracks[0].id
        val plain = run {
            val (p0, t) = Edits.addTrack(Project(id = "l", name = "L", createdAt = 0), "Vocal 1", TrackKind.VOCAL, true)
            render(Edits.addClip(p0, t.id, a.copy()))
        }
        // deleting the newer take brings the older one back, untouched
        val deleted = render(Edits.deleteClip(p, b.id))
        for (i in plain.indices) assertEquals(plain[i], deleted[i], 0f)

        // moving the newer take keeps it on top: it now covers 0.625–0.875 s instead
        val moved = Edits.moveClip(p, b.id, 30000)
        assertEquals(listOf(a.id, b.id), moved.track(track)!!.clips.map { it.id })
        val m = render(moved)
        assertEquals(0.5f, m[18000 * 2], 1e-6f)
        assertEquals(0.25f, m[36000 * 2], 1e-6f)

        // moving the OLDER take keeps it underneath
        val movedA = Edits.moveClip(p, a.id, 2000)
        assertEquals(0.25f, render(movedA)[18000 * 2], 1e-6f)

        // a clip completely covered by a newer one is silent, and has no visible span
        val hidden = clip("a.wav", 14000, 6000, offset = 100, source = 48000)
        val withHidden = Edits.addClip(Edits.deleteClip(p, b.id), track, hidden).let { Edits.addClip(it, track, b) }
        assertTrue(Layers.visible(withHidden.track(track)!!.clips).none { withHidden.track(track)!!.clips[it.index].id == hidden.id })
        val r1 = render(withHidden); val r0 = render(p)
        for (i in r0.indices) assertEquals(r0[i], r1[i], 0f)
    }

    @Test
    fun splittingUnderALayerIsInaudible() {
        val (p, a, _) = punchIn()
        val (split, _) = Edits.split(p, a.id, 6000)
        assertEquals(3, split.tracks[0].clips.size)
        val x = render(p); val y = render(split)
        for (i in x.indices) assertEquals(x[i], y[i], 0f)
        // a split right where the newer take starts is also seamless
        val (split2, _) = Edits.split(p, a.id, 12000)
        val z = render(split2)
        for (i in x.indices) assertEquals(x[i], z[i], 0f)
    }

    @Test
    fun hiddenAudioIsMarked() {
        val (p, _, b) = punchIn()
        val clips = p.tracks[0].clips
        val spans = Layers.visible(clips)
        assertEquals(listOf(0L to 12000L, 12000L to 24000L, 24000L to 48000L), spans.map { it.start to it.end })
        // only the newer take hides something under it, over its whole length
        assertEquals(listOf(12000L to 24000L), Layers.hiddenUnder(clips, spans.first { clips[it.index].id == b.id }))
        assertTrue(Layers.hiddenUnder(clips, spans.first()).isEmpty())
    }

    @Test
    fun reaperGetsWhatIsHeard() {
        val (p, _, _) = punchIn()
        val items = Rpp.build(p).split("<ITEM").drop(1).map { block ->
            // the heard take: the one after "TAKE SEL", or the first when no other take is selected
            val heard = block.split("\n      TAKE SEL\n").let { if (it.size > 1) it[1] else block }
            fun num(key: String) = Regex("\\n\\s*$key ([0-9.]+)").find(if (key == "SOFFS") heard else block)!!.groupValues[1].toDouble()
            fun fade(key: String) = Regex("\\n\\s*$key 0 ([0-9.]+)").find(block)!!.groupValues[1].toDouble()
            listOf(num("POSITION"), num("LENGTH"), num("SOFFS"), fade("FADEIN"), fade("FADEOUT"))
        }
        val s = { frames: Long -> frames.toDouble() / SAMPLE_RATE }
        val expected = listOf(
            listOf(0.0, s(12000 + x), 0.0, s(f), s(x)),
            listOf(s(12000), s(12000), 0.0, s(x), s(x)),
            listOf(s(24000 - x), s(24000 + x), s(24000 - x), s(x), s(f)),
        )
        assertEquals(expected.size, items.size)
        for ((e, g) in expected.zip(items)) for ((x, y) in e.zip(g)) assertEquals(x, y, 1e-9)
    }

    /** A realistic layered session; with -Dbooth.keep=DIR the REAPER zip and the app's mix are kept for a REAPER render. */
    @Test
    fun layeredSessionExports() {
        fun tone(freq: Double, frames: Int, amp: Float) = FloatArray(frames) { (amp * sin(2 * PI * freq * it / SAMPLE_RATE)).toFloat() }
        wav("beat.wav", tone(110.0, 4 * 48000, 0.3f))
        wav("t1.wav", tone(440.0, 3 * 48000, 0.25f))
        wav("t2.wav", tone(660.0, 48000, 0.25f))
        wav("t3.wav", tone(550.0, 30000, 0.25f))
        var p = Project(id = "s", name = "Layers", createdAt = 0)
        val (p1, beat) = Edits.addTrack(p, "Beat", TrackKind.BEAT, false)
        val (p2, vox) = Edits.addTrack(p1, "Vocal 1", TrackKind.VOCAL, true)
        p = Edits.addClip(p2, beat.id, clip("beat.wav", 0, 4 * 48000))
        p = Edits.addClip(p, vox.id, clip("t1.wav", 24000, 3 * 48000))             // whole verse
        p = Edits.addClip(p, vox.id, clip("t2.wav", 60000, 48000))                 // punch-in
        p = Edits.addClip(p, vox.id, clip("t3.wav", 75000, 20000, offset = 5000, source = 30000)) // punch inside the punch
        p = Edits.setGain(p, vox.id, -2f)
        val tmp = audio.parentFile!!
        val zip = File(tmp, "layers.zip"); val mix = File(tmp, "layers-mix.wav")
        SourceCache(audio).use { sc ->
            Exporters.reaperZip(p, sc, zip) { true }
            Exporters.mixWav(p, sc, mix) { true }
        }
        // verse | punch | inner punch | punch again | verse again, plus the beat
        assertEquals(6, Rpp.build(p).split("<ITEM").size - 1)
        // away from the joins, only the top take of the vocal track is heard
        val vocalOnly = render(Edits.setMuted(p, beat.id, true), 4 * 48000)
        val g = app.booth.model.dbToGain(-2f)
        fun expect(freq: Double, srcFrame: Int) = (g * 0.25f * sin(2 * PI * freq * srcFrame / SAMPLE_RATE)).toFloat()
        for (at in listOf(40000, 68000, 85000, 100000, 150000)) {
            val want = when (at) {
                in 75000 until 95000 -> expect(550.0, at - 75000 + 5000)
                in 60000 until 108000 -> expect(660.0, at - 60000)
                else -> expect(440.0, at - 24000)
            }
            assertEquals("frame $at", want, vocalOnly[at * 2], 1e-5f)
        }
        System.getProperty("booth.keep")?.let { dir ->
            zip.copyTo(File(dir, "layers.zip"), true); mix.copyTo(File(dir, "layers-mix.wav"), true)
        }
    }
}
