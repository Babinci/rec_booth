package app.booth

import app.booth.audio.BleedAlign.EventKind
import app.booth.audio.DelayMap
import app.booth.audio.ReportedDelay
import app.booth.audio.ReportedDelay.Sample
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

/**
 * The headphone route, simulated: the microphone hears no beat, so the only account of the output's delay is what
 * the phone reports. `reported(t)` is what the phone says the delay did (ms, relative to the start of the take);
 * the truth is `constant + reported(t) + unreported(t)`. Readings arrive five a second with noise and outliers.
 */
class ReportedDelayTest {
    private val start = 240_000L
    private fun ms(frames: Number) = frames.toDouble() * 1000.0 / SAMPLE_RATE

    private fun readings(seconds: Double, seed: Long = 1, noiseMs: Double = 0.6, outlierEvery: Int = 0, reported: (Double) -> Double): List<Sample> {
        val rnd = Random(seed)
        return (1..(seconds * 5).toInt()).map { k ->
            val t = k / 5.0
            var e = start - reported(t) * SAMPLE_RATE / 1000 + rnd.nextGaussian() * noiseMs * SAMPLE_RATE / 1000
            if (outlierEvery > 0 && k % outlierEvery == 0) e += (if (rnd.nextBoolean()) 60 else -60) * SAMPLE_RATE / 1000.0
            Sample((t * SAMPLE_RATE).toLong(), e)
        }
    }

    /** Largest |true lag − mapped lag| over the take, ms, skipping [skipS] seconds after each time in [around]. */
    private fun worst(r: ReportedDelay.Result, seconds: Double, truth: (Double) -> Double, around: List<Double> = emptyList(), skipS: Double = 0.5): Double {
        var w = 0.0
        var t = 0.0
        while (t < seconds) {
            if (around.none { t >= it - skipS && t <= it + skipS }) w = maxOf(w, abs(truth(t) - ms(DelayMap.lagAt(r.segments, (t * SAMPLE_RATE).toLong()))))
            t += 0.05
        }
        return w
    }

    @Test
    fun aSteadyLinkIsOnePieceShiftedByTheHeadphoneTest() {
        val frames = 60L * SAMPLE_RATE
        // the headphone test found the clicks 212 ms late, so the offset is −212 ms
        val off = -212 * SAMPLE_RATE / 1000
        val r = ReportedDelay.analyse(readings(60.0, outlierEvery = 23) { 0.0 }, start, frames, off)
        assertTrue(r.usable)
        assertEquals(1, r.segments.size)
        assertEquals(212.0, ms(r.segments[0].lagFrames), 0.5)
        assertEquals(0, r.jumps); assertTrue(r.events.isEmpty())
        // the placement is the old one: nominal start plus the offset
        assertEquals(start + off.toDouble(), DelayMap.place(r.segments, start, frames).single().start.toDouble(), 24.0)
        assertEquals("steady", ReportedDelay.summary(r))
    }

    @Test
    fun reportedJumpsBecomeStretchesAtTheRightPlaceAndSize() {
        val frames = 60L * SAMPLE_RATE
        val rep = { t: Double -> (if (t >= 12.4) 40.0 else 0.0) + (if (t >= 31.0) -25.0 else 0.0) + (if (t >= 47.2) 14.0 else 0.0) }
        for (seed in 1L..20L) {
            val r = ReportedDelay.analyse(readings(60.0, seed, outlierEvery = 17, reported = rep), start, frames, 0)
            assertTrue(DelayMap.wellFormed(r.segments, frames))
            assertEquals("seed $seed ${r.events}", 3, r.jumps)
            assertEquals(4, r.segments.size)
            assertEquals(40.0, r.maxJumpMs, 1.5)
            for ((at, e) in listOf(12.4, 31.0, 47.2).zip(r.events)) assertEquals(at, e.atFrame.toDouble() / SAMPLE_RATE, 0.25)
            assertTrue("seed $seed", worst(r, 60.0, rep, listOf(12.4, 31.0, 47.2)) <= 2.0)
        }
        val r = ReportedDelay.analyse(readings(60.0, reported = rep), start, frames, 0)
        assertEquals("3 jumps up to 40 ms, corrected", ReportedDelay.summary(r))
    }

