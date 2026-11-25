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
}
