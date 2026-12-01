package app.booth

import app.booth.audio.BleedAlign
import app.booth.audio.DelayMap
import app.booth.audio.BleedAlign.EventKind
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 1.8: takes recorded over a Bluetooth speaker are lined up by the beat the microphone hears. Every case here has a
 * known delay (the simulator's), and the measured delay map must stay within [LIMIT_MS] of it.
 */
class BleedAlignTest {
    companion object {
        /** Pass threshold from the brief: residual under 10 ms. Stable stretches are held to [TIGHT_MS]. */
        const val LIMIT_MS = 10.0
        const val TIGHT_MS = 2.0
        private val report = StringBuilder()
        fun note(line: String) { println("BT-ALIGN $line"); report.appendLine(line) }
    }

    private class Case(val name: String, val seconds: Double, val link: BtSim.Link, val room: BtSim.Room = BtSim.Room(), val voice: Boolean = true, val variation: Boolean = true)

    private fun run(c: Case): Pair<BleedAlign.Result, Pair<Double, Double>> {
        val frames = (c.seconds * SAMPLE_RATE).toInt()
        val beat = BtSim.beat(c.seconds + 2, variation = c.variation)
        val sent = { f: Long -> if (f in beat.indices) beat[f.toInt()] else 0f }
        val mic = BtSim.record(frames, sent, if (c.voice) BtSim.voice(c.seconds) else null, c.link, c.room)
        val ref = BtSim.decimate(FloatArray(frames) { beat[it] })
        val t0 = System.nanoTime()
        val r = BleedAlign.analyse(ref, BtSim.decimate(mic))
        val ms = (System.nanoTime() - t0) / 1e6
        val res = if (r.heard) BtSim.residual(r, c.link, frames) else Double.NaN to Double.NaN
        note("%-34s heard=%-5s residual max %5.2f ms mean %5.2f ms | segments %d jumps %d (max %.0f ms) drift %.1f ms dropouts %d | pnr %.0f coverage %.2f | %.0f ms cpu".format(
            c.name, r.heard, res.first, res.second, r.segments.size, r.jumps, r.maxJumpMs, r.driftMs, r.dropouts, r.pnr, r.coverage, ms))
        return r to res
    }

    @Test
    fun aSteadyLinkIsMeasuredToWithinTwoMilliseconds() {
        for (base in doubleArrayOf(0.0, 95.0, 180.0, 310.0, 640.0, -60.0)) {
            val (r, res) = run(Case("steady %.0f ms".format(base), 20.0, BtSim.Link(baseMs = base)))
            assertTrue(r.heard)
            assertEquals(1, r.segments.size)
            assertEquals(base, r.latencyMs, TIGHT_MS)
            assertTrue("max ${res.first}", res.first < TIGHT_MS)
            assertEquals(0, r.jumps); assertEquals(0, r.dropouts)
        }
    }

    @Test
    fun jumpsAreFoundTimedAndCorrected() {
        val link = BtSim.Link(baseMs = 190.0, jumps = listOf(BtSim.Jump(9.3, 40.0), BtSim.Jump(21.7, -25.0), BtSim.Jump(33.2, 80.0)))
        val (r, res) = run(Case("three jumps +40 −25 +80", 45.0, link))
        assertTrue(r.heard)
        assertEquals(3, r.jumps)
        assertEquals(80.0, r.maxJumpMs, 3.0)
        val found = r.events.filter { it.kind == EventKind.JUMP }
        for ((j, e) in link.jumps.zip(found)) {
            assertEquals(j.ms, e.ms, 3.0)
            // the cut is put at a quiet moment near the change: within half a second of it
            assertEquals(j.atSec, e.atFrame.toDouble() / SAMPLE_RATE, 0.5)
        }
        assertTrue("max ${res.first}", res.first < TIGHT_MS)
        assertEquals("Bluetooth delay 190 ms, 3 jumps up to 80 ms, corrected", BleedAlign.summary(r))
    }

    @Test
    fun driftAndWanderStayUnderTheLimit() {
        // 150 ppm for 90 s = 13.5 ms of drift, plus ±1.5 ms of wander
        val link = BtSim.Link(baseMs = 210.0, driftPpm = 150.0, wanderMs = 1.5)
        val (r, res) = run(Case("drift 150 ppm + wander", 90.0, link))
        assertTrue(r.heard)
        assertEquals(0, r.jumps)
        assertTrue("stepped at least once", r.segments.size >= 2)
        assertTrue("max ${res.first}", res.first < LIMIT_MS)
        assertEquals(13.5, r.driftMs, 6.0)
    }

    @Test
    fun fastDriftAsOnTheEmulatorIsSteppedAlong() {
        // the emulator's speaker and microphone clocks run 1,100 ppm apart (measured there): 44 ms over 40 s
        val link = BtSim.Link(baseMs = 160.0, driftPpm = 1100.0, jumps = listOf(BtSim.Jump(18.0, 40.0)))
        val (r, res) = run(Case("drift 1100 ppm + one jump", 40.0, link))
        assertTrue(r.heard)
        assertEquals(1, r.jumps)
        assertEquals(40.0, r.maxJumpMs, 3.0)
        assertEquals(44.0, r.driftMs, 6.0)
        assertTrue("max ${res.first}", res.first < LIMIT_MS)
    }

    @Test
    fun aRebufferThatCatchesUpIsFollowed() {
        // +60 ms after an underrun, then the speaker plays 0.5 % fast until it is back: a 12 s ramp
        val link = BtSim.Link(baseMs = 170.0, jumps = listOf(BtSim.Jump(10.0, 60.0)), catchUpRate = 0.005)
        val (r, res) = run(Case("re-buffer +60 then catch-up", 40.0, link))
        assertTrue(r.heard)
        assertTrue(r.jumps >= 1)
        assertTrue("max ${res.first}", res.first < LIMIT_MS)
    }

    @Test
    fun dropoutsAreReportedAndDoNotMoveTheTake() {
        val link = BtSim.Link(baseMs = 200.0, dropouts = listOf(BtSim.Dropout(8.0, 600.0), BtSim.Dropout(19.0, 900.0)))
        val (r, res) = run(Case("two dropouts 600/900 ms", 30.0, link, room = BtSim.Room(voiceLevel = 0.25f)))
        assertTrue(r.heard)
        assertEquals(0, r.jumps)
        assertEquals(2, r.dropouts)
        val gaps = r.events.filter { it.kind == EventKind.DROPOUT }
        assertEquals(8.0, gaps[0].atFrame.toDouble() / SAMPLE_RATE, 0.4)
        assertEquals(19.0, gaps[1].atFrame.toDouble() / SAMPLE_RATE, 0.4)
        assertTrue("max ${res.first}", res.first < TIGHT_MS)
    }

    @Test
    fun aLoudVoiceAQuietSpeakerAndAnInvertedOne() {
        val link = BtSim.Link(baseMs = 230.0, jumps = listOf(BtSim.Jump(15.0, 35.0)))
        // voice 20 dB above the beat in the mic
        val (loud, a) = run(Case("voice 20 dB over the beat", 30.0, link, BtSim.Room(beatLevel = 0.07f, voiceLevel = 0.7f)))
        assertTrue(loud.heard); assertEquals(1, loud.jumps); assertTrue("max ${a.first}", a.first < LIMIT_MS)
        // a boomy room and a noisy one
        val (room, b) = run(Case("reverberant, noisy room", 30.0, link, BtSim.Room(reverb = 0.8f, noise = 0.02f)))
        assertTrue(room.heard); assertEquals(1, room.jumps); assertTrue("max ${b.first}", b.first < LIMIT_MS)
        val (inv, c) = run(Case("speaker wired out of phase", 30.0, link, BtSim.Room(invert = true)))
        assertTrue(inv.heard); assertEquals(1, inv.jumps); assertTrue("max ${c.first}", c.first < TIGHT_MS)
    }

    @Test
    fun aBeatThatRepeatsExactlyDoesNotFoolIt() {
        // every bar identical: a delay one beat or one bar out correlates just as well inside a window
        for (base in doubleArrayOf(120.0, 280.0)) {
            val (r, res) = run(Case("identical bars, %.0f ms".format(base), 30.0, BtSim.Link(baseMs = base, jumps = listOf(BtSim.Jump(14.0, 30.0))), variation = false))
            assertTrue(r.heard)
            assertEquals(base, r.latencyMs, TIGHT_MS)
            assertEquals(1, r.jumps)
            assertTrue("max ${res.first}", res.first < TIGHT_MS)
        }
    }

    @Test
    fun headphonesMeanNothingIsHeardAndNothingIsChanged() {
        val (r, _) = run(Case("headphones: no beat in the mic", 20.0, BtSim.Link(), BtSim.Room(beatLevel = 0f)))
        assertFalse(r.heard)
        assertTrue(r.segments.isEmpty())
        // far too quiet to trust: 46 dB under the voice
        val (q, _) = run(Case("beat 46 dB under the voice", 20.0, BtSim.Link(), BtSim.Room(beatLevel = 0.003f, voiceLevel = 0.6f)))
        if (q.heard) assertEquals(180.0, q.latencyMs, LIMIT_MS) // if it does claim to hear it, it must be right
    }

    @Test
    fun aTakeWithNoVoiceAndAVeryShortOne() {
        val (r, res) = run(Case("beat only (no voice)", 12.0, BtSim.Link(baseMs = 260.0), voice = false))
        assertTrue(r.heard); assertTrue(res.first < TIGHT_MS)
        val (s, res2) = run(Case("4 s take", 4.0, BtSim.Link(baseMs = 150.0)))
        assertTrue(s.heard); assertTrue(res2.first < TIGHT_MS)
        val (tiny, _) = run(Case("1.5 s take (too short)", 1.5, BtSim.Link(baseMs = 150.0)))
        assertFalse(tiny.heard)
    }

    @Test
    fun randomLinksAllStayUnderTheLimit() {
        // 12 seeded links: base 80–350 ms, 0–4 jumps of ±15–90 ms, drift up to ±80 ppm, wander up to 2 ms
        var worst = 0.0
        for (seed in 1L..12L) {
            val rnd = java.util.Random(seed * 977)
            val seconds = 30.0 + rnd.nextInt(30)
            val jumps = (0 until rnd.nextInt(5)).map { BtSim.Jump(4.0 + rnd.nextDouble() * (seconds - 8), (15 + rnd.nextDouble() * 75) * (if (rnd.nextBoolean()) 1 else -1)) }
                .sortedBy { it.atSec }.fold(ArrayList<BtSim.Jump>()) { acc, j -> if (acc.isEmpty() || j.atSec - acc.last().atSec > 4.0) acc.add(j); acc }
            val link = BtSim.Link(80.0 + rnd.nextDouble() * 270, (rnd.nextDouble() * 2 - 1) * 80, rnd.nextDouble() * 2, jumps)
            val room = BtSim.Room(beatLevel = 0.15f + rnd.nextFloat() * 0.5f, voiceLevel = 0.3f + rnd.nextFloat() * 0.5f, reverb = 0.2f + rnd.nextFloat() * 0.5f)
            val (r, res) = run(Case("random link #$seed (${jumps.size} jumps)", seconds, link, room))
            assertTrue("seed $seed heard", r.heard)
            assertEquals("seed $seed jumps", jumps.size, r.jumps)
            assertTrue("seed $seed max ${res.first}", res.first < LIMIT_MS)
            worst = maxOf(worst, res.first)
        }
        note("random links: worst residual %.2f ms over 12 links".format(worst))
    }

    @Test
    fun placementNeverOverlapsAndKeepsTheFile() {
        val segs = listOf(DelayMap.Segment(0, 9000), DelayMap.Segment(480_000, 10_920), DelayMap.Segment(960_000, 9_600))
        val p = DelayMap.place(segs, nominalStart = 48_000, frames = 1_440_000)
        // first stretch: 9000 frames early; the delay then grew by 1920: that many frames are left out at the cut
        assertEquals(DelayMap.Placement(39_000, 0, 480_000), p[0])
        assertEquals(DelayMap.Placement(519_000, 481_920, 960_000), p[1])
        // then it shrank by 1320: a gap of 1320 frames on the timeline, nothing lost
        assertEquals(DelayMap.Placement(998_400, 960_000, 1_440_000), p[2])
        for ((x, y) in p.zip(p.drop(1))) assertTrue(x.start + (x.until - x.from) <= y.start)
        // a take that starts before the timeline's zero loses only what lies before it
        val early = DelayMap.place(listOf(DelayMap.Segment(0, 9000)), nominalStart = 1000, frames = 100_000)
        assertEquals(listOf(DelayMap.Placement(0, 8000, 100_000)), early)
        assertTrue(abs(BleedAlign.Decimator.DELAY) < 100)
    }
}
