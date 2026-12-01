package app.booth

import app.booth.audio.BleedAlign
import app.booth.model.SAMPLE_RATE
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * A beat repeats: at 120 BPM every 500 ms. The delay found must be the real one, not one a beat or half a bar away,
 * wherever the real one sits relative to what the engine assumed (the phone may or may not already know about most of
 * the Bluetooth delay, so "relative" can be near zero, negative, or several hundred ms).
 */
class BtAliasTest {
    private fun measure(bpm: Double, variation: Boolean, lagMs: Double, seconds: Double = 40.0, lead: Double = 0.0): BleedAlign.Result {
        val frames = (seconds * SAMPLE_RATE).toInt()
        val beat = BtSim.beat(seconds + 4, bpm = bpm, variation = variation)
        val off = (lead * SAMPLE_RATE).toLong() // the take starts [lead] s into the beat (0: together with it)
        val sent = { f: Long -> val g = f + off; if (g in beat.indices) beat[g.toInt()] else 0f }
        val mic = BtSim.record(frames, sent, BtSim.voice(seconds), BtSim.Link(baseMs = lagMs), BtSim.Room())
        // as the app does it: the reference with 1.3 s either side of the take
        val pad = 62_400
        val ref = BtSim.decimate(FloatArray(frames + 2 * pad) { sent(it.toLong() - pad) })
        return BleedAlign.analyse(ref, BtSim.decimate(mic), refLead = pad / BleedAlign.DECIM)
    }

    @Test
    fun theDelayIsNotFoundABeatAway() {
        val bad = ArrayList<String>()
        for (variation in listOf(true, false)) for (lead in listOf(0.0, 7.3)) for (lag in listOf(-700.0, -450.0, -120.0, -40.0, 0.0, 35.0, 180.0, 270.0, 480.0, 640.0, 900.0, 1150.0)) {
            val r = measure(120.0, variation, lag, lead = lead)
            val line = "BT-ALIAS 120 bpm variation=%-5s lead=%.1f true %6.1f ms -> %s".format(variation, lead, lag, if (r.heard) "%.1f ms (pnr %.0f) %s".format(r.latencyMs, r.pnr, r.events.joinToString { "${it.kind}@%.1fs:%.0fms".format(it.atFrame / 48000.0, it.ms) }) else "not heard")
            println(line)
            if (!r.heard || abs(r.latencyMs - lag) > 5 || r.segments.size != 1) bad += line
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }
}
