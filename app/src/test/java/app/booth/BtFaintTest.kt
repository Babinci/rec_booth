package app.booth

import app.booth.audio.BleedAlign
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The first real take over a Bluetooth speaker (25 November 2026, 86.3 s): the beat was in the recording, 87 ms
 * earlier than the phone's estimate and steady, but so far under the voice that no 2 s of it showed the beat; 1.9
 * said "not heard" and left the take 87 ms out. Only the measured numbers are used here (length, delay, that it
 * was steady and faint); the audio is simulated.
 */
class BtFaintTest {
    private fun measure(seconds: Double, lagMs: Double, level: Float, voiceSeed: Long = 5, jumpAt: Double = -1.0): BleedAlign.Result {
        val beat = BtSim.beat(seconds + 12, bpm = 90.0)
        val frames = (seconds * SAMPLE_RATE).toInt()
        val off = 5L * SAMPLE_RATE
        val sent = { f: Long -> val g = f + off; if (g in beat.indices) beat[g.toInt()] else 0f }
        val link = BtSim.Link(baseMs = lagMs, jumps = if (jumpAt > 0) listOf(BtSim.Jump(jumpAt, 60.0)) else emptyList())
        val mic = BtSim.record(frames, sent, BtSim.voice(seconds, voiceSeed), link, BtSim.Room(beatLevel = level))
        val pad = 62_400
        val ref = BtSim.decimate(FloatArray(frames + 2 * pad) { sent(it.toLong() - pad) })
        return BleedAlign.analyse(ref, BtSim.decimate(mic), refLead = pad / BleedAlign.DECIM)
    }

    @Test
    fun aBeatTooFaintForAnyWindowIsFoundByAddingUpTheTake() {
        var faintSeen = 0
        for (level in listOf(0.5f, 0.05f, 0.02f, 0.012f, 0.008f, 0.005f, 0.003f, 0.0f)) {
            val r = measure(86.3, -87.0, level)
            println("BT-FAINT beat level %.3f (voice 0.5): %s".format(level, if (!r.heard) "not heard" else "%s %.1f ms, confidence %.1f, agreeing %.0f %%".format(if (r.weak) "faint," else "heard,", r.latencyMs, r.pnr, r.coverage * 100)))
            if (level == 0f) assertFalse(r.heard)
            // whatever is claimed is right: never a delay that is not there
            if (r.heard) { assertEquals(-87.0, r.latencyMs, 5.0); assertEquals(1, r.segments.size) }
            if (r.heard && r.weak) faintSeen++
        }
        assertTrue("some level is found only by adding up", faintSeen >= 2)
    }

    @Test
    fun aVoiceAloneIsNeverTakenForAFaintBeat() {
        for (seed in 1L..12L) assertFalse("voice seed $seed", measure(60.0, 0.0, 0f, voiceSeed = seed).heard)
    }

    @Test
    fun aFaintBeatWhoseDelayJumpsIsNotGivenOneWrongDelay() {
        // the delay moves by 60 ms in the middle: there is no one delay; either nothing is claimed, or the delay of the larger part
        val r = measure(86.3, -87.0, 0.004f, jumpAt = 30.0)
        println("BT-FAINT with a 60 ms jump at 30 s: " + if (r.heard) "%.1f ms, agreeing %.0f %%".format(r.latencyMs, r.coverage * 100) else "not heard")
        if (r.heard) { assertTrue(r.weak); assertTrue(abs(r.latencyMs - (-27.0)) <= 5.0) }
    }
}