    @Test
    fun reportedDriftIsFollowedInSmallSteps() {
        val frames = 120L * SAMPLE_RATE
        val rep = { t: Double -> 36.0 * t / 120.0 }
        val r = ReportedDelay.analyse(readings(120.0, reported = rep), start, frames, 0)
        assertEquals(0, r.jumps)
        assertTrue(r.events.all { it.kind == EventKind.DRIFT } && r.events.size in 4..8)
        assertEquals(36.0, r.driftMs, 6.0)
        assertTrue(worst(r, 120.0, rep) <= 7.0)
    }

    /**
     * Headphones whose reports are off by a constant and drift: the phone leaves 187 ms unreported, and another
     * 9 ms creep in over two minutes that it never reports, while it does report one re-buffer of 55 ms.
     */
    @Test
    fun headphonesOffByAConstantAndDrifting() {
        val frames = 120L * SAMPLE_RATE
        val rep = { t: Double -> if (t >= 40.0) 55.0 else 0.0 }
        val truth = { t: Double -> 187.0 + rep(t) + 9.0 * t / 120.0 }
        val got = readings(120.0, reported = rep)
        // without the headphone test: the reported jump is followed, the constant stays in
        val bare = ReportedDelay.analyse(got, start, frames, 0)
        assertEquals(1, bare.jumps)
        val bareWorst = worst(bare, 120.0, truth, listOf(40.0))
        assertTrue("$bareWorst", bareWorst in 186.0..198.0)
        // with it (clicks landed 187 ms late → offset −187 ms): what is left is the unreported creep, at most 9 ms
        val cal = ReportedDelay.analyse(got, start, frames, -187 * SAMPLE_RATE / 1000)
        val calWorst = worst(cal, 120.0, truth, listOf(40.0))
        assertTrue("$calWorst", calWorst <= 11.0)
        println("BT-HEADPHONES off by 187 ms + 9 ms unreported creep, one reported 55 ms jump: worst error %.1f ms without the headphone test, %.1f ms with it".format(bareWorst, calWorst))
    }

    @Test
    fun aRouteChangeAlwaysStartsANewStretch() {
        val frames = 40L * SAMPLE_RATE
        // the second device is 8 ms later: below the jump threshold, but a change of device is flagged all the same
        val rep = { t: Double -> if (t >= 20.0) 8.0 else 0.0 }
        val r = ReportedDelay.analyse(readings(40.0, reported = rep), start, frames, 0, routeChanges = listOf(20L * SAMPLE_RATE))
        assertEquals(2, r.segments.size)
        assertEquals(20L * SAMPLE_RATE, r.segments[1].fromFrame)
        assertEquals(EventKind.JUMP, r.events.single().kind)
        assertEquals(8.0, r.events.single().ms, 1.5)
    }

    @Test
    fun tooFewReadingsOrNoneMeanTheOldPlacement() {
        val off = 36 * SAMPLE_RATE / 1000
        for (list in listOf(emptyList(), readings(1.6) { 0.0 })) {
            val r = ReportedDelay.analyse(list, start, 96_000, off)
            assertFalse(r.usable)
            assertEquals(listOf(DelayMap.Segment(0, -off)), r.segments)
        }
    }

    @Test
    fun anySeriesGivesAWellFormedMap() {
        val rnd = Random(11)
        repeat(300) {
            val seconds = 3.0 + rnd.nextInt(120)
            val frames = (seconds * SAMPLE_RATE).toLong()
            var level = 0.0
            val list = (1..(seconds * 5).toInt()).map { k ->
                if (rnd.nextInt(40) == 0) level += rnd.nextGaussian() * 60
                Sample((k / 5.0 * SAMPLE_RATE).toLong(), start - level * 48 + rnd.nextGaussian() * 200)
            }
            val changes = if (rnd.nextBoolean()) listOf((rnd.nextDouble() * frames).toLong()) else emptyList()
            val r = ReportedDelay.analyse(list, start, frames, rnd.nextInt(20_000) - 10_000, changes)
            assertTrue(DelayMap.wellFormed(r.segments, frames))
            // the placements cover the take in order without overlap (DelayMap's invariants hold for this source too)
            val pl = DelayMap.place(r.segments, start, frames)
            for (i in 1 until pl.size) assertTrue(pl[i].start >= pl[i - 1].end && pl[i].from >= pl[i - 1].until)
        }
    }
}
