package app.booth

import app.booth.audio.Calibration
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class CalibrationTest {
    /** What a microphone would capture: the clicks, [delay] frames late (per click), quieter, in room noise. */
    private fun capture(takeStart: Long, level: Float = 0.1f, noise: Float = 0.004f, delay: (Int) -> Int): FloatArray {
        val rnd = Random(3)
        val x = FloatArray((Calibration.TOTAL - takeStart).toInt()) { (rnd.nextFloat() * 2f - 1f) * noise }
        val t = Calibration.template()
        for (k in 0 until Calibration.CLICKS) {
            val at = (Calibration.clickPosition(k) - takeStart).toInt() + delay(k)
            for (i in t.indices) x[at + i] += t[i] * level
        }
        return x
    }

    @Test
    fun measuresAKnownDelay() {
        for (delayFrames in intArrayOf(0, 1800, -960, 9000, 17000, -17000)) {
            val takeStart = -24000L // the take began 500 ms before the timeline's zero
            val r = Calibration.analyse(capture(takeStart) { delayFrames }, takeStart)
            assertTrue(r.message, r.ok)
            assertEquals(Calibration.CLICKS, r.detected)
            assertEquals(delayFrames * 1000.0 / SAMPLE_RATE, r.residualMs, 0.05)
            assertTrue(r.spreadMs < 0.1)
        }
    }

    @Test
    fun toleratesAFewBadClicksButRejectsAnUnstableRoute() {
        val takeStart = 0L
        val twoOutliers = Calibration.analyse(capture(takeStart) { k -> if (k == 3 || k == 8) 6000 else 1200 }, takeStart)
        assertTrue(twoOutliers.ok)
        assertEquals(25.0, twoOutliers.residualMs, 0.05)
        assertEquals(Calibration.CLICKS - 2, twoOutliers.detected)

        val unstable = Calibration.analyse(capture(takeStart) { k -> k * 300 }, takeStart)
        assertFalse(unstable.ok)
    }

    @Test
    fun refusesWhenTheClicksAreNotAudible() {
        val r = Calibration.analyse(capture(0L, level = 0f) { 0 }, 0L)
        assertFalse(r.ok)
        assertTrue(r.message.contains("Could not hear"))
    }

    // ------------------------------------------------------------------ the phone-audio click test (1.14)

    /** The test as the phone-audio capture holds it: digital clicks, starting [at] frames into the file. */
    private fun captured(at: Int): FloatArray {
        val x = FloatArray(at + Calibration.TOTAL.toInt() + SAMPLE_RATE / 2)
        val t = Calibration.template()
        for (k in 0 until Calibration.CLICKS) System.arraycopy(t, 0, x, at + Calibration.clickPosition(k).toInt(), t.size)
        return x
    }

    /** What the microphone holds: it began [micStart] frames after the capture and hears each click [lag] frames late. */
    private fun heard(at: Int, micStart: Int, lag: Int, level: Float = 0.08f, noise: Float = 0.004f): FloatArray {
        val rnd = Random(5)
        val x = FloatArray(at + Calibration.TOTAL.toInt() + SAMPLE_RATE * 2) { (rnd.nextFloat() * 2f - 1f) * noise }
        val t = Calibration.template()
        for (k in 0 until Calibration.CLICKS) {
            val f = at + Calibration.clickPosition(k).toInt() + lag - micStart
            for (i in t.indices) if (f + i in x.indices) x[f + i] += t[i] * level
        }
        return x
    }

    @Test
    fun thePhoneAudioTestMeasuresHowLongAfterTheCaptureTheMicrophoneHearsAClick() {
        val at = 33_723 // the clicks began 0.7 s into the capture
        for (micStart in intArrayOf(0, 2400)) for (lag in intArrayOf(0, 3120, 10_560, 40_000, 66_000, -2400)) {
            val (c, m) = Calibration.captureLag(captured(at), heard(at, micStart, lag), micStart.toLong())
            assertTrue(c.ok); assertEquals(at.toDouble(), c.lagFrames, 0.01)
            assertTrue("lag $lag", m != null && m.ok)
            assertEquals(lag.toDouble(), m!!.lagFrames, 2.0)
            assertEquals(Calibration.CLICKS, m.detected)
        }
        // a session's origin on the timeline moves both alike
        val (_, m) = Calibration.captureLag(captured(at), heard(at, 2400, 3120), 500_000L + 2400, origin = 500_000L)
        assertEquals(3120.0, m!!.lagFrames, 2.0)
    }

    @Test
    fun aRecorderRunningAtASlightlyDifferentRateStillGivesOneDelay() {
        // 700 ppm (the emulator's microphone against its output): 3 ms from the first click to the last
        val at = 33_600
        val rnd = Random(5)
        val x = FloatArray(at + Calibration.TOTAL.toInt() + SAMPLE_RATE * 2) { (rnd.nextFloat() * 2f - 1f) * 0.004f }
        val t = Calibration.template()
        val mid = (Calibration.clickPosition(0) + Calibration.clickPosition(Calibration.CLICKS - 1)) / 2
        for (k in 0 until Calibration.CLICKS) {
            val f = at + Calibration.clickPosition(k).toInt() + 4800 + Math.round((Calibration.clickPosition(k) - mid) * 700e-6).toInt()
            for (i in t.indices) x[f + i] += t[i] * 0.08f
        }
        val (_, m) = Calibration.captureLag(captured(at), x, 0)
        assertTrue(m!!.ok)
        assertEquals(Calibration.CLICKS, m.detected)
        assertEquals("the delay in the middle of the pattern", 4800.0, m.lagFrames, 3.0)
        assertTrue("${m.spreadMs}", m.spreadMs < 0.2)
    }

    @Test
    fun oneLoudKnockInTheRecordingDoesNotOutweighTheTwelveClicks() {
        // seen on the emulator: one full-scale pop in the microphone recording, and the test then found 5 of 12
        val at = 33_600
        val mic = heard(at, 2400, 9000)
        for (i in 0 until 600) mic[119_000 + i] = if (i % 2 == 0) 1f else -1f
        mic[150_000] = 1f
        val (_, m) = Calibration.captureLag(captured(at), mic, 2400)
        assertTrue(m!!.ok)
        assertEquals(9000.0, m.lagFrames, 2.0)
        assertTrue(m.detected >= Calibration.CLICKS - 1)
    }

    @Test
    fun thePhoneAudioTestSaysSoWhenTheClicksAreMissingOnEitherSide() {
        val at = 30_000
        // nothing in the microphone (the headphone was not held to it)
        val (c1, m1) = Calibration.captureLag(captured(at), heard(at, 0, 3000, level = 0f), 0)
        assertTrue(c1.ok); assertFalse(m1!!.ok); assertFalse(m1.uneven)
        // nothing in the capture (Android did not hand rec_booth its own sound)
        val (c2, m2) = Calibration.captureLag(FloatArray(captured(at).size), heard(at, 0, 3000), 0)
        assertFalse(c2.ok); assertEquals(null, m2)
        // a delay outside the 1.5 s the test can tell apart is not mistaken for one inside
        val (_, m3) = Calibration.captureLag(captured(at), heard(at, 0, 100_000), 0)
        assertFalse(m3!!.ok)
    }

    @Test
    fun aMicrophoneFeedThatRepeatsTheClicksEveryOneAndAHalfSecondsGivesExactlyOneDelayInTheWindow() {
        // the emulator's microphone cannot hear its loudspeaker; its feed holds the click pattern folded into 1.5 s,
        // over and over (tools/e2e_capcal.sh). Whatever the phase, one delay in the 1.5 s window fits all twelve clicks.
        val period = SAMPLE_RATE * 3 / 2
        val t = Calibration.template()
        val tile = FloatArray(period)
        for (k in 0 until Calibration.CLICKS) for (i in t.indices) tile[((Calibration.clickPosition(k) + i) % period).toInt()] += t[i] * 0.3f
        for (phase in intArrayOf(0, 11_111, 47_000, 70_001)) {
            val mic = FloatArray(9 * SAMPLE_RATE) { tile[(it + phase) % period] }
            val (c, m) = Calibration.captureLag(captured(33_600), mic, 1200)
            assertTrue(c.ok); assertTrue("phase $phase", m!!.ok)
            assertEquals(Calibration.CLICKS, m.detected)
            assertTrue(m.lagFrames >= Calibration.CAPTURE_MIN_MS * 48.0 - 1 && m.lagFrames <= Calibration.CAPTURE_MAX_MS * 48.0 + 1)
            // and it is the feed's phase: mic frame f holds tile[(f + phase) % period]
            val expect = Math.floorMod(-(33_600L - 1200 + phase), period.toLong())
            val got = Math.floorMod(Math.round(m.lagFrames), period.toLong())
            assertTrue("phase $phase: $got vs $expect", minOf(Math.floorMod(got - expect, period.toLong()), Math.floorMod(expect - got, period.toLong())) <= 2)
        }
    }
}
