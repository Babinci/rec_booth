package app.booth

import app.booth.audio.DelayMap
import app.booth.audio.DelayMap.Segment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * The invariants of the time map, as stated in docs/bluetooth-recording.md ("The time map"), on random maps.
 * Seeded: the same 20,000 maps every run.
 */
class DelayMapTest {
    private fun randomMap(rnd: Random, frames: Long): List<Segment> {
        val raw = ArrayList<Segment>()
        var at = 0L
        val count = 1 + rnd.nextInt(8)
        for (i in 0 until count) {
            raw.add(Segment(at, rnd.nextInt(60_000) - 8_000))
            at += 1 + rnd.nextInt((frames / count).toInt().coerceAtLeast(1))
        }
        return DelayMap.normalise(raw, frames)
    }

    @Test
    fun invariantsHoldOnRandomMaps() {
        val rnd = Random(20261125)
        repeat(20_000) {
            val frames = 1L + rnd.nextInt(400_000)
            val segs = randomMap(rnd, frames)
            val nominal = rnd.nextInt(600_000).toLong() - 100_000
            assertTrue(DelayMap.wellFormed(segs, frames))
            val ps = DelayMap.place(segs, nominal, frames)
            var kept = 0L
            for ((i, p) in ps.withIndex()) {
                // I1 inside the file and on the timeline, never empty
                assertTrue(p.from >= 0 && p.from < p.until && p.until <= frames && p.start >= 0)
                // I2 exact: every kept frame is where its delay puts it
                assertEquals(nominal + p.from - DelayMap.lagAt(segs, p.from), p.start)
                assertEquals(DelayMap.lagAt(segs, p.from), DelayMap.lagAt(segs, p.until - 1)) // one delay per piece
                if (i > 0) {
                    // I3 file order kept, nothing used twice; I4 timeline order kept, nothing on top of anything
                    assertTrue(ps[i - 1].until <= p.from)
                    assertTrue(ps[i - 1].end <= p.start)
                }
                kept += p.length
            }
            // I5 a frame is left out only if it would land before timeline 0 or before the end of what is already placed
            var reach = 0L // end of the kept audio so far (timeline)
            var lost = 0L
            var pi = 0
            for ((i, s) in segs.withIndex()) {
                val until = if (i + 1 < segs.size) segs[i + 1].fromFrame else frames
                val shift = nominal - s.lagFrames
                val firstKept = maxOf(s.fromFrame, reach - shift, -shift)
                if (firstKept < until) {
                    assertEquals(DelayMap.Placement(firstKept + shift, firstKept, until), ps[pi]); pi++
                    lost += firstKept - s.fromFrame
                    reach = until + shift
                } else lost += until - s.fromFrame
            }
            assertEquals(ps.size, pi)
            assertEquals(frames, kept + lost)
            // I6 strictly increasing as a function of the take frame
            if (ps.isNotEmpty()) {
                val a = ps.first().from; val b = ps.last().until - 1
                val t0 = DelayMap.timelineOf(ps, a)!!; val t1 = DelayMap.timelineOf(ps, b)!!
                assertTrue(a == b || t0 < t1)
            }
        }
    }

    @Test
    fun aSteadyDelayIsOnePieceAndAGrowingDelayLosesExactlyTheOverlap() {
        val one = DelayMap.place(listOf(Segment(0, 9000)), 48_000, 100_000)
        assertEquals(listOf(DelayMap.Placement(39_000, 0, 100_000)), one)
        // the delay shrinks by 1,920 frames (40 ms) at frame 50,000: later on the timeline, a gap of 1,920
        val shrank = DelayMap.place(listOf(Segment(0, 9000), Segment(50_000, 9000 - 1920)), 48_000, 100_000)
        assertEquals(listOf(DelayMap.Placement(39_000, 0, 50_000), DelayMap.Placement(89_000 + 1920, 50_000, 100_000)), shrank)
        // it grows by 40 ms: the first 1,920 frames of the next stretch are left out, nothing overlaps
        val grew = DelayMap.place(listOf(Segment(0, 9000), Segment(50_000, 9000 + 1920)), 48_000, 100_000)
        assertEquals(listOf(DelayMap.Placement(39_000, 0, 50_000), DelayMap.Placement(89_000, 51_920, 100_000)), grew)
        assertNull(DelayMap.timelineOf(grew, 50_100))
        assertEquals(89_000L, DelayMap.timelineOf(grew, 51_920))
    }

    @Test
    fun aTakeThatWouldStartBeforeZeroLosesItsHead() {
        val ps = DelayMap.place(listOf(Segment(0, 9000)), 4000, 100_000)
        assertEquals(listOf(DelayMap.Placement(0, 5000, 100_000)), ps)
        assertTrue(DelayMap.place(emptyList(), 0, 1000).isEmpty())
    }

    @Test
    fun normaliseMakesAnyListWellFormed() {
        val rnd = Random(7)
        repeat(5000) {
            val frames = 1L + rnd.nextInt(1000)
            val raw = List(rnd.nextInt(7)) { Segment(rnd.nextInt(1200).toLong() - 100, rnd.nextInt(5) * 100) }
            val n = DelayMap.normalise(raw, frames)
            assertTrue(DelayMap.wellFormed(n, frames))
            assertEquals(n, DelayMap.normalise(n, frames))
        }
    }
}
