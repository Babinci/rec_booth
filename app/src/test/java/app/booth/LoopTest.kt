package app.booth

import app.booth.audio.LoopMath
import app.booth.audio.LoopRenderer
import app.booth.audio.Mixer
import app.booth.audio.PlayEpoch
import app.booth.audio.SourceCache
import app.booth.audio.WavWriter
import app.booth.export.Exporters
import app.booth.model.Clip
import app.booth.model.Edits
import app.booth.model.LoopRegion
import app.booth.model.LoopSnap
import app.booth.model.Project
import app.booth.model.SAMPLE_RATE
import app.booth.model.Track
import app.booth.model.TrackKind
import app.booth.model.formatTimeMs
import app.booth.model.parseTime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/** Loop playback: which timeline frame goes out when, the seam fade, and the loop's editing rules. */
class LoopTest {
    @get:Rule val tmp = TemporaryFolder()

    /**
     * Run [blocks] through the renderer from [cursor], returning the timeline frame rendered into every output frame
     * (taken from the render calls, so the seam fade does not get in the way) and the cursor afterwards.
     * Also checks each block is covered exactly once and agrees with [LoopMath.sourceAt].
     */
    private fun ids(cursor: Long, loop: LoopRegion?, blocks: List<Int>): Pair<LongArray, Long> {
        val all = ArrayList<Long>()
        var c = cursor
        for (b in blocks) {
            val ids = LongArray(b) { -1 }
            val r = LoopRenderer { start, frames, _, dst -> for (i in 0 until frames) { assertEquals(-1L, ids[dst + i]); ids[dst + i] = start + i } }
            val first = if (loop != null && c !in loop) loop.start else c
            c = r.fill(c, loop, b, FloatArray(b * 2))
            for (i in 0 until b) assertEquals("frame $i of a $b block", LoopMath.sourceAt(first, i.toLong(), loop), ids[i])
            assertEquals(LoopMath.sourceAt(first, b.toLong(), loop), c)
            all.addAll(ids.toList())
        }
        return all.toLongArray() to c
    }

    @Test fun exactSourceFramesAcrossIrregularBlocks() {
        val loop = LoopRegion(101, 109)
        val (got, _) = ids(105, loop, listOf(1, 3, 7, 2, 16, 5, 1, 9))
        val want = LongArray(got.size) { 101 + Math.floorMod(105 - 101 + it, 8).toLong() }
        assertArrayEquals(want, got)
        assertEquals(listOf(105L, 106, 107, 108, 101, 102), got.take(6))
        // 108 is the last frame played; 109 belongs to the next pass
        assertTrue(got.none { it == 109L || it < 101 })
    }

    @Test fun startOutsideTheLoopBeginsAtItsStart() {
        val (got, _) = ids(500, LoopRegion(101, 109), listOf(4))
        assertEquals(listOf(101L, 102, 103, 104), got.toList())
        assertEquals(101L, LoopMath.sourceAt(108, 1, LoopRegion(101, 109)))
        assertEquals(109L, LoopMath.sourceAt(108, 1, null))
    }

    @Test fun longLoopWithOneFrameTail() {
        val loop = LoopRegion(1000, 1000 + 48_001)
        // 47 blocks of 1024 is 48,128 frames: wraps once, after a block that ends one frame short of B
        val (got, end) = ids(1000, loop, List(47) { 1024 })
        for (i in got.indices) assertEquals(1000 + (i % 48_001).toLong(), got[i])
        assertEquals(1000L + (47 * 1024) % 48_001, end)
        val (tail, _) = ids(loop.endExclusive - 1, loop, listOf(3))
        assertEquals(listOf(49_000L, 1000, 1001), tail.toList())
    }

    @Test fun tenThousandWrapsWithoutDrift() {
        val loop = LoopRegion(48_000, 48_960) // 20 ms, the shortest allowed
        val r = LoopRenderer { _, _, _, _ -> }
        val buf = FloatArray(1024 * 2)
        var c = loop.start
        var total = 0L
        val sizes = intArrayOf(240, 1024, 7, 960, 961, 1)
        var k = 0
        while (total < 10_000L * loop.length) {
            val b = minOf(sizes[k++ % sizes.size].toLong(), 10_000L * loop.length - total).toInt()
            c = r.fill(c, loop, b, buf)
            total += b
        }
        assertEquals(loop.start, c) // exactly 10,000 passes later: back at A, not a frame off
        assertEquals(loop.start + 123, LoopMath.sourceAt(loop.start, 10_000L * loop.length + 123, loop))
    }

