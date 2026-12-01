package app.booth

import app.booth.audio.BleedAlign
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 1.15: a beat that repeats makes the delay ambiguous by whole repetitions. Found on the emulator on 1 December 2026:
 * its one-second beat sat at a delay of about 1,150 ms, a real jump of +60 ms took the delay past the end of the
 * search range (1,200 ms), the only peak left was the same beat one second earlier, the "no move of more than 250 ms"
 * rule held the old value, and the jump was never cut. The same with a jump that brings the delay back.
 *
 * Here: the delay map must follow every jump, whatever repetition the search happens to read the beat at. Where the
 * beat repeats exactly, the truth is only known up to a whole repetition, so the error is judged modulo the period.
 */
class BtPeriodTest {
    private class Out(val r: BleedAlign.Result, val worst: Double, val line: String)

    /** The emulator fixture's beat: one identical second. */
    private fun tile(): FloatArray = BtSim.beat(1.0, bpm = 120.0, variation = false).copyOf(SAMPLE_RATE)

    private fun run(name: String, sent: (Long) -> Float, seconds: Double, link: BtSim.Link, periodMs: Double, room: BtSim.Room = BtSim.Room(beatLevel = 0.4f, voiceLevel = 0.5f)): Out {
        val frames = (seconds * SAMPLE_RATE).toInt()
        val mic = BtSim.record(frames, sent, BtSim.voice(seconds), link, room)
        val pad = 62_400
        val ref = BtSim.decimate(FloatArray(frames + 2 * pad) { sent(it.toLong() - pad) })
        val r = BleedAlign.analyse(ref, BtSim.decimate(mic), refLead = pad / BleedAlign.DECIM)
        var worst = 0.0
        if (r.heard) {
            // one whole number of repetitions for the whole take (the first stretch decides), then plain error
            val k = if (periodMs > 0) ((r.lagAt(0) * 1000.0 / SAMPLE_RATE - link.delayMs(0.0)) / periodMs).roundToInt() else 0
            var f = 0
            while (f < frames) {
                val t = f.toDouble() / SAMPLE_RATE
                if (link.jumps.none { abs(t - it.atSec) < 0.6 }) worst = maxOf(worst, abs(r.lagAt(f.toLong()) * 1000.0 / SAMPLE_RATE - k * periodMs - link.delayMs(t)))
                f += SAMPLE_RATE / 20
            }
        }
        val line = "BT-PERIOD %-46s heard=%-5s worst %7.2f ms | start %.1f ms, segments %d, %s".format(
            name, r.heard, worst, r.latencyMs, r.segments.size, r.events.joinToString { "${it.kind}@%.1fs:%.0fms".format(it.atFrame / 48000.0, it.ms) })
        println(line)
        return Out(r, worst, line)
    }