    @Test fun epochsMapQueuedAudioAcrossASwitch() {
        val loop = LoopRegion(1000, 2000)
        // played straight from 0, the loop switched on at output frame 5000 while the cursor was at 5000 (outside): jumps to A
        val straight = PlayEpoch(0, 0, null, seek = true)
        val looping = PlayEpoch(5000, 1000, loop, seek = false)
        val list = listOf(straight, looping)
        assertEquals(4900L, PlayEpoch.audible(list, 4900.0)) // still hearing the queued straight audio
        assertEquals(1000L, PlayEpoch.audible(list, 5000.0))
        assertEquals(1500L, PlayEpoch.audible(list, 6500.0)) // wrapped once
        // a seek shows its target immediately, even before its audio is heard
        val seek = PlayEpoch(7000, 1200, loop, seek = true)
        assertEquals(1200L, PlayEpoch.audible(list + seek, 6900.0))
        assertEquals(1300L, PlayEpoch.audible(list + seek, 7100.0))
        // switched off mid-loop: carries on from the loop phase, straight through B
        val off = PlayEpoch(8000, 1800, null, seek = false)
        assertEquals(2300L, PlayEpoch.audible(list + seek + off, 8500.0))
        // the unwrapped coordinate a take is aligned with keeps counting; it never wraps
        assertEquals(1800.0 - 300, off.unwrapped(7700.0), 0.0)
    }

    @Test fun seamFadeRemovesTheJumpAndKeepsTheBeatInPlace() {
        val a = 10_000L; val b = 20_000L
        val loop = LoopRegion(a, b)
        // a hard discontinuity: +1 just before B, -1 from A on
        val dc = LoopRenderer { start, frames, out, dst ->
            for (i in 0 until frames) { val f = start + i; val v = if (f >= (a + b) / 2) 1f else -1f; out[(dst + i) * 2] = v; out[(dst + i) * 2 + 1] = v }
        }
        val buf = FloatArray(4096 * 2)
        dc.fill(b - 2000, loop, 4096, buf)
        var maxStep = 0f
        for (i in 1 until 4096) maxStep = maxOf(maxStep, abs(buf[i * 2] - buf[(i - 1) * 2]))
        assertTrue("step at the seam $maxStep", maxStep < 0.04f) // 2.0 without the fade
        // the fade only touches 2 ms each side
        assertEquals(1f, buf[(2000 - 97) * 2], 0f)
        assertEquals(-1f, buf[(2000 + 96) * 2], 0f)
        assertEquals(0f, LoopMath.envelope(a, loop), 0f)
        assertEquals(0f, LoopMath.envelope(b - 1, loop), 0f)
        assertEquals(1f, LoopMath.envelope(a + 96, loop), 0f)

        // a kick right at A: every pass puts it at exactly the same sample, one loop length apart
        val kick = LoopRenderer { start, frames, out, dst ->
            for (i in 0 until frames) {
                val d = start + i - a
                val v = if (d in 0 until 4800) (sin(2 * Math.PI * 60 * d / SAMPLE_RATE) * exp(-d / 800.0)).toFloat() else 0f
                out[(dst + i) * 2] = v; out[(dst + i) * 2 + 1] = v
            }
        }
        val len = loop.length.toInt()
        val out = FloatArray(len * 3 * 2)
        kick.fill(a, loop, len * 3, out)
        for (i in 0 until len) {
            assertEquals(out[i * 2], out[(i + len) * 2], 0f)
            assertEquals(out[i * 2], out[(i + 2 * len) * 2], 0f)
        }
        val peak = (0 until len).maxBy { abs(out[it * 2]) }
        assertTrue("kick peak at $peak", peak in 150..250) // the 60 Hz kick's first peak (~200), not moved by the fade
    }

    @Test fun shortLoopsFadeAQuarterAtMost() {
        val loop = LoopRegion(0, 960)
        assertEquals(96, LoopMath.fadeFrames(loop))
        assertEquals(60, LoopMath.fadeFrames(LoopRegion(0, 240)))
    }

    // ---- Mixer destination offset

    private fun wav(dir: File, name: String, frames: Int, f: (Int) -> Float) {
        val x = FloatArray(frames) { f(it) }
        WavWriter(File(dir, name), SAMPLE_RATE, 1, 24).use { it.write(x, 0, frames) }
    }

    private fun songProject(): Project {
        val beat = Clip("b1", "beat.wav", "Beat", 0, 0, 96_000, 96_000)
        val voc = Clip("v1", "voc.wav", "Take 1", 24_000, 0, 48_000, 48_000)
        return Project(
            id = "loop1", name = "Loop", createdAt = 0, bpm = 92.5,
            tracks = listOf(Track("t1", "Beat", TrackKind.BEAT, clips = listOf(beat)), Track("t2", "Vocal 1", TrackKind.VOCAL, gainDb = -3f, clips = listOf(voc))),
        )
    }

    @Test fun mixerWritesOnlyTheSliceItIsGiven() {
        val audio = tmp.newFolder("audio")
        wav(audio, "beat.wav", 96_000) { (0.3 * sin(it * 0.01)).toFloat() }
        wav(audio, "voc.wav", 48_000) { (0.2 * sin(it * 0.03)).toFloat() }
        val p = songProject()
        SourceCache(audio).use { sc ->
            val m = Mixer(sc)
            val whole = FloatArray(1000 * 2)
            m.render(p, 30_000, 1000, whole)
            val sliced = FloatArray(1200 * 2) { 7f } // sentinels
            m.render(p, 30_000, 600, sliced, dst = 100)
            m.render(p, 30_600, 400, sliced, dst = 700)
            for (i in 0 until 100 * 2) assertEquals(7f, sliced[i], 0f)
            for (i in 1100 * 2 until 1200 * 2) assertEquals(7f, sliced[i], 0f)
            for (i in 0 until 1000 * 2) assertEquals(whole[i], sliced[100 * 2 + i], 0f)
        }
    }

    @Test fun exportsIgnoreTheLoop() {
        val audio = tmp.newFolder("audio")
        wav(audio, "beat.wav", 96_000) { (0.3 * sin(it * 0.01)).toFloat() }
        wav(audio, "voc.wav", 48_000) { (0.2 * sin(it * 0.03)).toFloat() }
        val plain = songProject()
        val looping = Edits.setLoop(plain, 30_000, 60_000, enable = true)
        assertNotNull(looping.activeLoop)
        fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        SourceCache(audio).use { sc ->
            val a = File(tmp.root, "a.wav"); val b = File(tmp.root, "b.wav")
            Exporters.mixWav(plain, sc, a) { true }
            Exporters.mixWav(looping, sc, b) { true }
            assertEquals(sha(a), sha(b))
        }
        assertEquals(Exporters.readme(plain, "x"), Exporters.readme(looping, "x"))
    }

    // ---- editing rules

    @Test fun loopRangeRules() {
        val p = songProject() // 96,000 frames long
        assertEquals("Add audio to mark a loop", Edits.loopProblem(p.copy(tracks = emptyList()), 0, 1000))
        assertEquals("A loop must be at least 20 ms long", Edits.loopProblem(p, 1000, 1959))
        assertNull(Edits.loopProblem(p, 1000, 1960))
        assertNull(Edits.loopProblem(p, 0, 96_000))
        assertTrue(Edits.loopProblem(p, 0, 96_001)!!.startsWith("The end is after the song ends"))
        assertEquals("The end must be after the start", Edits.loopProblem(p, 5000, 5000))
        // either drag direction
        assertEquals(LoopRegion(1000, 9000), Edits.setLoop(p, 9000, 1000).loopRegion)
        // an invalid range leaves the project alone
        assertEquals(p, Edits.setLoop(p, 0, 10))
    }

    @Test fun shorteningTheSongPullsTheLoopIn() {
        val p = Edits.setLoop(songProject(), 60_000, 96_000, enable = true)
        // trimming the beat to 80,000 frames: B follows the new end
        val trimmed = Edits.normalizeLoop(Edits.trimEnd(p, "b1", 80_000))
        assertEquals(LoopRegion(60_000, 80_000), trimmed.loopRegion)
        assertTrue(trimmed.loopEnabled)
        // shorter than the loop start: the loop goes, and Play is no longer looping
        val cut = Edits.normalizeLoop(Edits.trimEnd(p, "b1", 50_000).let { Edits.deleteClip(it, "v1") })
        assertNull(cut.loopRegion)
        assertEquals(false, cut.loopEnabled)
        assertNull(cut.activeLoop)
    }

    @Test fun gridLinesAreComputedFromZeroEachTime() {
        // 92.5 BPM: a beat is 31,135.135… frames
        assertEquals(0L, Edits.gridLine(0, 92.5, 1))
        assertEquals(31_135L, Edits.gridLine(1, 92.5, 1))
        assertEquals(124_541L, Edits.gridLine(1, 92.5, 4)) // 124,540.54 → nearest
        assertEquals(Math.round(1000L * 48_000 * 60 / 92.5), Edits.gridLine(1000, 92.5, 1)) // no accumulated error
        // 120 BPM: 24,000 frames a beat; halfway between lines snaps to the earlier one
        assertEquals(24_000L, Edits.snapToGrid(36_000, 120.0, LoopSnap.BEAT))
        assertEquals(48_000L, Edits.snapToGrid(36_001, 120.0, LoopSnap.BEAT))
        assertEquals(96_000L, Edits.snapToGrid(100_000, 120.0, LoopSnap.BAR))
        assertEquals(124_541L, Edits.snapToGrid(120_000, 92.5, LoopSnap.BAR))
        assertEquals(12_345L, Edits.snapToGrid(12_345, 92.5, LoopSnap.FREE))
        assertEquals(12_345L, Edits.snapToGrid(12_345, Double.NaN, LoopSnap.BAR))
        assertEquals(false, Edits.gridUsable(0.0))
    }

    @Test fun typedTimes() {
        assertEquals(684_000L, parseTime("0:14.250"))
        assertEquals(684_000L, parseTime("14.25"))
        assertEquals(684_000L, parseTime("14,25"))
        assertEquals(2_880_000L, parseTime("1:00"))
        assertEquals(48L, parseTime("0:00.001"))
        assertEquals(24L, parseTime("0.0005")) // nearest frame
        assertNull(parseTime("1:75"))
        assertNull(parseTime("abc"))
        assertNull(parseTime("-3"))
        assertEquals("0:14.250", formatTimeMs(684_000))
        assertEquals("1:02.005", formatTimeMs(parseTime("1:02.005")!!))
    }
}