    @Test
    fun aJumpThatTakesTheDelayPastTheSearchRangeIsStillFollowed() {
        val tile = tile()
        val bad = ArrayList<String>()
        // the two emulator runs of 1 December, and the same below the lower end of the range
        val cases = listOf(
            "out at the top and staying" to BtSim.Link(baseMs = 1149.0, jumps = listOf(BtSim.Jump(5.0, 41.0), BtSim.Jump(12.0, -25.0), BtSim.Jump(21.0, 60.0))),
            "out at the top and back" to BtSim.Link(baseMs = 1160.0, jumps = listOf(BtSim.Jump(2.0, -25.0), BtSim.Jump(11.0, 60.0), BtSim.Jump(22.0, -35.0))),
            "drifting out at the top" to BtSim.Link(baseMs = 1185.0, driftPpm = 1100.0, jumps = listOf(BtSim.Jump(8.0, -25.0), BtSim.Jump(24.0, 40.0))),
            "out at the bottom and back" to BtSim.Link(baseMs = -770.0, jumps = listOf(BtSim.Jump(7.0, -45.0), BtSim.Jump(16.0, -25.0), BtSim.Jump(25.0, 85.0))),
        )
        for ((name, link) in cases) for (lead in listOf(0.0, 3.37)) {
            val off = (lead * SAMPLE_RATE).toLong()
            val o = run("$name, take %.2f s into the beat".format(lead), { f -> tile[Math.floorMod(f + off, SAMPLE_RATE.toLong()).toInt()] }, 34.0, link, 1000.0)
            val jumps = o.r.events.filter { it.kind == BleedAlign.EventKind.JUMP }
            val found = link.jumps.all { j -> jumps.any { abs(it.atFrame / 48000.0 - j.atSec) < 0.8 && abs(it.ms - j.ms) < 6 } }
            if (!o.r.heard || o.worst > 6.0 || !found) bad += o.line
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun aShortFigureWithVariationsIsFollowedPastTheRangeToo() {
        val bad = ArrayList<String>()
        val beat = BtSim.figureBeat(60.0)
        val period = BtSim.FIGURE_LOOP_SEC * 1000.0
        val cases = listOf(
            "in the middle of the range" to BtSim.Link(baseMs = 180.0, jumps = listOf(BtSim.Jump(6.0, 40.0), BtSim.Jump(15.0, -25.0), BtSim.Jump(26.0, 60.0))),
            "out at the top and back" to BtSim.Link(baseMs = 1160.0, jumps = listOf(BtSim.Jump(6.0, -25.0), BtSim.Jump(13.0, 60.0), BtSim.Jump(24.0, -35.0))),
            "out at the top and staying" to BtSim.Link(baseMs = 1170.0, jumps = listOf(BtSim.Jump(9.0, 45.0), BtSim.Jump(20.0, 40.0))),
            "out at the bottom and back" to BtSim.Link(baseMs = -775.0, jumps = listOf(BtSim.Jump(7.0, -45.0), BtSim.Jump(18.0, 85.0))),
        )
        for ((name, link) in cases) for (lead in listOf(0.0, 4.21)) {
            val off = (lead * SAMPLE_RATE).toLong()
            // the take lies inside a loop of the bar, as on the emulator and as when a loop region is rehearsed
            val o = run("figure: $name, %.2f s in".format(lead), { f -> beat[Math.floorMod(f + off, beat.size.toLong()).toInt()] }, 34.0, link, period)
            val jumps = o.r.events.filter { it.kind == BleedAlign.EventKind.JUMP }
            val found = link.jumps.all { j -> jumps.any { abs(it.atFrame / 48000.0 - j.atSec) < 0.8 && abs(it.ms - j.ms) < 6 } }
            if (!o.r.heard || o.worst > 6.0 || !found) bad += o.line
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun aJumpIsCutWhereItHappenedAlsoWhenTheClocksDriftFast() {
        // the emulator's two clocks drift apart by about 1 ms a second; a jump was then cut a second early (1.15)
        val beat = BtSim.figureBeat(60.0)
        val bad = ArrayList<String>()
        for (ppm in listOf(1100.0, -1100.0)) for (lead in listOf(0.0, 0.77, 1.31)) {
            val link = BtSim.Link(baseMs = 690.0, driftPpm = ppm, jumps = listOf(BtSim.Jump(4.76, 40.0), BtSim.Jump(11.77, -25.0), BtSim.Jump(20.77, 60.0)))
            val off = (lead * SAMPLE_RATE).toLong()
            val o = run("figure, %+.0f ppm, %.2f s in".format(ppm, lead), { f -> beat[Math.floorMod(f + off, beat.size.toLong()).toInt()] }, 34.0, link, BtSim.FIGURE_LOOP_SEC * 1000.0)
            val jumps = o.r.events.filter { it.kind == BleedAlign.EventKind.JUMP }
            if (!link.jumps.all { j -> jumps.any { abs(it.atFrame / 48000.0 - j.atSec) < 0.5 && abs(it.ms - j.ms) < 6 } }) bad += o.line
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun aFarJumpIsFollowedWhereTheTrackLooksNothingLikeItself() {
        // what plays is not a beat at all (a spoken backing track, here the synthetic voice): nothing repeats, so a
        // move of 400 ms that stays can only be the link
        val track = BtSim.voice(44.0, seed = 9)
        for (ms in listOf(400.0, -350.0)) {
            val link = BtSim.Link(baseMs = 200.0, jumps = listOf(BtSim.Jump(14.0, ms)))
            val o = run("spoken track, jump of %.0f ms".format(ms), { f -> if (f in track.indices) track[f.toInt()] * 0.7f else 0f }, 34.0, link, 0.0,
                room = BtSim.Room(beatLevel = 0.5f, voiceLevel = 0.25f))
            assertTrue(o.line, o.r.heard && o.worst < 6.0)
            assertEquals(o.line, 1, o.r.jumps)
        }
    }

    @Test
    fun aFarJumpOnABeatIsHeldOrFollowedButNeverInvented() {
        // a rhythmic beat is like itself at many distances: the far jump stays held (the listed price), or is
        // followed exactly; what must not happen is a delay that is neither
        val beat = BtSim.beat(40.0)
        val link = BtSim.Link(baseMs = 150.0, jumps = listOf(BtSim.Jump(15.0, 400.0)))
        val o = run("beat, jump of 400 ms", { f -> if (f in beat.indices) beat[f.toInt()] else 0f }, 34.0, link, 0.0)
        assertTrue(o.line, o.r.heard)
        val after = o.r.lagAt(25L * SAMPLE_RATE) * 1000.0 / SAMPLE_RATE
        assertTrue(o.line, abs(after - 150.0) < 3 || abs(after - 550.0) < 3)
    }

    @Test
    fun aSongThatDoesNotRepeatIsUntouched() {
        // the delay leaves the range on a beat with no repetition to read it at: nothing to follow, the old value is
        // held as before, and nothing is invented
        val bad = ArrayList<String>()
        for (seed in listOf(11L, 12L, 13L, 14L)) for ((base, jump) in listOf(1170.0 to 60.0, -775.0 to -60.0, 1185.0 to 85.0)) for (bpm in listOf(92.5, 104.0)) {
            val beat = BtSim.beat(40.0, bpm = bpm, seed = seed)
            val link = BtSim.Link(baseMs = base, jumps = listOf(BtSim.Jump(15.0, jump)))
            val o = run("no repetition, seed $seed, %.1f bpm, %.0f ms then %+.0f".format(bpm, base, jump), { f -> if (f in beat.indices) beat[f.toInt()] else 0f }, 34.0, link, 0.0)
            val before = o.r.lagAt(8L * SAMPLE_RATE) * 1000.0 / SAMPLE_RATE
            if (!o.r.heard || abs(before - base) > 3.0 || o.r.events.any { it.kind == BleedAlign.EventKind.JUMP && abs(it.ms - jump) > 6 }) bad += o.line
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }
}
